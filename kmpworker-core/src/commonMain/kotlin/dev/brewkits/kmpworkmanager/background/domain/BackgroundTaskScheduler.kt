package dev.brewkits.kmpworkmanager.background.domain

import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * The primary entry point for scheduling background work in KMP WorkManager.
 *
 * This interface provides a unified API across the supported platforms: Android
 * (WorkManager / AlarmManager) and the JVM (the in-process JVM backend). All methods are
 * thread-safe and can be called from any coroutine context.
 *
 * The interface itself is platform-neutral: it lives in `kmpworker-core` and knows nothing
 * about any operating system's scheduling primitives. What a backend can actually promise
 * is defined by its advertised capabilities, not by this interface.
 */
interface BackgroundTaskScheduler {
    /**
     * Enqueues a standalone task for execution.
     *
     * @param id A unique identifier for the task. If a task with this ID already exists,
     * the behavior depends on the [policy] (default: REPLACE).
     * @param trigger Defines when the task should run (e.g., OneTime, Periodic).
     * @param workerClassName The fully qualified name of your worker class.
     * @param constraints Optional conditions like network or charging requirements.
     * @param inputJson Optional data to pass to the worker.
     * @param policy Determines what happens if a task with the same ID is already pending.
     * @param tags User-defined labels for group cancellation via [cancelByTag]. Independent of
     * [workerClassName] — tasks of different worker types can share a business-context tag.
     * See [TaskRequest.tags] for the chain-step equivalent.
     * @param deadlineMs Optional Unix epoch millisecond deadline. If the task has not started
     * by this time it is skipped instead of executed, so a delayed run cannot produce stale
     * data. See [TaskRequest.deadlineMs] for the chain-step equivalent.
     * @return [ScheduleResult] indicating if the OS accepted the request.
     */
    suspend fun enqueue(
        id: String,
        trigger: TaskTrigger,
        workerClassName: String,
        constraints: Constraints = Constraints(),
        inputJson: String? = null,
        policy: ExistingPolicy = ExistingPolicy.REPLACE,
        tags: Set<String> = emptySet(),
        deadlineMs: Long? = null
    ): ScheduleResult

    /**
     * Starts an already registered task right now, without touching its schedule.
     *
     * The contract is identical on every backend that supports it:
     *
     * - no execution of the task is active: the request **starts** one;
     * - an immediate execution of the task is booked or already running: the request is
     *   **coalesced** into it and shares its identity - the running execution satisfies the
     *   request, and no second execution starts next to it;
     * - a *scheduled* execution is running: the request reserves the one **queued** follow-up
     *   of the task. It starts only after the running execution has physically exited. Every
     *   further request while the follow-up is pending receives the same follow-up ID.
     *   Once the follow-up runs, another request can reserve its one successor.
     *
     * A run-now never resets, replaces or shifts a recurring schedule, and it never starts
     * a second execution of the same task while one is running.
     *
     * The result says what became of the *request*. It does not promise that the work is
     * finished - completion is observed through [awaitExecution].
     *
     * ```kotlin
     * when (val outcome = scheduler.runNow(id = "sync")) {
     *     is RunNowOutcome.Started -> println("running as " + outcome.executionId.value)
     *     is RunNowOutcome.Coalesced -> println("sharing an execution already requested")
     *     is RunNowOutcome.Queued -> println("will run again after the current run")
     *     is RunNowOutcome.UnknownTask -> println("no such task")
     *     is RunNowOutcome.Rejected -> println("refused: " + outcome.reason)
     * }
     * ```
     *
     * @throws dev.brewkits.kmpworkmanager.backend.UnsupportedBackendCapabilityException if the
     *   backend does not implement immediate execution.
     */
    suspend fun runNow(id: String): RunNowOutcome =
        throw dev.brewkits.kmpworkmanager.backend.UnsupportedBackendCapabilityException(
            dev.brewkits.kmpworkmanager.backend.BackendCapability.IMMEDIATE_EXECUTION,
            "This scheduler does not support run-now requests"
        )

