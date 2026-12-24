package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.flow.Flow

fun interface BackendExecutionHost {
    /** Resolves, executes and closes a runtime-registered worker. Cancellation propagates. */
    suspend fun execute(request: BackendExecutionRequest): WorkerResult

    /**
     * Whether the host can resolve [workerKey].
     *
     * A backend that recovers persisted work after a process death needs to know whether the
     * worker of a registration still exists: a work item whose worker key was renamed is
     * **unresolved work**, not work to run blindly and not work to drop.
     *
     * The default is `true`: a host that cannot answer the question says nothing, and the
     * backend then discovers a missing worker when the first execution fails.
     */
    fun supports(workerKey: String): Boolean = true
}

fun interface BackendLogger {
    fun log(level: Logger.Level, tag: String, message: String, cause: Throwable?)
}

data class BackendConfiguration(
    val minBatteryLevelPercent: Int = 5
)

data class BackendContext(
    val executionHost: BackendExecutionHost,
    val logger: BackendLogger,
    val configuration: BackendConfiguration
)

/**
 * Operations available through a running backend. Optional operations default to explicit
 * Unsupported. Cancellation acknowledges submission of the cancellation request; it does
 * not promise an exact number of affected tasks or that a running worker has already stopped.
 */
@Suppress("TooManyFunctions") // The SPI/facade exposes independent operations on one interface.
interface BackendOperations {
    suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt>
    suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> =
        BackendResult.Unsupported(BackendCapability.TASK_CHAINS)
    fun cancel(id: String): BackendResult<Unit> = BackendResult.Unsupported(BackendCapability.TASK_CANCELLATION)
    fun cancelAll(): BackendResult<Unit> = BackendResult.Unsupported(BackendCapability.ALL_TASK_CANCELLATION)
    fun cancelByTag(tag: String): BackendResult<Unit> = BackendResult.Unsupported(BackendCapability.TAG_CANCELLATION)
    fun cancelByWorkerKey(workerKey: String): BackendResult<Unit> =
        BackendResult.Unsupported(BackendCapability.WORKER_TYPE_CANCELLATION)
    fun observeTaskState(id: String): BackendResult<Flow<TaskState>> =
        BackendResult.Unsupported(BackendCapability.TASK_STATE_OBSERVATION)
    suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>> =
        BackendResult.Unsupported(BackendCapability.TASK_QUERY)
    suspend fun getExecutionHistory(limit: Int): BackendResult<List<ExecutionRecord>> =
        BackendResult.Unsupported(BackendCapability.EXECUTION_HISTORY)
    suspend fun clearExecutionHistory(): BackendResult<Unit> =
        BackendResult.Unsupported(BackendCapability.EXECUTION_HISTORY)
    fun flushPendingProgress(): BackendResult<Unit> = BackendResult.Unsupported(BackendCapability.CHAIN_PROGRESS)
}

/**
 * Stable, platform-neutral SPI v1. Each runtime owns one fresh backend instance. Implementations
 * must support concurrent operation calls, keep capabilities constant, and release resources
 * even after a partial start. Start is synchronous so platform application startup can register
 * its callbacks before returning. Asynchronous setup can run in backend-owned scopes.
 *
 * Close contract:
 * - **At-most-once.** The runtime calls [close] exactly once per runtime. It is never retried
 *   after a failure, because the SPI does not require a backend to be re-entrant. A backend must
 *   therefore release every independently releasable resource even when one cleanup step fails.
 * - **Failure is reported.** An exception thrown by [close] is reported to the caller of the
 *   runtime close and rethrown by every later close, so a failed cleanup is never silently
 *   reported as a successful close.
 * - **Close releases resources without cancelling durable schedules.** An explicit cancel
 *   operation is what removes durable work. A caller-owned store, connection pool or scope is
 *   never closed by the runtime.
 *
 * Backend callbacks should use the execution host, and must safely handle a closed runtime.
 */
interface PlatformBackend : BackendOperations {
    val descriptor: BackendDescriptor
    val capabilities: BackendCapabilities
    fun start(context: BackendContext)

    /**
     * Releases the resources this backend instance owns.
     *
     * Called at most once per runtime. The implementation must release every independently
     * releasable resource even when one cleanup step fails, and must not cancel or delete
     * durable schedules: an explicit cancel operation removes those.
     */
    suspend fun close()
}

/** Thrown by the compatibility facade when the operation has no supported backend capability. */
class UnsupportedBackendCapabilityException(val capability: BackendCapability, message: String? = null) :
    UnsupportedOperationException(message ?: "Backend does not support $capability")

/** Thrown by facade operations whose signatures cannot represent a rejected result. */
class BackendRejectedException(val reason: RejectionReason, message: String? = null) :
    IllegalStateException(message ?: "Backend rejected operation: $reason")
