package example.backend

import dev.brewkits.kmpworkmanager.backend.*
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlin.concurrent.Volatile

/** Demonstrates zero-delay one-time execution with one active request per task ID. */
class InlineBackend : PlatformBackend {
    override val descriptor = BackendDescriptor(BackendId("example.inline"), "Inline sample", BACKEND_SPI_MAJOR)
    override val capabilities = BackendCapabilities(setOf(
        CapabilitySupport(BackendCapability.ONE_TIME, Guarantee.GUARANTEED, "Zero-delay requests only"),
        CapabilitySupport(BackendCapability.IMMEDIATE_EXECUTION, Guarantee.GUARANTEED),
        CapabilitySupport(BackendCapability.TASK_CANCELLATION, Guarantee.BEST_EFFORT)
    ))
    private val running = ConcurrentHashMap<String, Job>()
    @Volatile private var host: BackendExecutionHost? = null

    override fun start(context: BackendContext) {
        host = context.executionHost
    }

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        val executionHost = host ?: return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        val trigger = when (val value = request.trigger) {
            is TaskTrigger.OneTime -> value
            is TaskTrigger.Periodic -> return BackendResult.Unsupported(BackendCapability.PERIODIC)
            is TaskTrigger.Exact -> return BackendResult.Unsupported(BackendCapability.EXACT_TIME)
            is TaskTrigger.Windowed -> return BackendResult.Unsupported(BackendCapability.WINDOWED)
            is TaskTrigger.ContentUri -> return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        }
        if (trigger.initialDelayMs != 0L) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Inline sample only accepts zero delay")
        }
        val job = checkNotNull(currentCoroutineContext()[Job])
        if (running.putIfAbsent(request.id, job) != null) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task already executing")
        }
        try {
            executionHost.execute(BackendExecutionRequest(request.id, request.workerKey, request.inputJson))
            return BackendResult.Success(ScheduleReceipt(request.id))
        } finally {
            running.remove(request.id, job)
        }
    }

    override fun cancel(id: String): BackendResult<Unit> {
        running[id]?.cancel()
        return BackendResult.Success(Unit)
    }

    override suspend fun close() {
        host = null
    }
}

suspend fun useExternalBackend(): WorkerResult.Success {
    val factory = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = if (workerClassName == "Echo") {
            object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) = WorkerResult.Success(input)
            }
        } else null
    }
    val runtime = BackendRuntime.create(InlineBackend(), factory)
    try {
        val result = runtime.operations.enqueue(BackendTaskRequest("echo", TaskTrigger.OneTime(), "Echo", "hello"))
        check(result is BackendResult.Success)
        check(runtime.operations.queryTasks(BackendTaskQuery()) is BackendResult.Unsupported)
        return WorkerResult.Success(runtime.completionEvents.replayCache.single().message)
    } finally {
        runtime.close()
    }
}
