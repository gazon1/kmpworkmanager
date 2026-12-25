package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendOperations
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.UnsupportedBackendCapabilityException
import dev.brewkits.kmpworkmanager.backend.toRunNowOutcome
import dev.brewkits.kmpworkmanager.backend.validateChainPolicy
import dev.brewkits.kmpworkmanager.backend.valueOrThrow
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskChain
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * A [BackgroundTaskScheduler] on top of the JVM backend.
 *
 * The scheduler SPI ([BackgroundTaskScheduler]) is the API the shared sample code and most
 * consumer code is written against; the backend SPI ([BackendOperations]) is what the JVM
 * backend actually implements. This class is the bridge between them, so a desktop JVM
 * consumer gets the same scheduler-shaped API the Android facade offers - but backed by the
 * in-process JVM backend.
 *
 * **What it does not promise.** The JVM backend runs inside the consumer's own process.
 * Nothing here survives the process: a task armed and then lost with the process never
 * runs, and no operating system wakes the process to run it later. Operations the backend
 * does not support come back as an explicit rejection, never as a silent success.
 *
 * ```kotlin
 * val runtime = BackendRuntime.create(backend = JvmBackend(), workerFactory = myFactory)
 * val scheduler = JvmTaskScheduler(runtime)
 * scheduler.enqueue(id = "sync", trigger = TaskTrigger.OneTime(), workerClassName = "SyncWorker")
 * ```
 */
