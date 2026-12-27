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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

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
     *
     * The lock guards the lifecycle of the backend as well: the readiness check of an
     * operation and the acceptance of that operation are the same atomic step. An operation
     * that is accepted before the close is really accepted, and an operation that arrives
     * after the close finds the closed state and is refused.
     */
    private val lock = Any()

    /** The state of every task this backend owns, by task id. */
    private val tasks = HashMap<String, TaskState>()

    /** The number of executions the sample has started - part of the execution identity. */
    private val executionCounter = AtomicLong(0)

    /** The host that runs the workers. Guarded by [lock]. */
    private var host: BackendExecutionHost? = null

    /** Whether the backend is closed. Guarded by [lock]. */
    private var closed: Boolean = false

    init {
        // The job of the backend is the life of the backend: when it ends - because the
        // caller cancelled the scope the backend belongs to, or because the backend was
        // closed - the state of the backend is released and every waiter is woken up. The
        // cleanup runs in the thread that ends the job, never in the cancelled scope.
        backendJob.invokeOnCompletion {
            var released: List<CompletableDeferred<Unit>> = emptyList()
            synchronized(lock) {
                released = tasks.values.mapNotNull { it.slotFree }
                tasks.clear()
                host = null
                closed = true
            }
            released.forEach { it.complete(Unit) }
        }
    }

    /**
     * Whether the backend accepts work.
     *
     * A backend is ready when it is not closed, when its own job is still alive - the scope
     * of the caller is the parent of that job, and the cancellation of that scope ends the
     * backend - and when it has a host that runs its workers. Guarded by [lock].
     */
    private fun isReady(): Boolean = !closed && backendJob.isActive && host != null

    override fun start(context: BackendContext) {
        synchronized(lock) {
            // A backend that is already closed stays closed: it accepts no work any more.
            if (!closed && backendJob.isActive) host = context.executionHost
        }
    }

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        val trigger = when (val value = request.trigger) {
            is TaskTrigger.OneTime -> value
            is TaskTrigger.Periodic -> return BackendResult.Unsupported(BackendCapability.PERIODIC)
            is TaskTrigger.Exact -> return BackendResult.Unsupported(BackendCapability.EXACT_TIME)
            is TaskTrigger.Windowed -> return BackendResult.Unsupported(BackendCapability.WINDOWED)
            is TaskTrigger.ContentUri -> return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        }
        var scheduled: Job? = null
        var replaced: Job? = null
        var running: Job? = null
        synchronized(lock) {
            // The readiness of the backend and the registration of the task are one step: a
            // close that wins the race refuses the registration, and a registration that
            // wins the race is a registration the backend really owns.
            val executionHost = host
            if (executionHost == null || !isReady()) {
                return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
            }
            // A task that was cancelled while its worker still runs keeps its state: the new
            // registration waits for the same slot instead of running a second worker of the
            // same task id next to the first one.
            val state = tasks.getOrPut(request.id) { TaskState() }
            // The sample always replaces: arming the same id again drops the previous run
            // and the follow-up that was reserved for it. The execution that is running keeps
            // its slot until its worker has physically exited.
            replaced = state.scheduledJob
            running = state.active?.job
            state.generation += 1
            val generation = state.generation
            state.request = request
            state.followUpId = null
            // The task runs in the scope of the backend, not in the caller's coroutine: a task
            // outlives the enqueue that armed it. The job starts lazily, so the state of the
            // task is registered before the coroutine can run the worker.
            val job = backendScope.launch(start = CoroutineStart.LAZY) {
                if (trigger.initialDelayMs > 0) delay(trigger.initialDelayMs)
                runScheduled(executionHost, request, generation)
            }
            state.scheduledJob = job
            scheduled = job
        }
        // The jobs of the replaced registration are cancelled outside of the lock: a
        // cancelled coroutine may resume on this thread and would deadlock on the lock.
        replaced?.cancel()
        running?.cancel()
        scheduled?.start()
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
        var execution: Job? = null
        var dropped: Job? = null
        val receipt = synchronized(lock) {
            // The readiness of the backend and the reservation of the execution are one step:
            // a receipt of [RunNowDisposition.STARTED] always names an execution the backend
            // really accepted.
            val executionHost = host
            if (executionHost == null || !isReady()) {
                return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
            }
            val state = tasks[request.id]
                ?: return BackendResult.Rejected(
                    RejectionReason.UNKNOWN_TASK,
                    "No task registered with id '${request.id}'"
                )
            if (state.request == null) {
                // The registration of the task was cancelled: the task is unknown to the
                // backend now, although its worker may still be running.
                return BackendResult.Rejected(
                    RejectionReason.UNKNOWN_TASK,
                    "The task '${request.id}' was cancelled"
                )
            }
            val active = state.active
            if (active != null && active.generation != state.generation) {
                // The execution that runs belongs to an older registration: it cannot satisfy
                // the request of the current one, and it must not reserve a follow-up for it.
                return BackendResult.Rejected(
                    RejectionReason.INVALID_REQUEST,
                    "A previous registration is still running"
                )
            }
            val reserved = state.followUpId
            if (reserved != null) {
                // The one pending follow-up of the task: the request joins it.
                return BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.QUEUED, reserved)
                )
            }
            if (active != null) {
                if (active.isImmediate) {
                    // An immediate execution is running: the request is coalesced into it.
                    return BackendResult.Success(
                        RunNowReceipt(request.id, RunNowDisposition.COALESCED, active.executionId)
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
            val registered = state.request!!
            val generation = state.generation
            dropped = state.scheduledJob
            // The pending schedule is dropped: the coroutine of the old registration must
            // not run the request of a registration that is not the current one any more.
            state.scheduledJob = null
            val job = backendScope.launch(start = CoroutineStart.LAZY) {
                try {
                    executionHost.execute(
                        BackendExecutionRequest(
                            request.id,
                            registered.workerKey,
                            registered.inputJson
                        )
                    )
                } finally {
                    completeExecution(executionHost, request.id, executionId)
                }
            }
            // A job that is cancelled before its body runs never reaches the finally block:
            // the completion handler releases the slot of the task in that case too. The
            // handling of a completion is idempotent, so the finally block and the handler
            // never finish one execution twice.
            job.invokeOnCompletion { completeExecution(executionHost, request.id, executionId) }
            state.active = ActiveExecution(executionId, generation, isImmediate = true, job = job)
            state.slotFree = CompletableDeferred()
            execution = job
            BackendResult.Success(RunNowReceipt(request.id, RunNowDisposition.STARTED, executionId))
        }
        // Outside of the lock: the dropped schedule is cancelled, and the execution that was
        // accepted is started.
        dropped?.cancel()
        execution?.start()
        return receipt
    }

    override fun cancel(id: String): BackendResult<Unit> {
        var scheduled: Job? = null
        var running: Job? = null
        synchronized(lock) {
            val state = tasks[id] ?: return BackendResult.Success(Unit)
            // The registration of the task is invalidated: the follow-up that was reserved
            // for it is gone with it, and a run-now for the task is unknown from now on.
            state.request = null
            state.followUpId = null
            state.generation += 1
            scheduled = state.scheduledJob
            state.scheduledJob = null
            running = state.active?.job
            if (state.active == null) {
                // Nothing runs: the state of the task is gone for good.
                tasks.remove(id)
            }
            // A worker that still runs owns the slot of the task until it has physically
            // exited: the state of the task stays as a tombstone until then, and a
            // registration that arrives in the meantime waits for the same slot.
        }
        // The jobs are cancelled outside of the lock: a cancelled coroutine may resume on this
        // thread and would deadlock on the lock.
        // The slot of the task is *not* released here: the request to cancel a worker is not
        // the proof that the worker has exited.
        scheduled?.cancel()
        running?.cancel()
        return BackendResult.Success(Unit)
    }

    override suspend fun close() {
        var jobs: List<Job> = emptyList()
        var released: List<CompletableDeferred<Unit>> = emptyList()
        synchronized(lock) {
            // The close is atomic: from here on the backend refuses every operation, and no
            // registration of this backend is left behind.
            closed = true
            host = null
            jobs = tasks.values.flatMap { listOfNotNull(it.scheduledJob, it.active?.job) }
            released = tasks.values.mapNotNull { it.slotFree }
            tasks.clear()
        }
        // The jobs of the backend are cancelled outside of the lock: a cancelled coroutine may
        // resume on this thread and would deadlock on the lock.
        jobs.forEach { it.cancel() }
        released.forEach { it.complete(Unit) }
        // Only the backend-owned job is cancelled: a scope handed in by the caller stays alive.
        backendJob.cancel()
    }

    // ── The state machine ──────────────────────────────────────────────────────

    /**
     * The state of one registered task.
     *
     * The sample runs one task at a time. The state names the registration and the generation
     * it belongs to, the scheduled run that waits for its trigger, the execution that runs
     * right now - and whether it was started by a run-now - and the one follow-up that a
     * run-now may reserve.
     */
    private class TaskState {
        /**
         * The registration of the task: the worker it runs and its payload.
         *
         * `null` means that the registration is not valid any more - the task was cancelled -
         * while the state itself may still exist as the tombstone of a worker that runs.
         */
        var request: BackendTaskRequest? = null

        /** The generation of the registration. Every new registration gets a new one. */
        var generation: Long = 0

        /** The job of the scheduled run that waits for its trigger. */
        var scheduledJob: Job? = null

        /** The execution that runs right now, if any. It owns the slot of the task. */
        var active: ActiveExecution? = null

        /** The one pending follow-up of the task, reserved while a scheduled execution runs. */
        var followUpId: ExecutionId? = null

        /**
         * The signal that the slot of the task becomes free. It is completed when the worker
         * of the running execution has physically exited.
         */
        var slotFree: CompletableDeferred<Unit>? = null
    }

    /** The execution that owns the slot of a task while it runs. */
    private class ActiveExecution(
        val executionId: ExecutionId,
        /** The generation of the registration this execution belongs to. */
        val generation: Long,
        val isImmediate: Boolean,
        val job: Job?
    )

    /** A fresh identity for one execution of a task. */
    private fun newExecutionId(taskId: String): ExecutionId =
        ExecutionId("inline-$taskId-${executionCounter.incrementAndGet()}")

    /**
     * Runs the scheduled execution of a task.
     *
     * The execution takes the slot of the task only if the task still waits for it: a task
     * that was cancelled, replaced or is already running does not start a second worker. A run
     * that waits for the slot waits for the worker that runs now - the request to cancel a
     * worker is not the proof that the worker has exited.
     */
    private suspend fun runScheduled(
        executionHost: BackendExecutionHost,
        request: BackendTaskRequest,
        generation: Long
    ) {
        val scheduledJob = coroutineContext[Job]
        while (true) {
            var executionId: ExecutionId? = null
            var waitFor: CompletableDeferred<Unit>? = null
            synchronized(lock) {
                val state = tasks[request.id]
                // The registration is gone: the task was cancelled or the backend was closed.
                if (state == null) return
                // The registration was replaced: this run belongs to an older generation and
                // must not run the request of a registration that is not current any more.
                if (state.generation != generation || state.scheduledJob !== scheduledJob) return
                if (state.active != null) {
                    // The task is busy: the run waits for the worker that runs now.
                    waitFor = state.slotFree
                } else {
                    val id = newExecutionId(request.id)
                    state.active = ActiveExecution(
                        id,
                        generation,
                        isImmediate = false,
                        job = scheduledJob
                    )
                    state.slotFree = CompletableDeferred()
                    executionId = id
                }
            }
            val id = executionId
            if (id == null) {
                // The slot is busy. The wait happens outside of the lock; the run tries again
                // when the worker that runs now has physically exited.
                val signal = waitFor ?: return
                signal.await()
                continue
            }
            // The completion of the job releases the slot of the task even when the body of
            // the coroutine never runs. The handling of a completion is idempotent, so the
            // finally block and the handler never finish one execution twice.
            scheduledJob?.invokeOnCompletion {
                completeExecution(executionHost, request.id, id)
            }
            try {
                executionHost.execute(
                    BackendExecutionRequest(request.id, request.workerKey, request.inputJson)
                )
            } finally {
                // The worker has physically exited: the slot of the task is free now.
                completeExecution(executionHost, request.id, id)
            }
            return
        }
    }

    /**
     * Finishes one execution and starts the follow-up that was reserved for it, if any.
     *
     * The follow-up starts only after the worker of the execution has physically exited: the
     * worker returned, or the execution was cancelled and the host joined the worker. Two
     * executions of one task never run at the same time, not even when the worker of the
     * first one ignores its cancellation.
     *
     * An execution that no longer owns the task does not touch its state: the state of a
     * newer registration - and of a newer execution - stays untouched.
     */
    private fun completeExecution(
        executionHost: BackendExecutionHost,
        taskId: String,
        executionId: ExecutionId
    ) {
        var released: CompletableDeferred<Unit>? = null
        var followUp: Job? = null
        synchronized(lock) {
            val state = tasks[taskId] ?: return
            val active = state.active
            if (active == null || active.executionId != executionId) return
            state.active = null
            released = state.slotFree
            state.slotFree = null
            val reserved = state.followUpId
            if (reserved != null && state.request != null) {
                // The follow-up takes the slot of the execution that is over: it is the
                // running immediate execution of the task now.
                val registered = state.request!!
                state.followUpId = null
                val job = backendScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        executionHost.execute(
                            BackendExecutionRequest(taskId, registered.workerKey, registered.inputJson)
                        )
                    } finally {
                        completeExecution(executionHost, taskId, reserved)
                    }
                }
                job.invokeOnCompletion { completeExecution(executionHost, taskId, reserved) }
                state.active = ActiveExecution(reserved, state.generation, isImmediate = true, job = job)
                state.slotFree = CompletableDeferred()
                followUp = job
            } else {
                state.followUpId = null
                if (state.request == null) {
                    // The task was cancelled and nobody registered it again: the tombstone of
                    // the task is gone with the execution that owned the slot.
                    tasks.remove(taskId)
                }
            }
        }
        // Outside of the lock: the run that waits for the slot may take it now, and the
        // follow-up starts now that the worker of the previous execution has exited.
        released?.complete(Unit)
        followUp?.start()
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
