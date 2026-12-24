package dev.brewkits.kmpworkmanager.background.data

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The WorkManager side of the executions: the work that runs them, the watcher that follows
 * a running work, and the outcome a finished work stands for.
 */
internal class NativeExecutionWork(
    private val workManager: WorkManager,
    private val outcomes: NativeOutcomeRegistry,
    private val slots: NativeExecutionSlots,
    private val scope: CoroutineScope,
    private val workData: NativeWorkDataBuilder
) {
    /**
     * Enqueues the one-time work that runs an execution.
     *
     * The work carries the identity of the execution in its input data, so the worker can
     * report the outcome under it and release the slot it occupies.
     */
    fun enqueue(taskId: String, task: RegisteredTask, executionId: String, origin: FollowUpOrigin) {
        workManager.enqueueUniqueWork(
            executionWorkName(taskId),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            buildRequest(taskId, task, executionId, origin)
        )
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
            workManager.getWorkInfoByIdFlow(workId).collect { info ->
                when {
                    // The work is gone: nobody will ever finish it.
                    info == null -> {
                        outcomes.publishDerived(executionId, ExecutionOutcome.Unknown)
                        return@collect
                    }
                    info.state.isFinished -> {
                        // The state of the work is a fallback: the report of the worker wins.
                        // The worker of an execution of this process reports it itself, so
                        // the state of the work is only read when nobody will report.
                        if (!outcomes.isOwned(executionId)) {
                            outcomes.publishDerived(executionId, info.toOutcome())
                        }
                        return@collect
                    }
                }
            }
        }
    }

    /** The outcome a finished work stands for. */
    fun outcomeOf(info: WorkInfo): ExecutionOutcome = info.toOutcome()

    /**
     * Starts the follow-up that waited for an execution that is over.
     *
     * The work it enqueues occupies the slot of the task again, so the follow-up does not
     * overlap with the execution it waited for.
     *
     * [isCurrent] tells whether the reservation is still the one that belongs to the
     * registration of the task; it is asked once more right before the work is handed to
     * WorkManager, so that a follow-up of a replaced generation cannot start in between.
     *
     * Returns true when the work was handed to WorkManager.
     */
    fun startFollowUp(taskId: String, followUp: PersistedFollowUp, isCurrent: () -> Boolean): Boolean {
        outcomes.markKnown(followUp.executionId)
        if (!isCurrent()) {
            // The registration was replaced while the follow-up was waiting: it must not
            // run the payload of a registration that is gone.
            outcomes.publish(followUp.executionId, ExecutionOutcome.Cancelled)
            return false
        }
        val task = followUp.task.toRegisteredTask()
        val deadline = task.deadlineMs
        if (deadline != null && deadline < System.currentTimeMillis()) {
            // The follow-up is stale: it must not start. Its waiter learns that it was
            // skipped instead of waiting for an execution that will never happen.
            outcomes.publish(followUp.executionId, ExecutionOutcome.Skipped("The deadline of the follow-up passed"))
            return false
        }
        try {
            // The last look before the work is handed to WorkManager: a registration that
            // was replaced in the meantime must not get its payload executed.
            if (!isCurrent()) {
                outcomes.publish(followUp.executionId, ExecutionOutcome.Cancelled)
                return false
            }
            enqueue(taskId, task, followUp.executionId, followUp.origin)
            slots.occupy(taskId, followUp.executionId, immediate = followUp.origin == FollowUpOrigin.RUN_NOW)
            return true
        } catch (cause: IllegalStateException) {
            failFollowUp(followUp, cause)
        } catch (cause: IllegalArgumentException) {
            failFollowUp(followUp, cause)
        }
        return false
    }

    private fun failFollowUp(followUp: PersistedFollowUp, cause: Exception) {
        Logger.e(LogTags.SCHEDULER, "Could not start the follow-up of the task", cause)
        outcomes.publish(followUp.executionId, ExecutionOutcome.Failed(cause.message, cause))
    }

    /**
     * Cancels the work of an execution.
     *
     * The identity of an execution is the id of its work, so the work of a dropped follow-up
     * is reached by its id. A work that was never handed to WorkManager is not an error: it
     * has nothing to cancel.
     */
    fun cancel(executionId: String) {
        val workId = runCatching { UUID.fromString(executionId) }.getOrNull() ?: return
        runCatching { workManager.cancelWorkById(workId) }
            .onFailure { cause ->
                Logger.w(LogTags.SCHEDULER, "Could not cancel the work of the execution: " + cause.message)
            }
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
