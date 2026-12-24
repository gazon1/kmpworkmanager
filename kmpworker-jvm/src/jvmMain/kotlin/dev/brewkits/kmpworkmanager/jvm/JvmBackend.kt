package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendRecurrenceRequest
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.backend.validateChainPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.concurrent.Volatile

/**
 * The capability table of the JVM backend.
 *
 * Every declaration says what the guarantee is *about*. The backend runs in the consumer's own
 * JVM process, so everything it does stops when that process stops: the guarantees below are
 * about the work while the process lives, never about surviving it.
 *
 * The capabilities that are **absent** are the honest part of this table:
 *
 * - `PERSISTENT_SCHEDULE`, `PROCESS_DEATH_RECOVERY` and `BOOT_RECOVERY` are not declared. A
 *   schedule armed here is armed in memory only. Nothing is written to disk, so a task that was
 *   scheduled while the process was alive does not run after it is gone, and a task whose window
 *   passed while the process was closed is not replayed. A consumer that needs that has to
 *   re-arm on start, or use a durable backend.
 * - `CONTENT_URI`, `DEVICE_IDLE`, `ALLOW_WHILE_IDLE`, `BATTERY_CONSTRAINTS`,
 *   `STORAGE_CONSTRAINTS`, `NETWORK_CONSTRAINTS`, `UNMETERED_NETWORK_CONSTRAINT` and
 *   `CHARGING_CONSTRAINT` are not declared either. There is no operating system in the middle
 *   that could honour them, so a request carrying one is rejected with an explicit
 *   [BackendResult.Unsupported] instead of being silently ignored.
 */
val jvmBackendCapabilities: BackendCapabilities = BackendCapabilities(
    setOf(
        CapabilitySupport(
            BackendCapability.ONE_TIME,
            Guarantee.BEST_EFFORT,
            "Runs in the consumer's JVM process; a task armed after the process ends never runs"
        ),
        CapabilitySupport(
            BackendCapability.PERIODIC,
            Guarantee.BEST_EFFORT,
            "Fixed interval between runs, measured from the end of the previous run"
        ),
        CapabilitySupport(
            BackendCapability.EXACT_TIME,
            Guarantee.BEST_EFFORT,
            "Runs at the requested instant while the process lives; no operating system wakes it"
        ),
        CapabilitySupport(
            BackendCapability.WINDOWED,
            Guarantee.BEST_EFFORT,
            "Runs at the start of the window; the window end acts as the deadline"
        ),
        CapabilitySupport(
            BackendCapability.PERIODIC_FLEX,
            Guarantee.BEST_EFFORT,
            "The run is placed in the second half of the flex window of each period"
        ),
        CapabilitySupport(
            BackendCapability.IMMEDIATE_EXECUTION,
            Guarantee.BEST_EFFORT,
            "One-time tasks start without waiting for a scheduler tick"
        ),
        CapabilitySupport(
            BackendCapability.EXECUTION_OUTCOME_OBSERVATION,
            Guarantee.BEST_EFFORT,
            "In-memory outcomes of the executions this backend ran; they are gone when the " +
                "process exits"
        ),
        CapabilitySupport(
            BackendCapability.FOLLOW_UP_SCHEDULING,
            Guarantee.GUARANTEED,
            "Exactly one follow-up execution per task identity, started only after the " +
                "running execution has physically exited"
        ),
        CapabilitySupport(
            BackendCapability.TASK_TAGS,
            Guarantee.GUARANTEED,
            "Tags are held in memory for the lifetime of the process"
        ),
        CapabilitySupport(
            BackendCapability.TASK_DEADLINE,
            Guarantee.BEST_EFFORT,
            "A task whose deadline passed is skipped instead of executed"
        ),
        CapabilitySupport(
            BackendCapability.TASK_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels the loop and requests cooperative cancellation of a running worker"
        ),
        CapabilitySupport(
            BackendCapability.ALL_TASK_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels every task this backend registered"
        ),
        CapabilitySupport(
            BackendCapability.TAG_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels the tasks carrying the tag, in memory"
        ),
        CapabilitySupport(
            BackendCapability.WORKER_TYPE_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels the tasks running the worker key, in memory"
        ),
        CapabilitySupport(
            BackendCapability.TASK_STATE_OBSERVATION,
            Guarantee.GUARANTEED,
            "In-memory state, valid for the lifetime of the process"
        ),
        CapabilitySupport(
            BackendCapability.TASK_QUERY,
            Guarantee.GUARANTEED,
            "In-memory registry, valid for the lifetime of the process"
        ),
        CapabilitySupport(
            BackendCapability.EXECUTION_HISTORY,
            Guarantee.BEST_EFFORT,
            "In-memory history; it is gone when the process exits"
        ),
        CapabilitySupport(
            BackendCapability.CALENDAR_RECURRENCE,
            Guarantee.BEST_EFFORT,
            "Runs at a wall-clock boundary; the boundary is derived again after every run, so a " +
                "boundary that was missed while the process slept is not replayed"
        ),
        CapabilitySupport(
            BackendCapability.TASK_CHAINS,
            Guarantee.BEST_EFFORT,
            "Steps run in order, the workers of one step run in parallel; a worker that asks " +
                "for a retry is retried on its own, the chain itself is not run again"
        )
    )
)

