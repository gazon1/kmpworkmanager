package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.backend.EXACT_FOLLOW_UP_UNSUPPORTED
import dev.brewkits.kmpworkmanager.backend.validateChainPolicy
import dev.brewkits.kmpworkmanager.backend.valueOrThrow
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import dev.brewkits.kmpworkmanager.utils.BackoffJitter

/**
 * Android implementation of BackgroundTaskScheduler using WorkManager.
 */
open class NativeTaskScheduler(private val context: Context) : BackgroundTaskScheduler {

    private val workManager = WorkManager.getInstance(context)

    /**
     * The library-owned execution slot of this scheduler.
     *
     * WorkManager serializes the work of one unique name; a run-now execution and the
     * scheduled execution of the same task live under different names, so the exclusion of
     * two executions of one task is state the library has to keep itself.
     */
    private val coordinator = NativeExecutionCoordinator(context, workManager)

    /** Builds the WorkManager payload of the tasks: data, constraints and backoff. */
    private val workData = NativeWorkDataBuilder(context)

    init {
        // Clean up any leaked overflow JSON files from previous crashed sessions
        cleanupZombieInputFiles(context)
        // The workers are created by WorkManager, outside any scheduler instance: they need
        // a way to reach the coordinator that owns the slot of their task.
        NativeExecutionCoordinatorHolder.install(coordinator)
    }