@OptIn(InternalKmpWorkManagerApi::class)
// The scheduler SPI has many members; implementing all of them is the point of this class.
@Suppress("TooManyFunctions")
class JvmTaskScheduler(
    private val runtime: BackendRuntime
) : BackgroundTaskScheduler {

    private val operations: BackendOperations get() = runtime.operations

    override suspend fun enqueue(
        id: String,
        trigger: TaskTrigger,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String>,
        deadlineMs: Long?
    ): ScheduleResult {
        val result = operations.enqueue(
            BackendTaskRequest(
                id = id,
                trigger = trigger,
                workerKey = workerClassName,
                inputJson = inputJson,
                constraints = constraints,
                tags = tags,
                deadlineEpochMillis = deadlineMs,
                policy = policy
            )
        )
        return when (result) {
            is BackendResult.Success -> ScheduleResult.ACCEPTED
            is BackendResult.Rejected -> result.reason.toScheduleResult()
            is BackendResult.Unsupported -> {
                Logger.w(
                    LogTags.SCHEDULER,
                    "The JVM backend does not support ${result.capability} - the task '$id' was not scheduled"
                )
                ScheduleResult.REJECTED_OS_POLICY
            }
            is BackendResult.Failure -> {
                Logger.e(LogTags.SCHEDULER, "Scheduling '$id' failed", result.cause)
                ScheduleResult.REJECTED_OS_POLICY
            }
        }
    }

    override fun cancel(id: String) {
        report(operations.cancel(id), "cancel '$id'")
    }

    /**
     * Runs a registered task right now, without touching its schedule.
     *
     * The contract is the portable one: an idle task starts, an immediate run that is already
     * in flight satisfies the request, and a scheduled execution that is in flight gets the
     * one pending follow-up of the task. The outcome names the execution that satisfies the
     * request, so the caller can await *that* execution with [awaitExecution].
     */
    override suspend fun runNow(id: String): RunNowOutcome =
        operations.runNow(BackendRunNowRequest(id)).toRunNowOutcome()

    /**
     * Awaits the outcome of one execution.
     *
     * The outcomes of the JVM backend live in the process: they are gone when it exits. An
     * execution id the backend never issued - or one whose outcome was already pruned - comes
     * back as [ExecutionOutcome.Unknown] instead of waiting forever.
     */
    override suspend fun awaitExecution(executionId: ExecutionId): ExecutionOutcome =
        when (val result = operations.awaitExecution(executionId)) {
            is BackendResult.Success -> result.value
            is BackendResult.Unsupported -> throw UnsupportedBackendCapabilityException(
                result.capability, result.message
            )
            is BackendResult.Rejected -> ExecutionOutcome.Unknown
            is BackendResult.Failure -> throw result.cause
        }

    override fun cancelAll() {
        report(operations.cancelAll(), "cancelAll()")
    }

    override fun cancelByTag(tag: String) {
        report(operations.cancelByTag(tag), "cancelByTag('$tag')")
    }

    override fun cancelByWorkerClass(workerClassName: String) {
        report(operations.cancelByWorkerKey(workerClassName), "cancelByWorkerClass('$workerClassName')")
    }

    override fun beginWith(task: TaskRequest): TaskChain = TaskChain(this, listOf(task))

    override fun beginWith(tasks: List<TaskRequest>): TaskChain = TaskChain(this, tasks)

    override suspend fun enqueueChain(chain: TaskChain, id: String?, policy: ExistingPolicy) {
        validateChainPolicy(policy)?.valueOrThrow()
        val steps = chain.getSteps()
        val chainId = id ?: steps.firstOrNull()?.firstOrNull()?.let { "chain-${it.workerClassName}" } ?: "chain"
        report(
            operations.enqueueChain(BackendChainRequest(id = chainId, steps = steps, policy = policy)),
            "enqueueChain('$chainId')"
        )
    }

    override fun flushPendingProgress() {
        report(operations.flushPendingProgress(), "flushPendingProgress()")
    }

    override suspend fun getExecutionHistory(limit: Int): List<ExecutionRecord> =
        when (val result = operations.getExecutionHistory(limit)) {
            is BackendResult.Success -> result.value
            else -> {
                report(result, "getExecutionHistory()")
                emptyList()
            }
        }

    override suspend fun clearExecutionHistory() {
        report(operations.clearExecutionHistory(), "clearExecutionHistory()")
    }

    override fun observeTaskState(id: String): Flow<TaskState> =
        when (val result = operations.observeTaskState(id)) {
            is BackendResult.Success -> result.value
            else -> {
                report(result, "observeTaskState('$id')")
                flowOf(TaskState.Unknown)
            }
        }

    override suspend fun queryTasks(
        tags: Set<String>,
        workerClassNames: Set<String>,
        states: Set<TaskState.Kind>
    ): List<QueriedTask> =
        when (
            val result = operations.queryTasks(
                BackendTaskQuery(tags = tags, workerKeys = workerClassNames, states = states)
            )
        ) {
            is BackendResult.Success -> result.value
            else -> {
                report(result, "queryTasks()")
                emptyList()
            }
        }

    /** Logs a non-successful backend answer. A rejection is never reported as a success. */
    private fun report(result: BackendResult<*>, operation: String) {
        when (result) {
            is BackendResult.Success -> Unit
            is BackendResult.Rejected -> Logger.w(
                LogTags.SCHEDULER,
                "The JVM backend rejected $operation: ${result.reason}" +
                    (result.message?.let { " - $it" } ?: "")
            )
            is BackendResult.Unsupported -> Logger.w(
                LogTags.SCHEDULER,
                "The JVM backend does not support ${result.capability} - $operation did nothing"
            )
            is BackendResult.Failure -> Logger.e(LogTags.SCHEDULER, "$operation failed", result.cause)
        }
    }

    private fun RejectionReason.toScheduleResult(): ScheduleResult = when (this) {
        RejectionReason.DEADLINE_ALREADY_PASSED -> ScheduleResult.DEADLINE_ALREADY_PASSED
        RejectionReason.QUOTA -> ScheduleResult.THROTTLED
        // INVALID_REQUEST, OS_POLICY, STORAGE_UNAVAILABLE and BACKEND_NOT_READY all mean the
        // request was not accepted. The scheduler SPI has no finer vocabulary than that, and
        // inventing a success for any of them would be a lie.
        RejectionReason.INVALID_REQUEST,
        RejectionReason.OS_POLICY,
        RejectionReason.STORAGE_UNAVAILABLE,
        RejectionReason.BACKEND_NOT_READY,
        RejectionReason.UNKNOWN_TASK,
        // The work item is running: the request was not applied, and reporting a success
        // would be a lie. The scheduler SPI has no finer vocabulary for it.
        RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING -> ScheduleResult.REJECTED_OS_POLICY
    }
}