    /**
     * Awaits the terminal outcome of one particular execution.
     *
     * The execution identity comes from a [runNow] receipt or from any other source that
     * names an execution. A task id is **not** an execution id: one task runs many times, and
     * only the execution identity says which run the caller is waiting for.
     *
     * ```kotlin
     * val request = scheduler.runNow(id = "sync")
     * val executionId = (request as? RunNowOutcome.Started)?.executionId ?: return@launch
     * when (val result = scheduler.awaitExecution(executionId)) {
     *     is ExecutionOutcome.Succeeded -> showSynced()
     *     is ExecutionOutcome.Failed -> showError(result.message)
     *     is ExecutionOutcome.Cancelled -> showCancelled()
     *     else -> Unit
     * }
     * ```
     *
     * An unknown or already pruned execution id answers with [ExecutionOutcome.Unknown]
     * instead of waiting forever. Cancelling the waiter cancels the *waiter* only: the
     * execution keeps running, and the other waiters keep their answer.
     *
     * @throws dev.brewkits.kmpworkmanager.backend.UnsupportedBackendCapabilityException if the
     *   backend cannot report the outcome of an execution.
     */
    suspend fun awaitExecution(executionId: ExecutionId): ExecutionOutcome =
        throw dev.brewkits.kmpworkmanager.backend.UnsupportedBackendCapabilityException(
            dev.brewkits.kmpworkmanager.backend.BackendCapability.EXECUTION_OUTCOME_OBSERVATION,
            "This scheduler does not support execution outcome observation"
        )

    /** Cancels a pending or running task by its unique ID. */
    fun cancel(id: String)

    /** Cancels all background tasks managed by this scheduler. */
    fun cancelAll()

    /**
     * Cancels all pending or running tasks that carry the given user-defined tag.
     *
     * Matches both standalone tasks (see the `tags` parameter of [enqueue]) and chain steps
     * (see [TaskRequest.tags]); a caller thinks in terms of "cancel my work", not in terms
     * of which API scheduled it.
     *
     * ```kotlin
     * // Cancel every task related to a user session, whatever worker it uses:
     * scheduler.cancelByTag("user-123")
     * ```
     *
     * **Not supported for [TaskTrigger.Exact]** on Android: exact alarms run through
     * `AlarmManager` rather than WorkManager and are not tag-indexed. Cancel those by id.
     *
     * Has a no-op default so that adding this method does not break existing third-party
     * implementations of this interface (test doubles in particular). Real schedulers
     * override it; the default logs nothing and cancels nothing.
     */
    fun cancelByTag(tag: String) {
        // Intentionally does not cancel: see KDoc. A custom scheduler that never implemented
        // tagging has nothing to cancel, and throwing here would break callers of a working app.
        // It does warn, once, because a silent no-op is indistinguishable from a successful
        // cancellation at the call site — the caller believes the work is gone when it is not.
        UnimplementedCancellation.warnOnce(
            member = "cancelByTag",
            argument = tag,
            receiver = this
        )
    }

    /**
     * Cancels all pending or running tasks whose worker class name matches
     * [workerClassName] — standalone tasks and chain steps alike.
     *
     * Grouping is by worker *type* rather than by business context; use [cancelByTag] when
     * you need to cancel a set of differently-typed workers that belong to one operation.
     *
     * ```kotlin
     * scheduler.cancelByWorkerClass("SyncWorker")
     * ```
     *
     * Has a no-op default for the same source-compatibility reason as [cancelByTag].
     */
    fun cancelByWorkerClass(workerClassName: String) {
        // Intentionally does not cancel, and warns once: see cancelByTag.
        UnimplementedCancellation.warnOnce(
            member = "cancelByWorkerClass",
            argument = workerClassName,
            receiver = this
        )
    }

    /**
     * Starts building a sequential or parallel task chain.
     * Use this for complex workflows where order matters.
     */
    fun beginWith(task: TaskRequest): TaskChain

    /** Starts building a task chain where the first step executes multiple tasks in parallel. */
    fun beginWith(tasks: List<TaskRequest>): TaskChain

    /**
     * Submits a completed [TaskChain] to the native scheduler.
     */
    suspend fun enqueueChain(
        chain: TaskChain,
        id: String? = null,
        policy: ExistingPolicy = ExistingPolicy.REPLACE
    )

    /**
     * Forces an immediate flush of pending task progress to persistent storage.
     * Useful for critical data updates before app suspension.
     */
    fun flushPendingProgress()

    /**
     * Returns a list of recent task execution results, newest first.
     * Useful for debugging or displaying status in the UI.
     */
    suspend fun getExecutionHistory(limit: Int = 100): List<ExecutionRecord>

    /** Clears all execution history from local storage. */
    suspend fun clearExecutionHistory()