/**
 * The in-process JVM backend for the KMP WorkManager SPI.
 *
 * ## What it is
 *
 * A scheduler that runs the library's own workers inside the consumer's JVM process, using
 * coroutine-owned loops and an injected [Clock]. It implements the published SPI
 * v1 ([PlatformBackend]) and depends on `kmpworker-core` only - no Android facade, no native
 * engine, no DI framework.
 *
 * ## What it guarantees - and what it does not
 *
 * Work runs in the consumer's own process. **A scheduled task does not survive the process
 * exiting**, and a task whose window passed while the process was closed is not replayed on the
 * next start. Nothing is persisted: there is no schedule file, no recovery, no boot handling.
 * A consumer that needs durability has to re-arm on start, or use a backend that persists.
 * This is stated up front rather than discovered after a missed night of work.
 *
 * ## Lifecycle
 *
 * The backend owns the scope its loops run in. [close] cancels that scope and waits for the
 * loops to finish; it never cancels a scope handed in by the caller. A [scope] passed to the
 * constructor contributes its dispatcher and its lifetime - the backend observes it, it does not
 * own it.
 *
 * ```kotlin
 * val runtime = BackendRuntime.create(
 *     backend = JvmBackend(),
 *     workerFactory = myFactory,
 * )
 * try {
 *     runtime.operations.enqueue(BackendTaskRequest("sync", TaskTrigger.OneTime(), "SyncWorker"))
 * } finally {
 *     runtime.close()
 * }
 * ```
 */
