@file:OptIn(InternalKmpWorkManagerApi::class)

package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceCalculator
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceRule
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import dev.brewkits.kmpworkmanager.utils.Logger
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonObject

/** Runs one worker attempt. The backend supplies the implementation; the engine owns the loop. */
@InternalKmpWorkManagerApi
fun interface JvmTaskRunner {
    suspend fun run(taskId: String, workerKey: String, inputJson: String?, attempt: Int): WorkerResult
}

/** The internal schedule model of the engine: one shape for every trigger the SPI offers. */
@InternalKmpWorkManagerApi
sealed interface JvmSchedule {
    /** Runs once, [delayMs] after the schedule was armed. */
    @InternalKmpWorkManagerApi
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
    @InternalKmpWorkManagerApi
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
    @InternalKmpWorkManagerApi
    data class Recurrence(val rule: RecurrenceRule, val zone: TimeZone) : JvmSchedule
}

/**
 * One step of a chain: a single worker with its own input, constraints and deadline.
 *
 * The constraints and the deadline belong to *this* worker: a chain is not a bag of
 * settings, and the step that carries the constraint is the one that has to honour it.
 */
@InternalKmpWorkManagerApi
data class JvmChainStep(
    val workerKey: String,
    val inputJson: String? = null,
    val constraints: Constraints = Constraints(),
    val deadlineMs: Long? = null,
    val mergeOutputFromPreviousStep: Boolean = false,
    /**
     * Whether this step may be started again from the beginning after an interrupted execution.
     *
     * The flag travels with the step: a chain that is recovered after a process death replays
     * only the steps that may be repeated, and reports the others as interrupted.
     */
    val isIdempotent: Boolean = true
)

/** Everything the engine needs to run one task. */
@InternalKmpWorkManagerApi
sealed interface JvmTaskPlan {
    val id: String
    val schedule: JvmSchedule
    val tags: Set<String>
    val deadlineEpochMillis: Long?
    val policy: ExistingPolicy
    /** Worker keys this plan runs - one for a task, several for a chain. */
    val workerKeys: List<String>
}

@InternalKmpWorkManagerApi
data class JvmSinglePlan(
    override val id: String,
    val workerKey: String,
    val inputJson: String?,
    override val schedule: JvmSchedule,
    val constraints: Constraints,
    override val tags: Set<String>,
    override val deadlineEpochMillis: Long?,
    override val policy: ExistingPolicy,
    /**
     * Whether this work may be started again from the beginning after an interrupted execution.
     *
     * Non-idempotent work is never replayed blindly after a process death.
     */
    val isIdempotent: Boolean = true
) : JvmTaskPlan {
    override val workerKeys: List<String> get() = listOf(workerKey)
}

