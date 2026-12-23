package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import dev.brewkits.kmpworkmanager.utils.Logger
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Runs one worker attempt. The backend supplies the implementation; the engine owns the loop. */
internal fun interface JvmTaskRunner {
    suspend fun run(taskId: String, workerKey: String, inputJson: String?, attempt: Int): WorkerResult
}

/** The internal schedule model of the engine: one shape for every trigger the SPI offers. */
internal sealed interface JvmSchedule {
    /** Runs once, [delayMs] after the schedule was armed. */
    data class OneShot(val delayMs: Long) : JvmSchedule

    /**
     * Runs every [intervalMs]. [flexMs] places the run inside a window at the end of each
     * period; [initialDelayMs] is the delay before the very first run.
     */
    data class Periodic(
        val intervalMs: Long,
        val flexMs: Long? = null,
        val initialDelayMs: Long = 0
    ) : JvmSchedule

    /** Runs at a wall-clock boundary that is re-derived from the clock after every run. */
    data class Calendar(val recurrence: JvmCalendarSchedule) : JvmSchedule
}

/** One step of a chain: a single worker with its own input and deadline. */
internal data class JvmChainStep(
    val workerKey: String,
    val inputJson: String? = null,
    val deadlineMs: Long? = null,
    val mergeOutputFromPreviousStep: Boolean = false
)

/** Everything the engine needs to run one task. */
internal sealed interface JvmTaskPlan {
    val id: String
    val schedule: JvmSchedule
    val constraints: Constraints
    val tags: Set<String>
    val deadlineEpochMillis: Long?
    val policy: ExistingPolicy
    /** Worker keys this plan runs - one for a task, several for a chain. */
    val workerKeys: List<String>
}

internal data class JvmSinglePlan(
    override val id: String,
    val workerKey: String,
    val inputJson: String?,
    override val schedule: JvmSchedule,
    override val constraints: Constraints,
    override val tags: Set<String>,
    override val deadlineEpochMillis: Long?,
    override val policy: ExistingPolicy
) : JvmTaskPlan {
    override val workerKeys: List<String> get() = listOf(workerKey)
}

internal data class JvmChainPlan(
    override val id: String,
    val steps: List<List<JvmChainStep>>,
    override val constraints: Constraints,
    override val tags: Set<String>,
    override val deadlineEpochMillis: Long?,
    override val policy: ExistingPolicy
) : JvmTaskPlan {
    // A chain is a one-shot: it runs its steps in order and then finishes.
    override val schedule: JvmSchedule get() = JvmSchedule.OneShot(0)
    override val workerKeys: List<String> get() = steps.flatten().map { it.workerKey }
}

/**
 * The scheduler engine: a keyed registry of coroutine-owned loops.
 *
 * This is the JVM backend's port of the desktop background-work executor that ships in the
 * Sing repository. The semantics that were kept, and the reason each one exists:
 *
 * - **Coroutine-owned loops.** Every scheduled task owns exactly one coroutine. The registry
 *   is bounded by the number of task ids, not by how often anything is scheduled.
 * - **Keyed registry with synchronization.** Enqueue, cancel and run-now are callable from any
 *   thread, so the registry is guarded rather than being a plain mutable map.
 * - **Guarded runs.** A throwing worker must never take its loop down with it, or the task is
 *   dead for the rest of the session with no trace anywhere.
 * - **KEEP idempotency.** Re-scheduling an armed task keeps the existing loop: re-arming would
 *   restart its clock and silently move a daily task's boundary.
 * - **Immediate runs independent of the schedule.** A run-now does not touch the recurring
 *   schedule, and a second run-now while one is in flight is satisfied by the running one.
 * - **Wall-clock boundaries re-derived after every run.** A machine that slept for a day wakes
 *   up on the next boundary instead of firing a burst of catch-ups.
 *
 * What the port deliberately does not bring: Sing's job catalogue, its DI module, its crash
 * reporting port and its app-domain job classes. Workers come from the library's own
 * [dev.brewkits.kmpworkmanager.background.domain.WorkerFactory] through the SPI execution host.
 */