@Suppress("TooManyFunctions") // The SPI exposes one operation per scheduling concern.
class JvmBackend(
    private val clock: Clock = Clock.systemUTC(),
    scope: CoroutineScope? = null,
    defaultMaxRetries: Int = DEFAULT_MAX_RETRIES
) : PlatformBackend {

    override val descriptor: BackendDescriptor = BackendDescriptor(
        id = BackendId("jvm"),
        displayName = "KMP WorkManager JVM backend",
        spiMajor = BACKEND_SPI_MAJOR
    )

    override val capabilities: BackendCapabilities = jvmBackendCapabilities

    /** The backend-owned job. A child of the caller's job when one was supplied. */
    private val backendJob: Job = SupervisorJob(scope?.coroutineContext?.get(Job))

    /**
     * The scope the loops run in. The caller's dispatcher is reused, its job is not: the
     * backend owns its own job so that closing the backend cannot cancel the caller's scope.
     */
    private val backendScope: CoroutineScope = CoroutineScope(
        (scope?.coroutineContext?.minusKey(Job) ?: EmptyCoroutineContext) +
            backendJob + CoroutineName("kmpworker-jvm")
    )

    @Volatile
    private var executionHost: BackendExecutionHost? = null

    @Volatile
    private var backendLogger: BackendLogger = BackendLogger { _, _, _, _ -> }

    @Volatile
    private var closed = false

    private val engine: JvmTaskEngine = JvmTaskEngine(
        scope = backendScope,
        clock = clock,
        logger = BackendLogger { level, tag, message, cause -> backendLogger.log(level, tag, message, cause) },
        runner = JvmTaskRunner { taskId, workerKey, inputJson, attempt ->
            val host = executionHost
            if (host == null) {
                WorkerResult.Failure("The JVM backend is not running")
            } else {
                host.execute(BackendExecutionRequest(taskId, workerKey, inputJson, attempt))
            }
        },
        defaultMaxRetries = defaultMaxRetries
    )

    override fun start(context: BackendContext) {
        executionHost = context.executionHost
        backendLogger = context.logger
    }

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        if (request.id.isBlank() || request.workerKey.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task id and worker key must not be blank")
        }
        unsupportedConstraint(request.constraints)?.let { return it }
        invalidFlex(request)?.let { return it }
        periodicDeadline(request)?.let { return it }
        val plan = planFor(request) ?: return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        if (!engine.schedule(plan)) {
            // The engine was closed between the readiness check and the registration: a
            // receipt for work that will never run would be a lie.
            return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, "The backend was closed")
        }
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    @OptIn(InternalKmpWorkManagerApi::class)
    override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        validateChainPolicy(request.policy)?.let { return it }
        if (request.id.isBlank() || request.steps.isEmpty() || request.steps.any { it.isEmpty() }) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Chain must have an id and non-empty steps")
        }
        // Every worker of the chain is checked: a chain that carries a constraint the backend
        // cannot honour is refused as a whole, before a single worker is armed.
        request.steps.flatten().forEach { task ->
            unsupportedConstraint(task.constraints ?: Constraints())?.let { return it }
            invalidMergeInput(task)?.let { return it }
        }
        val plan = JvmChainPlan(
            id = request.id,
            steps = request.steps.map { step -> step.map { task -> task.toStep() } },
            tags = request.steps.flatten().flatMap { it.tags }.toSet(),
            deadlineEpochMillis = null,
            policy = request.policy
        )
        if (!engine.schedule(plan)) {
            // The engine was closed between the readiness check and the registration.
            return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, "The backend was closed")
        }
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    /**
     * One chain step, with the constraints and the deadline of *its* worker.
     *
     * A chain has no settings of its own: the request that carries the constraint is the one
     * that has to honour it, and the first step of the chain is not a stand-in for the others.
     */
    private fun TaskRequest.toStep(): JvmChainStep = JvmChainStep(
        workerKey = workerClassName,
        inputJson = inputJson,
        constraints = constraints ?: Constraints(),
        deadlineMs = deadlineMs,
        mergeOutputFromPreviousStep = mergeOutputFromPreviousStep
    )

    /**
     * The input of a step that merges the output of the previous step has to be a JSON object.
     *
     * A malformed input - or one that is not an object at all - would be turned into an empty
     * object by the merge, and the caller's data would be lost without a word. Such a request
     * is refused here, at the boundary, before a single worker of the chain is armed.
     */
    private fun invalidMergeInput(task: TaskRequest): BackendResult.Rejected? {
        if (!task.mergeOutputFromPreviousStep) return null
        val input = task.inputJson ?: return null
        val element = runCatching { Json.parseToJsonElement(input) }.getOrNull()
        if (element is JsonObject) return null
        return BackendResult.Rejected(
            RejectionReason.INVALID_REQUEST,
            "The input of a step that merges the previous output has to be a JSON object"
        )
    }

    /**
     * Arms a task that repeats at a wall-clock time - "every day at 03:00", "every Monday at
     * 09:00".
     *
     * The calendar arithmetic is Core's: the rule names a local time and a zone, and Core
     * calculates the next boundary. This backend keeps the timer - it waits for the boundary,
     * runs the worker, and asks for the next boundary afterwards. Nothing here re-implements
     * the calendar math.
     *
     * The recurrence is realised as a one-shot plus its successor, so a run that takes longer
     * than the period shifts the next boundary instead of producing a catch-up burst, and a
     * machine that was asleep through a boundary runs the task once at the next one - the missed
     * occurrences are not replayed.
     *
     * The zone travels with the request and is used for every boundary of this task. A consumer
     * that wants the schedule to follow another zone re-arms the task with that zone; the
     * machine's default zone is never used behind the caller's back.
     *
     * A task id owns one recurring loop: arming the same id again replaces the loop (or keeps
     * it, under the request's policy), it never adds a second one.
     */
    fun enqueueRecurrence(request: BackendRecurrenceRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        if (request.id.isBlank() || request.workerKey.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task id and worker key must not be blank")
        }
        unsupportedConstraint(request.constraints)?.let { return it }
        val plan = JvmSinglePlan(
            id = request.id,
            workerKey = request.workerKey,
            inputJson = request.inputJson,
            schedule = JvmSchedule.Recurrence(request.rule, request.zone),
            constraints = request.constraints,
            tags = request.tags,
            deadlineEpochMillis = request.deadlineEpochMillis,
            policy = request.policy
        )
        if (!engine.schedule(plan)) {
            // The engine was closed between the readiness check and the registration: a
            // receipt for work that will never run would be a lie.
            return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, "The backend was closed")
        }
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    override fun cancel(id: String): BackendResult<Unit> {
        notReady()?.let { return it }
        engine.cancel(id)
        return BackendResult.Success(Unit)
    }

    override fun cancelAll(): BackendResult<Unit> {
        notReady()?.let { return it }
        engine.cancelAll()
        return BackendResult.Success(Unit)
    }

    override fun cancelByTag(tag: String): BackendResult<Unit> {
        notReady()?.let { return it }
        engine.cancelByTag(tag)
        return BackendResult.Success(Unit)
    }

    override fun cancelByWorkerKey(workerKey: String): BackendResult<Unit> {
        notReady()?.let { return it }
        engine.cancelByWorkerKey(workerKey)
        return BackendResult.Success(Unit)
    }

    /**
     * Runs a registered task right now, without touching its schedule.
     *
     * This is the counterpart of a recurring schedule: "something changed locally, deliver it
     * now". A recurring task can be armed *and* run immediately.
     *
     * A task id is never executed twice at the same time. What a run-now does with an
     * execution that is already in flight depends on that execution:
     *
     * - An **immediate** run in flight - an earlier run-now - satisfies the request: no
     *   second execution starts, and the request is coalesced into the running one.
     * - A **recurring** execution in flight cannot satisfy it: the worker may already have
     *   read its data. The run is **queued** and starts as soon as that execution is over.
     *   Several run-nows during one recurring execution are coalesced into that single
     *   queued run, and it never runs next to the execution it was queued behind.
     *
     * A queued run is dropped by a cancel, a replace and a close.
     *
     * A run-now asked for while the task is only waiting for its next period starts an
     * execution at once; the recurring schedule is not touched.
     *
     * The deadline of the request applies here as well: a task whose deadline has passed is
     * not started by a run-now either - the run is refused with
     * [RejectionReason.DEADLINE_ALREADY_PASSED].
     */
    override suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> =
        runNowInternal(request.id)

    private fun runNowInternal(taskId: String): BackendResult<RunNowReceipt> {
        notReady()?.let { return it }
        if (taskId.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "The task id must not be blank")
        }
        val run = engine.runNow(taskId)
        return when (run.disposition) {
            JvmImmediateResult.STARTED -> BackendResult.Success(
                RunNowReceipt(taskId, RunNowDisposition.STARTED, run.executionId)
            )
            // The run is queued behind the scheduled execution that is in flight: it starts
            // as soon as that execution is over.
            JvmImmediateResult.QUEUED -> BackendResult.Success(
                RunNowReceipt(taskId, RunNowDisposition.QUEUED, run.executionId)
            )
            // The request was coalesced into an execution that already exists: the running
            // immediate run, or the one pending follow-up, satisfies it.
            JvmImmediateResult.ALREADY_RUNNING -> BackendResult.Success(
                RunNowReceipt(taskId, RunNowDisposition.COALESCED, run.executionId)
            )
            JvmImmediateResult.UNKNOWN ->
                BackendResult.Rejected(RejectionReason.UNKNOWN_TASK, "No task registered with id '${taskId}'")
            // A cancelled task stays cancelled: running it now would undo the cancellation
            // the caller already observed.
            JvmImmediateResult.CANCELLED ->
                BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task '${taskId}' was cancelled")
            // The deadline of the request applies to a run-now as well: work that is already
            // stale must not start.
            JvmImmediateResult.DEADLINE_PASSED ->
                BackendResult.Rejected(
                    RejectionReason.DEADLINE_ALREADY_PASSED,
                    "The deadline of task '${taskId}' has passed"
                )
            // A closed backend starts no new work: the run would outlive the close.
            JvmImmediateResult.CLOSED ->
                BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, "The backend was closed")
        }
    }

    /**
     * Runs a registered task right now, without touching its schedule.
     *
     * A convenience over [runNow] for the callers that only have the task id. The receipt
     * says what became of the request and names the execution that satisfies it.
     */
    fun runNow(taskId: String): BackendResult<RunNowReceipt> = runNowInternal(taskId)

    /**
     * Awaits the outcome of one execution this backend ran.
     *
     * The outcomes live in the process: they are gone when it exits. An execution that was
     * never issued - or whose outcome has already been pruned - answers with
     * [ExecutionOutcome.Unknown] instead of waiting forever.
     */
    override suspend fun awaitExecution(executionId: ExecutionId): BackendResult<ExecutionOutcome> {
        notReady()?.let { return it }
        return BackendResult.Success(engine.awaitOutcome(executionId))
    }

    override fun observeTaskState(id: String): BackendResult<Flow<TaskState>> {
        notReady()?.let { return it }
        return BackendResult.Success(engine.observeState(id))
    }

    override suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>> {
        notReady()?.let { return it }
        return BackendResult.Success(engine.query(query.tags, query.workerKeys, query.states.toSet()))
    }

    override suspend fun getExecutionHistory(limit: Int): BackendResult<List<ExecutionRecord>> {
        notReady()?.let { return it }
        return BackendResult.Success(engine.history(limit))
    }

    override suspend fun clearExecutionHistory(): BackendResult<Unit> {
        notReady()?.let { return it }
        engine.clearHistory()
        return BackendResult.Success(Unit)
    }

    /**
     * Cancels every loop this backend owns and waits for them to finish.
     *
     * The scope handed in by the caller is left alone: only the backend-owned job is cancelled,
     * and cancelling a child job never cancels its parent.
     */
    override suspend fun close() {
        closed = true
        executionHost = null
        backendJob.cancel()
        engine.close()
    }

    // ── Internals ─────────────────────────────────────────────────────────────────

    /**
     * Whether the backend can take work at all.
     *
     * The backend-owned job is a child of the caller's job when the caller supplied a scope,
     * so it dies with the caller's scope. A backend whose scope is gone cannot run anything:
     * it says so instead of handing out a receipt for work that will never happen.
     */
    private fun notReady(): BackendResult.Rejected? =
        if (closed || executionHost == null || !backendJob.isActive) {
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        } else {
            null
        }

    /**
     * The system constraints this backend cannot honour, with the capability that is missing.
     *
     * The same check serves a single task and every worker of a chain: a constraint that
     * cannot be honoured is refused where it was asked for, not silently dropped.
     */
    private fun unsupportedConstraint(constraints: Constraints): BackendResult.Unsupported? = when {
        constraints.requiresNetwork -> unsupported(BackendCapability.NETWORK_CONSTRAINTS)
        constraints.requiresUnmeteredNetwork -> unsupported(BackendCapability.UNMETERED_NETWORK_CONSTRAINT)
        constraints.requiresCharging -> unsupported(BackendCapability.CHARGING_CONSTRAINT)
        constraints.allowWhileIdle -> unsupported(BackendCapability.ALLOW_WHILE_IDLE)
        SystemConstraint.DEVICE_IDLE in constraints.systemConstraints -> unsupported(BackendCapability.DEVICE_IDLE)
        SystemConstraint.ALLOW_LOW_BATTERY in constraints.systemConstraints ||
            SystemConstraint.REQUIRE_BATTERY_NOT_LOW in constraints.systemConstraints ->
            unsupported(BackendCapability.BATTERY_CONSTRAINTS)

        SystemConstraint.ALLOW_LOW_STORAGE in constraints.systemConstraints ->
            unsupported(BackendCapability.STORAGE_CONSTRAINTS)

        else -> null
    }

    private fun unsupported(capability: BackendCapability): BackendResult.Unsupported =
        BackendResult.Unsupported(
            capability,
            "The in-process JVM backend cannot honour this constraint; no operating system is involved"
        )

    /**
     * A flex window that cannot describe a flex window.
     *
     * A flex window longer than the period it belongs to has no meaning, and a window of
     * zero milliseconds is not a window. Such a request is refused at the boundary instead of
     * being clamped into something the caller did not ask for.
     */
    private fun invalidFlex(request: BackendTaskRequest): BackendResult.Rejected? {
        val trigger = request.trigger as? TaskTrigger.Periodic ?: return null
        val flexMs = trigger.flexMs ?: return null
        if (flexMs in 1..trigger.intervalMs) return null
        return BackendResult.Rejected(
            RejectionReason.INVALID_REQUEST,
            "flexMs must be between 1 and the interval (${trigger.intervalMs}ms), got ${flexMs}ms"
        )
    }

    /**
     * A periodic task runs forever by design, so a total deadline on it is meaningless.
     * The native backend rejects the same combination.
     */
    private fun periodicDeadline(request: BackendTaskRequest): BackendResult.Unsupported? =
        if (request.trigger is TaskTrigger.Periodic && request.deadlineEpochMillis != null) {
            BackendResult.Unsupported(BackendCapability.TASK_DEADLINE, "Periodic work does not support a deadline")
        } else {
            null
        }

    /** Maps a normalized request onto the engine's schedule model. */
    private fun planFor(request: BackendTaskRequest): JvmTaskPlan? {
        val schedule = when (val trigger = request.trigger) {
            is TaskTrigger.OneTime -> JvmSchedule.OneShot(trigger.initialDelayMs.coerceAtLeast(0))
            is TaskTrigger.Exact -> JvmSchedule.OneShot((trigger.atEpochMillis - clock.millis()).coerceAtLeast(0))
            is TaskTrigger.Windowed -> JvmSchedule.OneShot((trigger.earliest - clock.millis()).coerceAtLeast(0))
            is TaskTrigger.Periodic -> JvmSchedule.Periodic(
                intervalMs = trigger.intervalMs,
                flexMs = trigger.flexMs,
                initialDelayMs = trigger.initialDelayMs.coerceAtLeast(0),
                // The SPI defers the first execution when the task must not run immediately;
                // the engine places that first run in the flex window of the first period.
                runImmediately = trigger.runImmediately
            )

            is TaskTrigger.ContentUri -> return null
        }
        val deadline = when {
            request.trigger is TaskTrigger.Windowed -> minOf(
                request.deadlineEpochMillis ?: Long.MAX_VALUE,
                (request.trigger as TaskTrigger.Windowed).latest
            )

            else -> request.deadlineEpochMillis
        }
        return JvmSinglePlan(
            id = request.id,
            workerKey = request.workerKey,
            inputJson = request.inputJson,
            schedule = schedule,
            constraints = request.constraints,
            tags = request.tags,
            deadlineEpochMillis = deadline,
            policy = request.policy
        )
    }

    companion object {
        /** How many times a failing task is retried when the request does not say otherwise. */
        const val DEFAULT_MAX_RETRIES: Int = 3
    }
}
