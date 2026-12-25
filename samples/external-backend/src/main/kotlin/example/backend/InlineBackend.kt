package example.backend

import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.concurrent.Volatile

/**
 * A minimal third-party backend, written against the published SPI only.
 *
 * It is deliberately small: it runs one-time tasks in the consumer's own process, with an
 * optional delay, and it can cancel a task that has not run yet. Everything it does not
 * implement is reported as [BackendResult.Unsupported] with the capability that is missing -
 * never as a silent success.
 *
 * The capabilities it declares are the ones it implements:
 *
 * - [BackendCapability.ONE_TIME] - a one-time task, with or without a delay;
 * - [BackendCapability.IMMEDIATE_EXECUTION] - a registered task starts at once;
 * - [BackendCapability.TASK_CANCELLATION] - a task that has not run yet is dropped.
 *
 * Everything else - tags, deadlines, chains, queries, history, the other cancellation
 * scopes - is absent on purpose, and the conformance suite skips the groups that need them.
 */
class InlineBackend(scope: CoroutineScope? = null) : PlatformBackend {

    override val descriptor: BackendDescriptor = BackendDescriptor(
        id = BackendId("example.inline"),
        displayName = "Inline sample",
        spiMajor = BACKEND_SPI_MAJOR
    )

    override val capabilities: BackendCapabilities = BackendCapabilities(
        setOf(
            CapabilitySupport(
                BackendCapability.ONE_TIME,
                Guarantee.GUARANTEED,
                "One-time tasks with an optional delay"
            ),
            CapabilitySupport(
                BackendCapability.IMMEDIATE_EXECUTION,
                Guarantee.BEST_EFFORT,
                "A registered task starts at once"
            ),
            CapabilitySupport(
                BackendCapability.TASK_CANCELLATION,
                Guarantee.BEST_EFFORT,
                "A task that has not run yet is dropped"
            )
        )
    )

    /** The job of the backend. A child of the caller's job when one was supplied. */
    private val backendJob: Job = SupervisorJob(scope?.coroutineContext?.get(Job))

    /** The scope the tasks of this backend run in. */
    private val backendScope: CoroutineScope = CoroutineScope(
        (scope?.coroutineContext?.minusKey(Job) ?: EmptyCoroutineContext) + backendJob
    )

    /**
     * The lock of the task states.
     *
     * Every transition of a task - the registration, the reservation of an execution, the
     * completion of one - happens under this lock, so two requests that arrive at the same
     * time are ordered instead of interleaved. The lock is never held while a worker runs or
     * while a coroutine waits: only the short state transitions are guarded.
     */
    private val lock = Any()

    /** The state of every task this backend owns, by task id. */
    private val tasks = HashMap<String, TaskState>()

    /** The number of executions the sample has started - part of the execution identity. */
    private val executionCounter = AtomicLong(0)

    @Volatile
    private var host: BackendExecutionHost? = null

    @Volatile
    private var closed: Boolean = false