@InternalKmpWorkManagerApi
data class JvmChainPlan(
    override val id: String,
    val steps: List<List<JvmChainStep>>,
    override val tags: Set<String>,
    override val deadlineEpochMillis: Long?,
    override val policy: ExistingPolicy,
    /**
     * The index of the first stage of [steps] in the **original** chain.
     *
     * A chain that is recovered after a process death does not start at its first stage: it
     * starts at the stage its checkpoint names. The index of that stage in the original chain
     * is what the checkpoint counts, so the plan has to carry it: an index that is relative to
     * [steps] would restart the chain at the wrong stage after the second restart.
     */
    val firstStepIndex: Int = 0,
    /**
     * The output of the stage before [steps] - the output a checkpoint restored.
     *
     * The stage that follows a stage with `mergeOutputFromPreviousStep` needs the output of
     * its predecessor. After a process death that output is not in memory any more, so it is
     * restored from the checkpoint and handed to the plan: the stage then sees the same input
     * it would have seen without the interruption.
     */
    val previousOutput: JsonObject? = null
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
 *   schedule. Requests during a running execution share its one queued successor.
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
) : JvmSchedulingDriver {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val records = ArrayDeque<ExecutionRecord>()

    /**
     * The shared worker execution and chain orchestration policy.
     *
     * The engine owns *when* a task runs; the executor owns *how* it runs. The durable driver
     * runs the very same executor, so a chain behaves identically in both drivers.
     */
    private val executor = JvmWorkExecutor(runner, clock, logger, defaultMaxRetries)

    /**
     * The outcomes of the executions this engine ran, keyed by their identity.
     *
     * The registry is what makes an execution observable: a caller that asked for an
     * immediate run gets the identity of the execution back and awaits *that* execution,
     * not "the next state of the task". Several waiters may await the same execution.
     *
     * The window is bounded: the oldest completed outcomes are dropped, and a caller that
     * asks for a dropped execution gets [ExecutionOutcome.Unknown] instead of a promise
     * that will never be kept.
     */
    private val executions = LinkedHashMap<ExecutionId, ExecutionOutcomeSlot>()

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
         * run-now asked for while a *scheduled* worker is running reserves a follow-up, and a
         * recurring execution that wakes up while a run-now is in flight waits for it.
         *
         * The slot belongs to the entry and not to the generation: a worker of a replaced
         * generation that is still winding down keeps the next execution of the same task id
         * waiting. A task id is therefore never executed twice at the same time - not by two
         * run-nows, not by a run-now next to the recurring loop, and not across a
         * replacement either.
         */
        var inFlight: CompletableDeferred<Unit>? = null

        /** Generation that took the slot, including while a replaced worker winds down. */
        var inFlightGeneration: Int = 0

        /**
         * The one pending follow-up of this task.
         *
         * There is exactly one such slot per task identity, and it is shared by the two
         * features that need it - a run-now asked for while an execution is running,
         * and an enqueue that asked for [ExistingPolicy.QUEUE_ONE_FOLLOW_UP]. A second request
         * that arrives while the slot is taken is coalesced into it: the pending work is a
         * slot, not a queue, and the backlog never grows beyond one.
         *
         * A cancel, a replace and a close drop it.
         */
        var pendingFollowUp: PendingFollowUp? = null

        /**
         * The identity of the immediate execution that holds the slot.
         *
         * The field is set when a run-now books the slot and it stays set while the worker
         * runs: a request that arrives in that time is coalesced into that execution, as the
         * SPI asks. It is empty while a *scheduled* execution holds the slot - such a
         * request reserves the one pending follow-up of the task instead.
         */
        var inFlightImmediateId: ExecutionId? = null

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
        val token: CompletableDeferred<Unit>,
        val executionId: ExecutionId
    )

    /**
     * The one follow-up that is waiting for the running execution of a task to be over.
     *
     * @property plan The work the follow-up executes. A run-now follow-up runs the plan the
     *   task was registered with; an enqueue follow-up runs the plan of the request that
     *   asked for it.
     * @property executionId The identity the follow-up will carry. It is handed out with the
     *   request that reserved it, so a caller can await the follow-up before it starts.
     * @property origin What created the follow-up.
     */
    private class PendingFollowUp(
        val plan: JvmTaskPlan,
        val executionId: ExecutionId,
        val origin: FollowUpOrigin
    )

    /** One execution this engine ran, and the outcome it will report. */
    private class ExecutionOutcomeSlot(
        val id: ExecutionId,
        val taskId: String,
        val outcome: CompletableDeferred<ExecutionOutcome>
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
        val staleJobs = mutableListOf<Job>()
        var droppedFollowUp: ExecutionId? = null
        val outcome = synchronized(lock) {
            if (closed || !scopeIsActive()) {
                // A backend that is closed - or whose scope died with the caller's scope -
                // accepts no new work: arming a task here would start a loop nobody will
                // ever cancel.
                log(Logger.Level.WARN, "Task ${plan.id} was not scheduled: the backend is not running")
                ScheduleOutcome(accepted = false, job = null)
            } else {
                val existing = entries[plan.id]
                // Only an *active* registration counts as an existing schedule. A terminal
                // entry is kept for observation, but it is not waiting for anything any
                // more - arming it again is a new registration, not a kept one.
                val active = existing?.takeIf { it.isActiveRegistration() }
                val pending = existing?.pendingFollowUp
                applyPolicyLocked(plan, existing, active, staleJobs).also {
                    if (existing?.pendingFollowUp !== pending) droppedFollowUp = pending?.executionId
                }
            }
        }
        // The jobs are cancelled outside the lock: a cancel that blocks inside the critical
        // section would hold up every other operation on the registry.
        staleJobs.forEach { it.cancel() }
        droppedFollowUp?.let { completeExecution(it, ExecutionOutcome.Cancelled) }
        // Started outside the lock: the job handle is registered inside it, so a cancel()
        // that arrives immediately still finds the loop to cancel.
        outcome.job?.start()
        return outcome.accepted
    }

    /** What a scheduling decision produced: whether the task was accepted, and the job to start. */
    private class ScheduleOutcome(val accepted: Boolean, val job: Job?)

    /**
     * Applies the policy of the plan to the registry. The lock is held.
     *
     * - KEEP keeps an existing armed task, including its schedule and its timer.
     * - REPLACE cancels the existing task and arms the new one from now.
     * - UPDATE replaces the payload of an existing task without resetting its timer.
     * - QUEUE_ONE_FOLLOW_UP keeps the work that is already there and retains a single
     *   successor for it.
     */
    private fun applyPolicyLocked(
        plan: JvmTaskPlan,
        existing: Entry?,
        active: Entry?,
        staleJobs: MutableList<Job>
    ): ScheduleOutcome = when (plan.policy) {
        ExistingPolicy.KEEP -> if (active != null) {
            log(Logger.Level.INFO, "Task ${plan.id} is already scheduled; keeping the existing loop")
            ScheduleOutcome(accepted = true, job = null)
        } else {
            armLocked(plan, existing, staleJobs)
        }

        ExistingPolicy.UPDATE -> if (active != null) {
            // The timer is not touched: only the payload changes.
            active.plan = merge(active.plan, plan)
            log(Logger.Level.INFO, "Task ${plan.id} updated without resetting its schedule")
            ScheduleOutcome(accepted = true, job = null)
        } else {
            armLocked(plan, existing, staleJobs)
        }

        ExistingPolicy.REPLACE -> {
            if (existing != null) staleJobs += cancelLocked(existing).jobs
            armLocked(plan, existing, staleJobs)
        }

        ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> followUpPolicyLocked(plan, existing, active, staleJobs)
    }

    /**
     * Applies the one-follow-up policy. The lock is held.
     *
     * The policy never replaces anything: it keeps the work that is already there and
     * retains a single successor for it.
     */
    private fun followUpPolicyLocked(
        plan: JvmTaskPlan,
        existing: Entry?,
        active: Entry?,
        staleJobs: MutableList<Job>
    ): ScheduleOutcome = when {
        active == null -> {
            // Nothing of that identity is active or pending: the request is enqueued normally.
            armLocked(plan, existing, staleJobs)
        }

        active.inFlight != null -> {
            // An execution of that identity is running. It cannot be interrupted, so the
            // request is retained as the one pending follow-up - and it starts only after the
            // running execution has physically exited.
            if (active.pendingFollowUp == null) {
                active.pendingFollowUp = PendingFollowUp(
                    plan = plan.asFollowUpPlan(),
                    executionId = newExecutionId(),
                    origin = FollowUpOrigin.ENQUEUE
                )
            } else {
                // A follow-up is already reserved: the request is coalesced into it. The
                // backlog never grows beyond one.
                log(
                    Logger.Level.INFO,
                    "Task ${plan.id} already has a pending follow-up; " +
                        "this request is coalesced into it"
                )
            }
            ScheduleOutcome(accepted = true, job = null)
        }

        else -> {
            // The work is armed but has not started: the duplicate is coalesced into the
            // pending execution. The payload of the first registration wins - the running
            // task's own input is never replaced by a duplicate request.
            log(
                Logger.Level.INFO,
                "Task ${plan.id} is pending; this request is coalesced into it"
            )
            ScheduleOutcome(accepted = true, job = null)
        }
    }

    /**
     * The driver seam: arms [plan] under its id.
     *
     * The in-process driver keeps the existing behaviour of [schedule] unchanged - the seam
     * exists so that the durable driver can offer the same operations, not so that this one
     * could change.
     */
    override fun register(plan: JvmTaskPlan): Boolean = schedule(plan)

    /**
     * Arms [plan] under its id. The lock is held.
     *
     * Returns the outcome of the registration: the job that runs the plan, and whether
     * the task was accepted at all. The registration is refused when the scope died between
     * the readiness check and the launch - the state and the plan of the entry are restored
     * in that case: a refused registration must not look like an armed task.
     */
    private fun armLocked(
        plan: JvmTaskPlan,
        existing: Entry?,
        staleJobs: MutableList<Job>
    ): ScheduleOutcome {
        val entry = existing ?: Entry(plan.id, plan).also { entries[plan.id] = it }
        val previousPlan = entry.plan
        val previousState = entry.state.value
        val previousGeneration = entry.generation
        // The loop of a terminal registration may still be winding down. It is stopped here,
        // so that the new registration is the only loop of this task id.
        existing?.loop?.takeIf { it.isActive }?.let(staleJobs::add)
        entry.plan = plan
        entry.cancelled = false
        // A replaced registration does not inherit the follow-up of the registration it
        // replaced: the follow-up belonged to the old generation.
        entry.pendingFollowUp = null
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
            return ScheduleOutcome(accepted = false, job = null)
        }
        entry.loop = job
        return ScheduleOutcome(accepted = true, job = job)
    }

    /**
     * Whether the scope this engine runs in is still alive.
     *
     * The scope belongs to the backend, but its lifetime follows the caller's scope when the
     * caller supplied one: a caller that cancels its scope cancels the backend's work with
     * it. A scope without a job is alive - the engine may run in one.
     */
    private fun scopeIsActive(): Boolean = scope.coroutineContext[Job]?.isActive != false

    /**
     * The plan a follow-up executes.
     *
     * A follow-up is **one** extra execution of an identity, never a second registration:
     * a recurring plan becomes a one-shot, and the delay of the request is dropped - the
     * follow-up runs as soon as the execution it waits for is over. The deadline stays: a
     * follow-up whose deadline passed does not start.
     */
    private fun JvmTaskPlan.asFollowUpPlan(): JvmTaskPlan = when (this) {
        is JvmSinglePlan -> copy(schedule = JvmSchedule.OneShot(0))
        // A chain is a one-shot already.
        is JvmChainPlan -> this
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
    override fun cancel(id: String): Boolean {
        val cancellation = synchronized(lock) { entries[id]?.let(::cancelLocked) } ?: return false
        finishCancellation(cancellation)
        return true
    }

    /** Cancels every registered task. Returns how many were cancelled. */
    override fun cancelAll(): Int = cancelMatching { true }

    /**
     * Cancels every task carrying [tag].
     *
     * The selection and the transition happen in one critical section: a replacement that
     * drops the tag cannot slip between them, so the task that is cancelled is the one that
     * carried the tag at the moment of the transition - and not the registration that
     * replaced it afterwards.
     */
    override fun cancelByTag(tag: String): Int = cancelMatching { tag in it.plan.tags }

    /**
     * Cancels every task running [workerKey].
     *
     * The selection and the transition happen in one critical section, exactly like
     * [cancelByTag].
     */
    override fun cancelByWorkerKey(workerKey: String): Int = cancelMatching { workerKey in it.plan.workerKeys }

    private fun cancelMatching(matches: (Entry) -> Boolean): Int {
        val cancellations = synchronized(lock) {
            entries.values.filter(matches).map(::cancelLocked)
        }
        cancellations.forEach(::finishCancellation)
        return cancellations.size
    }

    private class Cancellation(val jobs: List<Job>, val followUpId: ExecutionId?)

    private fun finishCancellation(cancellation: Cancellation) {
        cancellation.jobs.forEach { it.cancel() }
        cancellation.followUpId?.let { completeExecution(it, ExecutionOutcome.Cancelled) }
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
    private fun cancelLocked(entry: Entry): Cancellation {
        val loop = entry.loop
        val immediate = entry.immediate
        entry.loop = null
        entry.immediate = null
        // A pending follow-up belongs to the generation that asked for it: it does not
        // survive the cancellation.
        val followUpId = entry.pendingFollowUp?.executionId
        entry.pendingFollowUp = null
        // The generation moves so that a loop which is still winding down cannot write
        // the state of the task it no longer owns.
        entry.cancelled = true
        entry.generation++
        entry.state.value = TaskState.Cancelled
        return Cancellation(listOfNotNull(loop, immediate), followUpId)
    }

    // ── Immediate execution ───────────────────────────────────────────────────────

    /**
     * Runs [id] once, right now, without touching its schedule.
     *
     * A request shares any immediate execution of the task - one that is booked and has yet
     * to begin, and one that is already running: the running execution satisfies the request
     * and no second execution starts next to it.
     *
     * A *scheduled* execution of the task is the other case: the request reserves the one
     * pending follow-up of the task, which starts when the running worker exits.
     *
     * A run-now asked for while the task is only *waiting* for its next period starts an
     * execution at once; the recurring schedule is not touched.
     *
     * The deadline of the request applies here as well: a task whose deadline has passed is
     * not started by a run-now either.
     */
    fun runNow(id: String): JvmRunNow {
        var launch: ImmediateLaunch? = null
        val result = synchronized(lock) {
            if (closed || !scopeIsActive()) {
                // A closed engine - or one whose scope died with the caller's scope - starts
                // no new work: the job would outlive the close.
                log(Logger.Level.WARN, "Task $id was not run: the backend is not running")
                JvmRunNow(JvmImmediateResult.CLOSED)
            } else {
                val entry = entries[id]
                when {
                    entry == null -> JvmRunNow(JvmImmediateResult.UNKNOWN)

                    entry.cancelled -> {
                        // A cancelled task must stay cancelled: running it now would undo the
                        // cancellation the caller already observed.
                        log(Logger.Level.INFO, "Task $id was cancelled; it is not run again")
                        JvmRunNow(JvmImmediateResult.CANCELLED)
                    }

                    isExpired(entry.plan.deadlineEpochMillis) -> {
                        // The deadline of the request applies to a run-now as well: work that
                        // is already stale must not start.
                        JvmRunNow(JvmImmediateResult.DEADLINE_PASSED)
                    }

                    entry.inFlight != null -> runNowWhileBusy(entry)

                    else -> {
                        // The slot is taken here, under the lock, and not inside the
                        // coroutine: the job is started lazily, so a second run-now arriving
                        // before the coroutine body runs would otherwise not see the first one
                        // and would start a second execution.
                        val followUp = PendingFollowUp(
                            plan = entry.plan,
                            executionId = newExecutionId(),
                            origin = FollowUpOrigin.RUN_NOW
                        )
                        launch = reserveImmediateLocked(entry, entry.generation, followUp)
                        if (launch == null) JvmRunNow(JvmImmediateResult.CLOSED)
                        else JvmRunNow(JvmImmediateResult.STARTED, followUp.executionId)
                    }
                }
            }
        }
        launch?.let { startImmediate(it) }
        return result
    }

    /** Resolves a request against the occupied execution slot while the engine lock is held. */
    private fun runNowWhileBusy(entry: Entry): JvmRunNow {
        if (entry.inFlightGeneration != entry.generation) {
            return JvmRunNow(JvmImmediateResult.PREVIOUS_GENERATION_RUNNING)
        }
        // The slot is held by an immediate execution - booked or already running. The
        // request is coalesced into it: no second execution starts and the running one
        // satisfies the request. That is the rule of the SPI for an immediate execution,
        // and it is the reason no follow-up is reserved here.
        entry.inFlightImmediateId?.let { return JvmRunNow(JvmImmediateResult.ALREADY_RUNNING, it) }
        entry.pendingFollowUp?.let {
            beginExecution(entry.id, it.executionId)
            return JvmRunNow(JvmImmediateResult.QUEUED, it.executionId)
        }
        // A scheduled execution is running: the request reserves the one pending follow-up
        // of the task, which starts only after the running execution has physically exited.
        val followUp = PendingFollowUp(
            plan = entry.plan,
            executionId = beginExecution(entry.id),
            origin = FollowUpOrigin.RUN_NOW
        )
        entry.pendingFollowUp = followUp
        return JvmRunNow(JvmImmediateResult.QUEUED, followUp.executionId)
    }

    /**
     * Whether the pending run of [entry] may start now.
     *
     * A pending run belongs to the generation that asked for it: a cancellation, a
     * replacement and a close drop it, and a backend whose scope died starts nothing.
     */
    private fun canStartPendingFollowUp(entry: Entry): Boolean {
        if (entry.pendingFollowUp == null) return false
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
    private fun reserveImmediateLocked(
        entry: Entry,
        generation: Int,
        followUp: PendingFollowUp
    ): ImmediateLaunch? {
        val token = CompletableDeferred<Unit>()
        entry.inFlight = token
        entry.inFlightGeneration = generation
        // The slot belongs to an immediate execution from the moment it is booked: a request
        // that arrives before the worker starts and a request that arrives while it runs are
        // both satisfied by this execution.
        entry.inFlightImmediateId = followUp.executionId
        val name = CoroutineName("kmpworker-jvm-now-${entry.id}")
        val job = scope.launch(start = CoroutineStart.LAZY, context = name) {
            executeWithRetries(
                entry = entry,
                generation = generation,
                plan = followUp.plan,
                // A follow-up that was asked for by an enqueue carries a payload of its own.
                // It is an extra execution of the identity, not a new registration: it must
                // not move the state of the task it runs behind.
                publishState = followUp.origin == FollowUpOrigin.RUN_NOW,
                // The identity was handed out with the request that reserved this run:
                // the execution has to carry exactly that identity, or the caller that
                // awaits it would wait for an outcome that never arrives.
                reservedExecutionId = followUp.executionId,
                // The slot of the task belongs to this run: it is given back when the
                // execution reports its outcome.
                slotToken = token
            )
        }
        // The execution is observable from the moment it is reserved: the slot exists even
        // before the worker starts, so that a caller that awaits it right away waits.
        if (job.isCancelled) {
            entry.inFlight = null
            entry.inFlightImmediateId = null
            return null
        }
        beginExecution(entry.id, followUp.executionId)
        entry.immediate = job
        return ImmediateLaunch(entry, job, token, followUp.executionId)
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
            // A job that never ran its body - because it was cancelled before it started -
            // would leave the outcome of the execution unanswered. A waiter must never hang.
            completeExecution(launch.executionId, ExecutionOutcome.Cancelled)
        }
        launch.job.start()
    }

    // ── Executions ─────────────────────────────────────────────────────────────────

    /** A fresh, opaque identity for one logical execution. */
    private fun newExecutionId(): ExecutionId = ExecutionId(UUID.randomUUID().toString())

    /**
     * Registers a running execution, so that a caller can await its outcome.
     *
     * The slot is created before the worker starts: a caller that awaits the execution
     * while it is still running waits for the outcome instead of being told that the
     * execution is unknown.
     */
    private fun beginExecution(taskId: String, id: ExecutionId = newExecutionId()): ExecutionId {
        synchronized(lock) {
            // The slot of a reserved execution is created when the reservation is made, not
            // when the worker starts: a caller that awaits the execution right away has to
            // wait for its outcome instead of being told that it is unknown.
            executions.getOrPut(id) { ExecutionOutcomeSlot(id, taskId, CompletableDeferred()) }
        }
        return id
    }

    /**
     * Publishes the outcome of an execution and prunes the retention window.
     *
     * Completing the slot wakes every waiter. A waiter that was cancelled while it waited
     * does not affect the execution and does not affect the other waiters: the slot belongs
     * to the execution, not to a waiter.
     */
    private fun completeExecution(id: ExecutionId, outcome: ExecutionOutcome) {
        val slot = synchronized(lock) { executions[id] }
        slot?.outcome?.complete(outcome)
        synchronized(lock) {
            while (executions.size > EXECUTION_RETENTION) {
                val oldest = executions.values.firstOrNull { it.outcome.isCompleted } ?: break
                executions.remove(oldest.id)
            }
        }
    }

    /**
     * Awaits the outcome of one execution.
     *
     * An unknown identity - never issued, or already pruned - answers with
     * [ExecutionOutcome.Unknown] right away. The caller never waits for an outcome that
     * cannot arrive.
     */
    suspend fun awaitOutcome(id: ExecutionId): ExecutionOutcome {
        val slot = synchronized(lock) { executions[id] } ?: return ExecutionOutcome.Unknown
        return slot.outcome.await()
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

    /**
     * The work that is due right now.
     *
     * The in-process driver triggers itself: every task owns a coroutine that waits for its own
     * due time, so there is no queue to poll and nothing to report here. A durable driver polls
     * a persistent store and answers this question with the rows whose due time has passed.
     */
    override fun dueWork(nowEpochMillis: Long): List<JvmWorkDescription> = emptyList()

    /** The state of this driver, for a diagnostic report. */
    override fun diagnostics(): JvmDriverDiagnostics = synchronized(lock) {
        JvmDriverDiagnostics(
            driverName = DRIVER_NAME,
            registeredWorkCount = entries.size
        )
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────────

    /**
     * Cancels every loop this engine owns and waits for them to finish.
     *
     * Only backend-owned work is cancelled: the scope this engine runs in belongs to the
     * backend, and a scope handed in by the caller is never cancelled here.
     */
    override suspend fun close() {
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
                entry.pendingFollowUp = null
                entry.state.value = TaskState.Cancelled
                listOfNotNull(entry.loop, entry.immediate)
            }
        }
        jobs.forEach { it.cancel() }
        // close() waits for the backend-owned coroutines to finish: the caller gets a closed
        // backend, not a backend with work still in flight.
        jobs.forEach { it.join() }
        synchronized(lock) {
            // Every execution that is still running is over: the waiters are told so, so
            // that nobody waits for an outcome of a closed engine.
            executions.values
                .filterNot { it.outcome.isCompleted }
                .forEach { it.outcome.complete(ExecutionOutcome.Cancelled) }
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
        // The slot is given back inside the execution: the outcome of the execution is
        // reported only after the task is free again, so that a caller that reads the
        // outcome knows that the next request starts a new execution.
        return executeWithRetries(entry, generation, slotToken = token)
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
                    entry.inFlightGeneration = generation
                    // The slot belongs to the recurring execution now: a run-now that
                    // arrives while it runs reserves the one pending follow-up of the task.
                    entry.inFlightImmediateId = null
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
        var droppedFollowUp: ExecutionId? = null
        synchronized(lock) {
            if (entry.inFlight === token) {
                entry.inFlight = null
                entry.inFlightImmediateId = null
                // The follow-up that arrived while the execution was in flight starts now:
                // the execution that held the slot is physically over, so the follow-up does
                // not overlap with it. There is at most one of them.
                val followUp = entry.pendingFollowUp
                if (followUp != null) {
                    val canStart = canStartPendingFollowUp(entry)
                    entry.pendingFollowUp = null
                    if (canStart) launch = reserveImmediateLocked(entry, entry.generation, followUp)
                    if (launch == null) droppedFollowUp = followUp.executionId
                }
            }
        }
        token.complete(Unit)
        droppedFollowUp?.let { completeExecution(it, ExecutionOutcome.Cancelled) }
        launch?.let { startImmediate(it) }
    }

    /**
     * The retry loop of one execution: it repeats the worker while the outcome asks for it.
     *
     * Returns false when the task must not run again - its deadline has passed, or it is a
     * one-shot that is over.
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // The retry loop is the whole method.
    private suspend fun executeWithRetries(
        entry: Entry,
        generation: Int,
        plan: JvmTaskPlan = entry.plan,
        publishState: Boolean = true,
        reservedExecutionId: ExecutionId? = null,
        slotToken: CompletableDeferred<Unit>? = null
    ): Boolean {
        // The execution gets its identity before the worker starts: a caller that awaits it
        // while it is still running waits for the outcome instead of being told that the
        // execution is unknown.
        val executionId = beginExecution(entry.id, reservedExecutionId ?: newExecutionId())
        // The outcome of the execution. It stays [ExecutionOutcome.Cancelled] until a branch
        // below proves better - a cancelled or replaced execution never reports a success.
        var finalOutcome: ExecutionOutcome = ExecutionOutcome.Cancelled
        try {
            // The plan is frozen for the whole logical execution: an update that arrives while
            // this execution retries must not turn the retry into a different task. The next
            // execution of a recurring task reads the updated plan.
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
                    setState(entry, generation, TaskState.Cancelled, publishState)
                    finalOutcome = ExecutionOutcome.Skipped("Deadline exceeded")
                    return false
                }
                // A calendar recurrence is recurring too: it stays armed after every run, exactly
                // like a periodic task does.
                val recurring = plan.schedule is JvmSchedule.Periodic || plan.schedule is JvmSchedule.Recurrence
                setState(entry, generation, TaskState.Running, publishState)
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
                    setState(entry, generation, TaskState.Cancelled, publishState)
                    finalOutcome = ExecutionOutcome.Skipped(outcome.errorMessage)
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
                            if (recurring) TaskState.Enqueued else TaskState.Succeeded(result.message),
                            publishState
                        )
                        finalOutcome = ExecutionOutcome.Succeeded(result.message, result.data)
                        return recurring
                    }

                    is WorkerResult.Failure -> {
                        record(
                            entry, generation, plan, ExecutionStatus.FAILURE, retries, startedAt, endedAt,
                            result.message, failedStep = outcome.failedStep, completedSteps = outcome.completedSteps
                        )
                        val constraints = (plan as? JvmSinglePlan)?.constraints
                        if (result.shouldRetry && constraints != null && canRetry(constraints, attempt, null)) {
                            setState(entry, generation, TaskState.Enqueued, publishState)
                            delay(backoffDelay(constraints, attempt))
                            attempt++
                        } else {
                            setState(
                                entry, generation,
                                if (recurring) TaskState.Enqueued else TaskState.Failed(result.message),
                                publishState
                            )
                            finalOutcome = ExecutionOutcome.Failed(result.message)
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
                            setState(entry, generation, TaskState.Enqueued, publishState)
                            delay(result.delayMs ?: backoffDelay(constraints, attempt))
                            attempt++
                        } else {
                            setState(
                                entry, generation,
                                if (recurring) TaskState.Enqueued else TaskState.Failed(result.reason),
                                publishState
                            )
                            finalOutcome = ExecutionOutcome.Failed(result.reason)
                            return recurring
                        }
                    }
                }
            }
        } finally {
            // The task is free again before the outcome is published: a caller that awaits
            // the outcome and then asks for another run gets a new execution, not a
            // coalesced one.
            slotToken?.let { releaseSlot(entry, it) }
            // The outcome is published even when the execution was cancelled: a waiter must
            // never hang, not even on an execution that ended in a cancellation.
            completeExecution(executionId, finalOutcome)
        }
    }

    /**
     * Writes the state of a task, unless the task was replaced or cancelled meanwhile.
     *
     * The check and the write happen under the same lock: a worker that ignores the
     * cancellation keeps running for a while, and its loop would otherwise report
     * "succeeded" for a task that was cancelled or replaced in the meantime.
     */
    private fun setState(entry: Entry, generation: Int, state: TaskState, publish: Boolean = true) {
        // A follow-up that carries a payload of its own is an extra execution of the
        // identity, not a new registration: it must not move the state of the task it runs
        // behind - a periodic task would otherwise look finished after its follow-up.
        if (!publish) return
        synchronized(lock) {
            if (entry.generation == generation) entry.state.value = state
        }
    }

    /**
     * Runs the work behind the plan through the shared execution policy.
     *
     * The executor owns the retry decision, the chain orchestration and the deadline handling;
     * the engine owns the loop around it. A throw inside the worker is converted into a failure
     * result there, so it never reaches this loop.
     */
    private suspend fun runGuarded(plan: JvmTaskPlan, attempt: Int): JvmExecutionOutcome =
        executor.execute(plan, attempt)

    /**
     * Whether the deadline has passed.
     *
     * A deadline is a Unix epoch millisecond: a worker that has not started by then must not
     * start at all. `now == deadline` is already too late - the work would be stale.
     */
    private fun isExpired(deadlineEpochMillis: Long?): Boolean =
        executor.isExpired(deadlineEpochMillis)

    /** Whether another attempt is allowed, honouring the result cap and the request ceiling. */
    private fun canRetry(constraints: Constraints, attempt: Int, attemptCap: Int?): Boolean =
        executor.canRetry(constraints, attempt, attemptCap)

    /** The retry delay for [attempt], following the request's backoff policy. */
    private fun backoffDelay(constraints: Constraints, attempt: Int): Long =
        executor.backoffDelay(constraints, attempt)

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

        /**
         * How many execution outcomes this engine keeps.
         *
         * The window is a promise with an expiry: an outcome that has been dropped is
         * reported as [ExecutionOutcome.Unknown], never as a wrong result.
         */
        const val EXECUTION_RETENTION: Int = 500
        const val MAX_BACKOFF_DELAY_MS: Long = 6 * 60 * 60 * 1000L
        const val MAX_BACKOFF_SHIFT: Int = 16
        const val PLATFORM: String = "jvm"
        internal const val TAG = "KmpWorkManagerJvm"

        /** The name of this driver, used in a diagnostic report. */
        const val DRIVER_NAME: String = "in-process"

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

/**
 * What created a pending follow-up.
 *
 * The two origins share the one follow-up slot of a task, but they are not the same thing:
 * a run-now follow-up runs the task as it is registered, while an enqueue follow-up runs the
 * payload of the request that asked for it - and it does not move the state of the task it
 * runs behind.
 */
internal enum class FollowUpOrigin { RUN_NOW, ENQUEUE }

/**
 * The result of an immediate run request.
 *
 * @property disposition What became of the request.
 * @property executionId The identity of the execution that satisfies the request, when the
 *   engine knows it. It is the identity of the booked execution for a coalesced request and
 *   the identity the follow-up will carry for a queued one.
 */
internal data class JvmRunNow(
    val disposition: JvmImmediateResult,
    val executionId: ExecutionId? = null
)

/** The outcome of an immediate run request. */
internal enum class JvmImmediateResult {
    /** A run was started. */
    STARTED,

    /** An execution is running; this request shares its one queued successor. */
    QUEUED,

    /** An immediate run is booked and has yet to begin; that run satisfies the request. */
    ALREADY_RUNNING,

    /** No task is registered under that id. */
    UNKNOWN,

    /** The task was cancelled; a cancelled task is not run again. */
    CANCELLED,

    /** Work from a replaced generation still holds the execution slot. */
    PREVIOUS_GENERATION_RUNNING,

    /** The deadline of the task has passed; the work is stale and does not start. */
    DEADLINE_PASSED,

    /** The engine is closed; it starts no new work. */
    CLOSED
}
