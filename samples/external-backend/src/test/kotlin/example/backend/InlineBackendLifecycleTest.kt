package example.backend

import dev.brewkits.kmpworkmanager.backend.BackendConfiguration
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendLogger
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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The lifecycle and the scheduling of the sample backend, exercised against its public API.
 *
 * The tests are behavioural: they drive the backend through the public operations and observe
 * the workers it starts. Every wait is a signal of the worker itself - never a delay - and the
 * scheduler of the test decides when the backend runs: a step that must not happen is proved by
 * a non-blocking read of the channel of the runs, not by a timeout.
 *
 * The lifecycle races are driven against the backend itself and not against the runtime: the
 * runtime owns a close of its own and refuses the operations of a closed backend before they
 * ever reach the backend, which is exactly the race under test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InlineBackendLifecycleTest {

    /** The worker of the lifecycle tests: it reports every run it starts. */
    private class ReportingWorker(private val runs: Channel<String>) : Worker {
        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            runs.send(input ?: "")
            return WorkerResult.Success(input)
        }
    }

    /**
     * The worker of the replacement test: its first run ignores the cancellation and stays
     * alive until the test releases it.
     */
    private class StubbornWorker(
        private val runs: Channel<String>,
        private val release: CompletableDeferred<Unit>,
        private val active: AtomicInteger,
        private val peak: AtomicInteger
    ) : Worker {
        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            val running = active.incrementAndGet()
            peak.updateAndGet { current -> maxOf(current, running) }
            try {
                runs.send(input ?: "")
                if (input == "first") {
                    // The worker ignores the cancellation: it stays alive until the test
                    // releases it, so the request to cancel it is not the proof that it exited.
                    withContext(NonCancellable) { release.await() }
                }
                return WorkerResult.Success(input)
            } finally {
                active.decrementAndGet()
            }
        }
    }

    /** A factory that resolves the workers of the tests. */
    private fun factoryOf(vararg workers: Pair<String, Worker>) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            workers.firstOrNull { it.first == workerClassName }?.second
    }

    /** A context whose execution host answers every request at once. */
    private fun contextOf(): BackendContext = BackendContext(
        executionHost = BackendExecutionHost { WorkerResult.Success(null) },
        logger = BackendLogger { _, _, _, _ -> },
        configuration = BackendConfiguration()
    )

    /** A context whose execution host records every request it is asked to execute. */
    private fun recordingContext(
        executed: MutableList<String>,
        runs: Channel<String>
    ): BackendContext = BackendContext(
        executionHost = BackendExecutionHost { request ->
            val input = request.inputJson ?: ""
            synchronized(executed) { executed += input }
            runs.send(input)
            WorkerResult.Success(null)
        },
        logger = BackendLogger { _, _, _, _ -> },
        configuration = BackendConfiguration()
    )

    @Test
    fun `a closed backend refuses the operations that arrive after the close`() = runTest {
        val backend = InlineBackend(backgroundScope)
        backend.start(contextOf())
        runBlocking {
            backend.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(0), "Echo", null))
        }

        backend.close()

        // The backend is closed for good: it accepts no registration and no execution any more.
        val enqueued = runBlocking {
            backend.enqueue(BackendTaskRequest("after-close", TaskTrigger.OneTime(0), "Echo", null))
        }
        assertEquals(BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY), enqueued)
        val started = runBlocking { backend.runNow(BackendRunNowRequest("after-close")) }
        assertEquals(BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY), started)
    }

    @Test
    fun `a closed backend refuses the operations that race the close`() = runTest {
        // The race is repeated: a single round is a race that either side may win, but the
        // defect under test - an operation that reports an unknown task although the task was
        // registered - must not survive a single round, let alone many.
        val unknown = Collections.synchronizedList(mutableListOf<BackendResult<RunNowReceipt>>())
        repeat(ROUNDS) {
            val backend = InlineBackend()
            backend.start(contextOf())
            runBlocking {
                backend.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(60_000), "Echo", null))
            }

            val stop = AtomicBoolean(false)
            val running = CountDownLatch(RACERS)
            val racers = (1..RACERS).map {
                Thread {
                    runBlocking {
                        running.countDown()
                        while (!stop.get()) {
                            unknown += backend.runNow(BackendRunNowRequest("task"))
                        }
                    }
                }.apply { start() }
            }
            running.await()
            backend.close()
            stop.set(true)
            racers.forEach { it.join() }
        }

        // The task was registered, so a run-now that raced the close may be refused - but it
        // is never told that the task is unknown: the backend is closed, not forgetful.
        val reported = unknown.filterIsInstance<BackendResult.Rejected>()
            .filter { it.reason == RejectionReason.UNKNOWN_TASK }
        assertTrue(
            reported.isEmpty(),
            "a run-now that raced the close reported an unknown task: " + reported
        )
    }

    @Test
    fun `an operation that was accepted before the close leaves a consistent backend behind`() = runTest {
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val runs = Channel<String>(Channel.UNLIMITED)
        val backend = InlineBackend(backgroundScope)
        backend.start(recordingContext(executed, runs))
        runBlocking {
            backend.enqueue(BackendTaskRequest("accepted", TaskTrigger.OneTime(0), "Echo", "payload"))
        }
        // The scheduler of the test runs the backend: the accepted work runs in this step.
        runCurrent()
        assertEquals("payload", runs.tryReceive().getOrNull(), "the accepted work did not run")

        backend.close()

        // The accepted work may be cancelled by the close - that is allowed - but the backend
        // accepts nothing any more, and it never runs the accepted work a second time.
        val afterClose = runBlocking {
            backend.enqueue(BackendTaskRequest("after-close", TaskTrigger.OneTime(0), "Echo", "payload"))
        }
        assertEquals(BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY), afterClose)
        assertEquals(
            listOf("payload"),
            executed.toList(),
            "the accepted work was not run exactly once"
        )
    }

    @Test
    fun `a replaced registration never runs the request of the older registration`() = runTest {
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val runs = Channel<String>(Channel.UNLIMITED)
        val backend = InlineBackend(backgroundScope)
        backend.start(recordingContext(executed, runs))
        try {
            // The first registration waits for its trigger.
            backend.enqueue(
                BackendTaskRequest("replaced", TaskTrigger.OneTime(100), "Echo", "old")
            )
            // The scheduler of the test runs the backend: the run of the first registration
            // waits for its trigger.
            runCurrent()
            // The virtual time reaches the moment the trigger elapses. The run of the older
            // registration is resumed, but it did not enter the state machine yet: the
            // scheduler runs it only when the test says so.
            advanceTimeBy(100)

            // A second registration replaces the first one.
            backend.enqueue(
                BackendTaskRequest("replaced", TaskTrigger.OneTime(0), "Echo", "new")
            )
            // The queued work runs now: the run of the older registration belongs to a
            // registration that is not the current one any more and must not run its request,
            // while the run of the current registration runs its own request exactly once.
            runCurrent()

            assertEquals(
                listOf("new"),
                executed.toList(),
                "the worker of the task did not run exactly the request of the current registration"
            )
        } finally {
            runCatching { backend.close() }
        }
    }

    @Test
    fun `a registration that replaces a running task waits for the worker that still runs`() = runTest {
        val runs = Channel<String>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val runtime = BackendRuntime.create(
            InlineBackend(backgroundScope),
            factoryOf("Echo" to StubbornWorker(runs, release, active, peak))
        )
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("stubborn", TaskTrigger.OneTime(0), "Echo", "first")
            )
            // The scheduler of the test runs the backend: the worker of the first registration
            // starts in this step and stays alive until the test releases it.
            runCurrent()
            assertEquals(
                "first",
                runs.tryReceive().getOrNull(),
                "the first worker did not start"
            )

            // A second registration replaces the first one while its worker still runs. The
            // request to cancel the worker is not the proof that the worker exited.
            runtime.operations.enqueue(
                BackendTaskRequest("stubborn", TaskTrigger.OneTime(0), "Echo", "second")
            )
            // The scheduler runs the run of the new registration: it finds the slot of the
            // task busy and waits for the worker that runs now.
            runCurrent()

            // The scheduler is manual: nothing runs that the test did not start. The run of
            // the new registration has reached the point where it waits for the slot, so the
            // channel proves that the second worker did not start.
            assertNull(
                runs.tryReceive().getOrNull(),
                "the second worker of the task started while the first one was still running"
            )
            assertEquals(1, peak.get(), "two workers of one task ran at the same time")

            // The worker of the first registration exits: now the second one may run. The
            // completion of the old execution does not clear the state of the new one. The
            // scheduler runs the whole chain of the hand-over: the exit of the first worker,
            // the release of the slot of the task and the start of the second one.
            release.complete(Unit)
            runCurrent()
            assertEquals(
                "second",
                runs.tryReceive().getOrNull(),
                "the second worker did not start"
            )
            assertEquals(1, peak.get(), "two workers of one task ran at the same time")
        } finally {
            release.complete(Unit)
            runCatching { runtime.close() }
        }
    }

    @Test
    fun `a cancelled task keeps its slot until the worker has physically exited`() = runTest {
        val runs = Channel<String>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val runtime = BackendRuntime.create(
            InlineBackend(backgroundScope),
            factoryOf("Echo" to StubbornWorker(runs, release, active, peak))
        )
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("stubborn", TaskTrigger.OneTime(0), "Echo", "first")
            )
            // The scheduler of the test runs the backend: the worker of the first registration
            // starts in this step and stays alive until the test releases it.
            runCurrent()
            assertEquals(
                "first",
                runs.tryReceive().getOrNull(),
                "the first worker did not start"
            )

            // The task is cancelled: its registration is gone, but its worker still runs. The
            // request to cancel a worker is not the proof that the worker exited.
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("stubborn"))
            // The registration of the task is gone: a run-now of it does not know the task.
            val refused = runtime.operations.runNow(BackendRunNowRequest("stubborn"))
            assertEquals(
                RejectionReason.UNKNOWN_TASK,
                assertIs<BackendResult.Rejected>(refused).reason,
                "a run-now of a cancelled task must not find the task"
            )

            // The task is registered again while the worker of the cancelled registration
            // still runs: the new registration waits for the same slot.
            runtime.operations.enqueue(
                BackendTaskRequest("stubborn", TaskTrigger.OneTime(0), "Echo", "second")
            )
            runCurrent()
            assertNull(
                runs.tryReceive().getOrNull(),
                "the second worker of the task started while the first one was still running"
            )
            assertEquals(1, peak.get(), "two workers of one task ran at the same time")

            // The worker of the cancelled registration exits: now the new registration may run.
            release.complete(Unit)
            runCurrent()
            assertEquals(
                "second",
                runs.tryReceive().getOrNull(),
                "the worker of the new registration did not start"
            )
            assertEquals(1, peak.get(), "two workers of one task ran at the same time")
        } finally {
            release.complete(Unit)
            runCatching { runtime.close() }
        }
    }

    @Test
    fun `a run-now of a replaced registration does not join the execution of the older one`() =
        runTest {
            val runs = Channel<String>(Channel.UNLIMITED)
            val release = CompletableDeferred<Unit>()
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val runtime = BackendRuntime.create(
                InlineBackend(backgroundScope),
                factoryOf("Echo" to StubbornWorker(runs, release, active, peak))
            )
            try {
                runtime.operations.enqueue(
                    BackendTaskRequest("stale", TaskTrigger.OneTime(0), "Echo", "first")
                )
                runCurrent()
                assertEquals(
                    "first",
                    runs.tryReceive().getOrNull(),
                    "the worker of the older registration did not start"
                )

                // The registration is replaced while the worker of the older one still runs.
                runtime.operations.enqueue(
                    BackendTaskRequest("stale", TaskTrigger.OneTime(0), "Echo", "second")
                )

                // The run-now of the new registration must not join the execution of the older
                // one: that execution belongs to a registration that is not current any more.
                val refused = runtime.operations.runNow(BackendRunNowRequest("stale"))
                val rejected = assertIs<BackendResult.Rejected>(refused)
                assertEquals(
                    RejectionReason.INVALID_REQUEST,
                    rejected.reason,
                    "a run-now must not join the execution of an older registration"
                )
                runCurrent()
                assertNull(
                    runs.tryReceive().getOrNull(),
                    "the second worker of the task started while the first one was still running"
                )
                assertEquals(1, peak.get(), "two workers of one task ran at the same time")

                // The worker of the older registration exits: the new registration runs its
                // own worker - and nothing else: the refused request reserved no follow-up.
                release.complete(Unit)
                runCurrent()
                assertEquals(
                    "second",
                    runs.tryReceive().getOrNull(),
                    "the worker of the new registration did not start"
                )
                assertNull(
                    runs.tryReceive().getOrNull(),
                    "the refused request reserved a follow-up that ran a second worker"
                )
                assertEquals(1, peak.get(), "two workers of one task ran at the same time")
            } finally {
                release.complete(Unit)
                runCatching { runtime.close() }
            }
        }

    @Test
    fun `a backend refuses the operations that arrive after the scope of the caller was cancelled`() =
        runTest {
            val callerJob = Job()
            val backend = InlineBackend(
                CoroutineScope(callerJob + StandardTestDispatcher(testScheduler))
            )
            backend.start(contextOf())
            try {
                backend.enqueue(
                    BackendTaskRequest("task", TaskTrigger.OneTime(60_000), "Echo", null)
                )

                // The caller cancels its scope: the backend belongs to that scope and its work
                // stops with it.
                callerJob.cancel()

                val enqueued = backend.enqueue(
                    BackendTaskRequest("task", TaskTrigger.OneTime(0), "Echo", null)
                )
                assertEquals(
                    BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
                    enqueued,
                    "a backend whose caller scope was cancelled must not accept a registration"
                )
                val started = backend.runNow(BackendRunNowRequest("task"))
                assertEquals(
                    BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
                    started,
                    "a backend whose caller scope was cancelled must not accept a run-now"
                )
            } finally {
                runCatching { backend.close() }
            }
        }

    @Test
    fun `an execution that is cancelled before it starts leaves no worker and no stuck slot`() =
        runTest {
            val executed = Collections.synchronizedList(mutableListOf<String>())
            val runs = Channel<String>(Channel.UNLIMITED)
            val backend = InlineBackend(
                CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
            )
            backend.start(recordingContext(executed, runs))
            try {
                backend.enqueue(
                    BackendTaskRequest("lazy", TaskTrigger.OneTime(60_000), "Echo", "old")
                )
                val receipt = backend.runNow(BackendRunNowRequest("lazy"))
                assertEquals(
                    RunNowDisposition.STARTED,
                    assertIs<BackendResult.Success<RunNowReceipt>>(receipt).value.disposition
                )

                // The execution is cancelled before the body of its coroutine runs: the worker
                // never starts, and the slot of the task must not stay reserved for good.
                backend.cancel("lazy")
                runCurrent()
                assertEquals(
                    emptyList(),
                    executed.toList(),
                    "the worker of a cancelled execution must not run"
                )

                // The task is registered again: the slot of the cancelled execution was
                // released, so the new registration runs its own worker.
                backend.enqueue(
                    BackendTaskRequest("lazy", TaskTrigger.OneTime(0), "Echo", "new")
                )
                runCurrent()
                assertEquals(
                    listOf("new"),
                    executed.toList(),
                    "the new registration did not run its worker"
                )
            } finally {
                runCatching { backend.close() }
            }
        }

    private companion object {
        /** The number of threads that race the close. */
        const val RACERS = 8

        /** The number of rounds the close race is repeated. */
        const val ROUNDS = 25
    }
}
