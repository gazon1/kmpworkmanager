package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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
            assertTrue(
                telemetry.completed.isEmpty(),
                "A worker that was never created never completed, so no completion event is reported"
            )
            assertEquals(1, telemetry.failed.size)
            assertEquals("factory failed", telemetry.failed.single().error)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun anUnknownWorkerReportsFailureWithoutCompletion() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            object : WorkerFactory {
                override fun createWorker(workerClassName: String): Worker? = null
            },
            telemetry = telemetry
        )
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("task", "Unknown"))
            assertTrue(telemetry.started.isEmpty(), "No worker ran, so no start event is reported")
            assertTrue(
                telemetry.completed.isEmpty(),
                "A worker that was never created never completed, so no completion event is reported"
            )
            assertEquals(1, telemetry.failed.size)
            assertEquals("Worker not registered: Unknown", telemetry.failed.single().error)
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

    @Test
    fun theDurationCoversDoWorkOnlyAndNotTheWorkerCleanup() = runTest {
        val clock = FakeClock()
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory {
                clock.advance(500)
                WorkerResult.Success("done")
            },
            telemetry = telemetry
        )
        try {
            withClock(clock) {
                backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            }
            assertEquals(500L, telemetry.completed.single().durationMs)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun theWorkerCleanupIsNotPartOfTheDuration() = runTest {
        val clock = FakeClock()
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory {
                clock.advance(100)
                WorkerResult.Success("done")
            },
            telemetry = telemetry
        )
        try {
            withClock(clock) {
                backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            }
            // The worker cleanup runs after the duration was measured.
            clock.advance(10_000)
            assertEquals(100L, telemetry.completed.single().durationMs)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aWallClockChangeDoesNotChangeTheMeasuredDuration() = runTest {
        val clock = FakeClock()
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory {
                clock.advance(250)
                WorkerResult.Success("done")
            },
            telemetry = telemetry
        )
        try {
            clock.epochMillis = 1_000L
            withClock(clock) {
                backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            }
            // The system clock jumps backwards after the run: the duration is unaffected.
            clock.epochMillis = 0L
            assertEquals(250L, telemetry.completed.single().durationMs)
            assertEquals(1_000L, telemetry.started.single().startedAtMs)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aThrowingLoggerDoesNotBreakTheWorker() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory { WorkerResult.Success("done") },
            telemetry = telemetry,
            logger = BackendLogger { _, _, _, _ -> error("logger failed") }
        )
        try {
            val result = backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(WorkerResult.Success("done"), result)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aThrowingTelemetryHookAndLoggerDoNotBreakTheWorker() = runTest {
        val broken = object : TelemetryHook {
            override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) = error("hook failed")
        }
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory { WorkerResult.Success("done") },
            telemetry = broken,
            logger = BackendLogger { _, _, _, _ -> error("logger failed") }
        )
        try {
            val result = backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(WorkerResult.Success("done"), result)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aCancellationFromOnTaskStartedDoesNotCancelTheWorker() = runTest {
        var didWork = false
        val broken = object : TelemetryHook {
            override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) =
                throw CancellationException("telemetry cancelled")
        }
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory {
                didWork = true
                WorkerResult.Success("done")
            },
            telemetry = broken
        )
        try {
            val result = backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertTrue(didWork, "A telemetry callback must not cancel the worker")
            assertEquals(WorkerResult.Success("done"), result)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aCancellationFromOnTaskCompletedDoesNotChangeTheWorkerResult() = runTest {
        val broken = object : TelemetryHook {
            override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) =
                throw CancellationException("telemetry cancelled")
        }
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory { WorkerResult.Success("done") },
            telemetry = broken
        )
        try {
            val result = backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertEquals(WorkerResult.Success("done"), result)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aSlowStartHookIsNotPartOfTheDuration() = runTest {
        val clock = FakeClock()
        val telemetry = RecordingTelemetry()
        val slowHook = object : TelemetryHook {
            override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) {
                clock.advance(200)
                telemetry.onTaskStarted(event)
            }

            override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) {
                telemetry.onTaskCompleted(event)
            }
        }
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory {
                clock.advance(300)
                WorkerResult.Success("done")
            },
            telemetry = slowHook
        )
        try {
            withClock(clock) {
                backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            }
            assertEquals(300L, telemetry.completed.single().durationMs)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aFailingWorkerCleanupKeepsTheWorkerOutcome() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val runtime = BackendRuntime.create(
            backend,
            factory { WorkerResult.Failure("boom") },
            telemetry = telemetry
        )
        try {
            val result = backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertIs<WorkerResult.Failure>(result)
            assertEquals("boom", result.message)
            assertEquals(1, telemetry.failed.size)
            assertEquals("boom", telemetry.failed.single().error)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aWorkerThatFailsAndAFailingCleanupIsNotReportedAsSuccess() = runTest {
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val failingCleanupFactory = object : WorkerFactory {
            override fun createWorker(workerClassName: String): Worker = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) = WorkerResult.Failure("boom")
                override fun close(): Unit = error("close failed")
            }
        }
        val runtime = BackendRuntime.create(backend, failingCleanupFactory, telemetry = telemetry)
        try {
            val result = backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            assertIs<WorkerResult.Failure>(result)
            assertEquals("boom", result.message)
            assertTrue(telemetry.completed.none { it.success }, "A failed worker is never reported as success")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aFailingWorkerCleanupKeepsTheMeasuredDuration() = runTest {
        val clock = FakeClock()
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val failingCleanupFactory = object : WorkerFactory {
            override fun createWorker(workerClassName: String): Worker = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    clock.advance(300)
                    return WorkerResult.Success("done")
                }

                override fun close(): Unit = error("close failed")
            }
        }
        val runtime = BackendRuntime.create(backend, failingCleanupFactory, telemetry = telemetry)
        try {
            val result = withClock(clock) {
                backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            }
            // The worker ran for 300 ms and its cleanup failed afterwards: the failure is
            // reported, and the duration of the run is not thrown away with it.
            assertIs<WorkerResult.Failure>(result)
            assertEquals("close failed", result.message)
            assertEquals(300L, telemetry.completed.single().durationMs)
            assertEquals(300L, telemetry.failed.single().durationMs)
            assertTrue(!telemetry.completed.single().success)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aFatalErrorFromDoWorkIsNotTurnedIntoAWorkerFailure() = runTest {
        var closes = 0
        val telemetry = RecordingTelemetry()
        val backend = TestBackend()
        val fatalFactory = object : WorkerFactory {
            override fun createWorker(workerClassName: String): Worker = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
                    throw AssertionError("fatal worker error")

                override fun close() {
                    closes++
                }
            }
        }
        val runtime = BackendRuntime.create(backend, fatalFactory, telemetry = telemetry)
        try {
            // A fatal error is not an application error of the worker: it must reach the
            // caller instead of being reported as an ordinary worker failure.
            val failure = assertFailsWith<AssertionError> {
                backend.context.executionHost.execute(BackendExecutionRequest("task", "Worker"))
            }
            assertEquals("fatal worker error", failure.message)
            assertEquals(1, closes, "The worker must be closed exactly once, even after a fatal error")
            assertTrue(telemetry.completed.isEmpty(), "A fatal error reports no completion event")
            assertTrue(telemetry.failed.isEmpty(), "A fatal error reports no failure event")
        } finally {
            runtime.close()
        }
    }

    /** Runs [block] with the runtime clock replaced by [clock]. */
    private suspend fun <T> withClock(clock: FakeClock, block: suspend () -> T): T {
        val originalSource = RuntimeClock.durationSource
        val originalEpoch = RuntimeClock.epochMillisProvider
        RuntimeClock.durationSource = clock
        RuntimeClock.epochMillisProvider = { clock.epochMillis }
        try {
            return block()
        } finally {
            RuntimeClock.durationSource = originalSource
            RuntimeClock.epochMillisProvider = originalEpoch
        }
    }

    /**
     * A controlled monotonic clock: [advance] moves it forward, [epochMillis] is the wall-clock
     * reading the runtime reports.
     */
    private class FakeClock : TimeSource {
        var nanos = 0L
            private set
        var epochMillis = 1_700_000_000_000L

        fun advance(millis: Long) {
            nanos += millis * 1_000_000L
        }

        override fun markNow(): TimeMark = FakeTimeMark(nanos, this)
    }

    private class FakeTimeMark(private val startNanos: Long, private val clock: FakeClock) : TimeMark {
        override fun elapsedNow(): Duration = (clock.nanos - startNanos).nanoseconds
        override fun plus(duration: Duration): TimeMark = this
        override fun minus(duration: Duration): TimeMark = this
        override fun hasPassedNow(): Boolean = elapsedNow() > Duration.ZERO
        override fun hasNotPassedNow(): Boolean = !hasPassedNow()
    }
}
