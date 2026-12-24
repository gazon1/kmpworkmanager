package dev.brewkits.kmpworkmanager.testing

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowRejection
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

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

    /** Lets a running worker finish, successfully. */
    suspend fun finishWorker(id: String)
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
     * A second request while the first execution is running is coalesced into it: no second
     * execution starts, and both requests name the same execution.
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

        val second = subject.scheduler.runNow(taskId)
        check(second is RunNowOutcome.Coalesced) {
            "A request during a running execution must be coalesced into it, was $second"
        }
        check((second as RunNowOutcome.Coalesced).executionId == executionId) {
            "A coalesced request must name the execution that satisfies it"
        }

        subject.finishWorker(taskId)
        val result = subject.scheduler.awaitExecution(executionId)
        check(result is ExecutionOutcome.Succeeded) {
            "The coalesced execution must still report its outcome, was $result"
        }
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

    companion object {
        /** The worker key the suite registers its tasks with. */
        const val WORKER_KEY = "kmp-contract-worker"
    }
}
