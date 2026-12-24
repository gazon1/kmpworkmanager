package dev.brewkits.kmpworkmanager.testing

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowRejection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * What the shared contract suite needs from the backend under test.
 *
 * The suite is written against the *public* scheduler API, so a backend that passes it has
 * the same observable behaviour as every other backend that passes it. The subject provides
 * the two things the public API cannot do on its own: it registers a task and it lets the
 * worker of an execution run.
 */
interface ContractSubject {
    /** The scheduler under test. */
    val scheduler: BackgroundTaskScheduler

    /**
     * Registers a task that does not run on its own.
     *
     * The task has to be *idle*: armed, but not executing. A run-now request against it
     * therefore has to start an execution.
     */
    suspend fun registerIdleTask(id: String, workerKey: String)

    /**
     * Lets the worker of an execution run.
     *
     * Returns when the worker is running. The worker stays running until [finishWorker] is
     * called, so that a second request can be made while the first execution is in flight.
     */
    suspend fun startWorker(id: String, executionId: ExecutionId)

    /**
     * Lets a running worker finish with the given terminal outcome.
     *
     * The outcome is the one the *worker* reports: the backend has to pass it on to the
     * caller that awaits the execution, without turning it into a message of its own.
     */
    suspend fun finishWorkerWith(id: String, outcome: ExecutionOutcome)

    /** Lets a running worker finish, successfully. */
    suspend fun finishWorker(id: String) {
        finishWorkerWith(id, ExecutionOutcome.Succeeded("done"))
    }

    /**
     * Closes the backend under test.
     *
     * A closed backend starts no new work and leaves nobody waiting: the waiters of its
     * running executions are completed or cancelled.
     */
    suspend fun closeBackend()
}

/**
 * The contract every backend that supports run-now requests and execution observation has to
 * fulfil.
 *
 * The suite is deliberately free of a test framework: it lives in the published testing
 * artifact, so that a backend - inside this repository or outside it - can run the very same
 * checks against its own implementation. Each check is one `suspend` function that throws
 * when the backend breaks the contract; the backend's own test module turns them into test
 * cases.
 *
 * ```kotlin
 * class MyBackendContractTest : ContractSuite() {
 *     override fun subject(): ContractSubject = MySubject()
 * }
 * ```
 */
class BackendContractSuite(private val subject: ContractSubject) {

    /** An id that no backend knows. */
    private val unknownTaskId = "kmp-contract-never-registered"

    /**
     * A request for a task that is not registered is refused, and it is refused in a way the
     * caller can tell apart from a request that was accepted.
     */
    suspend fun checkUnknownTaskIsRefused() {
        val outcome = subject.scheduler.runNow(unknownTaskId)
        check(outcome is RunNowOutcome.UnknownTask) {
            "A run-now request for an unknown task must be refused as UnknownTask, was $outcome"
        }
    }

    /** A request without a task id is refused as an invalid request. */
    suspend fun checkBlankIdIsRejected() {
        val outcome = subject.scheduler.runNow("")
        check(outcome is RunNowOutcome.Rejected) {
            "A run-now request without an id must be rejected, was $outcome"
        }
        check((outcome as RunNowOutcome.Rejected).reason == RunNowRejection.INVALID_REQUEST) {
            "A run-now request without an id must be rejected as INVALID_REQUEST, was ${outcome.reason}"
        }
    }

    /**
     * A run-now request against an idle task starts an execution, and the outcome of that
     * execution can be awaited.
     */
    suspend fun checkRunNowStartsAnIdleTask() {
        val taskId = "kmp-contract-idle"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val outcome = subject.scheduler.runNow(taskId)
        check(outcome is RunNowOutcome.Started) {
            "A run-now request against an idle task must start an execution, was $outcome"
        }
        val executionId = (outcome as RunNowOutcome.Started).executionId
        subject.startWorker(taskId, executionId)
        subject.finishWorker(taskId)

        val result = subject.scheduler.awaitExecution(executionId)
        check(result is ExecutionOutcome.Succeeded) {
            "The execution of a run-now request must report its own outcome, was $result"
        }
    }

    /**
     * Requests during an active execution share one successor. Once that successor runs,
     * another group of requests can reserve one more execution.
     */
    suspend fun checkRepeatedRequestIsCoalesced() {
        val taskId = "kmp-contract-coalesced"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val first = subject.scheduler.runNow(taskId)
        check(first is RunNowOutcome.Started) {
            "The first run-now request must start an execution, was $first"
        }
        val executionId = (first as RunNowOutcome.Started).executionId
        subject.startWorker(taskId, executionId)

        val secondId = checkOneFollowUp(taskId, executionId)
        val failure = ExecutionOutcome.Failed(FAILURE_MESSAGE)
        subject.finishWorkerWith(taskId, failure)
        check(subject.scheduler.awaitExecution(executionId) == failure)

        subject.startWorker(taskId, secondId)
        val thirdId = checkOneFollowUp(taskId, secondId)
        check(thirdId != executionId) { "The third execution reused the first execution's identity" }
        subject.finishWorker(taskId)
        check(subject.scheduler.awaitExecution(secondId) is ExecutionOutcome.Succeeded)

        subject.startWorker(taskId, thirdId)
        subject.finishWorker(taskId)
        check(subject.scheduler.awaitExecution(thirdId) is ExecutionOutcome.Succeeded)
        check(subject.scheduler.awaitExecution(executionId) == failure)
    }

