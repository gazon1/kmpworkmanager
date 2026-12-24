@file:OptIn(InternalKmpWorkManagerApi::class)

package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.Logger
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The worker execution and chain orchestration policy of the JVM backend.
 *
 * This is the part of the backend that **does not** depend on how the work was scheduled. The
 * in-process driver runs it from a coroutine, the durable driver runs it from the scheduler's
 * worker thread - and both of them must produce the very same behaviour:
 *
 * - the same retry decision ([canRetry]) and the same backoff ([backoffDelay]);
 * - the same chain orchestration: the steps run in order, the workers of one step run in
 *   parallel, and a worker that asks for a retry is retried on its own - the chain is not run
 *   again from its first step;
 * - the same deadline handling: work that is past its deadline is skipped, not failed;
 * - the same output merging between two steps.
 *
 * The executor knows nothing about timers, tables or leases. It is handed a decoded plan and
 * runs it.
 */
@InternalKmpWorkManagerApi
class JvmWorkExecutor(
    private val runner: JvmTaskRunner,
    private val clock: Clock,
    private val logger: BackendLogger,
    private val defaultMaxRetries: Int = DEFAULT_MAX_RETRIES
) {

    /**
     * Runs the work behind [plan] once, converting a throw into a failure result.
     *
     * A throw here must not reach the driver's loop: the loop would die and the task would be
     * dead for the rest of the session with no trace anywhere.
     */
    suspend fun execute(
        plan: JvmTaskPlan,
        attempt: Int,
        /**
         * Called after every chain stage that completed successfully.
         *
         * The callback receives the number of stages that are done - 1 after the first stage, 2
         * after the second one and so on. The durable backend uses it to persist the chain
         * checkpoint, so that a chain that is recovered after a process death continues instead of
         * running from its first step again.
         */
        onStepCompleted: (Int) -> Unit = {}
    ): JvmExecutionOutcome = try {
        when (plan) {
            is JvmSinglePlan -> {
                val result = runner.run(plan.id, plan.workerKey, plan.inputJson, attempt)
                if (result is WorkerResult.Success) onStepCompleted(1)
                JvmExecutionOutcome(result)
            }
            is JvmChainPlan -> runChain(plan, onStepCompleted)
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: @Suppress("TooGenericExceptionCaught") Exception) {
        log(Logger.Level.ERROR, "Task ${plan.id} failed", cause)
        JvmExecutionOutcome(WorkerResult.Failure(cause.message ?: "Task ${plan.id} failed"))
    }

    /**
     * Runs the chain steps in order; the workers of one step run in parallel.
     *
     * Every worker is retried on its own - see [runChainWorker] - so a worker that asks for a
     * retry does not make the workers that already succeeded run again. A step whose worker
     * was past its deadline is skipped, and the steps that depend on it do not run.
     */
    private suspend fun runChain(plan: JvmChainPlan, onStepCompleted: (Int) -> Unit): JvmExecutionOutcome {
        var previousOutput: JsonObject? = null
        var retries = 0
        plan.steps.forEachIndexed { index, stage ->
            // Which workers of this stage may still start? A worker whose deadline has passed
            // must not run at all - but the others of the same stage still may.
            val runnable = stage.filterNot { isExpired(it.deadlineMs) }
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
                // The step that failed is reported, not the first step of the chain: a chain
                // that breaks in its third step has two completed steps, and the history has
                // to say so.
                return JvmExecutionOutcome(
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
            // The stage is done: the checkpoint is persisted before the next stage starts.
            onStepCompleted(index + 1)
        }
        return JvmExecutionOutcome(
            WorkerResult.Success("Chain ${plan.id} completed"),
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
    private fun deadlineOutcome(index: Int, retries: Int) = JvmExecutionOutcome(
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
    ): List<JvmWorkerOutcome> = if (stage.isEmpty()) {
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
    private suspend fun runChainWorker(chainId: String, step: JvmChainStep, input: String?): JvmWorkerOutcome {
        var attempt = 0
        while (true) {
            // A cancelled chain starts no further attempt - not even when the worker
            // swallowed the cancellation and asked for a retry.
            currentCoroutineContext().ensureActive()
            // The deadline belongs to this worker, and it is checked before every attempt:
            // a backoff that ends after the deadline must not produce a stale run.
            if (isExpired(step.deadlineMs)) {
                return JvmWorkerOutcome(WorkerResult.Failure("Deadline exceeded"), attempt, deadlineExceeded = true)
            }
            val result = try {
                runner.run(chainId, step.workerKey, input, attempt)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: @Suppress("TooGenericExceptionCaught") Exception) {
                // The exception belongs to this worker: the chain has to report the step it
                // happened in, not the first step of the chain.
                log(Logger.Level.ERROR, "Worker ${step.workerKey} of chain $chainId failed", cause)
                WorkerResult.Failure(cause.message ?: "Worker ${step.workerKey} failed")
            }
            // The worker may have swallowed the cancellation and returned an ordinary result.
            // The chain is over either way: nothing it returns is published and no further
            // attempt starts.
            currentCoroutineContext().ensureActive()
            when (result) {
                is WorkerResult.Success -> return JvmWorkerOutcome(result, attempt)

                is WorkerResult.Failure -> {
                    // The legacy retry hint is honoured: a worker that says so is retried
                    // with its own policy.
                    if (!result.shouldRetry || !canRetry(step.constraints, attempt, null)) {
                        return JvmWorkerOutcome(result, attempt)
                    }
                    delay(backoffDelay(step.constraints, attempt))
                    attempt++
                }

                is WorkerResult.Retry -> {
                    if (!canRetry(step.constraints, attempt, result.attemptCap)) {
                        // The worker asked for a retry the policy does not allow: the chain
                        // reports the failure it is.
                        return JvmWorkerOutcome(WorkerResult.Failure(result.reason), attempt)
                    }
                    delay(result.delayMs ?: backoffDelay(step.constraints, attempt))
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

    /**
     * Whether the deadline has passed.
     *
     * A deadline is a Unix epoch millisecond: a worker that has not started by then must not
     * start at all. `now == deadline` is already too late - the work would be stale.
     */
    fun isExpired(deadlineEpochMillis: Long?): Boolean =
        deadlineEpochMillis != null && clock.millis() >= deadlineEpochMillis

    /** Whether another attempt is allowed, honouring the result cap and the request ceiling. */
    fun canRetry(constraints: Constraints, attempt: Int, attemptCap: Int?): Boolean {
        val maxAttempts = attemptCap ?: if (constraints.maxRetries >= 0) {
            constraints.maxRetries + 1
        } else {
            defaultMaxRetries + 1
        }
        return attempt + 1 < maxAttempts
    }

    /** The retry delay for [attempt], following the request's backoff policy. */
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

    @InternalKmpWorkManagerApi
    companion object {
        const val DEFAULT_MAX_RETRIES: Int = 3
        const val MAX_BACKOFF_DELAY_MS: Long = 6 * 60 * 60 * 1000L
        const val MAX_BACKOFF_SHIFT: Int = 16
        private const val TAG = "KmpWorkManagerJvm"

        /**
         * A multiplication that saturates instead of overflowing.
         *
         * `base * (attempt + 1)` with a large base overflows into a negative number, and a
         * negative delay is not a delay at all: the retry would run immediately, again and again,
         * and the task would burn a core instead of backing off.
         */
        private fun saturatingMultiply(a: Long, b: Long): Long = when {
            a <= 0L || b <= 0L -> 0L
            a > Long.MAX_VALUE / b -> Long.MAX_VALUE
            else -> a * b
        }
    }
}

/** What one attempt produced: the result plus the chain bookkeeping behind it. */
@InternalKmpWorkManagerApi
data class JvmExecutionOutcome(
    val result: WorkerResult,
    /** The 0-based index of the step that failed, if the run was a chain. */
    val failedStep: Int? = null,
    /**
     * The number of steps that completed successfully before the run ended.
     *
     * A null means "this was not a chain": the step count of a single task follows from its
     * outcome - a task that succeeded completed its one step, a task that failed completed
     * none.
     */
    val completedSteps: Int? = null,
    /** The status the record must carry, when the result alone does not express it. */
    val status: ExecutionStatus? = null,
    /** The message that belongs to [status]. */
    val errorMessage: String? = null,
    /** How many retries the run actually performed. */
    val retries: Int? = null
)

/** The outcome of one chain worker: its result and the retries it needed. */
private data class JvmWorkerOutcome(
    val result: WorkerResult,
    val retries: Int,
    /**
     * Whether the worker was skipped because its own deadline had passed.
     *
     * A skip is not a failure: the chain reports it as [ExecutionStatus.SKIPPED], and the
     * stages that depend on it do not run.
     */
    val deadlineExceeded: Boolean = false
)
