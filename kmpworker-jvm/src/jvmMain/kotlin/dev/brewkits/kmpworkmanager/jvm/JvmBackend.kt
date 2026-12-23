package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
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
            BackendCapability.TASK_CHAINS,
            Guarantee.BEST_EFFORT,
            "Steps run in order, the workers of one step run in parallel; no chain-level retry"
        )
    )
)

/**
 * The in-process JVM backend for the KMP WorkManager SPI.
 *
 * ## What it is
 *
 * A scheduler that runs the library's own workers inside the consumer's JVM process, using
 * coroutine-owned loops and an injected [Clock] and [ZoneId]. It implements the published SPI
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
    private val zone: ZoneId = ZoneId.systemDefault(),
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
        zone = zone,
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
        unsupportedFeature(request)?.let { return it }
        periodicDeadline(request)?.let { return it }
        val plan = planFor(request) ?: return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        engine.schedule(plan)
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    /**
     * Arms [request] with a wall-clock recurrence instead of a fixed interval.
     *
     * The request is the same normalized request [enqueue] takes; only the trigger differs.
     * The next boundary is derived from the injected [Clock] and [ZoneId] after every run, so a
     * suspended machine lands on the next boundary instead of firing a burst of catch-ups.
     */
    suspend fun enqueueCalendar(
        request: BackendTaskRequest,
        schedule: JvmCalendarSchedule
    ): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        if (request.id.isBlank() || request.workerKey.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task id and worker key must not be blank")
        }
        unsupportedFeature(request)?.let { return it }
        periodicDeadline(request)?.let { return it }
        val plan = planFor(request, JvmSchedule.Calendar(schedule))
            ?: return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        engine.schedule(plan)
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        if (request.id.isBlank() || request.steps.isEmpty() || request.steps.any { it.isEmpty() }) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Chain must have an id and non-empty steps")
        }
        unsupportedChainFeature(request)?.let { return it }
        val plan = JvmChainPlan(
            id = request.id,
            steps = request.steps.map { step -> step.map { task -> task.toStep() } },
            constraints = request.steps.flatten().firstOrNull()?.constraints ?: Constraints(),
            tags = request.steps.flatten().flatMap { it.tags }.toSet(),
            deadlineEpochMillis = null,
            policy = request.policy
        )
        engine.schedule(plan)
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    private fun TaskRequest.toStep(): JvmChainStep = JvmChainStep(
        workerKey = workerClassName,
        inputJson = inputJson,
        deadlineMs = deadlineMs,
        mergeOutputFromPreviousStep = mergeOutputFromPreviousStep
    )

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
     * now". A recurring task can be armed *and* run immediately. A call made while an
     * execution of the task is already in flight - the recurring loop's or an earlier
     * run-now's - is satisfied by that execution rather than running the worker twice at once.
     */
    fun runNow(taskId: String): BackendResult<Unit> {
        notReady()?.let { return it }
        return when (engine.runNow(taskId)) {
            JvmImmediateResult.STARTED -> BackendResult.Success(Unit)
            JvmImmediateResult.ALREADY_RUNNING -> BackendResult.Success(Unit)
            JvmImmediateResult.UNKNOWN ->
                BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "No task registered with id '$taskId'")
            // A cancelled task stays cancelled: running it now would undo the cancellation
            // the caller already observed.
            JvmImmediateResult.CANCELLED ->
                BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task '$taskId' was cancelled")
        }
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

    private fun notReady(): BackendResult.Rejected? =
        if (closed || executionHost == null) {
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        } else {
            null
        }

    /** The features this backend cannot honour, with the capability that is missing. */
    private fun unsupportedFeature(request: BackendTaskRequest): BackendResult.Unsupported? {
        val constraints = request.constraints
        return when {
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
    }

    private fun unsupportedChainFeature(request: BackendChainRequest): BackendResult.Unsupported? {
        val constraints = request.steps.flatten().mapNotNull { it.constraints }
        return when {
            constraints.any { it.requiresNetwork } -> unsupported(BackendCapability.NETWORK_CONSTRAINTS)
            constraints.any { it.requiresUnmeteredNetwork } ->
                unsupported(BackendCapability.UNMETERED_NETWORK_CONSTRAINT)
            constraints.any { it.requiresCharging } -> unsupported(BackendCapability.CHARGING_CONSTRAINT)
            constraints.any { it.allowWhileIdle } -> unsupported(BackendCapability.ALLOW_WHILE_IDLE)
            else -> null
        }
    }

    private fun unsupported(capability: BackendCapability): BackendResult.Unsupported =
        BackendResult.Unsupported(
            capability,
            "The in-process JVM backend cannot honour this constraint; no operating system is involved"
        )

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
    private fun planFor(
        request: BackendTaskRequest,
        scheduleOverride: JvmSchedule? = null
    ): JvmTaskPlan? {
        val schedule = scheduleOverride ?: when (val trigger = request.trigger) {
            is TaskTrigger.OneTime -> JvmSchedule.OneShot(trigger.initialDelayMs.coerceAtLeast(0))
            is TaskTrigger.Exact -> JvmSchedule.OneShot((trigger.atEpochMillis - clock.millis()).coerceAtLeast(0))
            is TaskTrigger.Windowed -> JvmSchedule.OneShot((trigger.earliest - clock.millis()).coerceAtLeast(0))
            is TaskTrigger.Periodic -> JvmSchedule.Periodic(
                intervalMs = trigger.intervalMs,
                flexMs = trigger.flexMs,
                // The SPI defers the first execution by one full interval when the task must not
                // run immediately; everything after that is a plain fixed interval.
                initialDelayMs = if (trigger.runImmediately) {
                    trigger.initialDelayMs.coerceAtLeast(0)
                } else {
                    trigger.initialDelayMs + trigger.intervalMs
                }
            )

            is TaskTrigger.ContentUri -> return null
        }
        val deadline = when {
            scheduleOverride != null -> request.deadlineEpochMillis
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
