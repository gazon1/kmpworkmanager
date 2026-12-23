package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceCalculator
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceRule
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import dev.brewkits.kmpworkmanager.utils.Logger
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Runs one worker attempt. The backend supplies the implementation; the engine owns the loop. */
internal fun interface JvmTaskRunner {
    suspend fun run(taskId: String, workerKey: String, inputJson: String?, attempt: Int): WorkerResult
}

/** The internal schedule model of the engine: one shape for every trigger the SPI offers. */
internal sealed interface JvmSchedule {
    /** Runs once, [delayMs] after the schedule was armed. */
    data class OneShot(val delayMs: Long) : JvmSchedule

    /**
     * Runs every [intervalMs].
     *
     * [flexMs] is the flex window of the period. The run is placed in the *second half* of
     * that window, so the wait between two runs is [periodDelayMs] rather than the whole
     * interval - the promise the `PERIODIC_FLEX` capability makes. [initialDelayMs] is the
     * delay before the very first run, and [runImmediately] says whether that first run may
     * happen at once or has to wait for the first period.
     */
    data class Periodic(
        val intervalMs: Long,
        val flexMs: Long? = null,
        val initialDelayMs: Long = 0,
        val runImmediately: Boolean = true
    ) : JvmSchedule {
        init {
            require(intervalMs > 0) { "intervalMs must be positive, got $intervalMs" }
            require(flexMs == null || flexMs in 1..intervalMs) {
                "flexMs must be in 1..intervalMs, got $flexMs for an interval of $intervalMs"
            }
        }

        /** The wait between two runs: the start of the second half of the flex window. */
        val periodDelayMs: Long get() = intervalMs - (flexMs ?: 0L) / 2L

        /**
         * The wait before the first run.
         *
         * A task that must not run immediately waits for its first period - and it waits for
         * the flex window of that period too, so the first run lands in the same place in the
         * period as every later one.
         */
        val firstDelayMs: Long
            get() = if (runImmediately) initialDelayMs else initialDelayMs + periodDelayMs
    }

    /**
     * Runs at a wall-clock boundary, over and over.
     *
     * The rule and the zone are Core's: the engine asks [RecurrenceCalculator] when the next
     * boundary is and keeps the timer for itself. The boundary is derived again after every
     * run, so a long run shifts it instead of producing a catch-up burst, and a machine that
     * was asleep for a day runs the task once at the next boundary - the missed occurrences
     * are not replayed.
     */
    data class Recurrence(val rule: RecurrenceRule, val zone: TimeZone) : JvmSchedule
}

/**
 * One step of a chain: a single worker with its own input, constraints and deadline.
 *
 * The constraints and the deadline belong to *this* worker: a chain is not a bag of
 * settings, and the step that carries the constraint is the one that has to honour it.
 */
internal data class JvmChainStep(
    val workerKey: String,
    val inputJson: String? = null,
    val constraints: Constraints = Constraints(),
    val deadlineMs: Long? = null,
    val mergeOutputFromPreviousStep: Boolean = false
)

/** Everything the engine needs to run one task. */
internal sealed interface JvmTaskPlan {
    val id: String
    val schedule: JvmSchedule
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
    val constraints: Constraints,
    override val tags: Set<String>,
    override val deadlineEpochMillis: Long?,
    override val policy: ExistingPolicy
) : JvmTaskPlan {
    override val workerKeys: List<String> get() = listOf(workerKey)
}