    override fun start(context: BackendContext) {
        host = context.executionHost
    }

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        val executionHost = host
        if (executionHost == null || closed) {
            return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        }
        val trigger = when (val value = request.trigger) {
            is TaskTrigger.OneTime -> value
            is TaskTrigger.Periodic -> return BackendResult.Unsupported(BackendCapability.PERIODIC)
            is TaskTrigger.Exact -> return BackendResult.Unsupported(BackendCapability.EXACT_TIME)
            is TaskTrigger.Windowed -> return BackendResult.Unsupported(BackendCapability.WINDOWED)
            is TaskTrigger.ContentUri -> return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        }
        // The task runs in the scope of the backend, not in the caller's coroutine: a task
        // outlives the enqueue that armed it. The job starts lazily, so the state of the task
        // is registered before the coroutine can run the worker.
        val loop = backendScope.launch(start = CoroutineStart.LAZY) {
            if (trigger.initialDelayMs > 0) delay(trigger.initialDelayMs)
            runScheduled(executionHost, request)
        }
        synchronized(lock) {
            val state = tasks.getOrPut(request.id) { TaskState() }
            // The sample always replaces: arming the same id again drops the previous run,
            // the execution that is running and the follow-up that was reserved for it.
            state.scheduledJob?.cancel()
            state.activeJob?.cancel()
            state.request = request
            state.scheduledJob = loop
            state.activeId = null
            state.activeIsImmediate = false
            state.followUpId = null
        }
        loop.start()
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    /**
     * Starts a registered task right now, without touching its schedule.
     *
     * The contract is the one of the SPI, and the sample keeps all of it:
     *
     * - a task that was never registered is refused with [RejectionReason.UNKNOWN_TASK];
     * - a task whose scheduled run is still waiting for its trigger drops that run and
     *   starts the work at once - [RunNowDisposition.STARTED];
     * - a task whose *immediate* execution is running coalesces the request into that
     *   execution - [RunNowDisposition.COALESCED] with the identity of that execution;
     * - a task whose *scheduled* execution is running reserves the one pending follow-up of
     *   the task - [RunNowDisposition.QUEUED]. Every further request joins that follow-up and
     *   gets the same identity, so the backlog never grows beyond one.
     *
     * The follow-up starts only after the worker of the running execution has physically
     * exited: two executions of one task never run at the same time.
     */
    override suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> {
        val executionHost = host
        if (executionHost == null || closed) {
            return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        }
        var launch: Launch? = null
        val receipt = synchronized(lock) {
            val state = tasks[request.id]
                ?: return BackendResult.Rejected(
                    RejectionReason.UNKNOWN_TASK,
                    "No task registered with id '${request.id}'"
                )
            val reserved = state.followUpId
            if (reserved != null) {
                // The one pending follow-up of the task: the request joins it.
                return BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.QUEUED, reserved)
                )
            }
            val active = state.activeId
            if (active != null) {
                if (state.activeIsImmediate) {
                    // An immediate execution is running: the request is coalesced into it.
                    return BackendResult.Success(
                        RunNowReceipt(request.id, RunNowDisposition.COALESCED, active)
                    )
                }
                // A scheduled execution is running: the request reserves the one follow-up.
                val followUp = newExecutionId(request.id)
                state.followUpId = followUp
                return BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.QUEUED, followUp)
                )
            }
            // Nothing runs: the pending schedule is dropped and the work starts at once.
            val executionId = newExecutionId(request.id)
            state.scheduledJob?.cancel()
            state.activeId = executionId
            state.activeIsImmediate = true
            launch = Launch(request.id, state.request!!.workerKey, state.request!!.inputJson, executionId)
            BackendResult.Success(RunNowReceipt(request.id, RunNowDisposition.STARTED, executionId))
        }
        launch?.let { startImmediate(executionHost, it) }
        return receipt
    }

    override fun cancel(id: String): BackendResult<Unit> {
        synchronized(lock) {
            val state = tasks.remove(id)
            // The registration is gone: the follow-up of the task is gone with it, and the
            // execution that runs is cancelled on a best-effort basis.
            state?.scheduledJob?.cancel()
            state?.activeJob?.cancel()
        }
        return BackendResult.Success(Unit)
    }

    override suspend fun close() {
        closed = true
        host = null
        synchronized(lock) {
            tasks.values.forEach { state ->
                state.scheduledJob?.cancel()
                state.activeJob?.cancel()
            }
            tasks.clear()
        }
        // Only the backend-owned job is cancelled: a scope handed in by the caller stays alive.
        backendJob.cancel()
    }

    // ── The state machine ──────────────────────────────────────────────────────

    /**
     * The state of one registered task.
     *
     * The sample runs one task at a time. The state names the registration, the scheduled
     * run that waits for its trigger, the execution that runs right now - and whether it was
     * started by a run-now - and the one follow-up that a run-now may reserve.
     */
    private class TaskState {
        /** The registration of the task: the worker it runs and its payload. */
        var request: BackendTaskRequest? = null

        /** The job of the scheduled run that waits for its trigger. */
        var scheduledJob: Job? = null

        /** The job of the execution that runs right now, if any. */
        var activeJob: Job? = null

        /** The identity of the execution that runs right now, if any. */
        var activeId: ExecutionId? = null

        /** Whether the running execution was started by a run-now. */
        var activeIsImmediate: Boolean = false

        /** The one pending follow-up of the task, reserved while a scheduled execution runs. */
        var followUpId: ExecutionId? = null
    }

    /** One execution that is reserved and about to start. */
    private class Launch(
        val taskId: String,
        val workerKey: String,
        val inputJson: String?,
        val executionId: ExecutionId
    )

    /** A fresh identity for one execution of a task. */
    private fun newExecutionId(taskId: String): ExecutionId =
        ExecutionId("inline-$taskId-${executionCounter.incrementAndGet()}")

    /**
     * Runs the scheduled execution of a task.
     *
     * The execution takes the slot of the task only if the task still waits for it: a task
     * that was cancelled, replaced or is already running does not start a second worker.
     */
    private suspend fun runScheduled(executionHost: BackendExecutionHost, request: BackendTaskRequest) {
        val executionId = newExecutionId(request.id)
        val accepted = synchronized(lock) {
            val state = tasks[request.id]
            if (state == null || state.activeId != null) {
                false
            } else {
                state.activeId = executionId
                state.activeIsImmediate = false
                state.activeJob = coroutineContext[Job]
                true
            }
        }
        if (!accepted) return
        try {
            executionHost.execute(BackendExecutionRequest(request.id, request.workerKey, request.inputJson))
        } finally {
            completeExecution(executionHost, request.id, executionId)
        }
    }

    /**
     * Starts an execution that a run-now reserved, outside the lock.
     *
     * The job starts lazily and is started here, after the state of the task was registered:
     * a request that arrives in between finds the execution and does not start a second one.
     */
    private fun startImmediate(executionHost: BackendExecutionHost, launch: Launch) {
        val job = backendScope.launch(start = CoroutineStart.LAZY) {
            try {
                executionHost.execute(
                    BackendExecutionRequest(launch.taskId, launch.workerKey, launch.inputJson)
                )
            } finally {
                completeExecution(executionHost, launch.taskId, launch.executionId)
            }
        }
        synchronized(lock) {
            val state = tasks[launch.taskId]
            if (state == null || state.activeId != launch.executionId) {
                job.cancel()
                return
            }
            state.activeJob = job
        }
        job.start()
    }

    /**
     * Finishes one execution and starts the follow-up that was reserved for it, if any.
     *
     * The follow-up starts only after the worker of the execution has physically exited: the
     * worker returned, or the execution was cancelled. Two executions of one task never run
     * at the same time, not even when the worker of the first one ignores its cancellation.
     *
     * A cancelled execution drops its follow-up: the task was cancelled, and work that was
     * removed must not start afterwards. A failed execution keeps it: the worker is over, but
     * the request that asked for the follow-up is still valid.
     */
    private suspend fun completeExecution(
        executionHost: BackendExecutionHost,
        taskId: String,
        executionId: ExecutionId
    ) {
        val cancelled = !coroutineContext.isActive
        var followUp: ExecutionId? = null
        var workerKey: String? = null
        var inputJson: String? = null
        synchronized(lock) {
            val state = tasks[taskId] ?: return
            // An execution that no longer owns the task does not touch its state: the state
            // of a newer execution stays untouched.
            if (state.activeId != executionId) return
            val reserved = state.followUpId
            if (!cancelled && reserved != null) {
                // The follow-up takes the slot of the execution that is over: it is the
                // running immediate execution of the task now.
                state.activeId = reserved
                state.activeIsImmediate = true
                state.followUpId = null
                followUp = reserved
                workerKey = state.request?.workerKey
                inputJson = state.request?.inputJson
            } else {
                state.activeId = null
                state.activeIsImmediate = false
                state.followUpId = null
                state.activeJob = null
            }
        }
        if (followUp != null) {
            // The previous worker has physically exited: the follow-up may start now.
            try {
                executionHost.execute(BackendExecutionRequest(taskId, workerKey!!, inputJson))
            } finally {
                completeExecution(executionHost, taskId, followUp)
            }
        }
    }
}

/** The worker factory of the sample: one worker that echoes its input. */
class EchoWorkerFactory : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? = if (workerClassName == "Echo") EchoWorker else null
}

/** A worker that succeeds with the input it was given. */
object EchoWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult = WorkerResult.Success(input)
}