    private suspend fun checkOneFollowUp(taskId: String, runningId: ExecutionId): ExecutionId {
        val queued = subject.scheduler.runNow(taskId)
        check(queued is RunNowOutcome.Queued) {
            "A request during a running execution must reserve a successor, was $queued"
        }
        val followUpId = checkNotNull(queued.executionId)
        check(followUpId != runningId)
        val duplicates = coroutineScope {
            List(4) { async { subject.scheduler.runNow(taskId) } }.awaitAll()
        }
        check(duplicates.all { it == queued }) { "All repeated requests must name the same follow-up: $duplicates" }
        return followUpId
    }

    /**
     * Two waiters of the same execution get the same answer, and the answer survives the
     * second waiter.
     */
    suspend fun checkConcurrentWaitersShareTheOutcome() {
        val taskId = "kmp-contract-waiters"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val outcome = subject.scheduler.runNow(taskId)
        check(outcome is RunNowOutcome.Started) {
            "A run-now request against an idle task must start an execution, was $outcome"
        }
        val executionId = (outcome as RunNowOutcome.Started).executionId
        subject.startWorker(taskId, executionId)

        val answers = coroutineScope {
            val waiters = listOf(
                async { subject.scheduler.awaitExecution(executionId) },
                async { subject.scheduler.awaitExecution(executionId) }
            )
            subject.finishWorker(taskId)
            waiters.awaitAll()
        }
        check(answers.all { it is ExecutionOutcome.Succeeded }) {
            "Both waiters must see the outcome of the execution, saw $answers"
        }
        check(answers[0] == answers[1]) {
            "Two waiters of one execution must get the same answer"
        }
    }

    /** An execution id that was never issued has a defined answer instead of a wait. */
    suspend fun checkUnknownExecutionIsUnknown() {
        val result = subject.scheduler.awaitExecution(ExecutionId("kmp-contract-no-such-execution"))
        check(result is ExecutionOutcome.Unknown) {
            "An unknown execution id must answer with Unknown, was $result"
        }
    }

    /**
     * A worker that fails reports a failed execution - and the message it reported.
     *
     * The outcome of an execution is not a boolean: a caller has to be able to tell a
     * failure from a cancellation, and it has to learn *why* the work failed.
     */
    suspend fun checkFailedExecutionIsReported() {
        val taskId = "kmp-contract-failed"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val outcome = subject.scheduler.runNow(taskId)
        check(outcome is RunNowOutcome.Started) {
            "A run-now request against an idle task must start an execution, was $outcome"
        }
        val executionId = (outcome as RunNowOutcome.Started).executionId

        subject.startWorker(taskId, executionId)
        subject.finishWorkerWith(taskId, ExecutionOutcome.Failed(FAILURE_MESSAGE))

        val result = subject.scheduler.awaitExecution(executionId)
        check(result is ExecutionOutcome.Failed) {
            "A failed worker must report a failed execution, was $result"
        }
        check((result as ExecutionOutcome.Failed).message == FAILURE_MESSAGE) {
            "The message of the failure must survive, was ${result.message}"
        }
    }

    /**
     * An execution that is cancelled reports a cancelled execution.
     *
     * A cancellation is not a failure: the work did not fail, it was stopped. The caller
     * has to be able to tell the two apart.
     */
    suspend fun checkCancelledExecutionIsReported() {
        val taskId = "kmp-contract-cancelled"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val outcome = subject.scheduler.runNow(taskId)
        check(outcome is RunNowOutcome.Started) {
            "A run-now request against an idle task must start an execution, was $outcome"
        }
        val executionId = (outcome as RunNowOutcome.Started).executionId

        subject.startWorker(taskId, executionId)
        val followUpId = checkOneFollowUp(taskId, executionId)

        coroutineScope {
            val waiters = List(2) {
                async(start = CoroutineStart.UNDISPATCHED) { subject.scheduler.awaitExecution(followUpId) }
            }
            check(waiters.none { it.isCompleted }) { "A reserved follow-up must be observable before it starts" }
            subject.scheduler.cancel(taskId)
            check(waiters.awaitAll().all { it == ExecutionOutcome.Cancelled })
        }
        subject.finishWorkerWith(taskId, ExecutionOutcome.Cancelled)

        val result = subject.scheduler.awaitExecution(executionId)
        check(result is ExecutionOutcome.Cancelled) {
            "A cancelled execution must report a cancelled outcome, was $result"
        }
    }

