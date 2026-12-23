package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Issue #32: telemetry is owned by the runtime instance.
 *
 * Every backend that executes workers through the runtime execution host reports the same
 * worker lifecycle events, and no process-wide telemetry state is involved.
 */
@OptIn(InternalKmpWorkManagerApi::class)
class TelemetryOwnershipTest {

    private class RecordingTelemetry : TelemetryHook {
        val started = mutableListOf<TelemetryHook.TaskStartedEvent>()
        val completed = mutableListOf<TelemetryHook.TaskCompletedEvent>()
        val failed = mutableListOf<TelemetryHook.TaskFailedEvent>()

        override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) {
            started += event
        }

        override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) {
            completed += event
        }

        override fun onTaskFailed(event: TelemetryHook.TaskFailedEvent) {
            failed += event
        }
    }

    private open class TestBackend : PlatformBackend {
        override val descriptor = BackendDescriptor(BackendId("telemetry-test"), "Telemetry test", BACKEND_SPI_MAJOR)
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

    private fun factory(work: suspend () -> WorkerResult) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment) = work()
        }
    }

    @Test
    fun successfulWorkerReportsStartedAndCompleted() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory { WorkerResult.Success("done") },
            telemetry = telemetry
        )
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(listOf("Worker"), telemetry.started.map { it.taskName })
            assertEquals(listOf("Worker"), telemetry.completed.map { it.taskName })
            assertTrue(telemetry.completed.single().success)
            assertTrue(telemetry.failed.isEmpty())
            assertEquals("telemetry-test", telemetry.completed.single().platform)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun terminalFailureReportsCompletedAndFailed() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory { WorkerResult.Failure("boom") },
            telemetry = telemetry
        )
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(1, telemetry.completed.size)
            assertTrue(!telemetry.completed.single().success)
            assertEquals("boom", telemetry.completed.single().errorMessage)
            assertEquals(1, telemetry.failed.size)
            assertEquals("boom", telemetry.failed.single().error)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun retryReportsFailureWithoutTerminalCompletion() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory { WorkerResult.Retry("later") },
            telemetry = telemetry
        )
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker", attempt = 2))
            assertTrue(telemetry.completed.isEmpty(), "A retry is not a terminal completion")
            assertEquals(1, telemetry.failed.size)
            assertEquals(2, telemetry.failed.single().retryCount)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun workerFactoryFailureReportsFailure() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val failing = object : WorkerFactory {
            override fun createWorker(workerClassName: String): Worker = throw IllegalStateException("factory failed")
        }
        val runtime = BackendRuntime.create(backend, failing, telemetry = telemetry)
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertTrue(telemetry.started.isEmpty(), "No worker ran, so no start event is reported")
            assertEquals(1, telemetry.failed.size)
            assertEquals("factory failed", telemetry.failed.single().error)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun cancellationReportsNothing() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val entered = CompletableDeferred<Unit>()
        val runtime = BackendRuntime.create(
            backend,
            factory {
                entered.complete(Unit)
                awaitCancellation()
            },
            telemetry = telemetry
        )
        try {
            val execution = async {
                backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            }
            entered.await()
            execution.cancelAndJoin()
            assertTrue(telemetry.completed.isEmpty())
            assertTrue(telemetry.failed.isEmpty())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun telemetryIsInstanceScoped() = runTest {
        val firstTelemetry = RecordingTelemetry()
        val secondTelemetry = RecordingTelemetry()
        val firstBackend = TestBackend()
        val secondBackend = TestBackend()
        val first = BackendRuntime.create(firstBackend, factory { WorkerResult.Success("first") }, telemetry = firstTelemetry)
        val second = BackendRuntime.create(secondBackend, factory { WorkerResult.Success("second") }, telemetry = secondTelemetry)
        try {
            firstBackend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(1, firstTelemetry.completed.size)
            assertTrue(secondTelemetry.completed.isEmpty())

            secondBackend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(1, firstTelemetry.completed.size)
            assertEquals(1, secondTelemetry.completed.size)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun runtimeDoesNotInstallProcessWideEventState() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, factory { WorkerResult.Success("done") }, telemetry = telemetry)
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertNull(
                TaskEventManager.currentStoreForTest(),
                "An injected runtime must not register a process-wide event store"
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun eventsAreOrderedStartedBeforeCompletion() = runTest {
        val order = mutableListOf<String>()
        val telemetry = object : TelemetryHook {
            override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) {
                order += "started"
            }

            override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) {
                order += "completed"
            }

            override fun onTaskFailed(event: TelemetryHook.TaskFailedEvent) {
                order += "failed"
            }
        }
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, factory { WorkerResult.Success("done") }, telemetry = telemetry)
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(listOf("started", "completed"), order)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aBrokenTelemetryHookDoesNotBreakTheWorker() = runTest {
        val broken = object : TelemetryHook {
            override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) = error("hook failed")
            override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) = error("hook failed")
        }
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, factory { WorkerResult.Success("done") }, telemetry = broken)
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aCloseFailureIsReportedEvenWithTelemetryAttached() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = object : TestBackend() {
            override suspend fun close(): Unit = error("close failed")
        }
        val runtime = BackendRuntime.create(backend, factory { WorkerResult.Success("done") }, telemetry = telemetry)
        val failure = assertFailsWith<IllegalStateException> { runtime.close() }
        assertEquals("close failed", failure.message)
    }
}
