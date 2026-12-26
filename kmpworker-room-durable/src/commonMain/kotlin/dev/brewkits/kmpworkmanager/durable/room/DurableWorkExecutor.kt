@file:Suppress("TooGenericExceptionCaught")

package dev.brewkits.kmpworkmanager.durable.room

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** One worker of a chain stage. */
internal data class WorkStep(
    val workerKey: String,
    val inputJson: String?,
    val constraints: Constraints,
    val deadlineMs: Long?,
    val mergeOutputFromPreviousStep: Boolean,
    val isIdempotent: Boolean
)

/** The runtime plan of one persisted work item. */
internal data class WorkPlan(
    val id: String,
    val singleWorkerKey: String?,
    val singleInputJson: String?,
    val deadlineEpochMillis: Long?,
    val stages: List<List<WorkStep>>,
    val firstStepIndex: Int,
    val previousOutput: JsonObject?
)

internal data class DurableExecutionOutcome(
    val result: WorkerResult,
    val failedStep: Int? = null,
    val completedSteps: Int? = null,
    val status: ExecutionStatus? = null,
    val errorMessage: String? = null,
    val retries: Int? = null
)

internal sealed interface WorkProgress {
    data class StageStarted(val stageIndex: Int) : WorkProgress
    data class StageCompleted(val completedStages: Int, val output: JsonObject?) : WorkProgress
}

private data class WorkerOutcome(
    val result: WorkerResult,
    val retries: Int,
    val deadlineExceeded: Boolean = false
)

/**
 * The worker execution and chain orchestration policy of the durable backend.
 *
 * It is the same policy the in-process JVM backend and the shipped db-scheduler backend run:
 * retry decision, backoff, parallel workers of one stage, sequential stages, deadline skipping
 * and output merging. It knows nothing about tables, leases or transactions.
 */
