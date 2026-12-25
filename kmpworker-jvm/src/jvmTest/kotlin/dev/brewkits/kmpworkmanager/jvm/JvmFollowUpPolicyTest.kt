package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendRejectedException
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * ExistingPolicy.QUEUE_ONE_FOLLOW_UP on the JVM backend.
 *
 * The policy keeps the work that is already there and retains **one** successor for it. The
 * rules the tests pin down:
 *
 * - the follow-up starts only after the running execution has physically exited - the two
 *   never overlap;
 * - a duplicate request while the follow-up is pending is coalesced into it: the backlog
 *   never grows beyond one;
 * - the payload of the **first** accepted follow-up request wins - a later request does not
 *   merge its payload into the retained one;
 * - the recurring schedule is not reset by a follow-up request;
 * - a cancel drops the pending follow-up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JvmFollowUpPolicyTest {

    /**
     * A worker that parks on its first run and records what every run was asked to do.
     *
     * The park is what makes "while the execution is running" observable: the worker is
     * inside the backend, the test is outside, and the two are connected by a deferred.
     */
    private class ParkingWorker : Worker {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val inputs = mutableListOf<String?>()
        val concurrent = AtomicInteger(0)
        val peakConcurrency = AtomicInteger(0)
        private var run = 0

        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            inputs += input
            val active = concurrent.incrementAndGet()
            peakConcurrency.updateAndGet { previous -> maxOf(previous, active) }
            try {
                if (run++ == 0) {
                    started.complete(Unit)
                    release.await()
                }
                return WorkerResult.Success()
            } finally {
                concurrent.decrementAndGet()
            }
        }
    }

    private fun factoryOf(worker: Worker) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == "Sync") worker else null
    }

    /** A recurring task that runs at once and then every hour. */
    private fun recurring(
        id: String = "sync",
        input: String? = null,
        policy: ExistingPolicy = ExistingPolicy.REPLACE
    ) = BackendTaskRequest(
        id,
        TaskTrigger.Periodic(intervalMs = 3_600_000),
        "Sync",
        input,
        policy = policy
    )

    @Test
    fun `follow up policy is rejected for a chain without changing its work`() = runTest {
        val worker = ParkingWorker()
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            val original = BackendChainRequest(
                "chain", listOf(listOf(TaskRequest("Sync", "original")), listOf(TaskRequest("Sync", "next")))
            )
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueueChain(original))
            runCurrent()
            assertTrue(worker.started.isCompleted)
            val invalid = original.copy(policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            val runtimeResult = runtime.operations.enqueueChain(invalid)
            val directResult = backend.enqueueChain(invalid)
            val legacyResult = assertFailsWith<BackendRejectedException> {
                JvmTaskScheduler(runtime).beginWith(TaskRequest("Sync", "replacement"))
                    .enqueue(original.id, invalid.policy)
            }

            worker.release.complete(Unit)
            runCurrent()
            assertEquals(listOf<String?>("original", "next"), worker.inputs)
            assertEquals(RejectionReason.INVALID_REQUEST, assertIs<BackendResult.Rejected>(runtimeResult).reason)
            assertEquals(RejectionReason.INVALID_REQUEST, assertIs<BackendResult.Rejected>(directResult).reason)
            assertEquals(RejectionReason.INVALID_REQUEST, legacyResult.reason)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an enqueue against a running periodic task retains exactly one follow-up`() = runTest {
        checkSingleFollowUp(recurring())
    }

    @Test
    fun `an enqueue against a running one-time task retains exactly one follow-up`() = runTest {
        checkSingleFollowUp(recurring().copy(trigger = TaskTrigger.OneTime()))
    }

    private suspend fun TestScope.checkSingleFollowUp(request: BackendTaskRequest) {
        val worker = ParkingWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(request))
            runCurrent()
            assertTrue(worker.started.isCompleted, "the original run did not start")

            // The task is running: the request is retained as the one follow-up.
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    request.copy(inputJson = "first", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
                )
            )
            // A second request while the follow-up is pending is coalesced into it.
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    request.copy(inputJson = "second", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
                )
            )

            worker.release.complete(Unit)
            runCurrent()

            // Two runs in total: the running one and exactly one follow-up. A third run would
            // mean the backlog grew beyond one.
            assertEquals(2, worker.inputs.size, "the follow-up was not exactly one execution")
            assertEquals(
                1,
                worker.peakConcurrency.get(),
                "the follow-up overlapped the execution it was waiting for"
            )
            // The payload of the first accepted follow-up request wins; the second request is
            // coalesced into it and does not merge its payload in.
            assertEquals("first", worker.inputs[1], "the first follow-up request did not win")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a follow-up request does not reset the recurring schedule`() = runTest {
        val worker = ParkingWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(recurring()))
            runCurrent()

            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(recurring(policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP))
            )
            worker.release.complete(Unit)
            runCurrent()
            // The follow-up ran; the periodic run of the hour is still the next one.
            assertEquals(2, worker.inputs.size)

            advanceTimeBy(59.minutes)
            runCurrent()
            assertEquals(2, worker.inputs.size, "the follow-up request moved the recurring schedule")
            advanceTimeBy(2.minutes)
            runCurrent()
            assertEquals(3, worker.inputs.size, "the recurring run of the hour did not happen")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a cancel drops the pending follow-up`() = runTest {
        val worker = ParkingWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(recurring()))
            runCurrent()

            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(recurring(policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP))
            )
            runtime.operations.cancel("sync")

            worker.release.complete(Unit)
            runCurrent()

            assertEquals(1, worker.inputs.size, "a cancelled task still ran its follow-up")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a replacement drops the pending follow-up of the original task`() = runTest {
        val worker = ParkingWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(recurring(input = "original")))
            runCurrent()
            assertTrue(worker.started.isCompleted)
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(recurring(input = "queued", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP))
            )
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(recurring(input = "replacement")))
            worker.release.complete(Unit)
            runCurrent()

            assertEquals(listOf<String?>("original", "replacement"), worker.inputs)
            assertEquals(1, worker.peakConcurrency.get())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `closing the backend drops the pending follow-up`() = runTest {
        val worker = ParkingWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(recurring(input = "original")))
            runCurrent()
            assertTrue(worker.started.isCompleted)
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(recurring(input = "queued", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP))
            )

            runtime.close()
            worker.release.complete(Unit)
            runCurrent()

            assertEquals(listOf<String?>("original"), worker.inputs)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now during a running immediate execution is coalesced into it`() = runTest {
        val worker = ParkingWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        val scheduler = JvmTaskScheduler(runtime)
        val request = recurring(input = "registered").copy(trigger = TaskTrigger.OneTime(3_600_000))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(request))
            val first = assertIs<RunNowOutcome.Started>(scheduler.runNow(request.id))
            worker.started.await()
            val duplicate = request.copy(policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP, inputJson = "enqueued")
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(duplicate))
            // The execution that runs is an immediate one: the request is coalesced into it
            // and names its identity - the follow-up of the enqueue is not its business.
            val coalesced = assertIs<RunNowOutcome.Coalesced>(scheduler.runNow(request.id))
            assertEquals(first.executionId, coalesced.executionId)
            assertEquals(coalesced, scheduler.runNow(request.id))
            assertEquals(listOf<String?>("registered"), worker.inputs)

            worker.release.complete(Unit)
            assertIs<ExecutionOutcome.Succeeded>(scheduler.awaitExecution(first.executionId))
            // The follow-up of the enqueue still runs - after the immediate execution exited.
            assertEquals(listOf<String?>("registered", "enqueued"), worker.inputs)
            assertEquals(1, worker.peakConcurrency.get())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an enqueue against a task that is only waiting is coalesced into the pending execution`() = runTest {
        val worker = ParkingWorker()
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            // The task is armed but has not started: the duplicate is coalesced into the
            // pending execution, and the payload of the first registration wins.
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "waiting",
                        TaskTrigger.OneTime(initialDelayMs = 3_600_000),
                        "Sync",
                        "original"
                    )
                )
            )
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "waiting",
                        TaskTrigger.OneTime(initialDelayMs = 3_600_000),
                        "Sync",
                        "duplicate",
                        policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
                    )
                )
            )

            advanceTimeBy(1.hours)
            runCurrent()

            assertEquals(1, worker.inputs.size, "the duplicate produced a second execution")
            assertEquals("original", worker.inputs[0], "the duplicate replaced the pending payload")
        } finally {
            runtime.close()
        }
    }
}
