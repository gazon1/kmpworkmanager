package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The JVM backend driven through the published SPI.
 *
 * The behavioural assertions are the ones the Sing desktop executor was written for - KEEP
 * idempotency, an immediate run that leaves the recurring schedule alone, exception isolation,
 * cooperative cancellation, a close that only touches backend-owned work - expressed in the
 * library's own worker and result types.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JvmBackendTest {

    /**
     * The value of a successful result.
     *
     * The Core module keeps its own `valueOrThrow` helper behind an internal marker, and this
     * backend is not allowed to depend on Core internals - so the test unwraps the result the
     * way any other consumer of the published SPI has to.
     */
    private fun <T> BackendResult<T>.value(): T = when (this) {
        is BackendResult.Success -> value
        else -> error("expected a successful result, got $this")
    }

    /** A worker that records its calls and answers with whatever the test wants. */
    private class RecordingWorker(private val onRun: suspend (Int) -> WorkerResult) : Worker {
        val runs = AtomicInteger(0)

        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            runs.incrementAndGet()
            return onRun(runs.get())
        }
    }

    private fun factoryOf(worker: Worker) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == "Echo") worker else null
    }

    @Test
    fun `a one-time task runs the worker and reports completion`() = runTest {
        val done = CompletableDeferred<Unit>()
        val worker = RecordingWorker {
            done.complete(Unit)
            WorkerResult.Success("hello")
        }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            val result = runtime.operations.enqueue(
                BackendTaskRequest("echo", TaskTrigger.OneTime(), "Echo", "hello")
            )
            assertEquals(BackendResult.Success(ScheduleReceipt("echo")), result)
            done.await()
            assertEquals("hello", runtime.completionEvents.replayCache.single().message)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `the backend declares its in-process limits honestly`() = runTest {
        val runtime = BackendRuntime.create(
            JvmBackend(scope = backgroundScope),
            factoryOf(RecordingWorker { WorkerResult.Success() })
        )
        try {
            assertTrue(runtime.backendCapabilities.supports(BackendCapability.ONE_TIME))
            assertTrue(runtime.backendCapabilities.supports(BackendCapability.PERIODIC))
            // Nothing is persisted, so nothing can survive the process.
            assertFalse(runtime.backendCapabilities.supports(BackendCapability.PERSISTENT_SCHEDULE))
            assertFalse(runtime.backendCapabilities.supports(BackendCapability.PROCESS_DEATH_RECOVERY))
            assertFalse(runtime.backendCapabilities.supports(BackendCapability.BOOT_RECOVERY))
            // There is no operating system in the middle that could honour these.
            assertFalse(runtime.backendCapabilities.supports(BackendCapability.NETWORK_CONSTRAINTS))
            assertFalse(runtime.backendCapabilities.supports(BackendCapability.CONTENT_URI))
            assertEquals("jvm", runtime.backendDescriptor.id.value)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an unsupported constraint is rejected instead of silently ignored`() = runTest {
        val runtime = BackendRuntime.create(
            JvmBackend(scope = backgroundScope),
            factoryOf(RecordingWorker { WorkerResult.Success() })
        )
        try {
            assertEquals(
                BackendResult.Unsupported(BackendCapability.NETWORK_CONSTRAINTS),
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "net",
                        TaskTrigger.OneTime(),
                        "Echo",
                        constraints = Constraints(requiresNetwork = true)
                    )
                )
            )
            assertEquals(
                BackendResult.Unsupported(BackendCapability.CONTENT_URI),
                runtime.operations.enqueue(
                    BackendTaskRequest("uri", TaskTrigger.ContentUri("content://test"), "Echo")
                )
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `keep does not reset an existing schedule`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            val request = BackendTaskRequest("periodic", TaskTrigger.Periodic(intervalMs = 3_600_000), "Echo")
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(request))
            advanceTimeBy(30.minutes)
            runCurrent()
            assertEquals(1, worker.runs.get())

            // The second enqueue must not restart the running loop.
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(request.copy(policy = ExistingPolicy.KEEP))
            )
            advanceTimeBy(29.minutes)
            runCurrent()
            assertEquals(1, worker.runs.get(), "KEEP restarted the existing loop")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an immediate run does not disturb the recurring schedule`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest("periodic", TaskTrigger.Periodic(intervalMs = 3_600_000), "Echo")
                )
            )
            advanceTimeBy(30.minutes)
            runCurrent()
            assertEquals(1, worker.runs.get())

            assertEquals(BackendResult.Success(Unit), backend.runNow("periodic"))
            runCurrent()
            assertEquals(2, worker.runs.get(), "the immediate run did not add exactly one run")

            // The recurring schedule is untouched: the next periodic run is still at the hour.
            advanceTimeBy(29.minutes)
            runCurrent()
            assertEquals(2, worker.runs.get())
            advanceTimeBy(2.minutes)
            runCurrent()
            assertEquals(3, worker.runs.get())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a failing task is retried and can still succeed`() = runTest {
        val attempts = AtomicInteger(0)
        val attemptSignals = Channel<Unit>(Channel.UNLIMITED)
        val worker = RecordingWorker {
            attemptSignals.trySend(Unit)
            if (attempts.incrementAndGet() < 3) WorkerResult.Retry("flaky") else WorkerResult.Success("recovered")
        }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "flaky",
                        TaskTrigger.OneTime(),
                        "Echo",
                        constraints = Constraints(backoffDelayMs = 30_000)
                    )
                )
            )
            attemptSignals.receive()
            assertEquals(1, attempts.get())

            // The retry waits for the backoff the request asked for.
            advanceTimeBy(29.seconds)
            runCurrent()
            assertEquals(1, attempts.get(), "the retry ran before the backoff elapsed")
            advanceTimeBy(2.seconds)
            runCurrent()
            attemptSignals.receive()
            assertEquals(2, attempts.get())

            advanceTimeBy(60.seconds)
            runCurrent()
            attemptSignals.receive()
            assertEquals(3, attempts.get())
            assertEquals("recovered", runtime.completionEvents.replayCache.last().message)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a worker that throws does not take the schedule down`() = runTest {
        val worker = RecordingWorker { attempt ->
            if (attempt < 3) throw IllegalStateException("boom") else WorkerResult.Success("recovered")
        }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest("periodic", TaskTrigger.Periodic(intervalMs = 3_600_000), "Echo")
                )
            )
            advanceTimeBy(3.hours + 1.minutes)
            runCurrent()
            // The periodic task runs immediately and then once per hour: four runs in three hours.
            assertEquals(4, worker.runs.get(), "the loop died with the first throw")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `cancelling a task cancels the running worker cooperatively`() = runTest {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val worker = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(BackendTaskRequest("waiting", TaskTrigger.OneTime(), "Echo"))
            )
            started.await()
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("waiting"))
            stopped.await()
            assertEquals(
                TaskState.Cancelled,
                runtime.operations.observeTaskState("waiting").value().first()
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `closing the backend cancels its own loops but not the caller's scope`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val callerJob = Job()
        val callerScope = CoroutineScope(callerJob + StandardTestDispatcher(testScheduler))
        val backend = JvmBackend(scope = callerScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        runtime.operations.enqueue(
            BackendTaskRequest("periodic", TaskTrigger.Periodic(intervalMs = 3_600_000), "Echo")
        )
        advanceTimeBy(90.minutes)
        runCurrent()
        val beforeClose = worker.runs.get()

        runtime.close()
        advanceTimeBy(5.hours)
        runCurrent()

        assertEquals(beforeClose, worker.runs.get(), "the loop kept running after close()")
        assertTrue(callerScope.isActive, "closing the backend cancelled the caller's scope")
        assertTrue(callerJob.isActive, "closing the backend cancelled the caller's job")
    }

    @Test
    fun `cancelling the caller's scope stops the backend's loops`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val callerJob = Job()
        val callerScope = CoroutineScope(callerJob + StandardTestDispatcher(testScheduler))
        val runtime = BackendRuntime.create(JvmBackend(scope = callerScope), factoryOf(worker))
        runtime.operations.enqueue(
            BackendTaskRequest("periodic", TaskTrigger.Periodic(intervalMs = 3_600_000), "Echo")
        )
        advanceTimeBy(90.minutes)
        runCurrent()
        val beforeCancel = worker.runs.get()

        // The backend's job is a child of the caller's job: the caller can take the loops
        // down, and the backend does not have to be closed for it.
        callerJob.cancel()
        advanceTimeBy(5.hours)
        runCurrent()

        assertEquals(beforeCancel, worker.runs.get(), "the loop kept running after the caller's scope was cancelled")
        runtime.close()
    }

    @Test
    fun `a cancelled task is not run again by a run-now`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(BackendTaskRequest("echo", TaskTrigger.OneTime(), "Echo"))
            )
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("echo"))

            val result = backend.runNow("echo")
            assertIs<BackendResult.Rejected>(result)
            assertEquals(RejectionReason.INVALID_REQUEST, result.reason)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a closed backend refuses new work and can be closed again`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        runtime.close()
        // Closing twice must not throw: a consumer closes what it opened, and a failure path
        // may close it again.
        runtime.close()

        assertEquals(
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
            runtime.operations.enqueue(BackendTaskRequest("echo", TaskTrigger.OneTime(), "Echo"))
        )
        assertEquals(0, worker.runs.get(), "a closed backend ran a worker")
    }

    @Test
    fun `tags, state, query and history are reported`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success("done") }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "tagged",
                        TaskTrigger.OneTime(),
                        "Echo",
                        tags = setOf("session")
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(
                TaskState.Succeeded("done"),
                runtime.operations.observeTaskState("tagged").value().first()
            )
            assertEquals(
                listOf(QueriedTask("tagged", TaskState.Succeeded("done"))),
                runtime.operations.queryTasks(BackendTaskQuery(tags = setOf("session"))).value()
            )
            assertEquals(1, runtime.operations.getExecutionHistory(10).value().size)
            runtime.operations.clearExecutionHistory()
            assertEquals(0, runtime.operations.getExecutionHistory(10).value().size)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a task whose deadline passed is skipped`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "expired",
                        TaskTrigger.OneTime(),
                        "Echo",
                        deadlineEpochMillis = System.currentTimeMillis() - 1_000
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(0, worker.runs.get(), "a task past its deadline ran anyway")
            val history = runtime.operations.getExecutionHistory(10).value()
            assertEquals(1, history.size)
            assertEquals(ExecutionStatus.SKIPPED, history.single().status)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a calendar schedule fires on its wall-clock boundary`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        // Five minutes before a 03:00 boundary, 2026-10-06T02:55Z.
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant =
                Instant.ofEpochMilli(1_791_255_300_000L + testScheduler.currentTime)
        }
        val backend = JvmBackend(clock = clock, zone = ZoneOffset.UTC, scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            val request = BackendTaskRequest("daily", TaskTrigger.OneTime(), "Echo")
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueCalendar(request, JvmCalendarSchedule.Daily(atHour = 3, atMinute = 0))
            )
            advanceTimeBy(10.minutes)
            runCurrent()
            assertEquals(1, worker.runs.get(), "the daily task did not fire on its boundary")

            // Five hours later it is still the same day: no second run.
            advanceTimeBy(5.hours)
            runCurrent()
            assertEquals(1, worker.runs.get())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a constraint the JVM cannot honour is rejected by the backend itself`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(RecordingWorker { WorkerResult.Success() }))
        try {
            // The runtime rejects it before dispatch; the backend rejects it on its own too.
            assertEquals(
                BackendResult.Unsupported(BackendCapability.DEVICE_IDLE),
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "idle",
                        TaskTrigger.OneTime(),
                        "Echo",
                        constraints = Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE))
                    )
                )
            )
        } finally {
            runtime.close()
        }
    }
}
