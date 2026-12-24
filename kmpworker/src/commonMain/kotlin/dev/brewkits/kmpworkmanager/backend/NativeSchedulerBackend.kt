package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowRejection
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskChain
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger

/** Internal adapter over the existing native engines. The legacy facade preserves their
 * historical behavior, while SPI requests are validated against the documented contract. */
@Suppress("TooManyFunctions") // The SPI/facade exposes independent operations on one interface.
internal class NativeSchedulerBackend(
    override val descriptor: BackendDescriptor,
    override val capabilities: BackendCapabilities,
    private val schedulerProvider: () -> BackgroundTaskScheduler,
    private val onClose: suspend () -> Unit,
    private val taskLimitation: (BackendTaskRequest) -> BackendResult.Unsupported? = { null },
    private val chainLimitation: (BackendChainRequest) -> BackendResult.Unsupported? = { null },
    private val cancelLimitation: (String) -> BackendResult.Unsupported? = { null },
    private val observationLimitation: (String) -> BackendResult.Unsupported? = { null },
    private val flushProgress: (() -> Unit)? = null
) : PlatformBackend {
    internal val nativeScheduler: BackgroundTaskScheduler get() = schedulerProvider()

    override fun start(context: BackendContext) {
        // The existing executors own native worker registration and callbacks in v1.
        // Their platform registries are initialized before this adapter is started.
    }

    private fun unsupported(required: Set<BackendCapability>): BackendResult.Unsupported? =
        required.firstOrNull { !capabilities.supports(it) }?.let { BackendResult.Unsupported(it) }

    private inline fun <T> operation(capability: BackendCapability, action: () -> T): BackendResult<T> =
        unsupported(setOf(capability)) ?: capture { BackendResult.Success(action()) }

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        unsupported(request.requiredCapabilities())?.let { return it }
        validateRequest(request.id, request.workerKey, request.tags)?.let { return it }
        if (request.trigger is TaskTrigger.Periodic && request.deadlineEpochMillis != null) {
            return BackendResult.Unsupported(
                BackendCapability.TASK_DEADLINE, "Periodic work does not support a deadline"
            )
        }
        taskLimitation(request)?.let { return it }
        val window = request.trigger as? TaskTrigger.Windowed
        val deadline = request.deadlineEpochMillis
        val normalized = if (window != null && deadline != null) {
            request.copy(deadlineEpochMillis = minOf(deadline, window.latest))
        } else request
        return capture {
            when (enqueueLegacy(normalized)) {
                ScheduleResult.ACCEPTED -> BackendResult.Success(ScheduleReceipt(request.id))
                ScheduleResult.REJECTED_OS_POLICY -> BackendResult.Rejected(RejectionReason.OS_POLICY)
                ScheduleResult.DEADLINE_ALREADY_PASSED ->
                    BackendResult.Rejected(RejectionReason.DEADLINE_ALREADY_PASSED)
                ScheduleResult.THROTTLED -> BackendResult.Rejected(RejectionReason.QUOTA)
            }
        }
    }

    internal suspend fun enqueueLegacy(request: BackendTaskRequest): ScheduleResult = nativeScheduler.enqueue(
        request.id, request.trigger, request.workerKey, request.constraints, request.inputJson,
        request.policy, request.tags, request.deadlineEpochMillis
    )

    override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> {
        unsupported(request.requiredCapabilities())?.let { return it }
        validateChainRequest(request)?.let { return it }
        chainLimitation(request)?.let { return it }
        return capture {
            val chain = TaskChain(nativeScheduler, request.steps.first())
            request.steps.drop(1).forEach { chain.then(it) }
            enqueueLegacyChain(chain, request.id, request.policy)
            BackendResult.Success(ScheduleReceipt(request.id))
        }
    }

    /**
     * Starts a registered task right now, without touching its schedule.
     *
     * The native engines own the guarantee - the one pending follow-up of a task, the
     * coalescing of repeated requests and the exclusion of two executions of the same
     * identity. This adapter only translates the answer into the SPI vocabulary.
     */
    override suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> {
        unsupported(setOf(BackendCapability.IMMEDIATE_EXECUTION))?.let { return it }
        if (request.id.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "The task id must not be blank")
        }
        return capture {
            when (val outcome = nativeScheduler.runNow(request.id)) {
                is RunNowOutcome.Started -> BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.STARTED, outcome.executionId)
                )
                is RunNowOutcome.Coalesced -> BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.COALESCED, outcome.executionId)
                )
                is RunNowOutcome.Queued -> BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.QUEUED, outcome.executionId)
                )
                is RunNowOutcome.UnknownTask -> BackendResult.Rejected(
                    RejectionReason.UNKNOWN_TASK,
                    "No task registered with id '${request.id}'"
                )
                is RunNowOutcome.Rejected -> BackendResult.Rejected(
                    outcome.reason.toRejectionReason(),
                    outcome.message
                )
            }
        }
    }

    /**
     * Awaits the terminal outcome of one execution of a native engine.
     *
     * The Android engine can reattach to an execution after a process recreation, as long as
     * WorkManager still knows the work; an execution id it never issued comes back as
     * [ExecutionOutcome.Unknown].
     */
    override suspend fun awaitExecution(executionId: ExecutionId): BackendResult<ExecutionOutcome> {
        unsupported(setOf(BackendCapability.EXECUTION_OUTCOME_OBSERVATION))?.let { return it }
        return capture { BackendResult.Success(nativeScheduler.awaitExecution(executionId)) }
    }

    /** The public rejection vocabulary mapped back onto the SPI one. */
    private fun RunNowRejection.toRejectionReason(): RejectionReason = when (this) {
        RunNowRejection.INVALID_REQUEST -> RejectionReason.INVALID_REQUEST
        RunNowRejection.DEADLINE_ALREADY_PASSED -> RejectionReason.DEADLINE_ALREADY_PASSED
        RunNowRejection.BACKEND_CLOSED -> RejectionReason.BACKEND_NOT_READY
        RunNowRejection.UNSUPPORTED -> RejectionReason.OS_POLICY
        RunNowRejection.CHAIN_ID -> RejectionReason.INVALID_REQUEST
    }

    internal suspend fun enqueueLegacyChain(chain: TaskChain, id: String?, policy: ExistingPolicy) =
        nativeScheduler.enqueueChain(chain, id, policy)

    override fun cancel(id: String): BackendResult<Unit> =
        unsupported(setOf(BackendCapability.TASK_CANCELLATION)) ?: capture {
            cancelLimitation(id) ?: BackendResult.Success(nativeScheduler.cancel(id))
        }
    override fun cancelByTag(tag: String) = operation(BackendCapability.TAG_CANCELLATION) {
        nativeScheduler.cancelByTag(tag)
    }
    override fun cancelByWorkerKey(workerKey: String) = operation(BackendCapability.WORKER_TYPE_CANCELLATION) {
        nativeScheduler.cancelByWorkerClass(workerKey)
    }
    override fun observeTaskState(id: String): BackendResult<kotlinx.coroutines.flow.Flow<TaskState>> =
        unsupported(setOf(BackendCapability.TASK_STATE_OBSERVATION)) ?: capture {
            observationLimitation(id) ?: BackendResult.Success(nativeScheduler.observeTaskState(id))
        }
    override suspend fun queryTasks(query: BackendTaskQuery) = operation(BackendCapability.TASK_QUERY) {
        nativeScheduler.queryTasks(query.tags, query.workerKeys, query.states)
    }
    override suspend fun getExecutionHistory(limit: Int) = operation(BackendCapability.EXECUTION_HISTORY) {
        nativeScheduler.getExecutionHistory(limit)
    }
    override suspend fun clearExecutionHistory() = operation(BackendCapability.EXECUTION_HISTORY) {
        nativeScheduler.clearExecutionHistory()
    }
    override fun flushPendingProgress() = operation(BackendCapability.CHAIN_PROGRESS) {
        flushProgress?.invoke() ?: nativeScheduler.flushPendingProgress()
    }
    override suspend fun close() = onClose()
}
