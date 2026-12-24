package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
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

    /** Schedules a chain. [ExistingPolicy.QUEUE_ONE_FOLLOW_UP] applies only to standalone tasks. */
    @OptIn(InternalKmpWorkManagerApi::class)
    suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> =
        validateChainPolicy(request.policy) ?: BackendResult.Unsupported(BackendCapability.TASK_CHAINS)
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

    /**
     * Starts an already registered task right now, without touching its schedule.
     *
     * The contract is the same on every backend:
     *
     * 1. If no execution of the task is active, the request starts one execution as soon as
     *    the backend's own scheduling rules permit.
     * 2. If an *immediate* execution of the task is already running, the request is
     *    **coalesced** into it: no second execution starts and the running one satisfies the
     *    request.
     * 3. If a *scheduled* execution of the task is running, the request reserves the one
     *    **pending follow-up** of that task. The follow-up starts only after the running
     *    execution has physically exited - never next to it, not even when the worker
     *    ignores its cancellation. Any number of requests that arrive while that follow-up
     *    is pending are coalesced into it: the backlog never grows beyond one.
     * 4. A run-now never resets, replaces or shifts a recurring schedule.
     *
     * The receipt names the execution that satisfies the request, so the caller can await
     * *that* execution's outcome. It does not promise that the work is finished.
     */
    suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> =
        BackendResult.Unsupported(BackendCapability.IMMEDIATE_EXECUTION)

    /**
     * Awaits the terminal outcome of one particular execution.
     *
     * The execution identity comes from a run-now receipt or from another source that names
     * an execution. An unknown or already pruned identity answers with
     * [ExecutionOutcome.Unknown] instead of waiting forever.
     *
     * Cancelling a waiter cancels the *waiter* only: the execution keeps running and the
     * other waiters keep their answer.
     */
    suspend fun awaitExecution(executionId: ExecutionId): BackendResult<ExecutionOutcome> =
        BackendResult.Unsupported(BackendCapability.EXECUTION_OUTCOME_OBSERVATION)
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
