package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskChain
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.flow.Flow
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@Suppress("TooManyFunctions") // The SPI/facade exposes independent operations on one interface.
internal class BackendSchedulerFacade(
    private val runtime: KmpWorkManagerRuntime,
    internal val nativeAdapter: NativeSchedulerBackend?,
    private val legacyCompatibility: Boolean
) : BackgroundTaskScheduler {
    private val operations get() = runtime.operations
    private val legacyRuntime get() = runtime as NativeFacadeRuntime

    override suspend fun enqueue(
        id: String, trigger: TaskTrigger, workerClassName: String, constraints: Constraints,
        inputJson: String?, policy: ExistingPolicy, tags: Set<String>, deadlineMs: Long?
    ): ScheduleResult {
        val request = BackendTaskRequest(id, trigger, workerClassName, inputJson, constraints, tags, deadlineMs, policy)
        if (legacyCompatibility) return legacyRuntime.legacyAsync { enqueueLegacy(request) }
        return when (val result = operations.enqueue(request)) {
            is BackendResult.Success -> ScheduleResult.ACCEPTED
            is BackendResult.Rejected -> when (result.reason) {
                RejectionReason.OS_POLICY -> ScheduleResult.REJECTED_OS_POLICY
                RejectionReason.QUOTA -> ScheduleResult.THROTTLED
                RejectionReason.DEADLINE_ALREADY_PASSED -> ScheduleResult.DEADLINE_ALREADY_PASSED
                else -> throw BackendRejectedException(result.reason, result.message)
            }
            is BackendResult.Unsupported ->
                throw UnsupportedBackendCapabilityException(result.capability, result.message)
            is BackendResult.Failure -> throw result.cause
        }
    }

    override fun cancel(id: String) =
        if (legacyCompatibility) legacyRuntime.legacySync { nativeScheduler.cancel(id) }
        else operations.cancel(id).valueOrThrow()

    /**
     * Runs a registered task right now, without touching its schedule.
     *
     * The backend owns the guarantee: an idle task starts, an immediate run that is already in
     * flight satisfies the request, and a scheduled execution that is in flight gets the one
     * pending follow-up of the task. The outcome says what became of the *request* - the work
     * itself is observed with [awaitExecution].
     */
    override suspend fun runNow(id: String): RunNowOutcome =
        operations.runNow(BackendRunNowRequest(id)).toRunNowOutcome()

    /**
     * Awaits the terminal outcome of one particular execution.
     *
     * An execution id the backend never issued - or one whose outcome was already pruned - comes
     * back as [ExecutionOutcome.Unknown] instead of waiting forever.
     */
    override suspend fun awaitExecution(executionId: ExecutionId): ExecutionOutcome =
        when (val result = operations.awaitExecution(executionId)) {
            is BackendResult.Success -> result.value
            is BackendResult.Unsupported -> throw UnsupportedBackendCapabilityException(
                result.capability,
                result.message
            )
            is BackendResult.Rejected -> ExecutionOutcome.Unknown
            is BackendResult.Failure -> throw result.cause
        }
    override fun cancelAll() =
        if (legacyCompatibility) legacyRuntime.legacySync { nativeScheduler.cancelAll() }
        else operations.cancelAll().valueOrThrow()
    override fun cancelByTag(tag: String) = operations.cancelByTag(tag).valueOrThrow()
    override fun cancelByWorkerClass(workerClassName: String) =
        operations.cancelByWorkerKey(workerClassName).valueOrThrow()
    override fun observeTaskState(id: String): Flow<TaskState> =
        if (legacyCompatibility) legacyRuntime.observeLegacy(id) else operations.observeTaskState(id).valueOrThrow()
    override suspend fun queryTasks(tags: Set<String>, workerClassNames: Set<String>, states: Set<TaskState.Kind>) =
        operations.queryTasks(BackendTaskQuery(tags, workerClassNames, states)).valueOrThrow()
    override suspend fun getExecutionHistory(limit: Int) = operations.getExecutionHistory(limit).valueOrThrow()
    override suspend fun clearExecutionHistory() = operations.clearExecutionHistory().valueOrThrow()
    override fun flushPendingProgress() {
        if (legacyCompatibility) legacyRuntime.legacySync { nativeScheduler.flushPendingProgress() }
        else operations.flushPendingProgress().valueOrThrow()
    }
    override fun beginWith(task: TaskRequest) = beginWith(listOf(task))
    override fun beginWith(tasks: List<TaskRequest>): TaskChain {
        if (!legacyCompatibility && !runtime.backendCapabilities.supports(BackendCapability.TASK_CHAINS)) {
            throw UnsupportedBackendCapabilityException(BackendCapability.TASK_CHAINS)
        }
        return TaskChain(this, tasks)
    }
    @OptIn(ExperimentalUuidApi::class)
    override suspend fun enqueueChain(chain: TaskChain, id: String?, policy: ExistingPolicy) {
        if (legacyCompatibility) {
            legacyRuntime.legacyAsync { enqueueLegacyChain(chain, id, policy) }
        } else {
            val request = BackendChainRequest(id ?: Uuid.random().toString(), chain.getSteps(), policy)
            operations.enqueueChain(request).valueOrThrow()
        }
    }
}