    /**
     * Cancelling one waiter leaves the execution - and the other waiters - alone.
     *
     * The waiter is the caller's business: a caller that changes its mind must not stop
     * the work that other callers are waiting for.
     */
    suspend fun checkCancellingOneWaiterKeepsTheExecution() {
        val taskId = "kmp-contract-waiter-cancel"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val outcome = subject.scheduler.runNow(taskId)
        check(outcome is RunNowOutcome.Started) {
            "A run-now request against an idle task must start an execution, was $outcome"
        }
        val executionId = (outcome as RunNowOutcome.Started).executionId

        subject.startWorker(taskId, executionId)

        val answer = coroutineScope {
            val leaving = async { subject.scheduler.awaitExecution(executionId) }
            val staying = async { subject.scheduler.awaitExecution(executionId) }
            // Both waiters are waiting now - the one that leaves has really subscribed.
            yield()
            leaving.cancel()
            // The work goes on: the execution is not cancelled with the waiter.
            subject.finishWorker(taskId)
            staying.await()
        }
        check(answer is ExecutionOutcome.Succeeded) {
            "The execution must go on when one of its waiters leaves, was $answer"
        }
    }

    /**
     * A later execution does not change the outcome of an earlier one.
     *
     * This is the whole point of the execution identity: the caller that waits for *its*
     * run reads the outcome of that run, not the outcome of whatever ran afterwards.
     */
    suspend fun checkLaterExecutionDoesNotChangeAnEarlierOutcome() {
        val taskId = "kmp-contract-later-execution"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val first = subject.scheduler.runNow(taskId)
        check(first is RunNowOutcome.Started) {
            "A run-now request against an idle task must start an execution, was $first"
        }
        val firstId = (first as RunNowOutcome.Started).executionId
        subject.startWorker(taskId, firstId)
        subject.finishWorkerWith(taskId, ExecutionOutcome.Succeeded("first"))

        // The first execution is over. Its outcome is published only after the task is
        // free again, so the next request starts an execution of its own.
        val firstOutcome = subject.scheduler.awaitExecution(firstId)
        check(firstOutcome is ExecutionOutcome.Succeeded) {
            "The first execution must report its own outcome, was $firstOutcome"
        }

        val second = subject.scheduler.runNow(taskId)
        check(second is RunNowOutcome.Started) {
            "A run-now request after the first execution is over must start a second one, was $second"
        }
        val secondId = (second as RunNowOutcome.Started).executionId
        check(secondId != firstId) {
            "Two executions of one task must have two identities"
        }
        subject.startWorker(taskId, secondId)
        subject.finishWorkerWith(taskId, ExecutionOutcome.Failed("second"))

        val earlier = subject.scheduler.awaitExecution(firstId)
        check(earlier is ExecutionOutcome.Succeeded) {
            "The earlier execution must keep its own outcome, was $earlier"
        }
        val later = subject.scheduler.awaitExecution(secondId)
        check(later is ExecutionOutcome.Failed) {
            "The later execution must report its own outcome, was $later"
        }
    }

    /**
     * A closed backend leaves nobody waiting.
     *
     * The waiter of an execution that is still running when the backend closes has to be
     * released: the backend either completes it with a terminal outcome or cancels it. What
     * it must never do is leave it waiting for an outcome that will never arrive.
     */
    suspend fun checkCloseCompletesWaiters() {
        val taskId = "kmp-contract-close"
        subject.registerIdleTask(taskId, WORKER_KEY)

        val outcome = subject.scheduler.runNow(taskId)
        check(outcome is RunNowOutcome.Started) {
            "A run-now request against an idle task must start an execution, was $outcome"
        }
        val executionId = (outcome as RunNowOutcome.Started).executionId

        subject.startWorker(taskId, executionId)

        val answer = coroutineScope {
            val waiter = async { subject.scheduler.awaitExecution(executionId) }
            yield()
            subject.closeBackend()
            // The timeout is the safety net of the check: a waiter that hangs fails the
            // check instead of waiting for the test framework to give up.
            withTimeout(CLOSE_TIMEOUT_MS) {
                try {
                    waiter.await()
                } catch (cause: CancellationException) {
                    // A backend that cancels its waiters when it closes is as good as one
                    // that completes them: what matters is that the waiter is released.
                    // The cancellation of the *caller* is a different thing and is not
                    // swallowed here - it is rethrown.
                    if (!currentCoroutineContext().isActive) throw cause
                    null
                }
            }
        }
        check(answer == null || answer is ExecutionOutcome.Cancelled) {
            "A closed backend must release the waiters of its executions, was $answer"
        }
    }

    companion object {
        /** The worker key the suite registers its tasks with. */
        const val WORKER_KEY = "kmp-contract-worker"

        /** The message the failed worker of the suite reports. */
        const val FAILURE_MESSAGE: String = "the worker failed"

        /** How long a closed backend may take to release its waiters. */
        const val CLOSE_TIMEOUT_MS: Long = 10_000L
    }
}
