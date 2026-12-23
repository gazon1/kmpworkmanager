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

    /** Set by [close]; a closed engine accepts no new task. */
    @Volatile
    private var closed = false

    private class Entry(val id: String, var plan: JvmTaskPlan) {
        val state = MutableStateFlow<TaskState>(TaskState.Enqueued)
        var loop: Job? = null
        var immediate: Job? = null

        /**
         * The executions of this task that are in flight right now, per generation.
         *
         * The count is what keeps one task from being executed twice at the same time: a
         * run-now asked for while the recurring loop is still running its worker is satisfied
         * by that run instead of starting a second one. It is keyed by generation so that a
         * replaced task - whose old worker may still be winding down - does not block the
         * run-now of the task that replaced it.
         */
        val activeRuns: MutableMap<Int, Int> = HashMap()

        /**
         * Bumped on every re-arm and on every cancellation.
         *
         * A loop that was replaced or cancelled keeps running until its worker returns - the
         * cancellation of a worker is cooperative. Without a generation the stale loop could
         * write the state of the task that replaced it, and a replaced task could report
         * "succeeded" after it was cancelled. The generation is what tells the two apart.
         */
        @Volatile
        var generation: Int = 0

        /** A cancelled task must not run any more - not even through an immediate run. */
        @Volatile
        var cancelled: Boolean = false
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
        val generation: Int
        synchronized(lock) {
            if (closed) {
                // A backend that is closed accepts no new work: arming a task here would
                // start a loop nobody will ever cancel.
                log(Logger.Level.WARN, "Task ${plan.id} was not scheduled: the backend is closed")
                return
            }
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
            entry.cancelled = false
            entry.state.value = TaskState.Enqueued
            generation = ++entry.generation
            // Started lazily so the job handle is registered before the loop can run: a
            // cancel() that arrives immediately must find the loop to cancel.
            job = scope.launch(start = CoroutineStart.LAZY, context = CoroutineName("kmpworker-jvm-${plan.id}")) {
                runLoop(entry, generation)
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
            // The generation moves so that a loop which is still winding down cannot write
            // the state of the task it no longer owns.
            entry.cancelled = true
            entry.generation++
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
        entry.cancelled = true
        entry.generation++
        loop?.cancel()
        immediate?.cancel()
        entry.state.value = TaskState.Cancelled
    }

    // ── Immediate execution ───────────────────────────────────────────────────────

    /**
     * Runs [id] once, right now, without touching its schedule.
     *
     * A second call while a run is in flight is satisfied by that run rather than starting a
     * second one - the same idempotency the recurring path has. "In flight" covers the
     * recurring loop's own execution as well: a run-now asked for while the recurring worker
     * is still running is satisfied by it, so one task is never executed twice at once.
     */
    fun runNow(id: String): JvmImmediateResult {
        val entry: Entry
        val job: Job
        val generation: Int
        synchronized(lock) {
            entry = entries[id] ?: return JvmImmediateResult.UNKNOWN
            if (entry.cancelled) {
                // A cancelled task must stay cancelled: running it now would undo the
                // cancellation the caller already observed.
                log(Logger.Level.INFO, "Task $id was cancelled; it is not run again")
                return JvmImmediateResult.CANCELLED
            }
            if ((entry.activeRuns[entry.generation] ?: 0) > 0) {
                // An execution of this task is already in flight - the recurring loop's or an
                // earlier run-now's. Starting a second one would run the same worker twice at
                // the same time, so this request is satisfied by the running execution.
                log(Logger.Level.INFO, "Task $id is already running; this run is satisfied by it")
                return JvmImmediateResult.ALREADY_RUNNING
            }
            generation = entry.generation
            // The reservation is taken here, under the lock, and not inside the coroutine: the
            // job is started lazily, so a second run-now arriving before the coroutine body
            // runs would otherwise not see the first one and would start a second execution.
            entry.activeRuns[generation] = (entry.activeRuns[generation] ?: 0) + 1
            job = scope.launch(start = CoroutineStart.LAZY, context = CoroutineName("kmpworker-jvm-now-$id")) {
                execute(entry, generation, immediate = true)
            }
            entry.immediate = job
        }
        // The reservation is released when the job completes - including the case where it was
        // cancelled before its body ever ran, which would otherwise leave the task looking
        // busy for the rest of its life.
        job.invokeOnCompletion {
            releaseRun(entry, generation)
            synchronized(lock) {
                if (entry.immediate === job) entry.immediate = null
            }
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
            // The engine is closed from here on: a task registered concurrently with the close
            // must not start a loop that nobody would ever cancel.
            closed = true
            entries.values.flatMap { listOfNotNull(it.loop, it.immediate) }
        }
        jobs.forEach { it.cancel() }
        // close() waits for the backend-owned coroutines to finish: the caller gets a closed
        // backend, not a backend with work still in flight.
        jobs.forEach { it.join() }
        synchronized(lock) {
            entries.clear()
            records.clear()
        }
    }

    // ── The loop ──────────────────────────────────────────────────────────────────

    @Suppress("CyclomaticComplexMethod") // One branch per schedule kind, kept together on purpose.
    private suspend fun runLoop(entry: Entry, generation: Int) {
        when (val schedule = entry.plan.schedule) {
            is JvmSchedule.OneShot -> {
                if (schedule.delayMs > 0) delay(schedule.delayMs)
                execute(entry, generation, immediate = false)
            }

            is JvmSchedule.Periodic -> {
                var first = true
                while (scope.isActive) {
                    val wait = if (first) schedule.initialDelayMs else schedule.intervalMs
                    first = false
                    if (wait > 0) delay(wait)
                    if (!scope.isActive) break
                    execute(entry, generation, immediate = false)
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
                    execute(entry, generation, immediate = false)
                }
            }
        }
        log(Logger.Level.DEBUG_LEVEL, "Task ${entry.id} loop finished")
    }

    // ── Execution ─────────────────────────────────────────────────────────────────

    /**
     * Books one execution of [entry] as in flight.
     *
     * The reservation is what makes a run-now aware of a running worker even though the two
     * are different coroutines.
     */
    private fun reserveRun(entry: Entry, generation: Int) {
        synchronized(lock) {
            entry.activeRuns[generation] = (entry.activeRuns[generation] ?: 0) + 1
        }
    }

    /** Releases a reservation taken by [reserveRun]. */
    private fun releaseRun(entry: Entry, generation: Int) {
        synchronized(lock) {
            val remaining = (entry.activeRuns[generation] ?: 0) - 1
            if (remaining <= 0) entry.activeRuns.remove(generation) else entry.activeRuns[generation] = remaining
        }
    }

    /** Runs the task, retrying while the outcome asks for it. */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // The retry loop is the whole method.
    private suspend fun execute(entry: Entry, generation: Int, immediate: Boolean) {
        if (!immediate) reserveRun(entry, generation)
        try {
            executeWithRetries(entry, generation, immediate)
        } finally {
            if (!immediate) releaseRun(entry, generation)
        }
    }

    /** The retry loop of [execute]. */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // The retry loop is the whole method.
    private suspend fun executeWithRetries(entry: Entry, generation: Int, immediate: Boolean) {
        var attempt = 0
        while (true) {
            val plan = entry.plan
            if (!immediate && isPastDeadline(plan.deadlineEpochMillis)) {
                record(plan, ExecutionStatus.SKIPPED, attempt, errorMessage = "Deadline exceeded")
                setState(entry, generation, TaskState.Cancelled)
                return
            }
            val recurring = plan.schedule is JvmSchedule.Periodic || plan.schedule is JvmSchedule.Calendar
            setState(entry, generation, TaskState.Running)
            val startedAt = clock.millis()
            val outcome = runGuarded(plan, attempt)
            val endedAt = clock.millis()
            when (val result = outcome.result) {
                is WorkerResult.Success -> {
                    record(
                        plan, ExecutionStatus.SUCCESS, attempt, startedAt, endedAt,
                        completedSteps = outcome.completedSteps
                    )
                    // A recurring task stays armed after a run, so it is enqueued again rather
                    // than finished - the same distinction a periodic native request makes.
                    setState(
                        entry, generation,
                        if (recurring) TaskState.Enqueued else TaskState.Succeeded(result.message)
                    )
                    return
                }

                is WorkerResult.Failure -> {
                    record(
                        plan, ExecutionStatus.FAILURE, attempt, startedAt, endedAt, result.message,
                        failedStep = outcome.failedStep, completedSteps = outcome.completedSteps
                    )
                    if (!result.shouldRetry || !canRetry(plan, attempt, null)) {
                        setState(
                            entry, generation,
                            if (recurring) TaskState.Enqueued else TaskState.Failed(result.message)
                        )
                        return
                    }
                    setState(entry, generation, TaskState.Enqueued)
                    delay(backoffDelay(plan, attempt))
                    attempt++
                }

                is WorkerResult.Retry -> {
                    record(
                        plan, ExecutionStatus.FAILURE, attempt, startedAt, endedAt, result.reason,
                        failedStep = outcome.failedStep, completedSteps = outcome.completedSteps
                    )
                    if (!canRetry(plan, attempt, result.attemptCap)) {
                        setState(
                            entry, generation,
                            if (recurring) TaskState.Enqueued else TaskState.Failed(result.reason)
                        )
                        return
                    }
                    setState(entry, generation, TaskState.Enqueued)
                    delay(result.delayMs ?: backoffDelay(plan, attempt))
                    attempt++
                }
            }
        }
    }

    /**
     * Writes the state of a task, unless the task was replaced or cancelled meanwhile.
     *
     * A worker that ignores the cancellation keeps running for a while, and its loop would
     * otherwise report "succeeded" for a task that was cancelled or replaced in the meantime.
     */
    private fun setState(entry: Entry, generation: Int, state: TaskState) {
        if (entry.generation == generation) entry.state.value = state
    }

    /**
     * Runs the work behind the plan, converting a throw into a failure result.
     *
     * A throw here must not reach the loop: the loop would die and the task would be dead for
     * the rest of the session with no trace anywhere.
     */
    private suspend fun runGuarded(plan: JvmTaskPlan, attempt: Int): RunOutcome = try {
        when (plan) {
            is JvmSinglePlan -> RunOutcome(runner.run(plan.id, plan.workerKey, plan.inputJson, attempt))
            is JvmChainPlan -> runChain(plan, attempt)
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: @Suppress("TooGenericExceptionCaught") Exception) {
        log(Logger.Level.ERROR, "Task ${plan.id} failed", cause)
        RunOutcome(WorkerResult.Failure(cause.message ?: "Task ${plan.id} failed"))
    }

    /** Runs the chain steps in order; the workers of one step run in parallel. */
    private suspend fun runChain(plan: JvmChainPlan, attempt: Int): RunOutcome {
        var previousOutput: JsonObject? = null
        plan.steps.forEachIndexed { index, step ->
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
            // The step that failed is reported, not the first step of the chain: a chain that
            // breaks in its third step has two completed steps, and the history has to say so.
            if (failure != null) {
                return RunOutcome(WorkerResult.Failure(failure.message), failedStep = index, completedSteps = index)
            }
            val retry = results.filterIsInstance<WorkerResult.Retry>().firstOrNull()
            if (retry != null) {
                // A step that asks for a retry gets one: the chain inherits the step's delay
                // and attempt cap instead of swallowing the retry request.
                return RunOutcome(retry, failedStep = index, completedSteps = index)
            }
            previousOutput = results.filterIsInstance<WorkerResult.Success>().firstNotNullOfOrNull { it.data }
        }
        return RunOutcome(
            WorkerResult.Success("Chain ${plan.id} completed"),
            completedSteps = plan.steps.size
        )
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
            BackoffPolicy.LINEAR -> saturatingMultiply(base, attempt + 1L)
            BackoffPolicy.EXPONENTIAL ->
                saturatingMultiply(base, 1L shl attempt.coerceAtMost(MAX_BACKOFF_SHIFT))
        }
        return delay.coerceAtMost(MAX_BACKOFF_DELAY_MS)
    }

    /**
     * A multiplication that saturates instead of overflowing.
     *
     * `base * (attempt + 1)` with a large base overflows into a negative number, and a
     * negative delay is not a delay at all: the retry would run immediately, again and again,
     * and the task would burn a core instead of backing off.
     */
    private fun saturatingMultiply(a: Long, b: Long): Long = when {
        a <= 0L || b <= 0L -> 0L
        a > Long.MAX_VALUE / b -> Long.MAX_VALUE
        else -> a * b
    }

    private fun record(
        plan: JvmTaskPlan,
        status: ExecutionStatus,
        attempt: Int,
        startedAt: Long = clock.millis(),
        endedAt: Long = clock.millis(),
        errorMessage: String? = null,
        failedStep: Int? = null,
        completedSteps: Int? = null
    ) {
        val chain = plan as? JvmChainPlan
        val record = ExecutionRecord(
            id = UUID.randomUUID().toString(),
            chainId = plan.id,
            status = status,
            startedAtMs = startedAt,
            endedAtMs = endedAt,
            durationMs = (endedAt - startedAt).coerceAtLeast(0),
            totalSteps = chain?.steps?.size ?: 1,
            // The steps that ran before the failure are not the same as the steps of the chain:
            // a chain that breaks in its third step completed two.
            completedSteps = completedSteps
                ?: if (status == ExecutionStatus.SUCCESS) chain?.steps?.size ?: 1 else 0,
            failedStep = if (status == ExecutionStatus.FAILURE) failedStep ?: 0 else null,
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

/** What one attempt produced: the result plus the chain bookkeeping behind it. */
private data class RunOutcome(
    val result: WorkerResult,
    /** The 0-based index of the step that failed, if the run was a chain. */
    val failedStep: Int? = null,
    /**
     * The number of steps that completed successfully before the run ended.
     *
     * A null means "this was not a chain": the step count of a single task follows from its
     * outcome - a task that succeeded completed its one step, a task that failed completed
     * none.
     */
    val completedSteps: Int? = null
)

/** The outcome of an immediate run request. */
internal enum class JvmImmediateResult {
    /** A run was started. */
    STARTED,

    /** A run was already in flight; that run satisfies the request. */
    ALREADY_RUNNING,

    /** No task is registered under that id. */
    UNKNOWN,

    /** The task was cancelled; a cancelled task is not run again. */
    CANCELLED
}