@Suppress("TooManyFunctions") // One operation per registry and scheduling concern.
internal class JvmTaskEngine(
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val zone: ZoneId,
    private val logger: BackendLogger,
    private val runner: JvmTaskRunner,
    private val defaultMaxRetries: Int = DEFAULT_MAX_RETRIES,
    private val historyLimit: Int = HISTORY_LIMIT
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val records = ArrayDeque<ExecutionRecord>()

    private class Entry(val id: String, var plan: JvmTaskPlan) {
        val state = MutableStateFlow<TaskState>(TaskState.Enqueued)
        var loop: Job? = null
        var immediate: Job? = null
        var immediateRunning: Boolean = false
    }

    // ── Registration ──────────────────────────────────────────────────────────────

    /**
     * Arms [plan] under its id, honouring [JvmTaskPlan.policy].
     *
     * - `KEEP` keeps an existing armed task, including its schedule and its timer.
     * - `REPLACE` cancels the existing task and arms the new one from now.
     * - `UPDATE` replaces the payload of an existing task *without* resetting its timer.
     */
    fun schedule(plan: JvmTaskPlan) {
        val entry: Entry
        val job: Job
        synchronized(lock) {
            val existing = entries[plan.id]
            when (plan.policy) {
                ExistingPolicy.KEEP -> if (existing != null) {
                    log(Logger.Level.INFO, "Task ${plan.id} is already scheduled; keeping the existing loop")
                    return
                }

                ExistingPolicy.UPDATE -> if (existing != null) {
                    // The timer is not touched: only the payload changes.
                    existing.plan = merge(existing.plan, plan)
                    log(Logger.Level.INFO, "Task ${plan.id} updated without resetting its schedule")
                    return
                }

                ExistingPolicy.REPLACE -> existing?.let { cancelLocked(it) }
            }
            entry = existing ?: Entry(plan.id, plan).also { entries[plan.id] = it }
            entry.plan = plan
            entry.state.value = TaskState.Enqueued
            // Started lazily so the job handle is registered before the loop can run: a
            // cancel() that arrives immediately must find the loop to cancel.
            job = scope.launch(start = CoroutineStart.LAZY, context = CoroutineName("kmpworker-jvm-${plan.id}")) {
                runLoop(entry)
            }
            entry.loop = job
        }
        job.start()
    }

    private fun merge(existing: JvmTaskPlan, update: JvmTaskPlan): JvmTaskPlan = when {
        existing is JvmSinglePlan && update is JvmSinglePlan -> existing.copy(
            workerKey = update.workerKey,
            inputJson = update.inputJson,
            constraints = update.constraints,
            tags = update.tags,
            deadlineEpochMillis = update.deadlineEpochMillis
        )

        else -> update
    }

    // ── Cancellation ──────────────────────────────────────────────────────────────

    /** Cancels the loop of [id] and any immediate run in flight. Returns false if unknown. */
    fun cancel(id: String): Boolean {
        val entry = synchronized(lock) { entries[id] } ?: return false
        cancelEntry(entry)
        return true
    }

    /** Cancels every registered task. */
    fun cancelAll() {
        val snapshot = synchronized(lock) { entries.values.toList() }
        snapshot.forEach { cancelEntry(it) }
    }

    /** Cancels every task carrying [tag]. */
    fun cancelByTag(tag: String): Int {
        val snapshot = synchronized(lock) { entries.values.filter { tag in it.plan.tags } }
        snapshot.forEach { cancelEntry(it) }
        return snapshot.size
    }

    /** Cancels every task running [workerKey]. */
    fun cancelByWorkerKey(workerKey: String): Int {
        val snapshot = synchronized(lock) { entries.values.filter { workerKey in it.plan.workerKeys } }
        snapshot.forEach { cancelEntry(it) }
        return snapshot.size
    }

    private fun cancelEntry(entry: Entry) {
        val jobs = synchronized(lock) {
            val loop = entry.loop
            val immediate = entry.immediate
            entry.loop = null
            entry.immediate = null
            listOfNotNull(loop, immediate)
        }
        jobs.forEach { it.cancel() }
        entry.state.value = TaskState.Cancelled
    }

    private fun cancelLocked(entry: Entry) {
        val loop = entry.loop
        val immediate = entry.immediate
        entry.loop = null
        entry.immediate = null
        loop?.cancel()
        immediate?.cancel()
        entry.state.value = TaskState.Cancelled
    }

    // ── Immediate execution ───────────────────────────────────────────────────────

    /**
     * Runs [id] once, right now, without touching its schedule.
     *
     * A second call while a run is in flight is satisfied by that run rather than starting a
     * second one - the same idempotency the recurring path has.
     */
    fun runNow(id: String): JvmImmediateResult {
        val entry: Entry
        val job: Job
        synchronized(lock) {
            entry = entries[id] ?: return JvmImmediateResult.UNKNOWN
            if (entry.immediateRunning) {
                log(Logger.Level.INFO, "Task $id is already running; this run is satisfied by it")
                return JvmImmediateResult.ALREADY_RUNNING
            }
            entry.immediateRunning = true
            job = scope.launch(start = CoroutineStart.LAZY, context = CoroutineName("kmpworker-jvm-now-$id")) {
                try {
                    execute(entry, immediate = true)
                } finally {
                    synchronized(lock) { entry.immediateRunning = false }
                }
            }
            entry.immediate = job
        }
        job.start()
        return JvmImmediateResult.STARTED
    }

    // ── Observation ───────────────────────────────────────────────────────────────

    /** The state of [id], or [TaskState.Unknown] when the id was never registered. */
    fun observeState(id: String): Flow<TaskState> {
        val entry = synchronized(lock) { entries[id] }
        return entry?.state?.asStateFlow() ?: flowOf(TaskState.Unknown)
    }

    /** The registered tasks matching [query]. */
    fun query(tags: Set<String>, workerKeys: Set<String>, states: Set<TaskState.Kind>): List<QueriedTask> {
        val snapshot = synchronized(lock) { entries.values.toList() }
        return snapshot
            .filter { entry ->
                (tags.isEmpty() || tags.any { tag -> tag in entry.plan.tags }) &&
                    (workerKeys.isEmpty() || workerKeys.any { key -> key in entry.plan.workerKeys }) &&
                    (states.isEmpty() || entry.state.value.kind in states)
            }
            .map { entry -> QueriedTask(entry.id, entry.state.value) }
    }

    /** The most recent execution records, newest first. */
    fun history(limit: Int): List<ExecutionRecord> = synchronized(lock) {
        records.asReversed().take(limit.coerceAtLeast(0))
    }

    /** Drops every stored execution record. */
    fun clearHistory() {
        synchronized(lock) { records.clear() }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────────

    /**
     * Cancels every loop this engine owns and waits for them to finish.
     *
     * Only backend-owned work is cancelled: the scope this engine runs in belongs to the
     * backend, and a scope handed in by the caller is never cancelled here.
     */
    suspend fun close() {
        val jobs = synchronized(lock) {
            entries.values.flatMap { listOfNotNull(it.loop, it.immediate) }
        }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
        synchronized(lock) {
            entries.clear()
            records.clear()
        }
    }

    // ── The loop ──────────────────────────────────────────────────────────────────

    @Suppress("CyclomaticComplexMethod") // One branch per schedule kind, kept together on purpose.
    private suspend fun runLoop(entry: Entry) {
        when (val schedule = entry.plan.schedule) {
            is JvmSchedule.OneShot -> {
                if (schedule.delayMs > 0) delay(schedule.delayMs)
                execute(entry, immediate = false)
            }

            is JvmSchedule.Periodic -> {
                var first = true
                while (scope.isActive) {
                    val wait = if (first) schedule.initialDelayMs else schedule.intervalMs
                    first = false
                    if (wait > 0) delay(wait)
                    if (!scope.isActive) break
                    execute(entry, immediate = false)
                    // The next wait is measured from the end of this run: a long run shifts the
                    // cadence instead of producing a burst of catch-up runs afterwards.
                }
            }

            is JvmSchedule.Calendar -> {
                while (scope.isActive) {
                    // The boundary is derived from the clock *after* the previous run, so a
                    // suspended machine lands on the next boundary instead of replaying the
                    // hours it slept through.
                    val wait = JvmScheduleMath.delayUntil(schedule.recurrence, clock.instant().atZone(zone))
                    if (!wait.isZero && !wait.isNegative) delay(wait.toMillis())
                    if (!scope.isActive) break
                    execute(entry, immediate = false)
                }
            }
        }
        log(Logger.Level.DEBUG_LEVEL, "Task ${entry.id} loop finished")
    }

    // ── Execution ─────────────────────────────────────────────────────────────────

    /** Runs the task, retrying while the outcome asks for it. */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // The retry loop is the whole method.
    private suspend fun execute(entry: Entry, immediate: Boolean) {
        var attempt = 0
        while (true) {
            val plan = entry.plan
            if (!immediate && isPastDeadline(plan.deadlineEpochMillis)) {
                record(plan, ExecutionStatus.SKIPPED, attempt, errorMessage = "Deadline exceeded")
                entry.state.value = TaskState.Cancelled
                return
            }
            val recurring = plan.schedule is JvmSchedule.Periodic || plan.schedule is JvmSchedule.Calendar
            entry.state.value = TaskState.Running
            val startedAt = clock.millis()
            val result = runGuarded(plan, attempt)
            val endedAt = clock.millis()
            when (result) {
                is WorkerResult.Success -> {
                    record(plan, ExecutionStatus.SUCCESS, attempt, startedAt, endedAt)
                    // A recurring task stays armed after a run, so it is enqueued again rather
                    // than finished - the same distinction a periodic native request makes.
                    entry.state.value = if (recurring) TaskState.Enqueued else TaskState.Succeeded(result.message)
                    return
                }

                is WorkerResult.Failure -> {
                    record(plan, ExecutionStatus.FAILURE, attempt, startedAt, endedAt, result.message)
                    if (!result.shouldRetry || !canRetry(plan, attempt, null)) {
                        entry.state.value = if (recurring) TaskState.Enqueued else TaskState.Failed(result.message)
                        return
                    }
                    entry.state.value = TaskState.Enqueued
                    delay(backoffDelay(plan, attempt))
                    attempt++
                }

                is WorkerResult.Retry -> {
                    record(plan, ExecutionStatus.FAILURE, attempt, startedAt, endedAt, result.reason)
                    if (!canRetry(plan, attempt, result.attemptCap)) {
                        entry.state.value = if (recurring) TaskState.Enqueued else TaskState.Failed(result.reason)
                        return
                    }
                    entry.state.value = TaskState.Enqueued
                    delay(result.delayMs ?: backoffDelay(plan, attempt))
                    attempt++
                }
            }
        }
    }

    /**
     * Runs the work behind the plan, converting a throw into a failure result.
     *
     * A throw here must not reach the loop: the loop would die and the task would be dead for
     * the rest of the session with no trace anywhere.
     */
    private suspend fun runGuarded(plan: JvmTaskPlan, attempt: Int): WorkerResult = try {
        when (plan) {
            is JvmSinglePlan -> runner.run(plan.id, plan.workerKey, plan.inputJson, attempt)
            is JvmChainPlan -> runChain(plan, attempt)
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: @Suppress("TooGenericExceptionCaught") Exception) {
        log(Logger.Level.ERROR, "Task ${plan.id} failed", cause)
        WorkerResult.Failure(cause.message ?: "Task ${plan.id} failed")
    }

    /** Runs the chain steps in order; the workers of one step run in parallel. */
    private suspend fun runChain(plan: JvmChainPlan, attempt: Int): WorkerResult {
        var previousOutput: JsonObject? = null
        plan.steps.forEach { step ->
            val results = supervisorScope {
                step.map { chainStep ->
                    async {
                        val input = if (chainStep.mergeOutputFromPreviousStep) {
                            mergeJson(chainStep.inputJson, previousOutput)
                        } else {
                            chainStep.inputJson
                        }
                        runner.run(plan.id, chainStep.workerKey, input, attempt)
                    }
                }.awaitAll()
            }
            val failure = results.filterIsInstance<WorkerResult.Failure>().firstOrNull()
            if (failure != null) return WorkerResult.Failure(failure.message)
            val retry = results.filterIsInstance<WorkerResult.Retry>().firstOrNull()
            if (retry != null) return WorkerResult.Failure(retry.reason)
            previousOutput = results.filterIsInstance<WorkerResult.Success>().firstNotNullOfOrNull { it.data }
        }
        return WorkerResult.Success("Chain ${plan.id} completed")
    }

    private fun mergeJson(base: String?, overlay: JsonObject?): String? {
        if (overlay == null) return base
        val baseObject = base?.let { text ->
            runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        } ?: JsonObject(emptyMap())
        return JsonObject(baseObject + overlay).toString()
    }

    private fun isPastDeadline(deadlineEpochMillis: Long?): Boolean =
        deadlineEpochMillis != null && clock.millis() > deadlineEpochMillis

    /** Whether another attempt is allowed, honouring the result cap and the request ceiling. */
    private fun canRetry(plan: JvmTaskPlan, attempt: Int, attemptCap: Int?): Boolean {
        val maxAttempts = attemptCap ?: if (plan.constraints.maxRetries >= 0) {
            plan.constraints.maxRetries + 1
        } else {
            defaultMaxRetries + 1
        }
        return attempt + 1 < maxAttempts
    }

    /** The retry delay for [attempt], following the request's backoff policy. */
    private fun backoffDelay(plan: JvmTaskPlan, attempt: Int): Long {
        val base = plan.constraints.backoffDelayMs.coerceAtLeast(0)
        val delay = when (plan.constraints.backoffPolicy) {
            BackoffPolicy.LINEAR -> base * (attempt + 1)
            BackoffPolicy.EXPONENTIAL ->
                base * (1L shl attempt.coerceAtMost(MAX_BACKOFF_SHIFT))
        }
        return delay.coerceAtMost(MAX_BACKOFF_DELAY_MS)
    }

    private fun record(
        plan: JvmTaskPlan,
        status: ExecutionStatus,
        attempt: Int,
        startedAt: Long = clock.millis(),
        endedAt: Long = clock.millis(),
        errorMessage: String? = null
    ) {
        val record = ExecutionRecord(
            id = UUID.randomUUID().toString(),
            chainId = plan.id,
            status = status,
            startedAtMs = startedAt,
            endedAtMs = endedAt,
            durationMs = (endedAt - startedAt).coerceAtLeast(0),
            totalSteps = if (plan is JvmChainPlan) plan.steps.size else 1,
            completedSteps = if (status == ExecutionStatus.SUCCESS) (plan as? JvmChainPlan)?.steps?.size ?: 1 else 0,
            failedStep = if (status == ExecutionStatus.FAILURE) 0 else null,
            errorMessage = errorMessage,
            retryCount = attempt,
            platform = PLATFORM,
            workerClassNames = plan.workerKeys
        )
        synchronized(lock) {
            records.addLast(record)
            while (records.size > historyLimit) records.removeFirst()
        }
    }

    private fun log(level: Logger.Level, message: String, cause: Throwable? = null) {
        logger.log(level, TAG, message, cause)
    }

    companion object {
        const val DEFAULT_MAX_RETRIES: Int = 3
        const val HISTORY_LIMIT: Int = 500
        const val MAX_BACKOFF_DELAY_MS: Long = 6 * 60 * 60 * 1000L
        const val MAX_BACKOFF_SHIFT: Int = 16
        const val PLATFORM: String = "jvm"
        private const val TAG = "KmpWorkManagerJvm"
    }
}

/** The outcome of an immediate run request. */
internal enum class JvmImmediateResult {
    /** A run was started. */
    STARTED,

    /** A run was already in flight; that run satisfies the request. */
    ALREADY_RUNNING,

    /** No task is registered under that id. */
    UNKNOWN
}
