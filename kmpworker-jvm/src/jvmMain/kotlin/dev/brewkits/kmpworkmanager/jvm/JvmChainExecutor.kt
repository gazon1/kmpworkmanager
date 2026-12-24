package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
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

/**
 * The execution of a chain: the steps run in order, the workers of one step in parallel.
 *
 * Every worker is retried on its own, so a worker that asks for a retry does not make the
 * workers that already succeeded run again. A step whose worker was past its deadline is
 * skipped, and the steps that depend on it do not run.
 */
internal class JvmChainExecutor(
    private val runner: JvmTaskRunner,
    private val logger: BackendLogger,
    private val policy: JvmExecutionPolicy
) {
    /**
     * Runs the chain steps in order.
     *
     * The chain that failed is reported with the step it failed in, not with its first step:
     * a chain that breaks in its third step has two completed steps, and the history has to
     * say so.
     */
    suspend fun run(plan: JvmChainPlan): RunOutcome {
        var previousOutput: JsonObject? = null
        var retries = 0
        plan.steps.forEachIndexed { index, stage ->
            // Which workers of this stage may still start? A worker whose deadline has passed
            // must not run at all - but the others of the same stage still may.
            val runnable = stage.filterNot { policy.isExpired(it.deadlineMs) }
            val skipped = stage.size - runnable.size
            val outcomes = runStage(plan, runnable, previousOutput)
            retries += outcomes.sumOf { it.retries }
            if (outcomes.any { it.deadlineExceeded }) {
                // A worker of this stage got past its deadline while it was retrying: it is
                // skipped, not failed, and the stages that depend on it do not run either.
                return deadlineOutcome(index, retries)
            }
            val failure = outcomes.firstOrNull { it.result is WorkerResult.Failure }
            if (failure != null) {
                val failed = failure.result as WorkerResult.Failure
                return RunOutcome(
                    WorkerResult.Failure(failed.message),
                    failedStep = index,
                    completedSteps = index,
                    retries = retries
                )
            }
            if (skipped > 0) {
                // A worker of this stage was past its deadline: the stage did not complete,
                // and the steps that depend on it must not run either.
                return deadlineOutcome(index, retries)
            }
            previousOutput = outcomes
                .mapNotNull { (it.result as? WorkerResult.Success)?.data }
                .firstOrNull()
        }
        return RunOutcome(
            WorkerResult.Success("Chain " + plan.id + " completed"),
            completedSteps = plan.steps.size,
            retries = retries
        )
    }

    /**
     * The outcome of a chain that stops at a deadline.
     *
     * A worker that was past its deadline is skipped, not failed: the chain ends with
     * [ExecutionStatus.SKIPPED], and the steps that depend on it do not run.
     */
    private fun deadlineOutcome(index: Int, retries: Int) = RunOutcome(
        WorkerResult.Failure("Deadline exceeded"),
        status = ExecutionStatus.SKIPPED,
        completedSteps = index,
        errorMessage = "Deadline exceeded",
        retries = retries
    )

    /** Runs the workers of one stage in parallel and returns their outcomes. */
    private suspend fun runStage(
        plan: JvmChainPlan,
        stage: List<JvmChainStep>,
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

    /**
     * Runs one worker of a chain step, retrying that worker alone.
     *
     * The retry lives here and not around the whole chain: a worker that asks for a retry
     * must not make the workers that already succeeded - in an earlier stage or next to it in
     * this one - run again. Their side effects are not supposed to happen twice.
     */
    private suspend fun runChainWorker(chainId: String, step: JvmChainStep, input: String?): WorkerOutcome {
        var attempt = 0
        while (true) {
            // A cancelled chain starts no further attempt - not even when the worker
            // swallowed the cancellation and asked for a retry.
            currentCoroutineContext().ensureActive()
            // The deadline belongs to this worker, and it is checked before every attempt:
            // a backoff that ends after the deadline must not produce a stale run.
            if (policy.isExpired(step.deadlineMs)) {
                return WorkerOutcome(WorkerResult.Failure("Deadline exceeded"), attempt, deadlineExceeded = true)
            }
            val result = try {
                runner.run(chainId, step.workerKey, input, attempt)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: @Suppress("TooGenericExceptionCaught") Exception) {
                // The exception belongs to this worker: the chain has to report the step it
                // happened in, not the first step of the chain.
                logger.log(
                    Logger.Level.ERROR,
                    JvmTaskEngine.TAG,
                    "Worker " + step.workerKey + " of chain " + chainId + " failed",
                    cause
                )
                WorkerResult.Failure(cause.message ?: "Worker " + step.workerKey + " failed")
            }
            // The worker may have swallowed the cancellation and returned an ordinary result.
            // The chain is over either way: nothing it returns is published and no further
            // attempt starts.
            currentCoroutineContext().ensureActive()
            when (result) {
                is WorkerResult.Success -> return WorkerOutcome(result, attempt)

                is WorkerResult.Failure -> {
                    // The legacy retry hint is honoured: a worker that says so is retried
                    // with its own policy.
                    if (!result.shouldRetry || !policy.canRetry(step.constraints, attempt, null)) {
                        return WorkerOutcome(result, attempt)
                    }
                    delay(policy.backoffDelay(step.constraints, attempt))
                    attempt++
                }

                is WorkerResult.Retry -> {
                    if (!policy.canRetry(step.constraints, attempt, result.attemptCap)) {
                        // The worker asked for a retry the policy does not allow: the chain
                        // reports the failure it is.
                        return WorkerOutcome(WorkerResult.Failure(result.reason), attempt)
                    }
                    delay(result.delayMs ?: policy.backoffDelay(step.constraints, attempt))
                    attempt++
                }
            }
        }
    }

    /**
     * Merges the output of the previous step into the input of this one.
     *
     * The input has to be a JSON object. A malformed input - or one that is not an object at
     * all - would silently become an empty object and the caller's data would be lost without
     * a word. Such a request is refused at the boundary of the backend, before a single
     * worker is armed; this is the backstop, and it fails loudly instead of quietly dropping
     * the data.
     */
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
}
