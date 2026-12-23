package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.persistence.StoredEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Issue #6: instance-scoped runtime ownership and isolation.
 *
 * Two runtimes must be usable at the same time, even with identical task ids and worker keys.
 * Each of them uses only its own backend, worker factory, event streams, history and
 * configuration, and closing one leaves the other operational.
 */
class RuntimeIsolationTest {

    private open class RecordingBackend(
        override val descriptor: BackendDescriptor =
            BackendDescriptor(BackendId("recording"), "Recording", BACKEND_SPI_MAJOR),
        override val capabilities: BackendCapabilities = BackendCapabilities(
            setOf(
                CapabilitySupport(BackendCapability.ONE_TIME, Guarantee.BEST_EFFORT),
                CapabilitySupport(BackendCapability.EXECUTION_HISTORY, Guarantee.BEST_EFFORT)
            )
        ),
        private val history: List<ExecutionRecord> = emptyList()
    ) : PlatformBackend {
        val requests = mutableListOf<BackendTaskRequest>()
        var starts = 0
        var closes = 0
        lateinit var context: BackendContext

        override fun start(context: BackendContext) {
            starts++
            this.context = context
        }

        override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
            requests += request
            return BackendResult.Success(ScheduleReceipt(request.id))
        }

        override suspend fun getExecutionHistory(limit: Int) = BackendResult.Success(history.take(limit))

