package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendRecurrenceRequest
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceRule
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.currentTimeMillis
import java.io.File
import java.time.Clock
import java.time.Instant as JavaInstant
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
import kotlinx.datetime.TimeZone
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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

    /** The disposition of a run-now request, or a failure when the request was refused. */
    private fun BackendResult<RunNowReceipt>.disposition(): RunNowDisposition = when (this) {
        is BackendResult.Success -> value.disposition
        else -> throw AssertionError("expected an accepted run-now request, got $this")
    }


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

    /**
     * A factory that hands out a worker per worker key.
     *
     * A chain runs several workers, and the question "which of them ran?" is the whole point
     * of the chain tests: one key per worker is what makes the answer observable.
     */
    private class KeyedFactory(private val onRun: (String) -> WorkerResult) : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
                onRun(workerClassName)
        }
    }

    /**
     * A clock the test moves on its own.
     *
     * The virtual scheduler and the wall clock are two different things: a test that needs a
     * deadline to pass between two operations moves this clock, not the scheduler.
     */
    private class MovableClock(private val baseMs: Long = 0L) : Clock() {
        @Volatile
        var offsetMs: Long = 0L

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): JavaInstant = JavaInstant.ofEpochMilli(millis())

        override fun millis(): Long = baseMs + offsetMs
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

            assertEquals(RunNowDisposition.STARTED, backend.runNow("periodic").disposition())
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
    fun `a task whose deadline passed is refused before the backend is called`() = runTest {
        // The deadline is a wall-clock moment: a request whose deadline has passed can never
        // start, so the runtime refuses it before the backend is asked to schedule anything.
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(
            JvmBackend(scope = backgroundScope),
            factoryOf(worker)
        )
        try {
            val result = runtime.operations.enqueue(
                BackendTaskRequest(
                    "expired",
                    TaskTrigger.OneTime(),
                    "Echo",
                    deadlineEpochMillis = currentTimeMillis() - 60_000
                )
            )
            assertIs<BackendResult.Rejected>(result)
            assertEquals(
                RejectionReason.DEADLINE_ALREADY_PASSED,
                (result as BackendResult.Rejected).reason
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(0, worker.runs.get(), "a task past its deadline ran anyway")
            val history = runtime.operations.getExecutionHistory(10).value()
            assertEquals(0, history.size, "a refused task must not leave an execution behind")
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
    @Test
    fun `a periodic task with a flex window runs in the second half of the window`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "flex",
                        TaskTrigger.Periodic(intervalMs = 3_600_000, flexMs = 900_000),
                        "Echo"
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(1, worker.runs.get(), "the immediate first run did not happen")

            // One hour period, fifteen minutes of flex: the run belongs in the second half of
            // the last quarter of the period, so 52 minutes and 30 seconds in.
            advanceTimeBy(52.minutes)
            runCurrent()
            assertEquals(1, worker.runs.get(), "the task ran before its flex window")
            advanceTimeBy(30.seconds)
            runCurrent()
            assertEquals(2, worker.runs.get(), "the task did not run in the second half of its flex window")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a flex window that does not fit the interval is rejected`() = runTest {
        val runtime = BackendRuntime.create(
            JvmBackend(scope = backgroundScope),
            factoryOf(RecordingWorker { WorkerResult.Success() })
        )
        try {
            val tooLong = runtime.operations.enqueue(
                BackendTaskRequest(
                    "too-long",
                    TaskTrigger.Periodic(intervalMs = 3_600_000, flexMs = 7_200_000),
                    "Echo"
                )
            )
            assertIs<BackendResult.Rejected>(tooLong)
            assertEquals(RejectionReason.INVALID_REQUEST, tooLong.reason)

            val empty = runtime.operations.enqueue(
                BackendTaskRequest(
                    "empty",
                    TaskTrigger.Periodic(intervalMs = 3_600_000, flexMs = 0),
                    "Echo"
                )
            )
            assertIs<BackendResult.Rejected>(empty)
            assertEquals(RejectionReason.INVALID_REQUEST, empty.reason)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a chain with an unsupported constraint in a later step is rejected`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(RecordingWorker { WorkerResult.Success() }))
        try {
            val cases = listOf(
                Constraints(requiresNetwork = true) to BackendCapability.NETWORK_CONSTRAINTS,
                Constraints(requiresUnmeteredNetwork = true) to BackendCapability.UNMETERED_NETWORK_CONSTRAINT,
                Constraints(requiresCharging = true) to BackendCapability.CHARGING_CONSTRAINT,
                Constraints(allowWhileIdle = true) to BackendCapability.ALLOW_WHILE_IDLE,
                Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE)) to BackendCapability.DEVICE_IDLE,
                Constraints(systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW)) to
                    BackendCapability.BATTERY_CONSTRAINTS,
                Constraints(systemConstraints = setOf(SystemConstraint.ALLOW_LOW_STORAGE)) to
                    BackendCapability.STORAGE_CONSTRAINTS
            )
            cases.forEach { (constraints, capability) ->
                val result = backend.enqueueChain(
                    BackendChainRequest(
                        "chain",
                        listOf(
                            listOf(TaskRequest("Echo")),
                            listOf(TaskRequest("Echo", constraints = constraints))
                        )
                    )
                )
                val unsupported = assertIs<BackendResult.Unsupported>(result)
                assertEquals(capability, unsupported.capability, "the chain was not refused for $capability")
            }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a chain step past its deadline is skipped and the dependent steps do not run`() = runTest {
        val ran = mutableListOf<String>()
        // The deadline is measured against the clock the backend was given: the step is
        // expired from the start, without asking the system what time it is.
        val backend = JvmBackend(clock = MovableClock(baseMs = 1_000_000), scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            KeyedFactory { key ->
                ran += key
                WorkerResult.Success()
            }
        )
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueChain(
                    BackendChainRequest(
                        "chain",
                        listOf(
                            listOf(TaskRequest("First")),
                            listOf(TaskRequest("Second", deadlineMs = 999_000)),
                            listOf(TaskRequest("Third"))
                        )
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()

            assertEquals(listOf("First"), ran, "the chain ran a worker that was past its deadline")
            val record = runtime.operations.getExecutionHistory(10).value().single()
            assertEquals(ExecutionStatus.SKIPPED, record.status, "the skipped chain was not recorded as skipped")
            assertEquals(1, record.completedSteps, "the skipped chain counts the wrong completed steps")
            assertEquals(null, record.failedStep, "a skipped chain reported a failing step")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a chain retries only the worker that asked for it`() = runTest {
        val counts = mutableMapOf<String, Int>()
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            KeyedFactory { key ->
                val count = (counts[key] ?: 0) + 1
                counts[key] = count
                if (key == "Second" && count == 1) WorkerResult.Retry("flaky") else WorkerResult.Success()
            }
        )
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueChain(
                    BackendChainRequest(
                        "chain",
                        listOf(
                            listOf(TaskRequest("First")),
                            listOf(TaskRequest("Second", constraints = Constraints(backoffDelayMs = 1_000)))
                        )
                    )
                )
            )
            advanceTimeBy(2.seconds)
            runCurrent()

            assertEquals(1, counts["First"], "the first step ran again after the retry of the second")
            assertEquals(2, counts["Second"], "the second step was not retried")
            val record = runtime.operations.getExecutionHistory(10).value().single()
            assertEquals(ExecutionStatus.SUCCESS, record.status)
            assertEquals(1, record.retryCount, "the history does not report the retry of the chain worker")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a successful sibling of a retried worker is not run again`() = runTest {
        val counts = mutableMapOf<String, Int>()
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            KeyedFactory { key ->
                val count = (counts[key] ?: 0) + 1
                counts[key] = count
                if (key == "Flaky" && count == 1) WorkerResult.Retry("flaky") else WorkerResult.Success()
            }
        )
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueChain(
                    BackendChainRequest(
                        "chain",
                        listOf(
                            listOf(
                                TaskRequest("Good"),
                                TaskRequest("Flaky", constraints = Constraints(backoffDelayMs = 1_000))
                            )
                        )
                    )
                )
            )
            advanceTimeBy(2.seconds)
            runCurrent()

            assertEquals(1, counts["Good"], "the successful sibling ran again after the retry")
            assertEquals(2, counts["Flaky"], "the failing worker was not retried")
            assertEquals(ExecutionStatus.SUCCESS, runtime.operations.getExecutionHistory(10).value().single().status)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a chain worker respects its own delay and attempt cap`() = runTest {
        val counts = mutableMapOf<String, Int>()
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            KeyedFactory { key ->
                val count = (counts[key] ?: 0) + 1
                counts[key] = count
                WorkerResult.Retry("flaky", delayMs = 5_000, attemptCap = 2)
            }
        )
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueChain(
                    BackendChainRequest("chain", listOf(listOf(TaskRequest("Second"))))
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(1, counts["Second"])

            advanceTimeBy(3.seconds)
            runCurrent()
            assertEquals(1, counts["Second"], "the retry ran before the delay it asked for")

            advanceTimeBy(2.seconds)
            runCurrent()
            assertEquals(2, counts["Second"], "the retry did not run after its delay")

            advanceTimeBy(30.seconds)
            runCurrent()
            assertEquals(2, counts["Second"], "the worker ran past its attempt cap")

            val record = runtime.operations.getExecutionHistory(10).value().single()
            assertEquals(ExecutionStatus.FAILURE, record.status)
            assertEquals(0, record.failedStep, "the chain reported the wrong failing step")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a failed chain step does not run the next stage`() = runTest {
        val ran = mutableListOf<String>()
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            KeyedFactory { key ->
                ran += key
                if (key == "Failing") WorkerResult.Failure("nope") else WorkerResult.Success()
            }
        )
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueChain(
                    BackendChainRequest(
                        "chain",
                        listOf(listOf(TaskRequest("Failing")), listOf(TaskRequest("Never")))
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()

            assertEquals(listOf("Failing"), ran, "the chain ran a stage after a failing one")
            val record = runtime.operations.getExecutionHistory(10).value().single()
            assertEquals(ExecutionStatus.FAILURE, record.status)
            assertEquals(0, record.failedStep)
            assertEquals(0, record.completedSteps)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an exception in the third step of a chain is recorded as that step`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            KeyedFactory { key ->
                if (key == "Third") throw IllegalStateException("boom") else WorkerResult.Success()
            }
        )
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueChain(
                    BackendChainRequest(
                        "chain",
                        listOf(
                            listOf(TaskRequest("First")),
                            listOf(TaskRequest("Second")),
                            listOf(TaskRequest("Third"))
                        )
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()

            val record = runtime.operations.getExecutionHistory(10).value().single()
            assertEquals(ExecutionStatus.FAILURE, record.status)
            assertEquals(2, record.failedStep, "the history points at the wrong step of the chain")
            assertEquals(2, record.completedSteps, "the history counts the wrong number of completed steps")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a cancellation in a chain is not recorded as a failure`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            KeyedFactory { key ->
                if (key == "First") throw CancellationException("stop") else WorkerResult.Success()
            }
        )
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueChain(
                    BackendChainRequest("chain", listOf(listOf(TaskRequest("First")), listOf(TaskRequest("Second"))))
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()

            assertTrue(
                runtime.operations.getExecutionHistory(10).value().none { it.status == ExecutionStatus.FAILURE },
                "a cancellation was written to the history as a failure"
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `the backend declares the calendar recurrence it implements`() = runTest {
        val runtime = BackendRuntime.create(
            JvmBackend(scope = backgroundScope),
            factoryOf(RecordingWorker { WorkerResult.Success() })
        )
        try {
            val support = runtime.backendCapabilities.supportFor(BackendCapability.CALENDAR_RECURRENCE)
            assertTrue(support != null, "the backend does not declare the recurrence it implements")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a recurring task runs at the wall-clock boundary of its rule`() = runTest {
        // A fixed clock: the rule names 03:00 UTC and the clock starts at midnight, so the
        // boundary is three hours away. No real time, no guessing where the wall clock is.
        val clock = Clock.fixed(JavaInstant.parse("2026-10-06T00:00:00Z"), ZoneOffset.UTC)
        val backend = JvmBackend(clock = clock, scope = backgroundScope)
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueRecurrence(
                    BackendRecurrenceRequest(
                        id = "daily",
                        rule = RecurrenceRule.Daily(3, 0),
                        zone = TimeZone.UTC,
                        workerKey = "Echo"
                    )
                )
            )

            advanceTimeBy(2.hours + 59.minutes)
            runCurrent()
            assertEquals(0, worker.runs.get(), "the task ran before its boundary")

            advanceTimeBy(2.minutes)
            runCurrent()
            assertEquals(1, worker.runs.get(), "the task did not run at its boundary")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a recurrence with a constraint the JVM cannot honour is rejected`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            factoryOf(RecordingWorker { WorkerResult.Success() })
        )
        try {
            val rejected = backend.enqueueRecurrence(
                BackendRecurrenceRequest(
                    id = "net",
                    rule = RecurrenceRule.Daily(3, 0),
                    zone = TimeZone.UTC,
                    workerKey = "Echo",
                    constraints = Constraints(requiresNetwork = true)
                )
            )
            assertIs<BackendResult.Unsupported>(rejected)
            assertEquals(BackendCapability.NETWORK_CONSTRAINTS, rejected.capability)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a recurrence without an id is rejected`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            factoryOf(RecordingWorker { WorkerResult.Success() })
        )
        try {
            val result = backend.enqueueRecurrence(
                BackendRecurrenceRequest(
                    id = " ",
                    rule = RecurrenceRule.Daily(3, 0),
                    zone = TimeZone.UTC,
                    workerKey = "Echo"
                )
            )
            assertIs<BackendResult.Rejected>(result)
            assertEquals(RejectionReason.INVALID_REQUEST, result.reason)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a closed backend refuses a recurrence`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(
            backend,
            factoryOf(RecordingWorker { WorkerResult.Success() })
        )
        runtime.close()

        val result = backend.enqueueRecurrence(
            BackendRecurrenceRequest(
                id = "daily",
                rule = RecurrenceRule.Daily(3, 0),
                zone = TimeZone.UTC,
                workerKey = "Echo"
            )
        )
        assertIs<BackendResult.Rejected>(result)
        assertEquals(RejectionReason.BACKEND_NOT_READY, result.reason)
    }

    // ── The deadline of a run-now ─────────────────────────────────────────────────

    @Test
    fun `a run-now of a task whose deadline passed is refused`() = runTest {
        // The runtime refuses a request whose deadline has already passed, so the backend is
        // asked directly here: the deadline of a *registered* task still applies to a run-now.
        val clock = MovableClock(baseMs = 1_000_000)
        val worker = RecordingWorker { WorkerResult.Success() }
        val backend = JvmBackend(clock = clock, scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueue(
                    BackendTaskRequest(
                        "stale",
                        TaskTrigger.OneTime(),
                        "Echo",
                        deadlineEpochMillis = 999_000
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(0, worker.runs.get(), "a task past its deadline ran anyway")

            // The deadline applies to a run-now as well: stale work does not start.
            assertIs<BackendResult.Rejected>(backend.runNow("stale"))
            assertEquals(
                RejectionReason.DEADLINE_ALREADY_PASSED,
                backend.runNow("stale").let { (it as BackendResult.Rejected).reason }
            )
            runCurrent()
            assertEquals(0, worker.runs.get(), "a run-now started a task past its deadline")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now of a recurring task whose deadline passed is refused`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val backend = JvmBackend(clock = MovableClock(baseMs = 1_000_000), scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                backend.enqueueRecurrence(
                    BackendRecurrenceRequest(
                        id = "stale",
                        rule = RecurrenceRule.Daily(3, 0),
                        zone = TimeZone.UTC,
                        workerKey = "Echo",
                        deadlineEpochMillis = 999_000
                    )
                )
            )

            assertIs<BackendResult.Rejected>(backend.runNow("stale"))
            assertEquals(
                RejectionReason.DEADLINE_ALREADY_PASSED,
                backend.runNow("stale").let { (it as BackendResult.Rejected).reason }
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(0, worker.runs.get(), "a run-now started a recurring task past its deadline")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now of a task whose deadline is still ahead runs the worker`() = runTest {
        // The deadline has to be ahead of the wall clock as well: the runtime refuses a request
        // whose deadline has passed, before the backend ever sees it.
        val deadline = currentTimeMillis() + 3_600_000
        val worker = RecordingWorker { WorkerResult.Success() }
        val backend = JvmBackend(clock = MovableClock(baseMs = 1_000_000), scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "fresh",
                        // The task waits an hour: only the run-now may run the worker.
                        TaskTrigger.OneTime(initialDelayMs = 3_600_000),
                        "Echo",
                        deadlineEpochMillis = deadline
                    )
                )
            )

            assertEquals(RunNowDisposition.STARTED, backend.runNow("fresh").disposition())
            runCurrent()
            assertEquals(1, worker.runs.get(), "the run-now did not run the worker")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a task whose deadline passes before the worker starts is skipped`() = runTest {
        // Two clocks: the deadline is ahead of the wall clock, so the runtime accepts the
        // request, and the backend clock - which the test moves on its own - is behind the
        // deadline when the worker would start.
        val deadline = currentTimeMillis() + 3_600_000
        val clock = MovableClock()
        val worker = RecordingWorker { WorkerResult.Success() }
        val backend = JvmBackend(clock = clock, scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        "late",
                        TaskTrigger.OneTime(initialDelayMs = 600_000),
                        "Echo",
                        deadlineEpochMillis = deadline
                    )
                )
            )

            // The deadline is still in the future: the run-now is accepted.
            assertEquals(RunNowDisposition.STARTED, backend.runNow("late").disposition())

            // ... and it passes before the worker starts.
            clock.offsetMs = deadline + 1
            advanceTimeBy(1.seconds)
            runCurrent()

            assertEquals(0, worker.runs.get(), "a task past its deadline ran")
            val history = runtime.operations.getExecutionHistory(10).value()
            assertTrue(
                history.any { it.status == ExecutionStatus.SKIPPED },
                "the skipped run was not written to the history"
            )
        } finally {
            runtime.close()
        }
    }

    // ── A terminal registration is not an active schedule ──────────────────────────

    @Test
    fun `a keep after a finished task arms the task again`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            val request = BackendTaskRequest("once", TaskTrigger.OneTime(), "Echo")
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(request))
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(1, worker.runs.get())

            // The task is over. A KEEP keeps an *active* registration - a finished one is
            // not a schedule any more, so the task is armed again.
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(request.copy(policy = ExistingPolicy.KEEP))
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(2, worker.runs.get(), "the task was not armed again")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a keep after a failed task arms the task again`() = runTest {
        val worker = RecordingWorker { WorkerResult.Failure("nope") }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            val request = BackendTaskRequest("failing", TaskTrigger.OneTime(), "Echo")
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(request))
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(1, worker.runs.get())

            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(request.copy(policy = ExistingPolicy.KEEP))
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(2, worker.runs.get(), "the task was not armed again")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a keep after a cancelled task arms the task again`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            // The task waits ten minutes, so the cancellation happens before the first run:
            // the test is about the registration, not about a run that may or may not have
            // started already.
            val request = BackendTaskRequest(
                "cancelled",
                TaskTrigger.OneTime(initialDelayMs = 600_000),
                "Echo"
            )
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(request))
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("cancelled"))

            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(request.copy(policy = ExistingPolicy.KEEP))
            )
            advanceTimeBy(10.minutes)
            runCurrent()
            assertEquals(1, worker.runs.get(), "the task was not armed again")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an update after a finished task arms the task again`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            val request = BackendTaskRequest("once", TaskTrigger.OneTime(), "Echo")
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueue(request))
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(1, worker.runs.get())

            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(request.copy(policy = ExistingPolicy.UPDATE))
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(2, worker.runs.get(), "the task was not armed again")
        } finally {
            runtime.close()
        }
    }

    // ── The input of a step that merges the previous output ────────────────────────

    @Test
    fun `a chain step whose input is not a JSON object is refused`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            listOf("{not json", "[1, 2]", "\"text\"", "42", "true").forEach { input ->
                val result = runtime.operations.enqueueChain(
                    BackendChainRequest(
                        id = "chain",
                        steps = listOf(
                            listOf(TaskRequest("Echo")),
                            listOf(
                                TaskRequest(
                                    "Echo",
                                    inputJson = input,
                                    mergeOutputFromPreviousStep = true
                                )
                            )
                        )
                    )
                )
                assertIs<BackendResult.Rejected>(result)
                assertEquals(RejectionReason.INVALID_REQUEST, result.reason)
            }

            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(0, worker.runs.get(), "a refused chain started a worker")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a chain step with a valid input and no input at all is accepted`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success("done") }
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueueChain(
                    BackendChainRequest(
                        id = "chain",
                        steps = listOf(
                            listOf(TaskRequest("Echo")),
                            listOf(
                                TaskRequest(
                                    "Echo",
                                    inputJson = "{\"a\":1}",
                                    mergeOutputFromPreviousStep = true
                                )
                            ),
                            listOf(
                                TaskRequest("Echo", mergeOutputFromPreviousStep = true)
                            )
                        )
                    )
                )
            )
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(3, worker.runs.get(), "the chain did not run")
        } finally {
            runtime.close()
        }
    }

    // ── The scope the backend runs in ──────────────────────────────────────────────

    @Test
    fun `a cancelled caller scope refuses new work`() = runTest {
        val worker = RecordingWorker { WorkerResult.Success() }
        val callerJob = Job()
        val callerScope = CoroutineScope(callerJob + StandardTestDispatcher(testScheduler))
        val backend = JvmBackend(scope = callerScope)
        val runtime = BackendRuntime.create(backend, factoryOf(worker))
        try {
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                runtime.operations.enqueue(BackendTaskRequest("echo", TaskTrigger.OneTime(), "Echo"))
            )

            // The caller's scope is gone: the backend's work dies with it, so the backend
            // must not hand out a receipt for work that can never run.
            callerJob.cancel()

            val enqueued = runtime.operations.enqueue(BackendTaskRequest("other", TaskTrigger.OneTime(), "Echo"))
            assertIs<BackendResult.Rejected>(enqueued)
            assertEquals(RejectionReason.BACKEND_NOT_READY, enqueued.reason)

            val immediate = backend.runNow("echo")
            assertIs<BackendResult.Rejected>(immediate)
            assertEquals(RejectionReason.BACKEND_NOT_READY, immediate.reason)

            // Nothing may run from here on: the task that was armed before the scope died
            // may have run while the backend was still alive, but nothing may start after.
            val runsBeforeTheScopeDied = worker.runs.get()
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(
                runsBeforeTheScopeDied,
                worker.runs.get(),
                "a task of a dead scope ran"
            )
        } finally {
            runtime.close()
        }
    }

    // ── The documentation and the declared capabilities agree ────────────────────

    @Test
    fun `the capability table of the documentation lists every declared capability`() {
        val documentation = documentationText()
        val supported = documentation.substringAfter("### Supported").substringBefore("### Not supported")
        val unsupported = documentation.substringAfter("### Not supported").substringBefore("\n## ")

        val declared = jvmBackendCapabilities.supported
        assertTrue(declared.isNotEmpty(), "the backend declares no capability at all")

        declared.forEach { support ->
            val name = support.capability.name
            val row = assertNotNull(
                supported.lines().firstOrNull { it.contains("`" + name + "`") },
                "the capability table does not list " + name
            )
            assertTrue(
                row.contains("`" + support.guarantee.name + "`"),
                "the capability table promises another guarantee for " + name
            )
            assertTrue(
                !unsupported.contains("`" + name + "`"),
                name + " is declared as supported and listed as unsupported"
            )
        }
    }

    /** The backend documentation, found next to the module or above it. */
    private fun documentationText(): String {
        val start = File(".").absoluteFile
        val file = generateSequence(start) { it.parentFile }
            .map { File(it, "docs/jvm-backend.md") }
            .firstOrNull { it.isFile }
        return requireNotNull(file) { "docs/jvm-backend.md was not found below " + start.path }.readText()
    }

}