internal data class JvmChainPlan(
    override val id: String,
    val steps: List<List<JvmChainStep>>,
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
 *   schedule. A run-now during an immediate run is coalesced into it; a run-now during a
 *   recurring execution is queued behind it, because that execution may already have read
 *   its data.
 * - **One execution per task.** A task id is never executed twice at the same time - not by
 *   two run-nows, not by a run-now next to the recurring loop, and not across a replacement.
 *   The recurring execution that would overlap an in-flight run waits for it.
 * - **Generations.** Every re-arm and every cancellation moves a generation counter. A worker
 *   that is still winding down belongs to the generation it started in, and it may not write
 *   the state or the history of the task that replaced it.
 *
 * What the port deliberately does not bring: Sing's job catalogue, its DI module, its crash
 * reporting port and its app-domain job classes. Workers come from the library's own
 * [dev.brewkits.kmpworkmanager.background.domain.WorkerFactory] through the SPI execution host.
 */
@Suppress("TooManyFunctions") // One operation per registry and scheduling concern.
internal class JvmTaskEngine(
    private val scope: CoroutineScope,
    private val clock: Clock,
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
         * The execution of this task that is in flight right now, if any.
         *
         * The slot is what keeps one task from being executed twice at the same time: a
         * run-now asked for while the recurring loop is still running its worker is satisfied
         * by that run instead of starting a second one, and a recurring execution that wakes
         * up while a run-now is in flight waits for it.
         *
         * The slot belongs to the entry and not to the generation: a worker of a replaced
         * generation that is still winding down keeps the next execution of the same task id
         * waiting. A task id is therefore never executed twice at the same time - not by two
         * run-nows, not by a run-now next to the recurring loop, and not across a
         * replacement either.
         */
        var inFlight: CompletableDeferred<Unit>? = null

        /**
         * Whether the execution that holds the slot is an immediate run.
         *
         * A run-now that arrives while a *recurring* execution is in flight is not satisfied
         * by that execution - the worker may already have read its data - so it is queued as
         * the one pending immediate run. A run-now that arrives while an *immediate* run is
         * in flight is coalesced into it.
         */
        var immediateInFlight: Boolean = false

        /**
         * The one immediate run that was asked for while a recurring execution was in flight.
         *
         * Several run-nows during one recurring execution are coalesced into it: the pending
         * run is a flag, not a queue. A cancel, a replace and a close drop it.
         */
        var pendingImmediate: Boolean = false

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

        /**
         * Whether this entry is an *active* registration.
         *
         * A terminal entry - a task that succeeded, failed, was cancelled or was skipped
         * because its deadline passed - stays in the registry for state observation and for
         * the history, but it is not a schedule any more: `KEEP` and `UPDATE` arm a new
         * registration instead of believing that the finished one is still waiting.
         */
        fun isActiveRegistration(): Boolean {
            if (cancelled) return false
            return state.value.kind !in TERMINAL_STATES
        }
    }

    /** An immediate run that was reserved under the lock and is waiting to be started. */
    private class ImmediateLaunch(
        val entry: Entry,
        val job: Job,
        val token: CompletableDeferred<Unit>
    )

    // ── Registration ──────────────────────────────────────────────────────────────

    /**
     * Arms [plan] under its id, honouring [JvmTaskPlan.policy].
     *
     * - `KEEP` keeps an existing armed task, including its schedule and its timer.
     * - `REPLACE` cancels the existing task and arms the new one from now.
     * - `UPDATE` replaces the payload of an existing task *without* resetting its timer.
     *
     * Returns false when the engine is closed and refused the task: a caller that gets a
     * receipt for work nobody will ever run is worse than a caller that gets a refusal.
     */
    fun schedule(plan: JvmTaskPlan): Boolean {
        var job: Job? = null
        val staleJobs = mutableListOf<Job>()
        val accepted = synchronized(lock) {
            if (closed || !scopeIsActive()) {
                // A backend that is closed - or whose scope died with the caller's scope -
                // accepts no new work: arming a task here would start a loop nobody will
                // ever cancel.
                log(Logger.Level.WARN, "Task ${plan.id} was not scheduled: the backend is not running")
                false
            } else {
                val existing = entries[plan.id]
                // Only an *active* registration counts as an existing schedule. A terminal
                // entry is kept for observation, but it is not waiting for anything any
                // more - arming it again is a new registration, not a kept one.
                val active = existing?.takeIf { it.isActiveRegistration() }
                when (plan.policy) {
                    ExistingPolicy.KEEP -> if (active != null) {
                        log(Logger.Level.INFO, "Task ${plan.id} is already scheduled; keeping the existing loop")
                        true
                    } else {
                        job = armLocked(plan, existing, staleJobs)
                        job != null
                    }

                    ExistingPolicy.UPDATE -> if (active != null) {
                        // The timer is not touched: only the payload changes.
                        active.plan = merge(active.plan, plan)
                        log(Logger.Level.INFO, "Task ${plan.id} updated without resetting its schedule")
                        true
                    } else {
                        job = armLocked(plan, existing, staleJobs)
                        job != null
                    }

                    ExistingPolicy.REPLACE -> {
                        if (existing != null) staleJobs += cancelLocked(existing)
                        job = armLocked(plan, existing, staleJobs)
                        job != null
                    }
                }
            }
        }
        // The jobs are cancelled outside the lock: a cancel that blocks inside the critical
        // section would hold up every other operation on the registry.
        staleJobs.forEach { it.cancel() }
        // Started outside the lock: the job handle is registered inside it, so a cancel()
        // that arrives immediately still finds the loop to cancel.
        job?.start()
        return accepted
    }

    /**
     * Arms [plan] under its id. The lock is held.
     *
     * Returns the job that runs the plan, or null when the registration was refused - which
     * happens when the scope died between the readiness check and the launch. The state and
     * the plan of the entry are restored in that case: a refused registration must not look
     * like an armed task.
     */
    private fun armLocked(
        plan: JvmTaskPlan,
        existing: Entry?,
        staleJobs: MutableList<Job>
    ): Job? {
        val entry = existing ?: Entry(plan.id, plan).also { entries[plan.id] = it }
        val previousPlan = entry.plan
        val previousState = entry.state.value
        val previousGeneration = entry.generation
        // The loop of a terminal registration may still be winding down. It is stopped here,
        // so that the new registration is the only loop of this task id.
        existing?.loop?.takeIf { it.isActive }?.let(staleJobs::add)
        entry.plan = plan
        entry.cancelled = false
        entry.pendingImmediate = false
        entry.state.value = TaskState.Enqueued
        val generation = ++entry.generation
        // Started lazily so the job handle is registered before the loop can run: a
        // cancel() that arrives immediately must find the loop to cancel.
        val job = scope.launch(start = CoroutineStart.LAZY, context = CoroutineName("kmpworker-jvm-${plan.id}")) {
            runLoop(entry, generation)
        }
        if (job.isCancelled) {
            // The scope died between the readiness check and the launch: the loop would never
            // run, so the task is not registered at all. A receipt for work that can never
            // happen would be a lie.
            entry.plan = previousPlan
            entry.state.value = previousState
            entry.generation = previousGeneration
            if (existing == null) entries.remove(plan.id)
            return null
        }
        entry.loop = job
        return job
    }

    /**
     * Whether the scope this engine runs in is still alive.
     *
     * The scope belongs to the backend, but its lifetime follows the caller's scope when the
     * caller supplied one: a caller that cancels its scope cancels the backend's work with
     * it. A scope without a job is alive - the engine may run in one.
     */
    private fun scopeIsActive(): Boolean = scope.coroutineContext[Job]?.isActive != false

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
        var found = false
        val jobs = synchronized(lock) {
            val entry = entries[id]
            if (entry == null) {
                emptyList()
            } else {
                found = true
                cancelLocked(entry)
            }
        }
        jobs.forEach { it.cancel() }
        return found
    }

    /** Cancels every registered task. */
    fun cancelAll() {
        val jobs = synchronized(lock) { entries.values.flatMap { cancelLocked(it) } }
        jobs.forEach { it.cancel() }
    }

    /**
     * Cancels every task carrying [tag].
     *
     * The selection and the transition happen in one critical section: a replacement that
     * drops the tag cannot slip between them, so the task that is cancelled is the one that
     * carried the tag at the moment of the transition - and not the registration that
     * replaced it afterwards.
     */
    fun cancelByTag(tag: String): Int {
        var count = 0
        val jobs = synchronized(lock) {
            val matching = entries.values.filter { tag in it.plan.tags }
            count = matching.size
            matching.flatMap { cancelLocked(it) }
        }
        jobs.forEach { it.cancel() }
        return count
    }

    /**
     * Cancels every task running [workerKey].
     *
     * The selection and the transition happen in one critical section, exactly like
     * [cancelByTag].
     */
    fun cancelByWorkerKey(workerKey: String): Int {
        var count = 0
        val jobs = synchronized(lock) {
            val matching = entries.values.filter { workerKey in it.plan.workerKeys }
            count = matching.size
            matching.flatMap { cancelLocked(it) }
        }
        jobs.forEach { it.cancel() }
        return count
    }

    /**
     * Cancels one entry while the lock is already held and returns the jobs to cancel.
     *
     * The whole transition happens inside the lock: the generation moves, the state becomes
     * [TaskState.Cancelled] and the jobs are detached. A replace that arrives a moment later
     * therefore cannot be overwritten by this cancellation - the two are ordered, not
     * interleaved.
     *
     * The jobs are cancelled by the caller, outside the lock: a cancel that blocks inside the
     * critical section would hold up every other operation on the registry.
     */
    private fun cancelLocked(entry: Entry): List<Job> {
        val loop = entry.loop
        val immediate = entry.immediate
        entry.loop = null
        entry.immediate = null
        // A pending immediate run belongs to the generation that asked for it: it does not
        // survive the cancellation.
        entry.pendingImmediate = false
        // The generation moves so that a loop which is still winding down cannot write
        // the state of the task it no longer owns.
        entry.cancelled = true
        entry.generation++
        entry.state.value = TaskState.Cancelled
        return listOfNotNull(loop, immediate)
    }

    // ── Immediate execution ───────────────────────────────────────────────────────

    /**
     * Runs [id] once, right now, without touching its schedule.
     *
     * A call made while an execution of the task is already in flight is **coalesced** into
     * that execution: no second execution starts, and the running one satisfies the request.
     * "In flight" covers the recurring loop's own execution as well, so a run-now asked for
     * while the recurring worker is still running is satisfied by it - and a recurring
     * execution that wakes up while a run-now is in flight waits for that run. A task id is
     * never executed twice at the same time.
     *
     * A run-now asked for while the task is only *waiting* for its next period starts an
     * execution at once; the recurring schedule is not touched.
     */
    /**
     * Runs [id] once, right now, without touching its schedule.
     *
     * A call made while an *immediate* run of the task is already in flight is **coalesced**
     * into that run: no second execution starts, and the running one satisfies the request.
     *
     * A call made while a *recurring* execution is in flight is **queued**: the recurring
     * worker may already have read its data, so it cannot satisfy the request. The queued run
     * starts as soon as the recurring execution is over - and several run-nows during one
     * recurring execution are coalesced into that single run. A queued run never runs next to
     * the execution it was queued behind, and a cancel, a replace and a close drop it.
     *
     * A run-now asked for while the task is only *waiting* for its next period starts an
     * execution at once; the recurring schedule is not touched.
     *
     * The deadline of the request applies here as well: a task whose deadline has passed is
     * not started by a run-now either.
     */
    fun runNow(id: String): JvmImmediateResult {
        var launch: ImmediateLaunch? = null
        val result = synchronized(lock) {
            if (closed || !scopeIsActive()) {
                // A closed engine - or one whose scope died with the caller's scope - starts
                // no new work: the job would outlive the close.
                log(Logger.Level.WARN, "Task $id was not run: the backend is not running")
                JvmImmediateResult.CLOSED
            } else {
                val entry = entries[id]
                when {
                    entry == null -> JvmImmediateResult.UNKNOWN

                    entry.cancelled -> {
                        // A cancelled task must stay cancelled: running it now would undo the
                        // cancellation the caller already observed.
                        log(Logger.Level.INFO, "Task $id was cancelled; it is not run again")
                        JvmImmediateResult.CANCELLED
                    }

                    isExpired(entry.plan.deadlineEpochMillis) -> {
                        // The deadline of the request applies to a run-now as well: work that
                        // is already stale must not start.
                        JvmImmediateResult.DEADLINE_PASSED
                    }

                    entry.inFlight != null && entry.immediateInFlight -> {
                        // An immediate run is already in flight: the request is coalesced
                        // into it, exactly like two run-nows next to each other.
                        log(Logger.Level.INFO, "Task $id is already running; this run is satisfied by it")
                        JvmImmediateResult.ALREADY_RUNNING
                    }

                    entry.inFlight != null -> {
                        // A recurring execution is in flight. It may already have read its
                        // data, so it cannot satisfy this request: the run is queued and
                        // starts as soon as that execution is over.
                        entry.pendingImmediate = true
                        log(Logger.Level.INFO, "Task $id is running; this run is queued behind it")
                        JvmImmediateResult.QUEUED
                    }

                    else -> {
                        // The slot is taken here, under the lock, and not inside the
                        // coroutine: the job is started lazily, so a second run-now arriving
                        // before the coroutine body runs would otherwise not see the first one
                        // and would start a second execution.
                        launch = reserveImmediateLocked(entry, entry.generation)
                        if (launch == null) JvmImmediateResult.CLOSED else JvmImmediateResult.STARTED
                    }
                }
            }
        }
        launch?.let { startImmediate(it) }
        return result
    }

    /**
     * Whether the pending run of [entry] may start now.
     *
     * A pending run belongs to the generation that asked for it: a cancellation, a
     * replacement and a close drop it, and a backend whose scope died starts nothing.
     */
    private fun canStartPendingImmediate(entry: Entry): Boolean {
        if (!entry.pendingImmediate) return false
        if (closed || entry.cancelled) return false
        return scopeIsActive()
    }

    /**
     * Reserves the execution slot of an immediate run and creates its job.
     *
     * The lock is held. The job is started lazily and by the caller, outside the lock: a
     * cancel that arrives in between has to find the job to cancel it.
     *
     * Returns null when the scope died between the readiness check and the launch - the run
     * would never happen, and the slot is given back.
     */
    private fun reserveImmediateLocked(entry: Entry, generation: Int): ImmediateLaunch? {
        val token = CompletableDeferred<Unit>()
        entry.inFlight = token
        entry.immediateInFlight = true
        val name = CoroutineName("kmpworker-jvm-now-${entry.id}")
        val job = scope.launch(start = CoroutineStart.LAZY, context = name) {
            executeWithRetries(entry, generation)
        }
        if (job.isCancelled) {
            entry.inFlight = null
            entry.immediateInFlight = false
            return null
        }
        entry.immediate = job
        return ImmediateLaunch(entry, job, token)
    }

    /**
     * Starts an immediate run and gives its slot back when it is over.
     *
     * The slot is released when the job completes - including the case where it was
     * cancelled before its body ever ran, which would otherwise leave the task looking busy
     * for the rest of its life.
     */
    private fun startImmediate(launch: ImmediateLaunch) {
        launch.job.invokeOnCompletion {
            releaseSlot(launch.entry, launch.token)
            synchronized(lock) {
                if (launch.entry.immediate === launch.job) launch.entry.immediate = null
            }
        }
        launch.job.start()
    }

    // ── Observation ───────────────────────────────────────────────────────────────

    /** The state of [id], or [TaskState.Unknown] when the id was never registered. */
    fun observeState(id: String): Flow<TaskState> {
        val entry = synchronized(lock) { entries[id] }
        return entry?.state?.asStateFlow() ?: flowOf(TaskState.Unknown)
    }

    /**
     * The registered tasks matching [query].
     *
     * The snapshot is taken under the lock: a query that reads the entries after the lock
     * would see a plan that was updated and a state that was changed in between.
     */
    fun query(tags: Set<String>, workerKeys: Set<String>, states: Set<TaskState.Kind>): List<QueriedTask> =
        synchronized(lock) {
            entries.values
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
            entries.values.flatMap { entry ->
                // The generation moves so that a worker which is still winding down cannot
                // write the state of the task after the close, and the task ends in a
                // terminal state instead of looking like it is still waiting.
                entry.cancelled = true
                entry.generation++
                entry.pendingImmediate = false
                entry.state.value = TaskState.Cancelled
                listOfNotNull(entry.loop, entry.immediate)
            }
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

    private suspend fun runLoop(entry: Entry, generation: Int) {
        when (val schedule = entry.plan.schedule) {
            is JvmSchedule.OneShot -> {
                if (schedule.delayMs > 0) delay(schedule.delayMs)
                runExclusive(entry, generation)
            }

            is JvmSchedule.Periodic -> {
                var first = true
                var running = true
                while (scope.isActive && running) {
                    // The first wait is the one the request asked for; every later wait is
                    // measured from the end of the previous run, so a long run shifts the
                    // cadence instead of producing a burst of catch-up runs afterwards.
                    val wait = if (first) schedule.firstDelayMs else schedule.periodDelayMs
                    first = false
                    if (wait > 0) delay(wait)
                    if (!scope.isActive) break
                    // A recurring execution that cannot take the slot waits for the execution
                    // that holds it instead of running the worker a second time at the same
                    // time. A task that was cancelled or replaced in the meantime does not
                    // run at all.
                    running = runExclusive(entry, generation)
                }
            }

            is JvmSchedule.Recurrence -> runRecurrenceLoop(entry, generation, schedule)
        }
        log(Logger.Level.DEBUG_LEVEL, "Task ${entry.id} loop finished")
    }

    /**
     * The loop of a calendar recurrence: run, ask Core for the next boundary, wait for it.
     *
     * The boundary is asked for again after every run, so a run that took longer than the
     * period shifts the boundary instead of producing a catch-up burst, and a boundary that
     * was missed while the machine slept is not replayed.
     */
    private suspend fun runRecurrenceLoop(
        entry: Entry,
        generation: Int,
        schedule: JvmSchedule.Recurrence
    ) {
        var running = true
        while (scope.isActive && running) {
            val wait = recurrenceDelayMs(schedule)
            if (wait > 0) delay(wait)
            if (!scope.isActive) break
            running = runExclusive(entry, generation)
        }
    }

    /**
     * Runs the task while it holds the execution slot of its entry.
     *
     * The slot is taken *before* the run and given back after it. That is what makes the
     * "one task, one execution at a time" invariant hold between the recurring loop and a
     * run-now - and between two generations of the same task id.
     *
     * Returns false when the task must not run any more: it was cancelled, replaced or the
     * engine was closed while the slot was being taken.
     */
    /**
     * How long the loop waits for the next wall-clock boundary.
     *
     * The boundary comes from Core's calculation, and the engine's clock is the "now" it is
     * calculated from: the calculation itself never reads a clock, and it is handed the zone the
     * task was armed with, so a task does not silently follow the machine's default zone.
     */
    private fun recurrenceDelayMs(schedule: JvmSchedule.Recurrence): Long {
        val now = Instant.fromEpochMilliseconds(clock.millis())
        val next = RecurrenceCalculator.nextOccurrenceInstant(schedule.rule, now, schedule.zone)
        return (next - now).inWholeMilliseconds.coerceAtLeast(0L)
    }

    private suspend fun runExclusive(entry: Entry, generation: Int): Boolean {
        val token = acquireSlot(entry, generation) ?: return false
        return try {
            executeWithRetries(entry, generation)
        } finally {
            releaseSlot(entry, token)
        }
    }

    // ── Execution ─────────────────────────────────────────────────────────────────

    /**
     * Takes the execution slot of [entry], waiting for the execution that holds it.
     *
     * The check and the booking happen under the same lock, so a run-now and a recurring
     * execution that arrive at the same time are ordered instead of interleaved: one of them
     * gets the slot, the other waits for it.
     *
     * Returns null when the task must not run any more - it was cancelled, replaced, or the
     * engine was closed.
     */
    private suspend fun acquireSlot(entry: Entry, generation: Int): CompletableDeferred<Unit>? {
        while (true) {
            var waiting: CompletableDeferred<Unit>? = null
            val token = synchronized(lock) {
                if (closed || entry.cancelled || entry.generation != generation) return null
                val current = entry.inFlight
                if (current == null) {
                    val fresh = CompletableDeferred<Unit>()
                    entry.inFlight = fresh
                    fresh
                } else {
                    waiting = current
                    null
                }
            }
            if (token != null) return token
            // The slot is busy: the execution that holds it is either the recurring loop's own
            // worker or a run-now. Waiting for it is what keeps the task single-threaded.
            waiting!!.await()
        }
    }

    /**
     * Gives the execution slot back, if it is still the one that was taken.
     *
     * The token makes the release idempotent: the completion handler of a run-now job and
     * the `finally` of the loop may both release the same slot, and only the first one has
     * an effect.
     */
    private fun releaseSlot(entry: Entry, token: CompletableDeferred<Unit>) {
        var launch: ImmediateLaunch? = null
        synchronized(lock) {
            if (entry.inFlight === token) {
                entry.inFlight = null
                entry.immediateInFlight = false
                // A run-now that arrived while a recurring execution was in flight starts
                // now: the execution that held the slot is over, so the pending run does not
                // overlap with it.
                if (canStartPendingImmediate(entry)) {
                    entry.pendingImmediate = false
                    launch = reserveImmediateLocked(entry, entry.generation)
                }
            }
        }
        token.complete(Unit)
        launch?.let { startImmediate(it) }
    }

    /**
     * The retry loop of one execution: it repeats the worker while the outcome asks for it.
     *
     * Returns false when the task must not run again - its deadline has passed, or it is a
     * one-shot that is over.
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // The retry loop is the whole method.
    private suspend fun executeWithRetries(entry: Entry, generation: Int): Boolean {
        // The plan is frozen for the whole logical execution: an update that arrives while
        // this execution retries must not turn the retry into a different task. The next
        // execution of a recurring task reads the updated plan.
        val plan = entry.plan
        var attempt = 0
        while (true) {
            // A cancelled execution starts no further attempt - not even when the worker
            // swallowed the cancellation and asked for a retry.
            currentCoroutineContext().ensureActive()
            if (isExpired(plan.deadlineEpochMillis)) {
                // The deadline applies to every way of starting a task, a run-now included.
                record(
                    entry, generation, plan, ExecutionStatus.SKIPPED, attempt,
                    errorMessage = "Deadline exceeded"
                )
                setState(entry, generation, TaskState.Cancelled)
                return false
            }
            // A calendar recurrence is recurring too: it stays armed after every run, exactly
            // like a periodic task does.
            val recurring = plan.schedule is JvmSchedule.Periodic || plan.schedule is JvmSchedule.Recurrence
            setState(entry, generation, TaskState.Running)
            val startedAt = clock.millis()
            val outcome = runGuarded(plan, attempt)
            // The worker may have swallowed the cancellation and returned an ordinary result.
            // The execution is over either way: nothing it returns is published and no
            // further attempt starts.
            currentCoroutineContext().ensureActive()
            val endedAt = clock.millis()
            // A chain retries its own workers, so its retry count is the number of retries
            // those workers actually performed - not the number of times the chain ran.
            val retries = outcome.retries ?: attempt
            val status = outcome.status
            if (status != null) {
                // The run ended in a state the result alone does not express - a chain whose
                // step was skipped because its deadline had passed.
                record(
                    entry, generation, plan, status, retries, startedAt, endedAt,
                    errorMessage = outcome.errorMessage, completedSteps = outcome.completedSteps
                )
                setState(entry, generation, TaskState.Cancelled)
                return false
            }
            when (val result = outcome.result) {
                is WorkerResult.Success -> {
                    record(
                        entry, generation, plan, ExecutionStatus.SUCCESS, retries, startedAt, endedAt,
                        completedSteps = outcome.completedSteps
                    )
                    // A recurring task stays armed after a run, so it is enqueued again rather
                    // than finished - the same distinction a periodic native request makes.
                    setState(
                        entry, generation,
                        if (recurring) TaskState.Enqueued else TaskState.Succeeded(result.message)
                    )
                    return recurring
                }

                is WorkerResult.Failure -> {
                    record(
                        entry, generation, plan, ExecutionStatus.FAILURE, retries, startedAt, endedAt,
                        result.message, failedStep = outcome.failedStep, completedSteps = outcome.completedSteps
                    )
                    val constraints = (plan as? JvmSinglePlan)?.constraints
                    if (result.shouldRetry && constraints != null && canRetry(constraints, attempt, null)) {
                        setState(entry, generation, TaskState.Enqueued)
                        delay(backoffDelay(constraints, attempt))
                        attempt++
                    } else {
                        setState(
                            entry, generation,
                            if (recurring) TaskState.Enqueued else TaskState.Failed(result.message)
                        )
                        return recurring
                    }
                }

                is WorkerResult.Retry -> {
                    record(
                        entry, generation, plan, ExecutionStatus.FAILURE, retries, startedAt, endedAt,
                        result.reason, failedStep = outcome.failedStep, completedSteps = outcome.completedSteps
                    )
                    val constraints = (plan as? JvmSinglePlan)?.constraints
                    if (constraints != null && canRetry(constraints, attempt, result.attemptCap)) {
                        setState(entry, generation, TaskState.Enqueued)
                        delay(result.delayMs ?: backoffDelay(constraints, attempt))
                        attempt++
                    } else {
                        setState(
                            entry, generation,
                            if (recurring) TaskState.Enqueued else TaskState.Failed(result.reason)
                        )
                        return recurring
                    }
                }
            }
        }
    }

    /**
     * Writes the state of a task, unless the task was replaced or cancelled meanwhile.
     *
     * The check and the write happen under the same lock: a worker that ignores the
     * cancellation keeps running for a while, and its loop would otherwise report
     * "succeeded" for a task that was cancelled or replaced in the meantime.
     */
    private fun setState(entry: Entry, generation: Int, state: TaskState) {
        synchronized(lock) {
            if (entry.generation == generation) entry.state.value = state
        }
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
            is JvmChainPlan -> runChain(plan)
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: @Suppress("TooGenericExceptionCaught") Exception) {
        log(Logger.Level.ERROR, "Task ${plan.id} failed", cause)
        RunOutcome(WorkerResult.Failure(cause.message ?: "Task ${plan.id} failed"))
    }

    /**
     * Runs the chain steps in order; the workers of one step run in parallel.
     *
     * Every worker is retried on its own - see [runChainWorker] - so a worker that asks for a
     * retry does not make the workers that already succeeded run again. A step whose worker
     * was past its deadline is skipped, and the steps that depend on it do not run.
     */
    private suspend fun runChain(plan: JvmChainPlan): RunOutcome {
        var previousOutput: JsonObject? = null
        var retries = 0
        plan.steps.forEachIndexed { index, stage ->
            // Which workers of this stage may still start? A worker whose deadline has passed
            // must not run at all - but the others of the same stage still may.
            val runnable = stage.filterNot { isExpired(it.deadlineMs) }
            val skipped = stage.size - runnable.size
            val outcomes = runStage(plan, runnable, previousOutput)
            retries += outcomes.sumOf { it.retries }
            if (outcomes.any { it.deadlineExceeded }) {
                // A worker of this stage got past its deadline while it was retrying: it is
                // skipped, not failed, and the stages that depend on it do not run either.
                return deadlineOutcome(index, retries)
            }
            val failure = outcomes.firstOrNull { it.result is WorkerResult.Failure }
            if (failure != null) {
                val failed = failure.result as WorkerResult.Failure
                // The step that failed is reported, not the first step of the chain: a chain
                // that breaks in its third step has two completed steps, and the history has
                // to say so.
                return RunOutcome(
                    WorkerResult.Failure(failed.message),
                    failedStep = index,
                    completedSteps = index,
                    retries = retries
                )
            }
            if (skipped > 0) {
                // A worker of this stage was past its deadline: the stage did not complete,
                // and the steps that depend on it must not run either.
                return deadlineOutcome(index, retries)
            }
            previousOutput = outcomes
                .mapNotNull { (it.result as? WorkerResult.Success)?.data }
                .firstOrNull()
        }
        return RunOutcome(
            WorkerResult.Success("Chain ${plan.id} completed"),
            completedSteps = plan.steps.size,
            retries = retries
        )
    }

    /**
     * The outcome of a chain that stops at a deadline.
     *
     * A worker that was past its deadline is skipped, not failed: the chain ends with
     * [ExecutionStatus.SKIPPED], and the steps that depend on it do not run.
     */
    private fun deadlineOutcome(index: Int, retries: Int) = RunOutcome(
        WorkerResult.Failure("Deadline exceeded"),
        status = ExecutionStatus.SKIPPED,
        completedSteps = index,
        errorMessage = "Deadline exceeded",
        retries = retries
    )

    /** Runs the workers of one stage in parallel and returns their outcomes. */
    private suspend fun runStage(
        plan: JvmChainPlan,
        stage: List<JvmChainStep>,
        previousOutput: JsonObject?
    ): List<WorkerOutcome> = if (stage.isEmpty()) {
        emptyList()
    } else {
        supervisorScope {
            stage.map { step ->
                async {
                    val input = if (step.mergeOutputFromPreviousStep) {
                        mergeJson(step.inputJson, previousOutput)
                    } else {
                        step.inputJson
                    }
                    runChainWorker(plan.id, step, input)
                }
            }.awaitAll()
        }
    }

    /**
     * Runs one worker of a chain step, retrying that worker alone.
     *
     * The retry lives here and not around the whole chain: a worker that asks for a retry
     * must not make the workers that already succeeded - in an earlier stage or next to it in
     * this one - run again. Their side effects are not supposed to happen twice.
     */
    private suspend fun runChainWorker(chainId: String, step: JvmChainStep, input: String?): WorkerOutcome {
        var attempt = 0
        while (true) {
            // A cancelled chain starts no further attempt - not even when the worker
            // swallowed the cancellation and asked for a retry.
            currentCoroutineContext().ensureActive()
            // The deadline belongs to this worker, and it is checked before every attempt:
            // a backoff that ends after the deadline must not produce a stale run.
            if (isExpired(step.deadlineMs)) {
                return WorkerOutcome(WorkerResult.Failure("Deadline exceeded"), attempt, deadlineExceeded = true)
            }
            val result = try {
                runner.run(chainId, step.workerKey, input, attempt)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: @Suppress("TooGenericExceptionCaught") Exception) {
                // The exception belongs to this worker: the chain has to report the step it
                // happened in, not the first step of the chain.
                log(Logger.Level.ERROR, "Worker ${step.workerKey} of chain $chainId failed", cause)
                WorkerResult.Failure(cause.message ?: "Worker ${step.workerKey} failed")
            }
            // The worker may have swallowed the cancellation and returned an ordinary result.
            // The chain is over either way: nothing it returns is published and no further
            // attempt starts.
            currentCoroutineContext().ensureActive()
            when (result) {
                is WorkerResult.Success -> return WorkerOutcome(result, attempt)

                is WorkerResult.Failure -> {
                    // The legacy retry hint is honoured: a worker that says so is retried
                    // with its own policy.
                    if (!result.shouldRetry || !canRetry(step.constraints, attempt, null)) {
                        return WorkerOutcome(result, attempt)
                    }
                    delay(backoffDelay(step.constraints, attempt))
                    attempt++
                }

                is WorkerResult.Retry -> {
                    if (!canRetry(step.constraints, attempt, result.attemptCap)) {
                        // The worker asked for a retry the policy does not allow: the chain
                        // reports the failure it is.
                        return WorkerOutcome(WorkerResult.Failure(result.reason), attempt)
                    }
                    delay(result.delayMs ?: backoffDelay(step.constraints, attempt))
                    attempt++
                }
            }
        }
    }

    /**
     * Merges the output of the previous step into the input of this one.
     *
     * The input has to be a JSON object. A malformed input - or one that is not an object at
     * all - would silently become an empty object and the caller's data would be lost without
     * a word. Such a request is refused at the boundary of the backend, before a single
     * worker is armed; this is the backstop, and it fails loudly instead of quietly dropping
     * the data.
     */
    private fun mergeJson(base: String?, overlay: JsonObject?): String? {
        val baseObject = base?.let { text ->
            val element = Json.parseToJsonElement(text)
            require(element is JsonObject) {
                "The input of a step that merges the previous output has to be a JSON object"
            }
            element
        } ?: JsonObject(emptyMap())
        if (overlay == null) return base
        return JsonObject(baseObject + overlay).toString()
    }

    /**
     * Whether the deadline has passed.
     *
     * A deadline is a Unix epoch millisecond: a worker that has not started by then must not
     * start at all. `now == deadline` is already too late - the work would be stale.
     */
    private fun isExpired(deadlineEpochMillis: Long?): Boolean =
        deadlineEpochMillis != null && clock.millis() >= deadlineEpochMillis

    /** Whether another attempt is allowed, honouring the result cap and the request ceiling. */
    private fun canRetry(constraints: Constraints, attempt: Int, attemptCap: Int?): Boolean {
        val maxAttempts = attemptCap ?: if (constraints.maxRetries >= 0) {
            constraints.maxRetries + 1
        } else {
            defaultMaxRetries + 1
        }
        return attempt + 1 < maxAttempts
    }

    /** The retry delay for [attempt], following the request's backoff policy. */
    private fun backoffDelay(constraints: Constraints, attempt: Int): Long {
        val base = constraints.backoffDelayMs.coerceAtLeast(0)
        val delay = when (constraints.backoffPolicy) {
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
        entry: Entry,
        generation: Int,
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
        synchronized(lock) {
            // A run whose generation was invalidated - by a cancel or by a replace - does
            // not publish anything: the task it belonged to is no longer the one that ran.
            if (entry.generation != generation) return
            val record = ExecutionRecord(
                id = UUID.randomUUID().toString(),
                chainId = plan.id,
                status = status,
                startedAtMs = startedAt,
                endedAtMs = endedAt,
                durationMs = (endedAt - startedAt).coerceAtLeast(0),
                totalSteps = chain?.steps?.size ?: 1,
                // The steps that ran before the failure are not the same as the steps of the
                // chain: a chain that breaks in its third step completed two.
                completedSteps = completedSteps
                    ?: if (status == ExecutionStatus.SUCCESS) chain?.steps?.size ?: 1 else 0,
                failedStep = if (status == ExecutionStatus.FAILURE) failedStep ?: 0 else null,
                errorMessage = errorMessage,
                retryCount = attempt,
                platform = PLATFORM,
                workerClassNames = plan.workerKeys
            )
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

        /**
         * The states in which a registration is over.
         *
         * A task in one of these states is not waiting for anything any more: it is kept for
         * state observation and for the history, but it is not an active schedule.
         */
        private val TERMINAL_STATES = setOf(
            TaskState.Kind.SUCCEEDED,
            TaskState.Kind.FAILED,
            TaskState.Kind.CANCELLED
        )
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
    val completedSteps: Int? = null,
    /** The status the record must carry, when the result alone does not express it. */
    val status: ExecutionStatus? = null,
    /** The message that belongs to [status]. */
    val errorMessage: String? = null,
    /** How many retries the run actually performed. */
    val retries: Int? = null
)

/** The outcome of one chain worker: its result and the retries it needed. */
private data class WorkerOutcome(
    val result: WorkerResult,
    val retries: Int,
    /**
     * Whether the worker was skipped because its own deadline had passed.
     *
     * A skip is not a failure: the chain reports it as [ExecutionStatus.SKIPPED], and the
     * stages that depend on it do not run.
     */
    val deadlineExceeded: Boolean = false
)

/** The outcome of an immediate run request. */
internal enum class JvmImmediateResult {
    /** A run was started. */
    STARTED,

    /**
     * A recurring execution is in flight; the run is queued behind it.
     *
     * The queued run starts as soon as the recurring execution is over. Several run-nows
     * during one recurring execution are coalesced into that single run.
     */
    QUEUED,

    /** An immediate run was already in flight; that run satisfies the request. */
    ALREADY_RUNNING,

    /** No task is registered under that id. */
    UNKNOWN,

    /** The task was cancelled; a cancelled task is not run again. */
    CANCELLED,

    /** The deadline of the task has passed; the work is stale and does not start. */
    DEADLINE_PASSED,

    /** The engine is closed; it starts no new work. */
    CLOSED
}