    /**
     * Observes lifecycle state for the task or chain enqueued under [id] — the same string
     * passed to [enqueue]/[enqueueChain].
     *
     * **Android**: wraps `WorkManager.getWorkInfosForUniqueWorkFlow(id)` — precise and live,
     * the same durable tracking WorkManager itself relies on. Emits [TaskState.Unknown]
     * immediately if `id` has no `WorkInfo` at all (never scheduled, or its history already
     * aged out of WorkManager's own retention).
     *
     * **JVM (in-process backend)**: reports the state the backend itself tracks, live, for
     * as long as the host JVM lives. Nothing is persisted across a process restart, so a
     * task that was pending when the JVM exited is simply unknown afterwards.
     *
     * A caller that switches [ExistingPolicy] mid-flight (e.g. `REPLACE`-ing a task while an
     * old attempt's terminal record is still the most recent one on disk) may briefly see a
     * stale terminal state before the new attempt's [TaskState.Enqueued] is reflected — this
     * mirrors the same brief-staleness window `getWorkInfosForUniqueWorkFlow` itself has on
     * Android around a `REPLACE`, rather than being specific to one backend.
     *
     * Has a no-op default (single [TaskState.Unknown], then completes) for the same
     * source-compatibility reason as [cancelByTag] — a third-party/test implementation of
     * this interface compiled against an older library version won't break when this method
     * is added. Real schedulers override it.
     */
    fun observeTaskState(id: String): Flow<TaskState> = flowOf(TaskState.Unknown)

    /**
     * Batch-queries every currently-tracked task and chain, filtered by [tags],
     * [workerClassNames], and [states] — a `WorkQuery`-style read, matching WorkManager's
     * own `WorkQuery` convention: each of the three parameters is **AND**-ed together, while
     * multiple values *within* one parameter are **OR**-ed (e.g. `tags = setOf("a", "b")`
     * matches anything tagged `a` OR `b`, `workerClassNames = setOf(X, Y)` matches either).
     * An empty set for a parameter means "no filter on that axis" — passing all three empty
     * returns everything the library currently tracks.
     *
     * A chain matches [tags]/[workerClassNames] if **any** of its steps does — mirrors
     * [cancelByTag]/[cancelByWorkerClass]'s existing "cancel the whole chain if any step
     * matches" semantics, for the same reason: a caller thinks in terms of "does this chain
     * involve X", not "does step 3 specifically involve X".
     *
     * Read-only — unlike [cancelByTag]/[cancelByWorkerClass], this never mutates anything.
     *
     * **Coverage**: reflects only what the platform still remembers, exactly like
     * [observeTaskState] — Android via `WorkManager`'s own retention, and on the JVM only
     * what the running process still tracks. A task whose history has aged out is absent
     * from the results entirely, not present with [TaskState.Unknown] (unlike
     * [observeTaskState], which is asked about one specific id and must answer something).
     *
     * Has a no-op default (empty list) for the same source-compatibility reason as
     * [cancelByTag] — a third-party/test implementation of this interface compiled against
     * an older library version won't break when this method is added. Real schedulers
     * override it.
     */
    suspend fun queryTasks(
        tags: Set<String> = emptySet(),
        workerClassNames: Set<String> = emptySet(),
        states: Set<TaskState.Kind> = emptySet()
    ): List<QueriedTask> = emptyList()
}

/**
 * Warns, at most once per member per process, that a [BackgroundTaskScheduler] implementation
 * inherited a cancellation method that cancels nothing.
 *
 * The defaults on [BackgroundTaskScheduler.cancelByTag] and
 * [BackgroundTaskScheduler.cancelByWorkerClass] exist for source compatibility, so they must
 * not throw. But a caller cannot tell "nothing matched the tag" apart from "this scheduler
 * never implemented tagging" — both look like a successful cancellation, and the work keeps
 * running. One WARN at the first call names the offending class so the gap is visible in a
 * log without turning every subsequent call into noise.
 */
private object UnimplementedCancellation {

    // Set, not a Boolean pair: the key is member + implementing class, so two different
    // schedulers in one process each get their own warning instead of the second being
    // swallowed by the first. Guarded by an atomic ref because this is called from any thread.
    private val warned = atomic(emptySet<String>())

    fun warnOnce(member: String, argument: String, receiver: BackgroundTaskScheduler) {
        val implName = receiver::class.simpleName ?: "unknown"
        val key = "$implName#$member"
        while (true) {
            val current = warned.value
            if (key in current) return
            if (warned.compareAndSet(current, current + key)) break
        }
        Logger.w(
            LogTags.SCHEDULER,
            "$implName does not implement $member() — the call for '$argument' cancelled nothing. " +
                "This is the no-op default on BackgroundTaskScheduler; override $member() " +
                "if this scheduler is expected to support it."
        )
    }
}