    companion object {
        const val TAG_KMP_TASK = "kmp-worker-task"
        const val KEY_INPUT_JSON_FILE = "inputJsonFile"
        // Retry ceiling stamped from Constraints.maxRetries and read back by BaseKmpWorker.
        // Absent → treated as -1 (uncapped). WorkManager has no native max-retry API.
        const val KEY_MAX_RETRIES = "maxRetries"
        // Chain identity, stamped per-step by enqueueChain()/createWorkRequest() and read back
        // by BaseKmpWorker to populate TelemetryHook events and ExecutionRecord. Namespaced
        // (kmp_ prefix) rather than a bare key because WorkContinuation.then() merges a
        // prerequisite step's outputData into the next step's inputData via the default
        // OverwritingInputMerger — a user worker whose own outputData happened to use a bare key
        // would silently clobber this stamp for step 2+.
        const val KEY_CHAIN_ID = "kmp_chain_id"
        const val KEY_STEP_INDEX = "kmp_step_index"
        const val KEY_TOTAL_STEPS = "kmp_total_steps"
        // Per-task deadline: Unix epoch ms. BaseKmpWorker checks this before calling doWork().
        const val KEY_DEADLINE_MS = "kmp_deadline_ms"
        // InputMerger: flag indicating the previous step's output should be merged into inputJson.
        const val KEY_MERGE_PREVIOUS_OUTPUT = "kmp_merge_previous_output"

        // The caller-facing id of the task this work belongs to. It is what the execution
        // slot of the task is keyed by, so that a run-now execution and the scheduled
        // execution of the same task know they belong together.
        const val KEY_TASK_ID = "kmp_task_id"

        // The identity of the execution this work runs. It is the id of the WorkManager
        // request, so a caller can reattach to the execution after a process recreation.
        const val KEY_EXECUTION_ID = "kmp_execution_id"

        // True for the execution of a run-now request (and for its follow-up). A scheduled
        // execution is not one: it does not occupy the immediate slot of the task.
        const val KEY_RUN_NOW = "kmp_run_now"
        /**
         * InputMerger transport key. [BaseKmpWorker] writes the worker's
         * `WorkerResult.Success.data` here as a JSON string on success; WorkManager's default
         * `OverwritingInputMerger` then copies it into the next chain step's `inputData`,
         * where [BaseKmpWorker] reads it back if that step set [KEY_MERGE_PREVIOUS_OUTPUT].
         *
         * Namespaced for the same reason as [KEY_CHAIN_ID]: everything a prerequisite emits
         * lands in the successor's input, so a bare key could be clobbered by a user worker.
         */
        const val KEY_STEP_OUTPUT = "kmp_step_output"
        internal const val OVERFLOW_THRESHOLD_BYTES = 8192 // 8 KB

        /**
         * WorkManager's hard ceiling on one serialized [androidx.work.Data]
         * (`androidx.work.Data.MAX_DATA_BYTES`). Mirrored here rather than referenced because
         * the constant is not public API.
         */
        internal const val MAX_WORK_DATA_BYTES = 10240

        /**
         * WorkManager's floor on a periodic task's flex window
         * (`PeriodicWorkRequest.MIN_PERIODIC_FLEX_MILLIS`). Mirrored rather than referenced so
         * the clamp and the warning that reports it cannot drift apart.
         */
        internal const val MIN_FLEX_MS = 5 * 60 * 1000L

        /**
         * Spill threshold for a **chain step's** `inputJson`, and the ceiling
         * [BaseKmpWorker] applies to a chain step's forwarded output. Together they are the
         * shared budget the two sides of a chain hop have to live inside.
         *
         * **Why they are smaller than [OVERFLOW_THRESHOLD_BYTES].** A chain step's input and
         * its predecessor's output do not travel separately: WorkManager's `WorkerWrapper`
         * merges every prerequisite's `outputData` into the successor's `inputData` through
         * an `InputMerger` before the worker runs, and `InputMerger.merge` ends in
         * `Data.Builder.build()`, which enforces [MAX_WORK_DATA_BYTES]. Checking the two
         * halves independently against 8 KB let a perfectly legal pair — measured at 8 506
         * and 8 222 bytes — meet at 16 KB and blow the cap. The chain then died inside
         * WorkerWrapper with `IllegalStateException: Data cannot occupy more than 10240 bytes
         * when serialized`, before the successor's `doWork` was ever called, so no worker
         * code could observe or report it.
         *
         * The merge is unconditional: it happens for every chained step, whether or not the
         * step set [KEY_MERGE_PREVIOUS_OUTPUT] (that flag only tells [BaseKmpWorker] whether
         * to *read* the merged value). So the budget applies to all chain steps.
         *
         * **Why the split is lopsided.** Input over budget spills losslessly to a `cacheDir`
         * file; output over budget is dropped (see [BaseKmpWorker]'s `buildStepOutputData`
         * for why spilling output has no owner to clean it up). Output therefore gets the
         * larger share — the aim is to drop as little as possible. The 2 048 left over covers
         * key names, the chain stamps, and serialization overhead, measured at ~314 bytes for
         * a typical step; standalone tasks are unaffected and keep the full 8 KB.
         */
        internal const val CHAIN_STEP_INPUT_BUDGET_BYTES = 2048
        internal const val CHAIN_STEP_OUTPUT_BUDGET_BYTES = 6144
        private const val ZOMBIE_FILE_MAX_AGE_MS = 24 * 60 * 60 * 1000L // 24 hours

        /**
         * Hard ceiling on the `inputJson` an exact alarm's [AlarmStore.save] will persist.
         *
         * Unlike the Intent-extra path (which spills anything over [OVERFLOW_THRESHOLD_BYTES]
         * to a `cacheDir` file — see the overflow branch below), [AlarmStore] always writes
         * the FULL `inputJson` string into `SharedPreferences` so the value survives a reboot
         * even if `cacheDir` is cleared (see [AlarmStore]'s class doc). That design has no
         * upper bound of its own — an unusually large `inputJson` would previously be written
         * as-is, growing the single `SharedPreferences` XML file every exact-alarm task
         * shares (bloating parse/write time for ALL of them, not just the large one). 200 KB
         * is generous for the input-JSON use case this trigger type targets (a small payload
         * describing what to do) while still catching a clearly-pathological value before it
         * reaches persistent storage.
         */
        private const val MAX_ALARM_PERSISTED_INPUT_JSON_BYTES = 200_000
        private val cleanupStarted = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * Resets the cleanup flag. Used only for testing.
         */
        internal fun resetCleanupStartedForTesting() {
            cleanupStarted.set(false)
        }

        /**
         * Scans `cacheDir` for overflow input-JSON files (`kmp_input_*.json`) older than
         * [ZOMBIE_FILE_MAX_AGE_MS] and deletes them.
         *
         * Uses CoroutineScope with Dispatchers.IO to reuse system threads.
         */
        fun cleanupZombieInputFiles(context: Context) {
            if (cleanupStarted.getAndSet(true)) return

            // Re-use I/O thread pool via Coroutines
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    sweepZombieInputFiles(context)
                } catch (e: Exception) {
                    Logger.w(LogTags.SCHEDULER, "Zombie file cleanup failed: ${e.message}")
                }
            }
        }

        /**
         * The sweep itself - the same work [cleanupZombieInputFiles] does, but without the
         * "once per process" guard and without the background dispatch.
         *
         * The production entry point runs the sweep on [Dispatchers.IO] in the background, so
         * no caller can observe when it is over. A caller that has to *assert* the state of
         * the cache directory afterwards - a test - would otherwise race that background
         * coroutine and fail for a reason that has nothing to do with the cleanup. This
         * function is the seam for that: the caller runs the sweep and the state is settled
         * when the call returns.
         *
         * @return the number of deleted files.
         */
        internal fun sweepZombieInputFiles(context: Context): Int {
            val cacheDir = context.cacheDir
            val cutoffMs = System.currentTimeMillis() - ZOMBIE_FILE_MAX_AGE_MS

            val zombies = cacheDir.listFiles { file ->
                file.name.startsWith("kmp_input_") &&
                    file.name.endsWith(".json") &&
                    file.lastModified() < cutoffMs
            } ?: return 0

            var deleted = 0
            var freed = 0L
            for (file in zombies) {
                freed += file.length()
                if (file.delete()) deleted++
            }

            if (deleted > 0) {
                Logger.i(LogTags.SCHEDULER, "Cleaned up $deleted zombie overflow file(s), freed ${freed / 1024}KB")
            }
            return deleted
        }
    }

    /**
     * True when unique work named [id] already exists in a non-terminal state
     * (`ENQUEUED`/`RUNNING`/`BLOCKED`) — i.e. exactly the situation in which WorkManager's
     * `ExistingWorkPolicy.KEEP` will discard an incoming request.
     *
     * **Why this has to be asked BEFORE the request is built (v3.5.0).** Building a request
     * is not side-effect-free: for an `inputJson` over [OVERFLOW_THRESHOLD_BYTES],
     * `buildWorkData` spills the payload to `cacheDir` and calls
     * `OverflowFileRegistry.register`, which deletes whatever overflow file the id was
     * previously pointing at. Under `KEEP` that stale file belongs to the task WorkManager
     * is about to keep, so the kept task's payload was destroyed before it ever ran —
     * `BaseKmpWorker.resolveInputJson` then logged "Overflow input file missing" and handed
     * the worker `null`, surfacing as a confusing `Failure("Input is null")` rather than as
     * the payload loss it actually was. `scheduleExactAlarm` never had this problem because
     * it has always short-circuited KEEP first; this brings the WorkManager paths in line.
     *
     * **Known race, deliberately accepted:** the existing work can finish between this check
     * and the enqueue, in which case the incoming request is skipped where WorkManager would
     * have accepted it. The window is small, the same one `scheduleExactAlarm`'s equivalent
     * guard has always had, and its failure mode (one skipped re-schedule under KEEP, whose
     * whole contract is "there is already one of these, do nothing") is far milder than
     * silently emptying a live task's input.
     */
    private suspend fun hasPendingUniqueWork(id: String): Boolean = try {
        workManager.getWorkInfosForUniqueWork(id).await().any { !it.state.isFinished }
    } catch (e: Exception) {
        // Never let a WorkManager query failure block scheduling: fall through to the normal
        // path, which is what happened before this guard existed.
        Logger.w(LogTags.SCHEDULER, "KEEP pre-check failed for '$id', proceeding: ${e.message}")
        false
    }

    @OptIn(AndroidOnly::class)
    override suspend fun enqueue(
        id: String,
        trigger: TaskTrigger,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String>,
        deadlineMs: Long?
    ): ScheduleResult {
        if (trigger is TaskTrigger.Exact && policy == ExistingPolicy.QUEUE_ONE_FOLLOW_UP) {
            Logger.w(LogTags.SCHEDULER, "Task '$id': $EXACT_FOLLOW_UP_UNSUPPORTED")
            return ScheduleResult.REJECTED_OS_POLICY
        }

        // Carries the standalone task's tags/deadline down the same path chain steps use,
        // so `enqueue(tags = ...)` and `TaskRequest(tags = ...)` are stamped identically.
        val taskMeta = TaskRequest(
            workerClassName = workerClassName,
            inputJson = inputJson,
            constraints = constraints,
            tags = tags,
            deadlineMs = deadlineMs
        )

        // Exact alarms bypass WorkManager entirely (AlarmManager + AlarmReceiver), so the
        // tag index and the inputData deadline stamp are both unavailable on that path.
        // Warn instead of silently dropping — a caller who tagged a task expects
        // cancelByTag() to reach it.
        if (trigger is TaskTrigger.Exact && (tags.isNotEmpty() || deadlineMs != null)) {
            Logger.w(
                LogTags.SCHEDULER,
                "Task '$id' uses TaskTrigger.Exact: tags and deadlineMs are NOT supported on the " +
                    "exact-alarm path (it uses AlarmManager, not WorkManager). cancelByTag() will not " +
                    "match this task — cancel it by id instead."
            )
        }

        // KEEP + already-pending ⇒ WorkManager would discard this request anyway. Return before
        // building it, because building it has destructive side effects on the kept task's
        // overflow file. TaskTrigger.Exact is excluded: it does not go through WorkManager and
        // runs its own equivalent guard inside scheduleExactAlarm.
        if (policy == ExistingPolicy.KEEP && trigger !is TaskTrigger.Exact && hasPendingUniqueWork(id)) {
            Logger.i(
                LogTags.SCHEDULER,
                "Task '$id' already pending and policy is KEEP — keeping the existing task, " +
                    "discarding this request (its input is left untouched)."
            )
            return ScheduleResult.ACCEPTED
        }

        // The task is remembered so that a run-now request knows what to execute. An exact
        // alarm runs on the AlarmManager path, which has no immediate execution.
        val registered = RegisteredTask(
            workerClassName = workerClassName,
            inputJson = inputJson,
            constraints = constraints,
            deadlineMs = deadlineMs,
            tags = tags,
            immediateSupported = trigger !is TaskTrigger.Exact
        )

        // The one-follow-up policy is decided before any work is built: a request that
        // collides with a running execution is retained as the one pending follow-up of the
        // task, and a request that collides with a pending execution is coalesced into it.
        // The payload of the request that reserved the follow-up wins; a request that arrives
        // while that follow-up is pending is coalesced into it and changes nothing.
        if (policy == ExistingPolicy.QUEUE_ONE_FOLLOW_UP) {
            when (coordinator.handleEnqueueFollowUp(id, registered)) {
                // The request is fully handled by the coordinator: it is the one pending
                // follow-up of the task, or it is coalesced into a pending execution.
                FollowUpDecision.Retained, FollowUpDecision.Coalesced -> return ScheduleResult.ACCEPTED
                // The registration was replaced or cancelled while the request was prepared:
                // the request is stale and creates nothing.
                FollowUpDecision.Stale -> return ScheduleResult.ACCEPTED
                // The reservation of the follow-up did not reach the disk: the request is
                // not accepted. A follow-up that was not stored would be lost in the next
                // process, and the scheduler SPI has no finer vocabulary for that than a
                // rejection.
                FollowUpDecision.Failed -> return ScheduleResult.REJECTED_OS_POLICY
                // Nothing of that identity is active: the request is enqueued normally.
                FollowUpDecision.NotApplicable -> Unit
            }
        }

        val result = when (trigger) {
            is TaskTrigger.Exact -> scheduleExactAlarm(id, trigger, workerClassName, constraints, inputJson, policy)
            is TaskTrigger.Periodic -> schedulePeriodicWork(id, trigger, workerClassName, constraints, inputJson, policy, taskMeta)
            is TaskTrigger.ContentUri -> scheduleContentUriWork(id, trigger, workerClassName, constraints, inputJson, policy, taskMeta)
            is TaskTrigger.Windowed -> {
                val now = System.currentTimeMillis()
                if (trigger.latest < now) {
                    Logger.w(LogTags.SCHEDULER, "Windowed task '$id' rejected: deadline already passed")
                    ScheduleResult.DEADLINE_ALREADY_PASSED
                } else {
                    val delayMs = (trigger.earliest - now).coerceAtLeast(0L)
                    val updatedConstraints = constraints.copy()
                    // A Windowed trigger's `latest` IS a deadline, so honour it as one even when
                    // the caller passed no explicit deadlineMs. WorkManager cannot enforce
                    // `latest` itself; stamping it here lets BaseKmpWorker skip a run the OS
                    // delayed past the window.
                    scheduleOneTimeWork(
                        id, TaskTrigger.OneTime(initialDelayMs = delayMs),
                        workerClassName, updatedConstraints, inputJson, policy,
                        taskMeta.copy(deadlineMs = deadlineMs ?: trigger.latest)
                    )
                }
            }
            is TaskTrigger.OneTime -> scheduleOneTimeWork(id, trigger, workerClassName, constraints, inputJson, policy, taskMeta)
        }

        if (result == ScheduleResult.ACCEPTED) {
            // The coordinator is told the policy that was really applied: a one-time task
            // that was updated is a replacement, because WorkManager replaces its work.
            if (!coordinator.register(id, registered, effectivePolicy(trigger, policy))) {
                return ScheduleResult.REJECTED_OS_POLICY
            }
            val delayMs = when (trigger) {
                is TaskTrigger.OneTime -> trigger.initialDelayMs
                is TaskTrigger.Periodic -> trigger.initialDelayMs
                is TaskTrigger.Windowed -> (trigger.earliest - System.currentTimeMillis()).coerceAtLeast(0L)
                is TaskTrigger.Exact -> (trigger.atEpochMillis - System.currentTimeMillis()).coerceAtLeast(0L)
                else -> 0L
            }
            KmpWorkManagerRuntime.notifyTaskScheduled(
                TelemetryHook.TaskScheduledEvent(
                    taskId = id,
                    taskName = workerClassName,
                    triggerType = trigger::class.simpleName ?: "Unknown",
                    initialDelayMs = delayMs,
                    platform = "android"
                )
            )
        }
        
        return result
    }

    /**
     * The policy that was really applied to the work of the task.
     *
     * `UPDATE` only means something for a periodic task: it changes the payload of the
     * task without resetting its timer. Every other trigger has no timer to keep, and
     * WorkManager replaces the work of a one-time, a windowed or a content-uri task - so an
     * update of such a task is a replacement, and the registration has to say the same.
     */
    private fun effectivePolicy(trigger: TaskTrigger, policy: ExistingPolicy): ExistingPolicy = when {
        policy != ExistingPolicy.UPDATE -> policy
        trigger is TaskTrigger.Periodic -> ExistingPolicy.UPDATE
        else -> ExistingPolicy.REPLACE
    }

    private fun scheduleOneTimeWork(
        id: String,
        trigger: TaskTrigger.OneTime,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        taskMeta: TaskRequest? = null
    ): ScheduleResult {
        Logger.i(LogTags.SCHEDULER, "Scheduling one-time task - ID: '$id', Delay: ${trigger.initialDelayMs}ms")

        val workManagerPolicy = when (policy) {
            ExistingPolicy.KEEP -> ExistingWorkPolicy.KEEP
            ExistingPolicy.REPLACE,
            ExistingPolicy.UPDATE -> ExistingWorkPolicy.REPLACE  // UPDATE has no meaning for one-time tasks
            // The one-follow-up policy is decided in enqueue(), before any work is built:
            // by the time a request reaches this point, nothing of that identity is active,
            // so the request is enqueued normally.
            ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> ExistingWorkPolicy.KEEP
        }

        val wmConstraints = workData.buildConstraints(constraints)
        val workRequest = try {
            Logger.d(LogTags.SCHEDULER, "Building request for $workerClassName")
            buildOneTimeWorkRequest(
                id, workerClassName, constraints, inputJson,
                "one-time", trigger.initialDelayMs, wmConstraints,
                task = taskMeta
            )
        } catch (e: IllegalArgumentException) {
            Logger.e(LogTags.SCHEDULER, "Rejecting one-time task '$id': ${e.message}", e)
            return ScheduleResult.REJECTED_OS_POLICY
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "Rejecting one-time task '$id' due to unexpected error", e)
            return ScheduleResult.REJECTED_OS_POLICY
        }

        workManager.enqueueUniqueWork(id, workManagerPolicy, workRequest)
        return ScheduleResult.ACCEPTED
    }

    private fun schedulePeriodicWork(
        id: String,
        trigger: TaskTrigger.Periodic,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        taskMeta: TaskRequest? = null
    ): ScheduleResult {
        val intervalMs = trigger.intervalMs
        // WorkManager requires flexMs >= 5 min. Default to half the interval when not specified.
        // Clamp between the OS minimum and the interval (flex > interval is nonsensical).
        // If runImmediately is true, we use the full interval as flexMs to allow immediate execution.
        val effectiveFlexMs = workData.resolveFlexMs(id, trigger, intervalMs)

        // When runImmediately = false and no explicit delay is set, defer first run by one
        // full interval. This eliminates the workaround of setting initialDelayMs = intervalMs.
        val effectiveInitialDelayMs = if (!trigger.runImmediately && trigger.initialDelayMs == 0L) {
            intervalMs
        } else {
            trigger.initialDelayMs
        }

        Logger.i(LogTags.SCHEDULER, "Scheduling periodic task - ID: '$id', Interval: ${intervalMs}ms, " +
            "Flex: ${effectiveFlexMs}ms, EffectiveInitialDelay: ${effectiveInitialDelayMs}ms, runImmediately: ${trigger.runImmediately}")

        val workManagerPolicy = when (policy) {
            ExistingPolicy.KEEP -> androidx.work.ExistingPeriodicWorkPolicy.KEEP
            ExistingPolicy.REPLACE -> androidx.work.ExistingPeriodicWorkPolicy.REPLACE
            // UPDATE: preserve the existing schedule interval — only constraints/input change.
            // Requires WorkManager 2.8+. Safe to use: minSdk for this lib is API 26 (WM 2.7 era)
            // but WM 2.8 is pulled transitively via androidx.work:work-runtime:2.8+.
            ExistingPolicy.UPDATE -> androidx.work.ExistingPeriodicWorkPolicy.UPDATE
            // The one-follow-up policy is decided in enqueue(), before any work is built:
            // by the time a request reaches this point, nothing of that identity is active,
            // so the request is enqueued normally.
            ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> androidx.work.ExistingPeriodicWorkPolicy.KEEP
        }

        val wmConstraints = workData.buildConstraints(constraints)

        // The id of the request is the id of the execution of a periodic task. A
        // periodic work has one id for all of its periods, so the periods of a periodic task
        // share one execution identity - the run-now executions, the ones a caller waits for,
        // always have an id of their own.
        val executionId = java.util.UUID.randomUUID().toString()
        val payload = try {
            workData.buildPeriodic(id, workerClassName, inputJson, executionId)
        } catch (e: IllegalArgumentException) {
            Logger.e(LogTags.SCHEDULER, "Rejecting periodic task '$id': ${e.message}")
            return ScheduleResult.REJECTED_OS_POLICY
        }

        // Wrapped in try-catch to match scheduleOneTimeTask/scheduleContentUriWork — an
        // invalid Constraints/backoff combination should reject gracefully with
        // REJECTED_OS_POLICY, not throw out of this suspend enqueue() call.
        try {
            val builder = PeriodicWorkRequestBuilder<KmpWorker>(
                intervalMs, TimeUnit.MILLISECONDS,
                effectiveFlexMs, TimeUnit.MILLISECONDS
            )
                .setId(java.util.UUID.fromString(executionId))
                .setInitialDelay(effectiveInitialDelayMs, TimeUnit.MILLISECONDS)
                .setConstraints(wmConstraints)
                .setInputData(payload)
                .applyBackoff(constraints)
                .addTag(TAG_KMP_TASK)
                .addTag("type-periodic")
                .addTag("id-$id")
                .addTag("worker-$workerClassName")

            // Same "user-" namespacing as one-time work so cancelByTag() resolves periodic tasks too.
            taskMeta?.tags?.forEach { builder.addTag("user-$it") }

            // NOTE: deadlineMs is deliberately NOT stamped for periodic work. A deadline is a
            // one-shot concept ("skip if it hasn't started by T"); applied to a recurring task it
            // would permanently disable every future run once T passes, which is a cancel, not a
            // deadline. Callers wanting that should cancel the task instead.
            if (taskMeta?.deadlineMs != null) {
                Logger.w(
                    LogTags.SCHEDULER,
                    "Periodic task '$id' declared deadlineMs — ignored. A deadline would silently kill " +
                        "every run after it elapses; cancel the task instead."
                )
            }

            workManager.enqueueUniquePeriodicWork(id, workManagerPolicy, builder.build())
            return ScheduleResult.ACCEPTED
        } catch (e: IllegalArgumentException) {
            Logger.e(LogTags.SCHEDULER, "Rejecting periodic task '$id': ${e.message}", e)
            return ScheduleResult.REJECTED_OS_POLICY
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "Rejecting periodic task '$id' due to unexpected error", e)
            return ScheduleResult.REJECTED_OS_POLICY
        }
    }

    @OptIn(AndroidOnly::class)
    private fun scheduleContentUriWork(
        id: String,
        trigger: TaskTrigger.ContentUri,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        taskMeta: TaskRequest? = null
    ): ScheduleResult {
        val workManagerPolicy = when (policy) {
            ExistingPolicy.KEEP -> ExistingWorkPolicy.KEEP
            ExistingPolicy.REPLACE,
            ExistingPolicy.UPDATE -> ExistingWorkPolicy.REPLACE
            // The one-follow-up policy is decided in enqueue(), before any work is built:
            // by the time a request reaches this point, nothing of that identity is active,
            // so the request is enqueued normally.
            ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> ExistingWorkPolicy.KEEP
        }

        val wmConstraints = workData.buildConstraints(constraints) { builder ->
            builder.addContentUriTrigger(
                android.net.Uri.parse(trigger.uriString),
                trigger.triggerForDescendants
            )
        }

        val workRequest = try {
            buildOneTimeWorkRequest(
                id, workerClassName, constraints, inputJson,
                "content-uri", 0L, wmConstraints,
                task = taskMeta
            )
        } catch (e: IllegalArgumentException) {
            return ScheduleResult.REJECTED_OS_POLICY
        }

        workManager.enqueueUniqueWork(id, workManagerPolicy, workRequest)
        return ScheduleResult.ACCEPTED
    }

    @OptIn(AndroidOnly::class)
    private fun scheduleExactAlarm(
        id: String,
        trigger: TaskTrigger.Exact,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy
    ): ScheduleResult {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val canSchedule = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) alarmManager.canScheduleExactAlarms() else true

        Logger.i(LogTags.ALARM, "Package: ${context.packageName}, canSchedule: $canSchedule")

        // The whole decision and the whole action run in ONE critical section — the lock of
        // [ExactAlarms], the same lock the reconciliation and the cancellation take.
        //
        // **Why the decision has to be inside it.** The `KEEP` policy asks "is there already
        // an alarm for this id?" — and the answer is only meaningful together with the action
        // that follows it. Decided outside the lock, the answer is a snapshot that another
        // scheduling can invalidate in the window between the question and the action: a
        // concurrent `REPLACE` saves its metadata and registers its PendingIntent, and the
        // `KEEP` request — which saw nothing — then cancels that PendingIntent and overwrites
        // that metadata. A `KEEP` would have turned into a `REPLACE`, and the request that
        // arrived second would have won. Two concurrent `KEEP` requests race the same way:
        // both can see nothing and both write.
        //
        // Inside the lock the question and the action are atomic: a scheduling either happens
        // completely before the critical section (and the `KEEP` request sees its record and
        // keeps it) or completely after it (and the `REPLACE` request replaces the alarm the
        // `KEEP` request has just registered — which is what a `REPLACE` is for). The lock is
        // **process-local**: it protects against the races inside one process, it says nothing
        // about a second process.
        //
        // The order of the checks inside the section is the order they had before: the `KEEP`
        // guard comes first, so a `KEEP` request for an id that is already armed is accepted
        // without a permission, without a payload check and without a receiver — it changes
        // nothing at all.
        return synchronized(ExactAlarms.lock) {
            if (policy == ExistingPolicy.KEEP && AlarmStore.getFutureAlarms(context).any { it.id == id }) {
                Logger.i(
                    LogTags.ALARM,
                    "Exact alarm '$id' already exists and the policy is KEEP — keeping the existing alarm " +
                        "(its worker, its input and its trigger time stay untouched)."
                )
                return@synchronized ScheduleResult.ACCEPTED
            }

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S && !canSchedule) {
                Logger.e(LogTags.ALARM, "SCHEDULE_EXACT_ALARM permission not granted — rejecting exact alarm for '$id'")
                return@synchronized ScheduleResult.REJECTED_OS_POLICY
            }

            // AlarmStore.save() below always persists the FULL inputJson into SharedPreferences
            // (unlike the Intent-extra path just below, which spills large payloads to a
            // cacheDir file) — reject clearly-pathological sizes now rather than silently
            // bloating the shared alarms.xml file every exact-alarm task reads/writes.
            if (inputJson != null && inputJson.encodeToByteArray().size > MAX_ALARM_PERSISTED_INPUT_JSON_BYTES) {
                Logger.e(
                    LogTags.ALARM,
                    "Rejecting exact alarm '$id': inputJson (${inputJson.encodeToByteArray().size} bytes) exceeds " +
                        "the $MAX_ALARM_PERSISTED_INPUT_JSON_BYTES byte limit for AlarmStore persistence. " +
                        "Exact alarms persist their full input to SharedPreferences for reboot-survival; " +
                        "use a smaller payload or a different trigger type for large inputs."
                )
                return@synchronized ScheduleResult.REJECTED_OS_POLICY
            }

            val receiverClass = getAlarmReceiverClass() ?: return@synchronized ScheduleResult.REJECTED_OS_POLICY

            // The intent and the PendingIntent are built by [ExactAlarms] — the same path the
            // reconciliation uses to restore an alarm. Two paths that build a PendingIntent
            // would drift apart (a different request code, a different receiver, a different
            // spill threshold), and the drift would only show up as an alarm that never fires.
            val metadata = AlarmStore.AlarmMetadata(
                id = id,
                atEpochMillis = trigger.atEpochMillis,
                workerClassName = workerClassName,
                inputJson = inputJson,
                // The receiver of the alarm is stored with it: the reconciliation has to rebuild
                // the very same PendingIntent, and a host app may have its own receiver.
                receiverClassName = receiverClass.name
            )

            // Cancel any stale PendingIntent first (idempotency guard — handles divergence between
            // AlarmStore and AlarmManager state, e.g. after AlarmStore clear without AlarmManager cancel).
            //
            // The previous registration has to be cancelled with the receiver it was registered
            // with: the component of a PendingIntent is part of its identity, so a receiver that
            // changed (an app update that renamed the receiver) leaves the old registration
            // alive — the old alarm would fire next to the new one, with a trigger time that
            // was replaced long ago. The previous record is read before it is overwritten.
            val previous = AlarmStore.find(context, id)
            val cancellation = ExactAlarms.cancelRegisteredPendingIntents(
                context,
                id,
                storedReceiverClassName = previous?.receiverClassName,
                receiverClass = receiverClass
            )
            if (cancellation == AlarmCancellation.FAILED) {
                // The previous registration may still be armed. A new registration on top of
                // it would leave two alarms for one logical task, and the old one would
                // fire with the trigger time that was replaced long ago. The record of the
                // previous alarm stays as it is: the alarm that is still registered keeps
                // the data it needs, and the reconciliation restores it at the next start.
                Logger.e(
                    LogTags.ALARM,
                    "The registration of the previous alarm '$id' could not be cancelled — " +
                        "the replacement is refused and the previous record is kept."
                )
                return@synchronized ScheduleResult.REJECTED_OS_POLICY
            }

            // The previous alarm is gone now (its registration is cancelled), so the
            // overflow file it spilled its input into is released with it: nothing can
            // read that file any more. The new alarm spills its own input when it is
            // armed below - a new input that fits into the intent needs no file at all,
            // and the file of the previous alarm must not stay bound to the task id.
            OverflowFileRegistry.consumeAndDelete(context, id)

            // Save BEFORE arming, on purpose: the alarm can fire the instant it is set, and
            // AlarmReceiver/AlarmBootReceiver need the metadata to already be there. The cost of
            // that ordering is that a failure to arm leaves the row behind — so undo it here.
            //
            // Arming can still fail after canScheduleExactAlarms() returned true, and it used to
            // throw straight out of the public enqueue() — a caller that reasonably expects a
            // ScheduleResult got a crash, and AlarmStore was left claiming an alarm AlarmManager
            // never accepted. See the rollback below.
            AlarmStore.save(context, metadata)

            if (ExactAlarms.arm(context, metadata, receiverClass)) {
                ScheduleResult.ACCEPTED
            } else {
                // Roll the stored metadata back: AlarmStore must never claim an alarm that
                // AlarmManager does not hold — the `ExistingPolicy.KEEP` guard above would
                // otherwise honour the phantom forever and silently swallow every later
                // attempt to schedule the same id.
                Logger.e(LogTags.ALARM, "AlarmManager refused exact alarm '$id' — rolling back stored metadata")
                val rollback = ExactAlarms.cancelRegisteredPendingIntents(
                    context,
                    id,
                    storedReceiverClassName = metadata.receiverClassName,
                    receiverClass = receiverClass
                )
                if (rollback == AlarmCancellation.FAILED) {
                    // The registration of the refused alarm could not be cancelled: it may
                    // still be armed, so the record has to survive. An armed alarm without
                    // its record would fire without the data of the task — the record, on the
                    // other hand, is recoverable: the reconciliation restores the alarm at
                    // the next start of the app.
                    Logger.e(
                        LogTags.ALARM,
                        "The registration of the refused alarm '$id' could not be cancelled — " +
                            "the record is kept, the alarm may still be armed."
                    )
                } else {
                    AlarmStore.remove(context, id)
                    // The refused alarm spilled its input into a file before the
                    // registration failed. Nothing can read that file any more, so it is
                    // released together with the record of the refused alarm.
                    OverflowFileRegistry.consumeAndDelete(context, id)
                }
                ScheduleResult.REJECTED_OS_POLICY
            }
        }
    }

    private fun buildOneTimeWorkRequest(
        id: String,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        taskType: String,
        initialDelayMs: Long,
        wmConstraints: androidx.work.Constraints,
        chainId: String? = null,
        stepIndex: Int? = null,
        totalSteps: Int? = null,
        task: TaskRequest? = null
    ): OneTimeWorkRequest {
        // The work carries the identity of the execution it runs: the id of the request
        // is the id of the execution, so a caller can reattach to it after a process
        // recreation and the worker can report the outcome under it.
        val executionId = java.util.UUID.randomUUID().toString()
        val payload = workData.build(
            id, workerClassName, inputJson, constraints.maxRetries,
            chainId, stepIndex, totalSteps,
            deadlineMs = task?.deadlineMs,
            mergeOutputFromPreviousStep = task?.mergeOutputFromPreviousStep ?: false,
            executionId = executionId
        )
        val builder = if (constraints.isHeavyTask) {
            OneTimeWorkRequestBuilder<KmpHeavyWorker>()
        } else {
            OneTimeWorkRequestBuilder<KmpWorker>()
        }

        builder.setId(java.util.UUID.fromString(executionId))
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setConstraints(wmConstraints)
            .setInputData(payload)
            .applyBackoff(constraints)
            .addTag(TAG_KMP_TASK)
            .addTag("type-$taskType")
            .addTag("id-$id")
            .addTag("worker-$workerClassName")

        // A chain step's own "id-" tag above is a random per-step UUID (see createWorkRequest),
        // not the caller-facing chain id — WorkInfo exposes no other way to recover which
        // chain a step belongs to (inputData, where chainId actually lives via KEY_CHAIN_ID,
        // isn't readable from WorkInfo). Stamp the real chain id separately so
        // queryTasks() can group a chain's steps back together.
        if (chainId != null) builder.addTag("chain-$chainId")

        // Stamp user-defined tags from TaskRequest so cancelByTag() can resolve them.
        // Tag format: "user-<tag>" to avoid collisions with our internal "worker-", "id-", etc.
        task?.tags?.forEach { builder.addTag("user-$it") }

        if (shouldExpedite(task, constraints, initialDelayMs)) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }

        return builder.build()
    }

    /**
     * Applies the backoff policy of a task — unless the task waits for an idle device.
     *
     * **Why the exception.** WorkManager does not support the combination of a backoff
     * policy and a device-idle constraint: `OneTimeWorkRequest.Builder.build()` (and its
     * periodic twin) throws `IllegalArgumentException("Cannot set backoff criteria on an
     * idle mode job")` when the request carries both. The library attached a backoff
     * policy to *every* request it built, so a task with [SystemConstraint.DEVICE_IDLE] was
     * rejected outright — a perfectly valid request that the OS would have accepted.
     *
     * The idle constraint itself is untouched: it is still part of the WorkManager
     * constraints (see `NativeWorkDataBuilder.buildConstraints`), only the backoff is left
     * out. A request without [SystemConstraint.DEVICE_IDLE] keeps its policy, its delay
     * and its jitter exactly as before.
     *
     * `internal` and not `private` so that a unit test can drive this decision through the
     * real builder instead of through the source text of this file.
     */
    internal fun <B : WorkRequest.Builder<B, *>> B.applyBackoff(constraints: Constraints): B =
        if (SystemConstraint.DEVICE_IDLE in constraints.systemConstraints) {
            this
        } else {
            setBackoffCriteria(
                workData.backoffPolicy(constraints),
                workData.backoffDelayMs(constraints),
                TimeUnit.MILLISECONDS
            )
        }

    /**
     * `TaskPriority.kt`'s KDoc documents `CRITICAL`/`HIGH` -> `setExpedited()`, `NORMAL`/`LOW` ->
     * standard work. This used to expedite unconditionally (ignoring `task?.priority` entirely),
     * so even LOW-priority chain steps jumped the WorkManager quota queue. Standalone `enqueue()`
     * tasks have no priority parameter on either platform (`TaskPriority` lives on `TaskRequest`,
     * which is chain-step-only by contract) — `task` is null there, so they never qualify. This
     * is an intentional behavior change; see CHANGELOG.
     *
     * `internal` (not `private`) so a Robolectric test can exercise this decision directly
     * without needing to inspect WorkManager's internal `WorkSpec.expedited` field, which has
     * no stable public accessor.
     */
    internal fun shouldExpedite(task: TaskRequest?, constraints: Constraints, initialDelayMs: Long): Boolean {
        val isHighPriority = task?.priority == TaskPriority.HIGH || task?.priority == TaskPriority.CRITICAL
        if (initialDelayMs != 0L || constraints.isHeavyTask || !isHighPriority) return false
        // Expedited WorkRequests only support the network-type constraint — every other
        // constraint (charging, device-idle, battery-not-low, ...) is unsupported and can
        // cause the request to be rejected/degraded. requiresCharging/requiresUnmeteredNetwork
        // were already excluded here; DEVICE_IDLE and REQUIRE_BATTERY_NOT_LOW are also stamped
        // onto the same androidx.work.Constraints object by buildWorkManagerConstraints's
        // SystemConstraint loop, so they need the same exclusion — previously a
        // HIGH/CRITICAL-priority task with either of those set was still routed through
        // setExpedited(), for a combination WorkManager doesn't actually support as expedited.
        if (SystemConstraint.DEVICE_IDLE in constraints.systemConstraints ||
            SystemConstraint.REQUIRE_BATTERY_NOT_LOW in constraints.systemConstraints
        ) return false
        // Safe to set only if it's a simple urgent task.
        return !constraints.requiresCharging && !constraints.requiresUnmeteredNetwork
    }

    protected open fun getAlarmReceiverClass(): Class<out AlarmReceiver>? = DefaultAlarmReceiver::class.java

    // -- Run now and execution observation ---------------------------------------

    /**
     * Starts a registered task right now, without touching its schedule.
     *
     * The contract is the portable one: an idle task starts an execution, an immediate
     * execution that is already in flight satisfies the request, and a scheduled execution
     * that is in flight gets the one pending follow-up of the task.
     */
    override suspend fun runNow(id: String): RunNowOutcome = coordinator.runNow(id)

    /**
     * Awaits the terminal outcome of one execution.
     *
     * An execution of this process is awaited through the coordinator; an execution of an
     * earlier process is reattached through WorkManager, which still knows the work. An id
     * that was never issued comes back as [ExecutionOutcome.Unknown].
     */
    override suspend fun awaitExecution(executionId: ExecutionId): ExecutionOutcome =
        coordinator.awaitExecution(executionId)

    /**
     * Releases the execution reservations of this scheduler.
     *
     * A closed scheduler starts no new work: the pending follow-ups of its tasks are dropped
     * and the waiters of its executions are completed, so that nobody waits forever.
     */
    internal fun closeCoordinator() {
        coordinator.close()
        NativeExecutionCoordinatorHolder.uninstall(coordinator)
    }


    override fun cancel(id: String) {
        // Fence the follow-up before cancelling its predecessor in WorkManager.
        coordinator.cancelTasks { taskId, _ -> taskId == id }
        workManager.cancelUniqueWork(id)
        // The run-now executions of the task live under their own unique work name: they are
        // part of the task and a cancel has to reach them too. The pending follow-up is
        // dropped with them - a cancelled task must not run once more.
        workManager.cancelUniqueWork(NativeExecutionWork.executionWorkName(id))
        // The metadata AND the PendingIntent of the alarm, under the lock the
        // reconciliation uses: a reconciliation that is running at this moment must not
        // re-create the alarm from an older snapshot of the store.
        val cancellation = ExactAlarms.cancel(context, id, getAlarmReceiverClass())
        // Free the overflow `cacheDir/kmp_input_*.json` file (if any) that was associated
        // with this task. Pre-fix the file lingered until the 24 h sweep ran;
        // schedule-then-cancel-heavy workloads (e.g. user spamming draft saves) leaked
        // megabytes into cacheDir. v2.5 QA fix.
        //
        // The file is released only when the registration is really gone. A cancellation
        // that FAILED means the registration may still be armed: the alarm would fire and
        // its receiver would read the input from a file that no longer exists - the task
        // would run without its input. The file (and its registry entry) stay in that case;
        // the alarm that may still be armed keeps the data it needs.
        if (cancellation == AlarmCancellation.FAILED) {
            Logger.e(
                LogTags.ALARM,
                "The registration of alarm '$id' could not be cancelled — the overflow file of " +
                    "the task is kept, the alarm may still be armed."
            )
        } else {
            OverflowFileRegistry.consumeAndDelete(context, id)
        }
        // `id` may also be a chainId (cancel() serves both standalone tasks and chains —
        // both are enqueued as WorkManager unique work under this same id). Chain steps
        // register their overflow files under a derived per-step key (see createWorkRequest),
        // not under the chainId itself, so a separate lookup is needed to find them all.
        // A no-op for a standalone task id (no chain-step entries will match its prefix).
        OverflowFileRegistry.consumeAndDeleteForChain(context, id)
    }

    /**
     * Cancels all pending or running tasks that carry the given user-defined tag.
     *
     * Tags are stamped as `"user-<tag>"` in WorkManager so they don't collide with
     * the library's own internal tags (`"worker-*"`, `"id-*"`, `"type-*"`).
     */
    override fun cancelByTag(tag: String) {
        Logger.i(LogTags.SCHEDULER, "Cancelling tasks by tag '$tag'")
        // A follow-up that is only reserved is not a work of WorkManager yet: it carries no
        // tag there and would survive the cancellation. The reservations of the matching
        // tasks are invalidated here, and their tasks are cancelled as well - a task that
        // was cancelled by its tag must not come back through a run-now request.
        // An exact alarm does not run through WorkManager and carries no tag there: it is
        // not matched by a cancellation by tag (see the warning in enqueue()).
        coordinator.cancelTasks { _, task -> task.immediateSupported && tag in task.tags }
        workManager.cancelAllWorkByTag("user-$tag")
    }

    /**
     * Cancels all pending or running tasks whose workerClassName matches [workerClassName].
     *
     * Uses the `"worker-<className>"` tag that is stamped on every WorkRequest by
     * [buildOneTimeWorkRequest] and [schedulePeriodicWork].
     */
    override fun cancelByWorkerClass(workerClassName: String) {
        Logger.i(LogTags.SCHEDULER, "Cancelling tasks by worker class '$workerClassName'")
        // The same as a cancellation by tag: a reserved follow-up is no work of WorkManager
        // and has to be invalidated by the backend itself.
        // An exact alarm runs through AlarmManager, not through WorkManager: it carries no
        // worker tag there and is not matched by a cancellation by worker class.
        coordinator.cancelTasks { _, task ->
            task.immediateSupported && task.workerClassName == workerClassName
        }
        workManager.cancelAllWorkByTag("worker-$workerClassName")
    }

    override fun cancelAll() {
        // Everything is cancelled: the pending follow-ups are dropped with it, the waiters of
        // their executions are released, and the registrations do not run any more.
        coordinator.cancelTasks { _, _ -> true }
        workManager.cancelAllWorkByTag(TAG_KMP_TASK)
    }

    override fun flushPendingProgress() {}

    override fun beginWith(task: TaskRequest): TaskChain = TaskChain(this, listOf(task))
    override fun beginWith(tasks: List<TaskRequest>): TaskChain = TaskChain(this, tasks)

    override suspend fun enqueueChain(chain: TaskChain, id: String?, policy: ExistingPolicy) {
        val steps = chain.getSteps()
        if (steps.isEmpty()) return

        val chainId = id ?: java.util.UUID.randomUUID().toString()
        val totalSteps = steps.size
        val wmPolicy = when (policy) {
            ExistingPolicy.REPLACE,
            ExistingPolicy.UPDATE -> ExistingWorkPolicy.REPLACE
            ExistingPolicy.KEEP -> ExistingWorkPolicy.KEEP
            ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> checkNotNull(validateChainPolicy(policy)).valueOrThrow()
        }

        // Same KEEP pre-check as enqueue() — and it matters more here, because a chain builds
        // one request per step, so every step's overflow file for this chainId would be
        // deleted before beginUniqueWork discarded the lot. See hasPendingUniqueWork.
        if (policy == ExistingPolicy.KEEP && hasPendingUniqueWork(chainId)) {
            Logger.i(
                LogTags.SCHEDULER,
                "Chain '$chainId' already pending and policy is KEEP — keeping the existing chain, " +
                    "discarding this request (its steps' inputs are left untouched)."
            )
            return
        }

        // Stamp chainId/stepIndex/totalSteps into every step's inputData so BaseKmpWorker can
        // recover chain identity for TelemetryHook events and ExecutionRecord — WorkManager's
        // native then()-chaining carries no chain metadata of its own (only a per-step tag).
        var continuation = workManager.beginUniqueWork(
            chainId, wmPolicy,
            steps.first().mapIndexed { taskIndex, task -> createWorkRequest(task, chainId, 0, totalSteps, taskIndex) }
        )
        steps.drop(1).forEachIndexed { offset, step ->
            val stepIndex = offset + 1
            continuation = continuation.then(
                step.mapIndexed { taskIndex, task ->
                    createWorkRequest(task, chainId, stepIndex, totalSteps, taskIndex)
                }
            )
        }
        continuation.enqueue()

        // A chain is not run as a whole: a run-now request for its id is refused explicitly
        // instead of looking like an unknown task.
        coordinator.register(
            chainId,
            RegisteredTask(
                workerClassName = steps.first().firstOrNull()?.workerClassName ?: "",
                inputJson = null,
                constraints = Constraints(),
                deadlineMs = null,
                tags = emptySet(),
                isChain = true
            ),
            ExistingPolicy.REPLACE
        )
    }

    @OptIn(AndroidOnly::class)
    private fun createWorkRequest(
        task: TaskRequest,
        chainId: String? = null,
        stepIndex: Int? = null,
        totalSteps: Int? = null,
        taskIndex: Int = 0
    ): OneTimeWorkRequest {
        val wmConstraints = workData.buildConstraints(task.constraints ?: Constraints())
        // A stable, derivable key (chainId#stepIndex#taskIndex) instead of a random UUID —
        // needed so a large-input step's overflow file (see buildWorkData/OverflowFileRegistry)
        // can actually be found and deleted when the chain is cancelled by chainId before this
        // step ever runs. A random UUID discarded right after this call can never be looked up
        // again, so the overflow file (and its registry entry) leaked forever. See
        // OverflowFileRegistry.consumeAndDeleteForChain.
        val overflowKey = if (chainId != null) {
            OverflowFileRegistry.chainStepKey(chainId, stepIndex ?: 0, taskIndex)
        } else {
            java.util.UUID.randomUUID().toString()
        }
        return buildOneTimeWorkRequest(
            overflowKey,
            task.workerClassName,
            task.constraints ?: Constraints(),
            task.inputJson,
            "chain",
            0L,
            wmConstraints,
            chainId,
            stepIndex,
            totalSteps,
            task = task  // Pass full TaskRequest to stamp tags, deadlineMs, mergeOutputFromPreviousStep
        )
    }

    override suspend fun getExecutionHistory(limit: Int): List<ExecutionRecord> =
        KmpWorkManagerRuntime.executionHistoryStore?.getRecords(limit) ?: emptyList()

    override suspend fun clearExecutionHistory() {
        KmpWorkManagerRuntime.executionHistoryStore?.clear()
    }

    override fun observeTaskState(id: String): Flow<TaskState> =
        workManager.getWorkInfosForUniqueWorkFlow(id).map { infos ->
            if (infos.isEmpty()) return@map TaskState.Unknown
            // ExistingPolicy.REPLACE can briefly leave WorkManager's own history holding
            // both the just-superseded (terminal) WorkInfo and the freshly-enqueued one
            // for the same unique name — prefer whichever entry is still active so a
            // REPLACE doesn't look like the old attempt's terminal state.
            val info = infos.firstOrNull { !it.state.isFinished } ?: infos.last()
            info.state.toTaskState()
        }

    internal fun WorkInfo.State.toTaskState(): TaskState = when (this) {
        // BLOCKED means "waiting on a WorkManager-level dependency" — this library never
        // creates such dependencies itself (chains are custom-executed, not WorkManager
        // work chains), but map it to Enqueued defensively rather than falling through.
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> TaskState.Enqueued
        WorkInfo.State.RUNNING -> TaskState.Running
        WorkInfo.State.SUCCEEDED -> TaskState.Succeeded()
        WorkInfo.State.FAILED -> TaskState.Failed()
        WorkInfo.State.CANCELLED -> TaskState.Cancelled
    }

    override suspend fun queryTasks(
        tags: Set<String>,
        workerClassNames: Set<String>,
        states: Set<TaskState.Kind>
    ): List<QueriedTask> {
        // Single fetch of every WorkInfo this library has ever created (bounded by
        // WorkManager's own retention) — every one carries TAG_KMP_TASK. All three filters
        // are then applied in-memory against each WorkInfo's own tag set, avoiding N
        // round-trips through WorkManager's WorkQuery API (which also can't express
        // "workerClassName" as its own axis — it only has ids/uniqueWorkNames/tags/states).
        val infos = workManager.getWorkInfosByTag(TAG_KMP_TASK).await()

        // Group by the caller-facing id: a chain step carries "chain-<chainId>" (see
        // buildOneTimeWorkRequest); a standalone task's "id-<id>" tag IS the caller-facing
        // id, since scheduleOneTimeTask/schedulePeriodicWork use `id` as both the
        // enqueueUniqueWork name and this tag. A WorkInfo with neither (shouldn't happen for
        // anything this library created) is dropped rather than surfaced with a null id.
        val byId: Map<String, List<WorkInfo>> = infos.groupBy { info ->
            info.tags.firstOrNull { it.startsWith("chain-") }?.removePrefix("chain-")
                ?: info.tags.firstOrNull { it.startsWith("id-") }?.removePrefix("id-")
                ?: return@groupBy ""
        }.filterKeys { it.isNotEmpty() }

        return byId.mapNotNull { (id, group) ->
            if (tags.isNotEmpty() && group.none { info -> tags.any { "user-$it" in info.tags } }) {
                return@mapNotNull null
            }
            if (workerClassNames.isNotEmpty() &&
                group.none { info -> workerClassNames.any { "worker-$it" in info.tags } }
            ) {
                return@mapNotNull null
            }

            // A chain's steps can each be in a different WorkInfo.State at once (step 2
            // RUNNING while step 4 is still ENQUEUED). Prefer the "most alive" signal —
            // Running over Enqueued over whatever terminal state is last in the list —
            // mirroring observeTaskState's own "prefer active over stale terminal" handling
            // for the ExistingPolicy.REPLACE window.
            val candidateStates = group.map { it.state.toTaskState() }
            val state = candidateStates.firstOrNull { it.kind == TaskState.Kind.RUNNING }
                ?: candidateStates.firstOrNull { it.kind == TaskState.Kind.ENQUEUED }
                ?: candidateStates.last()

            if (states.isNotEmpty() && state.kind !in states) return@mapNotNull null

            QueriedTask(id, state)
        }
    }

}
