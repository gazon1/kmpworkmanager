package example.backend

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The run-now contract of the SPI, exercised against the sample backend.
 *
 * The tests are behavioural: they drive the backend through the public operations of the
 * runtime and observe the workers it starts. Every wait is a signal of the worker itself,
 * never a delay.
 */
class InlineBackendRunNowTest {

    /** The worker of the tests: it parks until the test releases it. */
    private class ParkingWorker(private val gate: ParkingGate) : Worker {
        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            gate.entered()
            try {
                gate.awaitRelease()
                return WorkerResult.Success("done")
            } finally {
                // The worker physically exited - cancelled or released. A follow-up may only
                // start after this point.
                gate.exited()
            }
        }
    }

    /** The signals the parked worker and the test share. */
    private class ParkingGate {
        private val lock = Any()
        private var starts = 0
        private var active = 0
        private var maxActive = 0
        private val first = CompletableDeferred<Unit>()
        private val second = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()
        private val exit = CompletableDeferred<Unit>()

        /** Records the start of a run of the worker. */
        fun entered() {
            val count = synchronized(lock) {
                starts += 1
                // The worker is inside its work now: the number of the workers that run at
                // the same time is what proves that two executions of one task never run
                // together.
                active += 1
                if (active > maxActive) maxActive = active
                starts
            }
            if (count == 1) first.complete(Unit) else second.complete(Unit)
        }

        /** Waits until the test releases the worker. */
        suspend fun awaitRelease() {
            release.await()
        }

        /** Releases the worker of the first run. */
        fun release() {
            release.complete(Unit)
        }

        /** How often the worker started. */
        fun startCount(): Int = synchronized(lock) { starts }

        /**
         * Records the exit of a run of the worker from its work.
         *
         * The exit is recorded in the `finally` of the worker, so it is seen when the worker
         * returned, when it failed and when it was cancelled.
         */
        fun leave() {
            synchronized(lock) {
                if (active > 0) active -= 1
            }
        }

        /** The highest number of workers that were inside their work at the same time. */
        fun maxActive(): Int = synchronized(lock) { maxActive }

        /** Waits until the worker started for the first time. */
        suspend fun awaitFirstStart() {
            first.await()
        }

        /** Waits until the worker started a second time. */
        suspend fun awaitSecondStart() {
            second.await()
        }

        /** Records the exit of a run of the worker. */
        fun exited() {
            leave()
            exit.complete(Unit)
        }

        /** Waits until a run of the worker exited. */
        suspend fun awaitExit() {
            exit.await()
        }
    }

    /** A factory that runs the parked worker under [gate]. */
    private fun factoryOf(gate: ParkingGate) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == "Parking") ParkingWorker(gate) else null
    }

    /** Runs a run-now request and returns its receipt. */
    private suspend fun BackendRuntime.runNowOf(id: String): RunNowReceipt {
        val result = operations.runNow(BackendRunNowRequest(id))
        return assertIs<BackendResult.Success<RunNowReceipt>>(result).value
    }

    @Test
    fun `a run-now for a task that was never registered is refused`() = runTest {
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(ParkingGate()))
        try {
            val result = runtime.operations.runNow(BackendRunNowRequest("never-registered"))
            val rejected = assertIs<BackendResult.Rejected>(result)
            assertEquals(RejectionReason.UNKNOWN_TASK, rejected.reason)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now replaces the pending schedule of the task and starts it`() = runTest {
        val gate = ParkingGate()
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(gate))
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("delayed", TaskTrigger.OneTime(60_000), "Parking", null)
            )
            val receipt = runtime.runNowOf("delayed")
            assertEquals(RunNowDisposition.STARTED, receipt.disposition)
            assertNotNull(receipt.executionId, "a started run-now names its execution")
            gate.awaitFirstStart()
            // The pending schedule was dropped: the task ran once, not twice.
            gate.release()
            assertEquals(1, gate.startCount())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now during a running immediate execution is coalesced into it`() = runTest {
        val gate = ParkingGate()
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(gate))
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("immediate", TaskTrigger.OneTime(60_000), "Parking", null)
            )
            val first = runtime.runNowOf("immediate")
            assertEquals(RunNowDisposition.STARTED, first.disposition)
            gate.awaitFirstStart()

            val second = runtime.runNowOf("immediate")
            assertEquals(RunNowDisposition.COALESCED, second.disposition)
            assertEquals(first.executionId, second.executionId)
            // The running execution satisfies the request: no second worker was started.
            assertEquals(1, gate.startCount())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now during a running scheduled execution reserves one follow-up`() = runTest {
        val gate = ParkingGate()
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(gate))
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("scheduled", TaskTrigger.OneTime(0), "Parking", null)
            )
            gate.awaitFirstStart()

            val first = runtime.runNowOf("scheduled")
            assertEquals(RunNowDisposition.QUEUED, first.disposition)
            val second = runtime.runNowOf("scheduled")
            assertEquals(RunNowDisposition.QUEUED, second.disposition)
            // Every request that joins the pending follow-up gets the same identity.
            assertEquals(first.executionId, second.executionId)
            assertEquals(1, gate.startCount())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `the reserved follow-up starts only after the running worker exited`() = runTest {
        val gate = ParkingGate()
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(gate))
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("follow-up", TaskTrigger.OneTime(0), "Parking", null)
            )
            gate.awaitFirstStart()
            val receipt = runtime.runNowOf("follow-up")
            assertEquals(RunNowDisposition.QUEUED, receipt.disposition)
            // The worker of the task is still running: the follow-up waits for it.
            assertEquals(1, gate.startCount())

            gate.release()
            gate.awaitSecondStart()
            assertEquals(2, gate.startCount())
            assertEquals(
                1,
                gate.maxActive(),
                "the follow-up ran next to the worker that was still running"
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `the follow-up of a cancelled task never starts`() = runTest {
        val gate = ParkingGate()
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(gate))
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("cancelled", TaskTrigger.OneTime(0), "Parking", null)
            )
            gate.awaitFirstStart()
            val receipt = runtime.runNowOf("cancelled")
            assertEquals(RunNowDisposition.QUEUED, receipt.disposition)

            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("cancelled"))
            // The worker of the cancelled task exited: the follow-up must not start now.
            gate.awaitExit()
            assertEquals(1, gate.startCount())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `concurrent run-nows start one execution and share its identity`() = runTest {
        val gate = ParkingGate()
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(gate))
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("racing", TaskTrigger.OneTime(60_000), "Parking", null)
            )
            // The requests run on a real dispatcher and start together: they arrive at the
            // backend at the same time, not one after the other.
            val start = CompletableDeferred<Unit>()
            val requests = (1..8).map {
                async(Dispatchers.Default) {
                    start.await()
                    runtime.runNowOf("racing")
                }
            }
            start.complete(Unit)
            val receipts = requests.awaitAll()

            val started = receipts.filter { it.disposition == RunNowDisposition.STARTED }
            assertEquals(1, started.size, "exactly one run-now starts the execution: " + receipts)
            val identities = receipts.map { it.executionId }.toSet()
            assertEquals(1, identities.size, "every request names the same execution: " + receipts)
            gate.awaitFirstStart()
            assertEquals(1, gate.startCount(), "the racing run-nows started more than one worker")
            assertNotNull(started.first().executionId)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now of an unknown task creates no registration`() = runTest {
        val gate = ParkingGate()
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf(gate))
        try {
            runtime.operations.runNow(BackendRunNowRequest("ghost"))
            // The refused request did not register anything: a later run-now is still refused.
            val result = runtime.operations.runNow(BackendRunNowRequest("ghost"))
            assertIs<BackendResult.Rejected>(result)
            assertEquals(0, gate.startCount())
        } finally {
            runtime.close()
        }
    }
}
