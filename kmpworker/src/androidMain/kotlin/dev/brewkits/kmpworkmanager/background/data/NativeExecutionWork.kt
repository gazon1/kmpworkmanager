package dev.brewkits.kmpworkmanager.background.data

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The WorkManager side of the executions: the work that runs them, the watcher that follows
 * a running work, and the outcome a finished work stands for.
 */
internal class NativeExecutionWork(
    private val workManager: WorkManager,
    private val outcomes: NativeOutcomeRegistry,
    private val scope: CoroutineScope,
    private val workData: NativeWorkDataBuilder
) {
    /**
     * Enqueues the one-time work that runs an execution.
     *
     * The work carries the identity of the execution in its input data, so the worker can
     * report the outcome under it and release the slot it occupies.
     *
     * The operation is what confirms that WorkManager has taken the work: a reservation that
     * waits for this work may only be removed once the operation has succeeded.
     */
    fun enqueue(taskId: String, task: RegisteredTask, executionId: String, origin: FollowUpOrigin): Operation {
        // The seam the tests use to make WorkManager refuse the work.
        refuseWork?.invoke()
        return enqueueWork(executionWorkName(taskId), buildRequest(taskId, task, executionId, origin))
    }

    /** Allows testing an ambiguous WorkManager acknowledgement for a submitted request. */
    internal var enqueueWork: (String, OneTimeWorkRequest) -> Operation = { name, request ->
        workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /**
     * A seam for the tests: it is called right before the work is handed to WorkManager.
     *
     * A test uses it to make WorkManager refuse the work, the way a rejected request or a
     * full disk would.
     */
    internal var refuseWork: (() -> Unit)? = null

    /** Allows testing a failed WorkManager lookup before the recovery attempt completes. */
    internal var refuseLookup: ((UUID) -> Unit)? = null

    suspend fun findWork(executionId: UUID): WorkInfo? {
        refuseLookup?.invoke(executionId)
        return workManager.getWorkInfoById(executionId).await()
    }

    // Cancelling an await cannot prove that WorkManager stopped enqueuing.
    suspend fun awaitAcknowledgement(operation: Operation) = withContext(NonCancellable) { operation.result.await() }

    /** A failed acknowledgement may still have committed the work under this execution ID. */
    @Suppress("TooGenericExceptionCaught") // WorkManager propagates failures from its database executor.
    suspend fun acknowledgeImmediate(executionId: String, operation: Operation): Result<WorkInfo?> {
        val failure = try {
            awaitAcknowledgement(operation)
            return Result.success(null)
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            IllegalStateException("WorkManager cancelled the enqueue", cause)
        } catch (cause: Exception) {
            currentCoroutineContext().ensureActive()
            cause
        }
        val workId = UUID.fromString(executionId)
        var retryDelay = INITIAL_WORK_MANAGER_RETRY_MS
        while (true) {
            val lookup = runCatching { findWork(workId) }
            lookup.getOrNull()?.let { return Result.success(it) }
            if (outcomes.isOwned(executionId) || outcomes.outcomeOf(executionId) != null) {
                return Result.success(null)
            }
            if (lookup.isSuccess) return Result.failure(failure)
            delay(retryDelay)
            retryDelay = nextWorkManagerRetryDelay(retryDelay)
        }
    }

    @Suppress("TooGenericExceptionCaught") // WorkManager forwards failures from its database executor.
    suspend fun whenFinished(workId: UUID, complete: suspend () -> Unit) {
        // The worker reports before WorkManager records the result. Wait outside the
        // worker so APPEND_OR_REPLACE sees a failed prerequisite and can drop it.
        val finished = try {
            findWork(workId)?.state?.isFinished != false
        } catch (cause: Exception) {
            currentCoroutineContext().ensureActive()
            Logger.w(LogTags.SCHEDULER, "Could not inspect predecessor $workId: " + cause.message)
            false
        }
        if (finished) {
            complete()
        } else {
            scope.launch {
                var waitMillis = INITIAL_WORK_MANAGER_RETRY_MS
                workManager.getWorkInfoByIdFlow(workId)
                    .retryWhen { cause, _ ->
                        if (cause !is Exception || cause is CancellationException) return@retryWhen false
                        delay(waitMillis)
                        waitMillis = nextWorkManagerRetryDelay(waitMillis)
                        true
                    }
                    .first { it == null || it.state.isFinished }
                complete()
            }
        }
    }

    /**
     * The work request of an execution.
     *
     * An execution is a work of the same kind as a scheduled task, and it is built the same
     * way: the payload of the task, its constraints and its backoff are the ones the task
     * was registered with. A run-now request and the follow-up of a task therefore run under
     * the same conditions as the task itself - and a payload that does not fit into the
     * WorkManager budget is spilled to a file, exactly as it is for a scheduled task.
     */
    internal fun buildRequest(
        taskId: String,
        task: RegisteredTask,
        executionId: String,
        origin: FollowUpOrigin
    ): OneTimeWorkRequest {
        val workId = UUID.fromString(executionId)
        val builder = if (task.constraints.isHeavyTask) {
            OneTimeWorkRequestBuilder<KmpHeavyWorker>()
        } else {
            OneTimeWorkRequestBuilder<KmpWorker>()
        }
        builder.setId(workId)
            .setInputData(
                workData.build(
                    taskId = taskId,
                    workerClassName = task.workerClassName,
                    inputJson = task.inputJson,
                    maxRetries = task.constraints.maxRetries,
                    deadlineMs = task.deadlineMs,
                    executionId = executionId,
                    runNow = origin == FollowUpOrigin.RUN_NOW,
                    // The overflow file of an execution is filed under its own key: it must
                    // not replace the overflow file of the scheduled work of the same task.
                    // The key starts with the id of the task, so that a cancel of the task
                    // deletes it together with the other overflow files of that task.
                    overflowKey = taskId + OverflowFileRegistry.KEY_SEPARATOR + executionId
                )
            )
            .setConstraints(workData.buildConstraints(task.constraints))
            .setBackoffCriteria(
                workData.backoffPolicy(task.constraints),
                workData.backoffDelayMs(task.constraints),
                TimeUnit.MILLISECONDS
            )
            .addTag(NativeTaskScheduler.TAG_KMP_TASK)
            .addTag("id-" + taskId)
            .addTag("worker-" + task.workerClassName)
        task.tags.forEach { builder.addTag("user-" + it) }
        return builder.build()
    }

    /** Follows the WorkManager work of an execution and publishes its outcome. */
    fun watch(executionId: String, workId: UUID) {
        val alreadyWatched = !outcomes.markWatched(executionId)
        if (alreadyWatched) return
        scope.launch {
            // The watcher follows the work until it is over: a work that reaches a terminal
            // state - or a work that is gone - is the end of it. A watcher that never ends
            // would keep the identity of every execution it ever watched, and a long-lived
            // process would accumulate them all.
            val info = workManager.getWorkInfoByIdFlow(workId)
                .first { it == null || it.state.isFinished }
            when {
                // The work is gone: nobody will ever finish it. The cancellation of the
                // execution is the one exception: the coordinator confirmed it, and it
                // publishes the outcome itself.
                info == null -> if (!outcomes.isCancelled(executionId)) {
                    outcomes.publishDerived(executionId, ExecutionOutcome.Unknown)
                }
                // The state of the work is a fallback: the report of the worker wins.
                // The worker of an execution of this process reports it itself, so
                // the state of the work is only read when nobody will report.
                !outcomes.isOwned(executionId) -> outcomes.publishDerived(executionId, info.toOutcome())
            }
        }
    }

    /** The outcome a finished work stands for. */
    fun outcomeOf(info: WorkInfo): ExecutionOutcome = info.toOutcome()

    /**
     * Cancels the work of an execution.
     *
     * The identity of an execution is the id of its work, so the work of a dropped follow-up
     * is reached by its id. A work that was never handed to WorkManager is not an error: it
     * has nothing to cancel.
     */
    fun cancel(executionId: String): Operation? {
        val workId = runCatching { UUID.fromString(executionId) }.getOrNull() ?: return null
        return runCatching { workManager.cancelWorkById(workId) }
            .onFailure { cause ->
                Logger.w(LogTags.SCHEDULER, "Could not cancel the work of the execution: " + cause.message)
            }
            .getOrNull()
    }

    /** Requests cancellation and checks for a terminal cancellation without waiting for WorkManager. */
    fun cancelAndCheck(executionId: String): Boolean {
        cancel(executionId)
        return runCatching {
            val info = workManager.getWorkInfoById(UUID.fromString(executionId))
            info.isDone && info.get()?.state == WorkInfo.State.CANCELLED
        }.getOrDefault(false)
    }

    private fun WorkInfo.toOutcome(): ExecutionOutcome = when (state) {
        WorkInfo.State.SUCCEEDED -> ExecutionOutcome.Succeeded(null)
        WorkInfo.State.FAILED -> ExecutionOutcome.Failed(null)
        WorkInfo.State.CANCELLED -> ExecutionOutcome.Cancelled
        // Not terminal: the caller does not get an answer for a running execution here.
        WorkInfo.State.ENQUEUED,
        WorkInfo.State.RUNNING,
        WorkInfo.State.BLOCKED -> ExecutionOutcome.Unknown
    }

    companion object {
        /** The unique work name under which the executions of a task run. */
        fun executionWorkName(taskId: String): String = "kmp-execution:" + taskId
    }
}

internal const val INITIAL_WORK_MANAGER_RETRY_MS = 1_000L
private const val MAX_WORK_MANAGER_RETRY_MS = 30_000L

internal fun nextWorkManagerRetryDelay(waitMillis: Long): Long =
    (waitMillis * 2).coerceAtMost(MAX_WORK_MANAGER_RETRY_MS)
