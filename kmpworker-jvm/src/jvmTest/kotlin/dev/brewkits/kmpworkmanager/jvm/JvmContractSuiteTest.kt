package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.testing.BackendContractSuite
import dev.brewkits.kmpworkmanager.testing.ContractSubject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The JVM backend against the shared contract suite.
 *
 * The suite lives in the published testing artifact, so the very same checks run against the
 * Android backend - the two backends cannot drift apart without a test failing.
 */
class JvmContractSuiteTest {

    /**
     * The subject of the suite: the JVM backend, driven through the public scheduler API.
     */
    private class JvmSubject(
        private val runtime: BackendRuntime,
        private val worker: GatedWorker
    ) : ContractSubject {
        override val scheduler: BackgroundTaskScheduler = JvmTaskScheduler(runtime)

        override suspend fun registerIdleTask(id: String, workerKey: String) {
            // An armed task that waits: it is registered, but it does not run on its own,
            // so a run-now request against it has to start an execution.
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = id,
                    trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000L),
                    workerKey = workerKey
                )
            )
        }

        override suspend fun startWorker(id: String, executionId: ExecutionId) {
            worker.started.receive()
        }

        override suspend fun finishWorkerWith(id: String, outcome: ExecutionOutcome) {
            when (outcome) {
                is ExecutionOutcome.Succeeded -> {
                    worker.result = WorkerResult.Success(outcome.message)
                    worker.release()
                }

                is ExecutionOutcome.Failed -> {
                    // The failure is terminal: a retry would report a different outcome.
                    worker.result = WorkerResult.Failure(outcome.message ?: "the worker failed", shouldRetry = false)
                    worker.release()
                }

                // A cancellation stops the work. The engine reports the execution as
                // cancelled - a cancelled worker never reports a success.
                else -> scheduler.cancel(id)
            }
        }

        override suspend fun closeBackend() {
            runtime.close()
        }
    }

    /**
     * A worker that announces that it runs and then waits for the test to release it.
     *
     * The wait is what makes a second request land *while* the first execution is in flight.
     * The channels - and not a pair of one-shot promises - are what lets one worker serve
     * several executions: a second execution of the same task runs the same worker again.
     */
    private class GatedWorker : Worker {
        /** The attempts that started, one per execution. */
        val started = Channel<Unit>(Channel.UNLIMITED)

        /** The releases that let an attempt finish, one per execution. */
        val releases = Channel<Unit>(Channel.UNLIMITED)

        /** The result the next attempt reports. */
        @Volatile
        var result: WorkerResult = WorkerResult.Success("done")

        /** Called when an attempt starts - the test uses it to move the clock. */
        @Volatile
        var onAttempt: () -> Unit = {}

        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            started.send(Unit)
            onAttempt()
            releases.receive()
            return result
        }

        /** Lets the running attempt finish. */
        suspend fun release() {
            releases.send(Unit)
        }
    }

    private fun suite(worker: GatedWorker, runtime: BackendRuntime) =
        BackendContractSuite(JvmSubject(runtime, worker))

    @Test
    fun `a request for an unknown task is refused`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkUnknownTaskIsRefused()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a request without an id is rejected`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkBlankIdIsRejected()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a request against an idle task starts an execution`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkRunNowStartsAnIdleTask()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `repeated requests during a running execution are coalesced into it`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkRepeatedRequestIsCoalesced()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `two waiters share the outcome of one execution`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkConcurrentWaitersShareTheOutcome()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an unknown execution id has a defined answer`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkUnknownExecutionIsUnknown()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a failed worker reports a failed execution`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkFailedExecutionIsReported()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a cancelled execution reports a cancelled outcome`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkCancelledExecutionIsReported()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `cancelling one waiter leaves the execution alone`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkCancellingOneWaiterKeepsTheExecution()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a later execution does not change an earlier outcome`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkLaterExecutionDoesNotChangeAnEarlierOutcome()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a closed backend releases its waiters`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            suite(worker, runtime).checkCloseCompletesWaiters()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `closing the JVM backend actually cancels its execution`() = runTest {
        val worker = GatedWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        val subject = JvmSubject(runtime, worker)
        try {
            val id = "jvm-cancelled-at-close"
            subject.registerIdleTask(id, BackendContractSuite.WORKER_KEY)
            val execution = assertIs<RunNowOutcome.Started>(subject.scheduler.runNow(id)).executionId
            subject.startWorker(id, execution)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { subject.scheduler.awaitExecution(execution) }
            subject.closeBackend()
            assertEquals(ExecutionOutcome.Cancelled, waiter.await())
        } finally {
            runtime.close()
        }
    }

    private fun factoryOf(worker: Worker) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == BackendContractSuite.WORKER_KEY) worker else null
    }
}
