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
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The lifecycle and the scheduling of the sample backend, exercised against its public API.
 *
 * The tests are behavioural: they drive the backend through the public operations and observe
 * the workers it starts. Every wait is a signal of the worker itself - never a delay - and the
 * only bounded waits are the ones that prove that a worker does *not* start.
 *
 * The lifecycle races are driven against the backend itself and not against the runtime: the
 * runtime owns a close of its own and refuses the operations of a closed backend before they
 * ever reach the backend, which is exactly the race under test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InlineBackendLifecycleTest {

    /**
     * A dispatcher that runs a task only when the test says so.
     *
     * It is the way to hold a coroutine between two of its steps: a coroutine that was
     * resumed - its trigger elapsed - waits in the queue of the dispatcher until the test
     * runs it. That is the window in which a registration is replaced.
     */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val lock = Any()
        private val queue = ArrayDeque<Runnable>()
        private var signal: CountDownLatch = CountDownLatch(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(lock) {
                queue.addLast(block)
                signal.countDown()
            }
        }

        /** Arms the signal that is counted down when the next task is dispatched. */
        fun arm(): CountDownLatch = synchronized(lock) {
            CountDownLatch(1).also { signal = it }
        }

        /** Runs the next task of the queue, if there is one. */
        fun runNext() {
            val task = synchronized(lock) { queue.removeFirstOrNull() } ?: return
            task.run()
        }
    }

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

    /** Waits for the next run of a worker, with a real timeout. */
    private suspend fun Channel<String>.awaitRun(timeoutMs: Long): String? =
        withContext(Dispatchers.Default) {
            try {
                withTimeout(timeoutMs) { receive() }
            } catch (timeout: TimeoutCancellationException) {
                null
            }
        }

    /**
     * The lock that guards the state of the tasks of the backend.
     *
     * The race of a replaced registration is only reachable when the run of the older
     * registration waits for that lock while the registration is replaced. The test has to own
     * that moment, so it takes the lock itself - the only way to reproduce the race without a
     * seam in the production code.
     */
    private fun backendLock(backend: InlineBackend): Any {
        val field = InlineBackend::class.java.getDeclaredField("lock")
        field.isAccessible = true
        return field.get(backend)
    }

    /** Waits until the thread waits for the lock of the backend. */
    private fun awaitBlocked(thread: Thread, timeoutMs: Long) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) return
            LockSupport.parkNanos(1_000_000)
        }
        throw AssertionError("the run of the older registration did not wait for the lock")
    }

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
        assertEquals("payload", runs.awaitRun(10_000), "the accepted work did not run")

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
    fun `a replaced registration whose trigger has not elapsed never runs`() = runTest {
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val runs = Channel<String>(Channel.UNLIMITED)
        val dispatcher = ManualDispatcher()
        // The backend runs on the manual dispatcher: the test decides when the runs of the
        // backend happen. The host answers directly, so the run of a worker is observed in the
        // very step that starts it.
        val backend = InlineBackend(CoroutineScope(Job() + dispatcher))
        backend.start(recordingContext(executed, runs))
        try {
            // The first registration waits for its trigger.
            runBlocking {
                backend.enqueue(
                    BackendTaskRequest("replaced", TaskTrigger.OneTime(100), "Echo", "old")
                )
            }
            dispatcher.runNext()
            // The trigger of the first registration elapses: its run is resumed and waits in
            // the queue of the dispatcher. It has not entered the state machine yet.
            val resumed = dispatcher.arm()
            assertTrue(
                resumed.await(10, TimeUnit.SECONDS),
                "the trigger of the first registration did not elapse"
            )

            // A second registration replaces the first one.
            runBlocking {
                backend.enqueue(
                    BackendTaskRequest("replaced", TaskTrigger.OneTime(0), "Echo", "new")
                )
            }
            // The resumed run of the older registration runs now: it belongs to a registration
            // that is not the current one any more and must not run its request.
            dispatcher.runNext()
            // The run of the current registration runs now.
            dispatcher.runNext()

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
    fun `a replaced registration never runs the request of the older registration`() = runTest {
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val runs = Channel<String>(Channel.UNLIMITED)
        val dispatcher = ManualDispatcher()
        val backend = InlineBackend(CoroutineScope(Job() + dispatcher))
        backend.start(recordingContext(executed, runs))
        try {
            // The first registration: its run waits in the queue of the dispatcher.
            runBlocking {
                backend.enqueue(
                    BackendTaskRequest("replaced", TaskTrigger.OneTime(0), "Echo", "old")
                )
            }

            // The test owns the lock of the backend for the whole replacement: the run of the
            // older registration waits for it, and the replacement happens in the meantime.
            val stale = Thread { dispatcher.runNext() }
            synchronized(backendLock(backend)) {
                stale.start()
                awaitBlocked(stale, 10_000)
                // A second registration replaces the first one.
                runBlocking {
                    backend.enqueue(
                        BackendTaskRequest("replaced", TaskTrigger.OneTime(0), "Echo", "new")
                    )
                }
            }
            stale.join()
            // The run of the current registration runs now.
            dispatcher.runNext()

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
            assertEquals("first", runs.awaitRun(10_000), "the first worker did not start")

            // A second registration replaces the first one while its worker still runs. The
            // request to cancel the worker is not the proof that the worker exited.
            runtime.operations.enqueue(
                BackendTaskRequest("stubborn", TaskTrigger.OneTime(0), "Echo", "second")
            )
            runCurrent()

            assertNull(
                runs.awaitRun(500),
                "the second worker of the task started while the first one was still running"
            )
            assertEquals(1, peak.get(), "two workers of one task ran at the same time")

            // The worker of the first registration exits: now the second one may run. The
            // completion of the old execution does not clear the state of the new one.
            release.complete(Unit)
            assertEquals("second", runs.awaitRun(10_000), "the second worker did not start")
            assertEquals(1, peak.get(), "two workers of one task ran at the same time")
        } finally {
            release.complete(Unit)
            runCatching { runtime.close() }
        }
    }

    private companion object {
        /** The number of threads that race the close. */
        const val RACERS = 8

        /** The number of rounds the close race is repeated. */
        const val ROUNDS = 25
    }
}
