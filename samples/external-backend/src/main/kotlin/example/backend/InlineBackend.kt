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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.EmptyCoroutineContext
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

    /** The loop of every task this backend still owns. */
    private val running: ConcurrentHashMap<String, Job> = ConcurrentHashMap()

    /** Every task the sample has registered, by task id. */
    private val registered: ConcurrentHashMap<String, BackendTaskRequest> = ConcurrentHashMap()

    /** The execution that is currently running for a task, by task id. */
    private val executions: ConcurrentHashMap<String, ExecutionId> = ConcurrentHashMap()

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
        // outlives the enqueue that armed it.
        val loop = backendScope.launch {
            if (trigger.initialDelayMs > 0) delay(trigger.initialDelayMs)
            val executionId = ExecutionId("inline-${request.id}-${executionCounter.incrementAndGet()}")
            executions[request.id] = executionId
            try {
                executionHost.execute(BackendExecutionRequest(request.id, request.workerKey, request.inputJson))
            } finally {
                // The execution is over: a later run-now starts a new one.
                executions.remove(request.id, executionId)
            }
        }
        // The sample always replaces: arming the same id again drops the previous loop.
        running.remove(request.id)?.cancel()
        running[request.id] = loop
        registered[request.id] = request
        return BackendResult.Success(ScheduleReceipt(request.id))
    }

    /**
     * Starts a registered task right now, without touching its schedule.
     *
     * The sample is in-process, so the contract it can keep is the simple one:
     *
     * - a task that was never registered is refused with [RejectionReason.UNKNOWN_TASK];
     * - a task whose execution is already running is **coalesced** into that execution - no
     *   second execution starts and the running one satisfies the request;
     * - otherwise the pending schedule is dropped and the work starts at once.
     */
    override suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> {
        val executionHost = host
        if (executionHost == null || closed) {
            return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        }
        val task = registered[request.id]
            ?: return BackendResult.Rejected(RejectionReason.UNKNOWN_TASK, "No task registered with id '${request.id}'")
        executions[request.id]?.let { runningExecution ->
            return BackendResult.Success(
                RunNowReceipt(request.id, RunNowDisposition.COALESCED, runningExecution)
            )
        }
        // The scheduled run is dropped: the request starts the work now.
        running.remove(request.id)?.cancel()
        val executionId = ExecutionId("inline-${request.id}-${executionCounter.incrementAndGet()}")
        executions[request.id] = executionId
        val loop = backendScope.launch {
            try {
                executionHost.execute(BackendExecutionRequest(request.id, task.workerKey, task.inputJson))
            } finally {
                executions.remove(request.id, executionId)
            }
        }
        running[request.id] = loop
        return BackendResult.Success(
            RunNowReceipt(request.id, RunNowDisposition.STARTED, executionId)
        )
    }

    override fun cancel(id: String): BackendResult<Unit> {
        running.remove(id)?.cancel()
        registered.remove(id)
        return BackendResult.Success(Unit)
    }

    override suspend fun close() {
        closed = true
        host = null
        running.values.forEach { it.cancel() }
        running.clear()
        registered.clear()
        executions.clear()
        // Only the backend-owned job is cancelled: a scope handed in by the caller stays alive.
        backendJob.cancel()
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