internal class DurableWorkExecutor(
    private val runner: suspend (taskId: String, workerKey: String, inputJson: String?, attempt: Int) -> WorkerResult,
    private val clock: DurableClock,
    private val logger: BackendLogger,
    private val defaultMaxRetries: Int
) {
    suspend fun execute(
        plan: WorkPlan,
        attempt: Int,
        onProgress: suspend (WorkProgress) -> Unit = {}
    ): DurableExecutionOutcome = try {
        val singleKey = plan.singleWorkerKey
        if (singleKey != null) {
            val result = runner(plan.id, singleKey, plan.singleInputJson, attempt)
            if (result is WorkerResult.Success) {
                onProgress(WorkProgress.StageCompleted(1, result.data))
            }
            DurableExecutionOutcome(result)
        } else {
            runChain(plan, onProgress)
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Throwable) {
        log(Logger.Level.ERROR, "Task ${plan.id} failed", cause)
        DurableExecutionOutcome(WorkerResult.Failure(cause.message ?: "Task ${plan.id} failed"))
    }

    private suspend fun runChain(
        plan: WorkPlan,
        onProgress: suspend (WorkProgress) -> Unit
    ): DurableExecutionOutcome {
        var previousOutput: JsonObject? = plan.previousOutput
        var retries = 0
        plan.stages.forEachIndexed { index, stage ->
            val stageIndex = plan.firstStepIndex + index
            val runnable = stage.filterNot { isExpired(it.deadlineMs) }
            val skipped = stage.size - runnable.size
            if (runnable.isNotEmpty()) {
                onProgress(WorkProgress.StageStarted(stageIndex))
            }
            val outcomes = runStage(plan, runnable, previousOutput)
            retries += outcomes.sumOf { it.retries }
            if (outcomes.any { it.deadlineExceeded }) {
                return deadlineOutcome(stageIndex, retries)
            }
            val failure = outcomes.firstOrNull { it.result is WorkerResult.Failure }
            if (failure != null) {
                val failed = failure.result as WorkerResult.Failure
                return DurableExecutionOutcome(
                    WorkerResult.Failure(failed.message),
                    failedStep = stageIndex,
                    completedSteps = stageIndex,
                    retries = retries
                )
            }
            if (skipped > 0) {
                return deadlineOutcome(stageIndex, retries)
            }
            previousOutput = outcomes
                .mapNotNull { (it.result as? WorkerResult.Success)?.data }
                .firstOrNull()
            onProgress(WorkProgress.StageCompleted(stageIndex + 1, previousOutput))
        }
        return DurableExecutionOutcome(
            WorkerResult.Success("Chain ${plan.id} completed"),
            completedSteps = plan.firstStepIndex + plan.stages.size,
            retries = retries
        )
    }

    private fun deadlineOutcome(index: Int, retries: Int) = DurableExecutionOutcome(
        WorkerResult.Failure("Deadline exceeded"),
        status = ExecutionStatus.SKIPPED,
        completedSteps = index,
        errorMessage = "Deadline exceeded",
        retries = retries
    )

    private suspend fun runStage(
        plan: WorkPlan,
        stage: List<WorkStep>,
        previousOutput: JsonObject?
    ): List<WorkerOutcome> = if (stage.isEmpty()) {
        emptyList()
    } else {
        supervisorScope {
            stage.map { step ->
                async {
                    val input = if (step.mergeOutputFromPreviousStep) {
                        mergeJson(step.inputJson, previousOutput)
                    } else {
                        step.inputJson
                    }
                    runChainWorker(plan.id, step, input)
                }
            }.awaitAll()
        }
    }

    private suspend fun runChainWorker(chainId: String, step: WorkStep, input: String?): WorkerOutcome {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (isExpired(step.deadlineMs)) {
                return WorkerOutcome(WorkerResult.Failure("Deadline exceeded"), attempt, deadlineExceeded = true)
            }
            val result = try {
                runner(chainId, step.workerKey, input, attempt)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                log(Logger.Level.ERROR, "Worker ${step.workerKey} of chain $chainId failed", cause)
                WorkerResult.Failure(cause.message ?: "Worker ${step.workerKey} failed")
            }
            currentCoroutineContext().ensureActive()
            when (result) {
                is WorkerResult.Success -> return WorkerOutcome(result, attempt)
                is WorkerResult.Failure -> {
                    if (!result.shouldRetry || !canRetry(step.constraints, attempt, null)) {
                        return WorkerOutcome(result, attempt)
                    }
                    delay(backoffDelay(step.constraints, attempt))
                    attempt++
                }
                is WorkerResult.Retry -> {
                    if (!canRetry(step.constraints, attempt, result.attemptCap)) {
                        return WorkerOutcome(WorkerResult.Failure(result.reason), attempt)
                    }
                    delay(result.delayMs ?: backoffDelay(step.constraints, attempt))
                    attempt++
                }
            }
        }
    }

    private fun mergeJson(base: String?, overlay: JsonObject?): String? {
        val baseObject = base?.let { text ->
            val element = Json.parseToJsonElement(text)
            require(element is JsonObject) {
                "The input of a step that merges the previous output has to be a JSON object"
            }
            element
        } ?: JsonObject(emptyMap())
        if (overlay == null) return base
        return JsonObject(baseObject + overlay).toString()
    }

    fun isExpired(deadlineEpochMillis: Long?): Boolean =
        deadlineEpochMillis != null && clock.nowMillis() >= deadlineEpochMillis

    fun canRetry(constraints: Constraints, attempt: Int, attemptCap: Int?): Boolean {
        val maxAttempts = attemptCap ?: if (constraints.maxRetries >= 0) {
            constraints.maxRetries + 1
        } else {
            defaultMaxRetries + 1
        }
        return attempt + 1 < maxAttempts
    }

    fun backoffDelay(constraints: Constraints, attempt: Int): Long {
        val base = constraints.backoffDelayMs.coerceAtLeast(0)
        val delay = when (constraints.backoffPolicy) {
            BackoffPolicy.LINEAR -> saturatingMultiply(base, attempt + 1L)
            BackoffPolicy.EXPONENTIAL ->
                saturatingMultiply(base, 1L shl attempt.coerceAtMost(MAX_BACKOFF_SHIFT))
        }
        return delay.coerceAtMost(MAX_BACKOFF_DELAY_MS)
    }

    private fun log(level: Logger.Level, message: String, cause: Throwable? = null) {
        logger.log(level, TAG, message, cause)
    }

    companion object {
        const val MAX_BACKOFF_DELAY_MS: Long = 6 * 60 * 60 * 1000L
        const val MAX_BACKOFF_SHIFT: Int = 16
        private const val TAG = "KmpWorkManagerRoomDurable"

        private fun saturatingMultiply(a: Long, b: Long): Long = when {
            a <= 0L || b <= 0L -> 0L
            a > Long.MAX_VALUE / b -> Long.MAX_VALUE
            else -> a * b
        }
    }
}
