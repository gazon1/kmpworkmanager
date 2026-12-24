package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.testing.BackendContractSuite
import dev.brewkits.kmpworkmanager.testing.ContractSubject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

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
            worker.started.await()
        }

        override suspend fun finishWorker(id: String) {
            worker.release.complete(Unit)
        }
    }

    /**
     * A worker that announces that it runs and then waits for the test to release it.
     *
     * The wait is what makes a second request land *while* the first execution is in flight.
     */
    private class GatedWorker : Worker {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            started.complete(Unit)
            release.await()
            return WorkerResult.Success("done")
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
    fun `a repeated request is coalesced into the running execution`() = runTest {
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

    private fun factoryOf(worker: Worker) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == BackendContractSuite.WORKER_KEY) worker else null
    }
}
