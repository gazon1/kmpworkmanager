package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.KmpWorkManagerConfig
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime as RuntimeContainer
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.persistence.StoredEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Issues #6 and #32 at the facade level: an injected runtime owns its telemetry and its event
 * storage, and it never touches the process-wide compatibility state of the built-in Android
 * path.
 */
class InjectedRuntimeOwnershipTest {

    private open class TestBackend : PlatformBackend {
        override val descriptor = BackendDescriptor(BackendId("facade"), "Facade", BACKEND_SPI_MAJOR)
        override val capabilities = BackendCapabilities(
            setOf(CapabilitySupport(BackendCapability.ONE_TIME, Guarantee.BEST_EFFORT))
        )
        lateinit var context: BackendContext

        override fun start(context: BackendContext) {
            this.context = context
        }

        override suspend fun enqueue(request: BackendTaskRequest) =
            BackendResult.Success(ScheduleReceipt(request.id))

        override suspend fun close() = Unit
    }

    private class RecordingTelemetry : TelemetryHook {
        val started = mutableListOf<TelemetryHook.TaskStartedEvent>()
        val completed = mutableListOf<TelemetryHook.TaskCompletedEvent>()

        override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) {
            started += event
        }

        override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) {
            completed += event
        }
    }

    private class RecordingStore : EventStore {
        val saved = mutableListOf<TaskCompletionEvent>()

        override suspend fun saveEvent(event: TaskCompletionEvent): String {
            saved += event
            return saved.size.toString()
        }

        override suspend fun getUnconsumedEvents(): List<StoredEvent> = emptyList()
        override suspend fun markEventConsumed(eventId: String) = Unit
        override suspend fun clearOldEvents(olderThanMs: Long) = 0
        override suspend fun clearAll() {
            saved.clear()
        }

        override suspend fun getEventCount() = saved.size
    }

    private fun factory(label: String) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment) = WorkerResult.Success(label)
        }
    }

    @Test
    fun injectedRuntimeReportsWorkerLifecycleToItsOwnTelemetryHook() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = KmpWorkManagerRuntime.create(
            backend,
            factory("done"),
            KmpWorkManagerConfig(telemetryHook = telemetry)
        )
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(listOf("Worker"), telemetry.started.map { it.taskName })
            assertEquals(listOf("Worker"), telemetry.completed.map { it.taskName })
            assertTrue(telemetry.completed.single().success)
            assertEquals("facade", telemetry.completed.single().platform)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun injectedRuntimeDoesNotTouchProcessWideState() = runTest {
        val telemetry = RecordingTelemetry()
        val store = RecordingStore()
        val backend = TestBackend()
        val runtime = KmpWorkManagerRuntime.create(
            backend,
            factory("done"),
            KmpWorkManagerConfig(telemetryHook = telemetry),
            store
        )
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))

            // The completion went to the runtime-owned store only.
            assertEquals(listOf("done"), store.saved.map { it.message })
            assertNull(TaskEventManager.currentStoreForTest(), "No process-wide event store may be installed")
            // The built-in Android compatibility state is untouched by an injected runtime.
            assertNull(RuntimeContainer.telemetryHook)
            assertNull(RuntimeContainer.executionHistoryStore)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun twoInjectedRuntimesStayIsolated() = runTest {
        val firstTelemetry = RecordingTelemetry()
        val secondTelemetry = RecordingTelemetry()
        val firstBackend = TestBackend()
        val secondBackend = TestBackend()
        val first = KmpWorkManagerRuntime.create(
            firstBackend,
            factory("first"),
            KmpWorkManagerConfig(telemetryHook = firstTelemetry)
        )
        val second = KmpWorkManagerRuntime.create(
            secondBackend,
            factory("second"),
            KmpWorkManagerConfig(telemetryHook = secondTelemetry)
        )
        try {
            firstBackend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(1, firstTelemetry.completed.size)
            assertTrue(secondTelemetry.completed.isEmpty())
            assertEquals("first", first.completionEvents.replayCache.single().message)
            assertTrue(second.completionEvents.replayCache.isEmpty())

            first.close()
            // The surviving runtime keeps working after the other one was closed.
            secondBackend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(1, secondTelemetry.completed.size)
            assertEquals("second", second.completionEvents.replayCache.single().message)
        } finally {
            second.close()
        }
    }

    @Test
    fun injectedRuntimeRejectsAnAlreadyOwnedBackend() = runTest {
        val backend = TestBackend()
        val first = KmpWorkManagerRuntime.create(backend, factory("first"))
        try {
            val failure = kotlin.test.assertFailsWith<IllegalStateException> {
                KmpWorkManagerRuntime.create(backend, factory("second"))
            }
            assertTrue(failure.message!!.contains("already owned"))
        } finally {
            first.close()
        }
    }

    @Test
    fun injectedRuntimeKeepsItsOwnTaskIdsAndWorkerKeys() = runTest {
        val backend = TestBackend()
        val runtime = KmpWorkManagerRuntime.create(backend, factory("done"))
        try {
            val result = runtime.operations.enqueue(
                BackendTaskRequest("shared", TaskTrigger.OneTime(), "Worker")
            )
            assertEquals(BackendResult.Success(ScheduleReceipt("shared")), result)
        } finally {
            runtime.close()
        }
    }
}