        override suspend fun close() {
            closes++
        }
    }

    private val emptyFactory = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = null
    }

    /** A backend whose hash code changes while it is registered. */
    private class MutableHashCodeBackend : RecordingBackend() {
        var hashSeed = 0
        override fun hashCode(): Int = hashSeed
    }

    /** A backend whose cleanup always fails. */
    private class FailingCloseBackend : RecordingBackend() {
        override suspend fun close() {
            closes++
            error("close failed")
        }
    }

    private fun factory(label: String, created: MutableList<String> = mutableListOf()) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? {
            created += workerClassName
            return object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) =
                    WorkerResult.Success("$label:$input")
            }
        }
    }

    private fun task(id: String) = BackendTaskRequest(id, TaskTrigger.OneTime(), "SharedWorker")

    @Test
    fun twoRuntimesWithOverlappingIdsKeepTheirOwnBackendAndEvents() = runTest {
        val firstBackend = RecordingBackend()
        val secondBackend = RecordingBackend()
        val firstCreated = mutableListOf<String>()
        val secondCreated = mutableListOf<String>()
        val first = BackendRuntime.create(firstBackend, factory("first", firstCreated))
        val second = BackendRuntime.create(secondBackend, factory("second", secondCreated))
        try {
            val request = task("shared-id")

            assertTrue(first.operations.enqueue(request) is BackendResult.Success)
            assertTrue(second.operations.enqueue(request) is BackendResult.Success)

            // Each backend saw only its own request.
            assertEquals(listOf(request), firstBackend.requests)
            assertEquals(listOf(request), secondBackend.requests)

            // Each runtime executed its own worker and published only its own event.
            val firstResult = firstBackend.context.executionHost.execute(
                BackendExecutionRequest("shared-id", "SharedWorker", "in")
            )
            val secondResult = secondBackend.context.executionHost.execute(
                BackendExecutionRequest("shared-id", "SharedWorker", "in")
            )
            assertEquals(WorkerResult.Success("first:in"), firstResult)
            assertEquals(WorkerResult.Success("second:in"), secondResult)
            assertEquals(listOf("SharedWorker"), firstCreated)
            assertEquals(listOf("SharedWorker"), secondCreated)
            assertEquals("first:in", first.completionEvents.replayCache.single().message)
            assertEquals("second:in", second.completionEvents.replayCache.single().message)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun configurationOfOneRuntimeDoesNotAffectAnother() = runTest {
        val firstBackend = RecordingBackend()
        val secondBackend = RecordingBackend()
        val first = BackendRuntime.create(firstBackend, emptyFactory, BackendConfiguration(minBatteryLevelPercent = 10))
        val second = BackendRuntime.create(secondBackend, emptyFactory, BackendConfiguration(minBatteryLevelPercent = 90))
        try {
            assertEquals(10, firstBackend.context.configuration.minBatteryLevelPercent)
            assertEquals(90, secondBackend.context.configuration.minBatteryLevelPercent)
            assertNotEquals(firstBackend.context.configuration, secondBackend.context.configuration)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun historyIsServedByTheOwnBackend() = runTest {
        val record = ExecutionRecord(
            id = "record",
            chainId = "chain",
            status = ExecutionStatus.SUCCESS,
            startedAtMs = 0L,
            endedAtMs = 1L,
            durationMs = 1L,
            totalSteps = 1,
            completedSteps = 1,
            platform = "recording"
        )
        val firstBackend = RecordingBackend(history = listOf(record))
        val secondBackend = RecordingBackend()
        val first = BackendRuntime.create(firstBackend, emptyFactory)
        val second = BackendRuntime.create(secondBackend, factory("second"))
        try {
            assertEquals(BackendResult.Success(listOf(record)), first.operations.getExecutionHistory(10))
            assertEquals(BackendResult.Success(emptyList()), second.operations.getExecutionHistory(10))
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun closingOneRuntimeLeavesTheOtherOperational() = runTest {
        val firstBackend = RecordingBackend()
        val secondBackend = RecordingBackend()
        val first = BackendRuntime.create(firstBackend, emptyFactory)
        val second = BackendRuntime.create(secondBackend, factory("second"))
        try {
            first.close()

            assertEquals(1, firstBackend.closes)
            assertEquals(0, secondBackend.closes)

            // The surviving runtime still admits work and still publishes its own events.
            assertTrue(second.operations.enqueue(task("task")) is BackendResult.Success)
            assertEquals(
                WorkerResult.Success("second:null"),
                secondBackend.context.executionHost.execute(BackendExecutionRequest("task", "worker"))
            )
            assertEquals(1, second.completionEvents.replayCache.size)

            // The closed runtime rejects new work and does not publish anything any more.
            assertEquals(
                BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
                first.operations.enqueue(task("task"))
            )
            assertTrue(first.completionEvents.replayCache.isEmpty())
        } finally {
            second.close()
        }
    }

    @Test
    fun aBackendInstanceCannotBeOwnedByTwoRuntimes() = runTest {
        val backend = RecordingBackend()
        val first = BackendRuntime.create(backend, emptyFactory)
        try {
            val failure = assertFailsWith<IllegalStateException> {
                BackendRuntime.create(backend, emptyFactory)
            }
            assertTrue(failure.message!!.contains("already owned"))
            assertEquals(1, backend.starts)
        } finally {
            first.close()
        }
    }

    @Test
    fun aClosedRuntimeReleasesItsBackendInstance() = runTest {
        val backend = RecordingBackend()
        val first = BackendRuntime.create(backend, emptyFactory)
        first.close()

        // The instance is no longer owned, so a new runtime may claim it.
        val second = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(2, backend.starts)
        } finally {
            second.close()
        }
    }

    @Test
    fun aRejectedRuntimeCreationLeavesNoChildJobInTheCallerScope() = runTest {
        val backend = RecordingBackend()
        val owner = BackendRuntime.create(backend, emptyFactory)
        val callerJob = SupervisorJob()
        val callerScope = CoroutineScope(callerJob + Dispatchers.Default)
        try {
            val failure = assertFailsWith<IllegalStateException> {
                BackendRuntime.create(backend, emptyFactory, scope = callerScope)
            }
            assertTrue(failure.message!!.contains("already owned"))
            assertEquals(
                emptyList(),
                callerJob.children.toList(),
                "A rejected runtime must not leave a child job in the caller-owned scope"
            )
        } finally {
            owner.close()
            callerJob.cancelAndJoin()
        }
    }

    @Test
    fun callerOwnedScopeIsNotCancelledWhenTheRuntimeCloses() = runTest {
        val callerJob = SupervisorJob()
        val callerScope = CoroutineScope(callerJob + Dispatchers.Default)
        val runtime = BackendRuntime.create(RecordingBackend(), emptyFactory, scope = callerScope)
        try {
            runtime.close()
            assertTrue(callerJob.isActive, "The runtime must not cancel a caller-owned scope")
            assertTrue(callerScope.coroutineContext[Job]!!.isActive)
        } finally {
            callerJob.cancelAndJoin()
        }
    }

    @Test
    fun aFailedRuntimeConstructionReleasesTheBackendOwnership() = runTest {
        // A backend of a foreign SPI major cannot be used by this Core version, so the
        // runtime cannot be constructed for it.
        val backend = object : RecordingBackend() {
            override val descriptor = BackendDescriptor(
                BackendId("foreign-spi"), "Foreign SPI", BACKEND_SPI_MAJOR + 1
            )
        }
        val failure = assertFailsWith<IllegalArgumentException> {
            BackendRuntime.create(backend, emptyFactory)
        }
        assertTrue(failure.message!!.contains("requires SPI major"))
        // The construction failed after the ownership was claimed, so the claim must be
        // gone: the instance may be claimed again.
        BackendOwnership.acquire(backend)
        BackendOwnership.release(backend)
    }

    @Test
    fun callerOwnedEventStoreIsNotClosedByTheRuntime() = runTest {
        var closed = false
        val store = object : EventStore {
            override suspend fun saveEvent(event: TaskCompletionEvent) = "id"
            override suspend fun getUnconsumedEvents(): List<StoredEvent> = emptyList()
            override suspend fun markEventConsumed(eventId: String) = Unit
            override suspend fun clearOldEvents(olderThanMs: Long) = 0
            override suspend fun clearAll() {
                closed = true
            }
            override suspend fun getEventCount() = 0
        }
        val runtime = BackendRuntime.create(RecordingBackend(), emptyFactory, eventStore = store)
        runtime.close()
        assertFalse(closed, "The runtime must not close a caller-owned event store")
        // The store is still usable for its owner.
        assertEquals("id", store.saveEvent(TaskCompletionEvent("t", true, "m")))
    }

    @Test
    fun observationOfOneRuntimeDoesNotLeakIntoAnother() = runTest {
        val firstBackend = object : RecordingBackend(
            capabilities = BackendCapabilities(
                setOf(CapabilitySupport(BackendCapability.TASK_STATE_OBSERVATION, Guarantee.BEST_EFFORT))
            )
        ) {
            override fun observeTaskState(id: String) = BackendResult.Success(flowOf(TaskState.Enqueued))
        }
        val secondBackend = RecordingBackend()
        val first = BackendRuntime.create(firstBackend, emptyFactory)
        val second = BackendRuntime.create(secondBackend, emptyFactory)
        try {
            val observed = first.operations.observeTaskState("task")
            assertTrue(observed is BackendResult.Success)
            assertEquals(TaskState.Enqueued, (observed as BackendResult.Success).value.first())
            // The second runtime never advertised the capability and never observed anything.
            assertEquals(
                BackendResult.Unsupported(BackendCapability.TASK_STATE_OBSERVATION),
                second.operations.observeTaskState("task")
            )
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun concurrentRuntimesDoNotShareBackendState() = runTest {
        val backendA = RecordingBackend()
        val backendB = RecordingBackend()
        val runtimeA = BackendRuntime.create(backendA, emptyFactory)
        val runtimeB = BackendRuntime.create(backendB, emptyFactory)
        try {
            val gate = CompletableDeferred<Unit>()
            val a = async {
                gate.await()
                runtimeA.operations.enqueue(task("a"))
            }
            val b = async {
                gate.await()
                runtimeB.operations.enqueue(task("b"))
            }
            gate.complete(Unit)
            a.await()
            b.await()
            assertEquals(listOf("a"), backendA.requests.map { it.id })
            assertEquals(listOf("b"), backendB.requests.map { it.id })
        } finally {
            runtimeA.close()
            runtimeB.close()
        }
    }

    @Test
    fun aBackendWithAMutableHashCodeIsReleasedAfterTheRuntimeCloses() = runTest {
        val backend = MutableHashCodeBackend()
        val first = BackendRuntime.create(backend, emptyFactory)

        // The backend changes its hash code while it is registered.
        backend.hashSeed = 42
        assertFailsWith<IllegalStateException> {
            BackendRuntime.create(backend, emptyFactory)
        }

        first.close()

        // The successful close released the ownership, even though the hash code changed.
        val second = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(2, backend.starts)
        } finally {
            second.close()
        }
    }

    @Test
    fun twoConcurrentRuntimesCannotOwnTheSameBackend() = runTest {
        val backend = RecordingBackend()
        val gate = CompletableDeferred<Unit>()
        val first = async {
            gate.await()
            runCatching { BackendRuntime.create(backend, emptyFactory) }
        }
        val second = async {
            gate.await()
            runCatching { BackendRuntime.create(backend, emptyFactory) }
        }
        gate.complete(Unit)
        val outcomes = listOf(first.await(), second.await())

        // Exactly one runtime owns the backend; the other one is rejected.
        assertEquals(1, outcomes.count { it.isSuccess })
        assertEquals(1, outcomes.count { it.exceptionOrNull() is IllegalStateException })
        outcomes.filter { it.isSuccess }.forEach { (it.getOrThrow() as BackendRuntime).close() }
    }

    @Test
    fun aFailedCloseKeepsTheBackendOwned() = runTest {
        val backend = FailingCloseBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        assertFailsWith<IllegalStateException> { runtime.close() }

        // The cleanup failed, so the backend is still owned: a second runtime is rejected.
        assertFailsWith<IllegalStateException> {
            BackendRuntime.create(backend, emptyFactory)
        }
    }

    @Test
    fun aCallerScopeCancelledBeforeTheRuntimeStillClosesCleanly() = runTest {
        val callerJob = SupervisorJob()
        val callerScope = CoroutineScope(callerJob + Dispatchers.Default)
        val backend = RecordingBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory, scope = callerScope)

        // The caller cancels its own scope before the runtime is closed.
        callerJob.cancelAndJoin()
        runtime.close()

        assertEquals(1, backend.closes, "A cancelled caller scope does not skip the backend close")
    }
}
