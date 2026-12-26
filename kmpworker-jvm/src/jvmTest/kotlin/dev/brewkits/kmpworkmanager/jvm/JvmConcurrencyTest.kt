package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The races the scheduler engine has to survive.
 *
 * Issue #8 asks for one thing above all: the engine must behave correctly when enqueue,
 * cancel, run-now and close happen *at the same time*. The tests here pin that behaviour
 * down.
 *
 * ## How a race is staged
 *
 * The engine is a JVM backend, so its operations are called from arbitrary threads. The
 * tests therefore do not fake concurrency with a sleep - a sleep is a guess about timing, and
 * a guess is not a test. Instead:
 *
 * - The racing operations run on real threads ([Dispatchers.Default]).
 * - They are released together by a [CompletableDeferred], so they overlap in time without
 *   anybody guessing how long the overlap lasts.
 * - The engine's own loops run on the test scheduler, so the *consequences* of the race are
 *   observed with the virtual clock and asserted as counts - "one loop", "one execution",
 *   "no run after the cancellation" - rather than as internal fields.
 *
 * ## Why the race is staged with [runBlocking] and not with a suspending await
 *
 * A test that suspends while real threads are running lets the test scheduler advance the
 * virtual clock on its own, because a suspended test has nothing else to do. The engine's
 * loops then fire during the race, and the counts the test asserts stop being about the race
 * at all. Blocking the test thread with [runBlocking] keeps the clock where it is: the race
 * happens, and the clock only moves when the test moves it.
 *
 * ## What each race is allowed to end in
 *
 * A race has more than one legitimate outcome - whoever wins the lock wins the race. The
 * tests therefore assert the invariant that holds for *every* outcome, and they spell out the
 * acceptable set where the outcome is observable.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JvmConcurrencyTest {

    /** A worker that counts its calls and answers with whatever the test wants. */
    private class CountingRunner(private val onRun: suspend (Int) -> WorkerResult = { WorkerResult.Success() }) :
        JvmTaskRunner {
        val runs = AtomicInteger(0)

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            val run = runs.incrementAndGet()
            return onRun(run)
        }
    }

    /**
     * A worker that parks until the test lets it go.
     *
     * This is what makes "while the worker is running" observable: the worker is inside the
     * backend, the test is outside, and the two are connected by two deferreds.
     */
    private class ParkingRunner : JvmTaskRunner {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runs = AtomicInteger(0)

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs.incrementAndGet()
            started.complete(Unit)
            release.await()
            return WorkerResult.Success()
        }
    }

    /**
     * A worker that ignores the cancellation and finishes its work anyway.
     *
     * The cancellation of a worker is cooperative, so a worker *may* come back after it was
     * cancelled. The engine has to survive that: the result belongs to the generation it
     * started in and may not be published for the task that replaced it.
     */
    private class StubbornRunner : JvmTaskRunner {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runs = AtomicInteger(0)

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs.incrementAndGet()
            started.complete(Unit)
            try {
                release.await()
            } catch (cause: CancellationException) {
                // The worker does not stop: it finishes its work and reports the result.
            }
            return WorkerResult.Success()
        }
    }

    /**
     * A worker that records how many of its invocations are alive at the same time.
     *
     * The invariant under test is "one task, one execution at a time". A runner that counts
     * its own concurrency is what makes a violation observable: a peak above one means the
     * engine ran the same task twice at once.
     *
     * A [stubborn] worker ignores the cancellation and finishes its work anyway, so the
     * engine has to keep the next execution waiting for it.
     */
    private class ConcurrencyTrackingRunner(private val stubborn: Boolean = false) : JvmTaskRunner {
        val alive = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val runs = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs.incrementAndGet()
            val now = alive.incrementAndGet()
            peak.updateAndGet { previous -> maxOf(previous, now) }
            started.complete(Unit)
            try {
                if (stubborn) {
                    // A truly stubborn worker: the cancellation does not reach it, so it
                    // stays alive until the test releases it.
                    withContext(NonCancellable) { release.await() }
                } else {
                    release.await()
                }
            } catch (cause: CancellationException) {
                if (!stubborn) throw cause
                // A stubborn worker finishes its work anyway.
            } finally {
                alive.decrementAndGet()
            }
            return WorkerResult.Success()
        }
    }

    /**
     * A worker that catches the cancellation and reports an ordinary result anyway.
     *
     * The cancellation of a worker is cooperative, so a worker *may* swallow it. The engine
     * has to notice that the execution the worker belongs to is over: a retry that starts
     * after the cancellation would repeat a side effect the cancellation was meant to stop.
     */
    private class SwallowingRunner(private val result: WorkerResult) : JvmTaskRunner {
        val runs = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs.incrementAndGet()
            started.complete(Unit)
            try {
                awaitCancellation()
            } catch (cause: CancellationException) {
                // The worker ignores the cancellation and reports an ordinary result.
            }
            return result
        }
    }

    private fun engineFor(
        scope: TestScope,
        runner: JvmTaskRunner,
        clock: Clock = Clock.systemUTC()
    ) = JvmTaskEngine(
        scope = scope.backgroundScope,
        clock = clock,
        logger = BackendLogger { _, _, _, _ -> },
        runner = runner
    )

    /**
     * An engine whose loops run on real threads.
     *
     * The close race needs it: a close that waits for the coroutines it owns can only finish
     * when the scheduler that owns them is running, and a test that blocks its thread to keep
     * the virtual clock still would starve exactly that scheduler.
     */
    private fun realEngine(runner: JvmTaskRunner) = JvmTaskEngine(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        clock = Clock.systemUTC(),
        logger = BackendLogger { _, _, _, _ -> },
        runner = runner
    )

    private fun plan(
        id: String = "job",
        schedule: JvmSchedule,
        policy: ExistingPolicy = ExistingPolicy.KEEP,
        workerKey: String = "worker",
        inputJson: String? = null,
        tags: Set<String> = emptySet()
    ) = JvmSinglePlan(
        id = id,
        workerKey = workerKey,
        inputJson = inputJson,
        schedule = schedule,
        constraints = Constraints(),
        tags = tags,
        deadlineEpochMillis = null,
        policy = policy
    )

    private val hourly = JvmSchedule.Periodic(intervalMs = 3_600_000, initialDelayMs = 3_600_000)

    @Test
    fun `a replace racing a cancel leaves one loop and no run behind the cancellation`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        runBlocking {
            val go = CompletableDeferred<Unit>()
            val racers = listOf(
                async(Dispatchers.Default) {
                    go.await()
                    engine.schedule(plan(schedule = hourly, policy = ExistingPolicy.REPLACE))
                },
                async(Dispatchers.Default) {
                    go.await()
                    engine.cancel("job")
                }
            )
            go.complete(Unit)
            racers.awaitAll()
        }

        advanceTimeBy(2.hours + 1.minutes)

        // Whichever side won, at most one loop survived the race: two loops would have
        // produced four runs instead of two.
        assertTrue(runner.runs.get() <= 2, "the race left more than one loop running: " + runner.runs.get())
        val state = engine.observeState("job").first()
        assertTrue(
            state == TaskState.Enqueued || state == TaskState.Cancelled,
            "the task ended up in an unexpected state: " + state
        )
    }

    @Test
    fun `a cancel racing a replace leaves the state and the loop in agreement`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        // The first run is an hour away, so nothing runs while the race itself happens.
        engine.schedule(plan(schedule = hourly))

        runBlocking {
            val go = CompletableDeferred<Unit>()
            val racers = listOf(
                async(Dispatchers.Default) {
                    go.await()
                    engine.schedule(plan(schedule = hourly, policy = ExistingPolicy.REPLACE))
                },
                async(Dispatchers.Default) {
                    go.await()
                    engine.cancel("job")
                }
            )
            go.complete(Unit)
            racers.awaitAll()
        }

        val state = engine.observeState("job").first()
        advanceTimeBy(2.hours + 1.minutes)
        runCurrent()

        // The state and the loop have to agree. A task that says "cancelled" while its loop
        // is still running is the bug this test is about: the cancellation of the old
        // generation overwrote the state of the new one.
        if (state == TaskState.Cancelled) {
            assertEquals(0, runner.runs.get(), "a cancelled task kept running")
        } else {
            assertTrue(runner.runs.get() > 0, "an enqueued task did not run")
        }
    }

    @Test
    fun `a worker that finishes after a replace does not change the new generation`() = runTest {
        val runner = StubbornRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runner.started.await()

        // The task is replaced while its worker is still running. The new generation waits an
        // hour, so only the stale worker can produce a run in this test.
        engine.schedule(
            plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000, initialDelayMs = 3_600_000), policy = ExistingPolicy.REPLACE)
        )
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(
            TaskState.Enqueued,
            engine.observeState("job").first(),
            "the stale worker wrote the state of the task that replaced it"
        )
        assertTrue(
            engine.history(10).none { it.status == ExecutionStatus.SUCCESS },
            "the stale worker published a success for the task that replaced it"
        )
    }

    @Test
    fun `a worker that finishes after a cancel does not record a success`() = runTest {
        val runner = StubbornRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runner.started.await()

        engine.cancel("job")
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(
            TaskState.Cancelled,
            engine.observeState("job").first(),
            "the cancelled task is not in the cancelled state"
        )
        assertTrue(
            engine.history(10).none { it.status == ExecutionStatus.SUCCESS },
            "a cancelled run was written to the history as a success"
        )
    }

    @Test
    fun `a keep racing a re-registration of the same id keeps exactly one loop`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        runBlocking {
            val go = CompletableDeferred<Unit>()
            val racers = (1..8).map {
                async(Dispatchers.Default) {
                    go.await()
                    engine.schedule(plan(schedule = hourly, policy = ExistingPolicy.KEEP))
                }
            }
            go.complete(Unit)
            racers.awaitAll()
        }

        advanceTimeBy(2.hours + 1.minutes)

        // One loop at one run per hour: two runs in two hours. KEEP is what makes the eight
        // racing registrations harmless.
        assertEquals(2, runner.runs.get(), "the racing registrations started more than one loop")
    }

    @Test
    fun `a run-now during a recurring execution is queued behind it`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        // The recurring task runs at once: its worker is already inside the backend.
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()

        // The recurring worker may already have read its data, so it cannot satisfy the
        // request: the run-now is queued behind it instead of starting a second execution.
        assertEquals(
            JvmImmediateResult.QUEUED,
            engine.runNow("job").disposition,
            "a run-now during a recurring execution was not queued behind it"
        )
        assertEquals(1, runner.runs.get(), "the queued run-now started an execution at once")

        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        // The queued run happened after the recurring execution was over - exactly once.
        assertEquals(2, runner.runs.get(), "the queued run-now did not run after the recurring execution")
    }

    @Test
    fun `two concurrent run-nows start one execution`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        runBlocking {
            val go = CompletableDeferred<Unit>()
            val racers = listOf(
                async(Dispatchers.Default) {
                    go.await()
                    engine.runNow("job").disposition
                },
                async(Dispatchers.Default) {
                    go.await()
                    engine.runNow("job").disposition
                }
            )
            go.complete(Unit)
            racers.awaitAll()
        }

        // One of the two starts the run, the other is satisfied by it: the second one sees
        // the reservation the first one took, even though neither worker has run yet.
        assertEquals(
            JvmImmediateResult.ALREADY_RUNNING,
            engine.runNow("job").disposition,
            "a third run-now did not see the run that was already in flight"
        )

        runner.started.await()
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "two concurrent run-nows executed the worker twice")
    }

    @Test
    fun `a run-now before the first execution starts the worker at once`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        // The recurring task waits an hour for its first run, so nothing is running yet.
        engine.schedule(plan(schedule = hourly))

        assertEquals(JvmImmediateResult.STARTED, engine.runNow("job").disposition, "the run-now did not start")
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the run-now did not run the worker before the first period")
    }

    @Test
    fun `repeated run-nows during a running immediate execution are coalesced into it`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        val first = engine.runNow("job")
        assertEquals(JvmImmediateResult.STARTED, first.disposition, "the first run-now did not start")
        runner.started.await()

        // The immediate execution is running: it satisfies every request that arrives
        // while it runs, and no second execution starts next to it.
        val second = engine.runNow("job")
        assertEquals(JvmImmediateResult.ALREADY_RUNNING, second.disposition)
        assertEquals(first.executionId, second.executionId, "the request named another execution")
        repeat(5) {
            assertEquals(second, engine.runNow("job"))
        }
        assertEquals(1, runner.runs.get(), "a second worker started next to the running one")

        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the coalesced run-nows must not add an execution")
    }

    @Test
    fun `a run-now after the execution finished starts a new execution`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        assertEquals(JvmImmediateResult.STARTED, engine.runNow("job").disposition, "the first run-now did not start")
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, runner.runs.get(), "the first run-now did not run the worker")

        // The execution is over: the slot is free, so the next run-now is a new execution and
        // not a coalesced one.
        assertEquals(
            JvmImmediateResult.STARTED,
            engine.runNow("job").disposition,
            "a run-now after the execution finished was coalesced into the finished execution"
        )
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(2, runner.runs.get(), "the run-now after the execution finished did not run the worker")
    }

    @Test
    fun `a recurring execution waits for the run-now that holds the slot`() = runTest {
        val runner = ConcurrencyTrackingRunner()
        val engine = engineFor(this, runner)
        // The first recurring run is an hour away, so the run-now below owns the slot when
        // the recurring loop wakes up.
        engine.schedule(plan(schedule = hourly))

        assertEquals(JvmImmediateResult.STARTED, engine.runNow("job").disposition, "the run-now did not start")
        runner.started.await()

        // The recurring loop wakes up while the run-now is still in flight. It has to wait:
        // the same task may not be executed twice at the same time.
        advanceTimeBy(1.hours)
        runCurrent()
        assertEquals(1, runner.runs.get(), "the recurring execution ran while the run-now was in flight")

        // The run-now is over, so the recurring execution gets the slot and runs.
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(2, runner.runs.get(), "the recurring execution did not run after the run-now finished")
        assertEquals(1, runner.peak.get(), "the task was executed twice at the same time")
    }

    @Test
    fun `run-nows racing a recurring execution never overlap`() = runTest {
        val runner = ConcurrencyTrackingRunner()
        val engine = engineFor(this, runner)
        // The recurring task runs at once: its worker is already inside the backend.
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()

        runBlocking {
            val go = CompletableDeferred<Unit>()
            val racers = (1..8).map {
                async(Dispatchers.Default) {
                    go.await()
                    engine.runNow("job").disposition
                }
            }
            go.complete(Unit)
            racers.awaitAll()
        }

        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        // The racing run-nows are coalesced into the one pending run behind the recurring
        // execution - and they never overlap with it.
        assertEquals(2, runner.runs.get(), "the racing run-nows did not produce exactly one pending run")
        assertEquals(1, runner.peak.get(), "the task was executed twice at the same time")
    }

    @Test
    fun `a run-now during a running worker is cancelled with the task`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))
        engine.runNow("job").disposition
        runner.started.await()

        assertTrue(engine.cancel("job"), "the cancel of a registered task reported nothing")
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the worker kept running after the cancel")
        assertTrue(
            engine.history(10).none { it.status == ExecutionStatus.SUCCESS },
            "a cancelled run-now was written to the history as a success"
        )
    }

    @Test
    fun `a replaced task is not executed while the worker it replaced is still running`() = runTest {
        val runner = ConcurrencyTrackingRunner(stubborn = true)
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runner.started.await()

        // The task is replaced while its worker is still running. The old worker ignores the
        // cancellation, so it is still alive when the new generation asks for the slot.
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0), policy = ExistingPolicy.REPLACE))
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the replaced task ran while the old worker was still running")
        assertEquals(1, runner.peak.get(), "the task was executed twice at the same time")

        // The old worker finishes: now the new generation may run.
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(2, runner.runs.get(), "the new generation never ran")
        assertEquals(1, runner.peak.get(), "the task was executed twice at the same time")
    }

    @Test
    fun `a cancel during a running worker stops it and records no success`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runner.started.await()

        assertTrue(engine.cancel("job"), "the cancel of a registered task reported nothing")
        // The worker is cancelled cooperatively; releasing it afterwards must not revive it.
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the worker kept running after the cancel")
        assertEquals(
            TaskState.Cancelled,
            engine.observeState("job").first(),
            "the cancelled task is not in the cancelled state"
        )
        assertTrue(
            engine.history(10).none { it.status == ExecutionStatus.SUCCESS },
            "a cancelled run was written to the history as a success"
        )
    }

    @Test
    fun `a close during a running worker waits for it and stops the loop`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()

        engine.close()
        advanceTimeBy(2.hours)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the loop kept running after close()")
    }

    @Test
    fun `a closed engine refuses new work`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))
        engine.close()

        val accepted = engine.schedule(plan(schedule = hourly, policy = ExistingPolicy.REPLACE))
        assertFalse(accepted, "a closed engine accepted a task")
        advanceTimeBy(2.hours + 1.minutes)
        runCurrent()

        assertEquals(0, runner.runs.get(), "a closed engine started a loop")
    }

    @Test
    fun `a close racing a registration runs nothing after the close`() = runTest {
        val runTimes = Collections.synchronizedList(mutableListOf<Long>())
        val closedAt = AtomicLong(Long.MAX_VALUE)
        val runner = JvmTaskRunner { _, _, _, _ ->
            runTimes.add(System.nanoTime())
            WorkerResult.Success()
        }
        val engine = realEngine(runner)
        try {
            runBlocking {
                val go = CompletableDeferred<Unit>()
                val racers = listOf(
                    async(Dispatchers.Default) {
                        go.await()
                        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
                    },
                    async(Dispatchers.Default) {
                        go.await()
                        engine.close()
                        closedAt.set(System.nanoTime())
                    }
                )
                go.complete(Unit)
                racers.awaitAll()
            }

            // Whatever the race ended in, no worker may run behind the close: the close waits
            // for the coroutines it owns, and a task registered next to it must not outlive it.
            assertTrue(
                runTimes.all { it < closedAt.get() },
                "a worker ran after the close completed"
            )
            // One task id, one loop: a second loop would have run the worker twice.
            assertTrue(runTimes.size <= 1, "the race left more than one loop running: " + runTimes.size)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `a run-now racing a close starts no work behind the close`() = runTest {
        val runTimes = Collections.synchronizedList(mutableListOf<Long>())
        val closedAt = AtomicLong(Long.MAX_VALUE)
        val runner = JvmTaskRunner { _, _, _, _ ->
            runTimes.add(System.nanoTime())
            WorkerResult.Success()
        }
        // Real threads: a close that waits for the coroutines it owns can only finish when
        // the scheduler that owns them is running.
        val engine = realEngine(runner)
        try {
            engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
            val results = Collections.synchronizedList(mutableListOf<JvmImmediateResult>())
            runBlocking {
                val go = CompletableDeferred<Unit>()
                val racers = listOf(
                    async(Dispatchers.Default) {
                        go.await()
                        results.add(engine.runNow("job").disposition)
                    },
                    async(Dispatchers.Default) {
                        go.await()
                        engine.close()
                        closedAt.set(System.nanoTime())
                    }
                )
                go.complete(Unit)
                racers.awaitAll()
            }

            // The run-now either started before the close and was cancelled with it, or it
            // was refused. What must not happen is a worker that runs behind the close.
            assertTrue(runTimes.all { it < closedAt.get() }, "a worker ran behind the close")
            assertTrue(
                results.all { it == JvmImmediateResult.STARTED || it == JvmImmediateResult.CLOSED },
                "a run-now ended in an unexpected result: " + results
            )
        } finally {
            engine.close()
        }
    }

    @Test
    fun `an enqueue racing a close is acknowledged or refused, never silently dropped`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val backend = JvmBackend(scope = scope)
        val runtime = BackendRuntime.create(
            backend,
            object : WorkerFactory {
                override fun createWorker(workerClassName: String): Worker? = object : Worker {
                    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
                        WorkerResult.Success()
                }
            }
        )
        val results = Collections.synchronizedList(mutableListOf<BackendResult<ScheduleReceipt>>())
        try {
            runBlocking {
                val go = CompletableDeferred<Unit>()
                val racers = listOf(
                    async(Dispatchers.Default) {
                        go.await()
                        results.add(
                            runtime.operations.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(), "Echo"))
                        )
                    },
                    async(Dispatchers.Default) {
                        go.await()
                        // Only the backend is closed: the runtime stays usable, so the enqueue
                        // in flight is not cancelled but answered.
                        backend.close()
                    }
                )
                go.complete(Unit)
                racers.awaitAll()
            }

            // The caller gets an answer it can act on: either the task is registered, or the
            // request is refused. A receipt for work that was never registered is the failure
            // this test is about.
            results.forEach { result ->
                assertTrue(
                    result is BackendResult.Success || result is BackendResult.Rejected,
                    "the enqueue ended in an unexpected result: " + result
                )
            }
        } finally {
            runtime.close()
            scope.cancel()
        }
    }

    @Test
    fun `a repeated close is harmless`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        engine.close()
        engine.close()

        advanceTimeBy(2.hours + 1.minutes)
        runCurrent()

        assertEquals(0, runner.runs.get(), "the loop ran after the engine was closed")
    }

    @Test
    fun `a cancelled task that is registered again runs one loop again`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))
        engine.cancel("job")
        engine.schedule(plan(schedule = hourly, policy = ExistingPolicy.REPLACE))

        advanceTimeBy(2.hours + 1.minutes)
        runCurrent()

        assertEquals(2, runner.runs.get(), "the re-registered task did not run exactly one loop")
    }

    @Test
    fun `a cancelled task is not run again by a run-now`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))
        engine.cancel("job")

        assertEquals(JvmImmediateResult.CANCELLED, engine.runNow("job").disposition)

        advanceTimeBy(2.hours + 1.minutes)
        runCurrent()
        assertEquals(0, runner.runs.get(), "the cancelled task was executed anyway")
    }

    @Test
    fun `a chain that breaks in its third step records the failing step`() = runTest {
        val runner = CountingRunner { run ->
            if (run == 3) WorkerResult.Failure("step three failed") else WorkerResult.Success()
        }
        val engine = engineFor(this, runner)
        val chain = JvmChainPlan(
            id = "chain",
            steps = listOf(
                listOf(JvmChainStep("first")),
                listOf(JvmChainStep("second")),
                listOf(JvmChainStep("third"))
            ),
            tags = emptySet(),
            deadlineEpochMillis = null,
            policy = ExistingPolicy.KEEP
        )

        engine.schedule(chain)
        advanceTimeBy(1.minutes)
        runCurrent()

        val record = engine.history(10).single { it.status == ExecutionStatus.FAILURE }
        assertEquals(2, record.failedStep, "the history points at the wrong step of the chain")
        assertEquals(2, record.completedSteps, "the history counts the wrong number of completed steps")
        assertEquals(3, record.totalSteps, "the history reports the wrong number of steps")
    }

    @Test
    fun `a backoff with a huge base delay does not overflow into a negative delay`() = runTest {
        // The failure asks for a retry, so the backoff policy is the thing under test.
        val runner = CountingRunner { WorkerResult.Failure("nope", shouldRetry = true) }
        val engine = engineFor(this, runner)
        val plan = JvmSinglePlan(
            id = "overflow",
            workerKey = "worker",
            inputJson = null,
            schedule = JvmSchedule.OneShot(delayMs = 0),
            constraints = Constraints(
                backoffDelayMs = Long.MAX_VALUE / 2,
                backoffPolicy = BackoffPolicy.LINEAR
            ),
            tags = emptySet(),
            deadlineEpochMillis = null,
            policy = ExistingPolicy.KEEP
        )

        engine.schedule(plan)
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, runner.runs.get(), "the first attempt did not run")

        // The backoff is capped at six hours, so the retries are hours apart.
        advanceTimeBy(6.hours)
        runCurrent()
        assertEquals(2, runner.runs.get(), "the first retry did not run after the backoff")
        advanceTimeBy(6.hours)
        runCurrent()
        assertEquals(3, runner.runs.get(), "the second retry did not run after the backoff")

        // The third backoff is the one that overflows: base * 3 is past Long.MAX_VALUE. A
        // negative delay is not a delay at all - the retry would run at once.
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(
            3,
            runner.runs.get(),
            "the retry with the overflowing backoff ran immediately instead of waiting"
        )
        advanceTimeBy(6.hours)
        runCurrent()
        assertEquals(4, runner.runs.get(), "the retry after the overflowing backoff never ran")
    }

    // ── The scope the engine runs in ───────────────────────────────────────────────

    @Test
    fun `an engine whose scope died refuses a new task`() = runTest {
        val runner = CountingRunner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = JvmTaskEngine(
            scope = scope,
            clock = Clock.systemUTC(),
            logger = BackendLogger { _, _, _, _ -> },
            runner = runner
        )
        // The caller's scope is gone: the backend's work dies with it, so the engine must
        // not hand out a registration for work that can never run.
        scope.cancel()

        assertFalse(
            engine.schedule(plan(schedule = hourly)),
            "an engine whose scope died accepted a task"
        )
        assertEquals(0, runner.runs.get(), "a task of a dead scope ran")
    }

    @Test
    fun `an engine whose scope died refuses a run-now`() = runTest {
        val runner = CountingRunner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = JvmTaskEngine(
            scope = scope,
            clock = Clock.systemUTC(),
            logger = BackendLogger { _, _, _, _ -> },
            runner = runner
        )
        engine.schedule(plan(schedule = hourly))
        scope.cancel()

        assertEquals(
            JvmImmediateResult.CLOSED,
            engine.runNow("job").disposition,
            "an engine whose scope died started a run-now"
        )
        assertEquals(0, runner.runs.get(), "a run-now of a dead scope ran")
    }

    // ── A worker that swallows the cancellation ────────────────────────────────────

    @Test
    fun `a worker that swallowed the cancellation is not retried`() = runTest {
        val runner = SwallowingRunner(WorkerResult.Retry("again", delayMs = 0))
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runner.started.await()

        engine.cancel("job")
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the task was retried after it was cancelled")
        assertTrue(
            engine.history(10).none { it.status == ExecutionStatus.SUCCESS },
            "a cancelled run was written to the history as a success"
        )
    }

    @Test
    fun `a worker that swallowed the cancellation is not retried after a failure`() = runTest {
        val runner = SwallowingRunner(WorkerResult.Failure("nope", shouldRetry = true))
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runner.started.await()

        engine.cancel("job")
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the task was retried after it was cancelled")
    }

    @Test
    fun `a chain worker that swallowed the cancellation is not retried`() = runTest {
        val runner = SwallowingRunner(WorkerResult.Retry("again", delayMs = 0))
        val engine = engineFor(this, runner)
        engine.schedule(
            JvmChainPlan(
                id = "chain",
                steps = listOf(listOf(JvmChainStep("first"))),
                tags = emptySet(),
                deadlineEpochMillis = null,
                policy = ExistingPolicy.KEEP
            )
        )
        runner.started.await()

        engine.cancel("chain")
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the chain worker was retried after the chain was cancelled")
    }

    @Test
    fun `a closed engine does not start another attempt`() = runTest {
        val runner = SwallowingRunner(WorkerResult.Retry("again", delayMs = 0))
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runner.started.await()

        engine.close()
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the task was retried after the engine was closed")
    }

    // ── The pending run-now ────────────────────────────────────────────────────────

    @Test
    fun `a run-now during a recurring execution runs once after it`() = runTest {
        val runner = ConcurrencyTrackingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()

        assertEquals(JvmImmediateResult.QUEUED, engine.runNow("job").disposition)
        assertEquals(1, runner.runs.get(), "the queued run-now started a second execution at once")

        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(2, runner.runs.get(), "the queued run-now did not run after the recurring execution")
        assertEquals(1, runner.peak.get(), "the task was executed twice at the same time")    }

    @Test
    fun `several run-nows during one recurring execution run once`() = runTest {
        val runner = ConcurrencyTrackingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()

        repeat(5) {
            assertEquals(
                JvmImmediateResult.QUEUED,
                engine.runNow("job").disposition,
                "a run-now during a recurring execution was not queued behind it"
            )
        }

        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(2, runner.runs.get(), "the queued run-nows did not coalesce into one run")
        assertEquals(1, runner.peak.get(), "the task was executed twice at the same time")
    }

    @Test
    fun `the recurring cadence survives a queued run-now`() = runTest {
        val runner = ConcurrencyTrackingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()

        assertEquals(JvmImmediateResult.QUEUED, engine.runNow("job").disposition)
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(2, runner.runs.get())

        // The next period is not lost and does not produce a burst: the cadence is measured
        // from the end of the previous run.
        advanceTimeBy(58.minutes)
        runCurrent()
        assertEquals(2, runner.runs.get(), "the recurring run happened too early")
        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(3, runner.runs.get(), "the next period was lost")
    }

    @Test
    fun `a queued run-now is dropped by a cancel`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()
        assertEquals(JvmImmediateResult.QUEUED, engine.runNow("job").disposition)

        engine.cancel("job")
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the queued run-now ran after the task was cancelled")
    }

    @Test
    fun `a queued run-now is dropped by a replace`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()
        val queued = engine.runNow("job")
        assertEquals(JvmImmediateResult.QUEUED, queued.disposition)

        // The replacement waits an hour, so only the stale worker can produce a run.
        engine.schedule(
            plan(
                schedule = JvmSchedule.Periodic(intervalMs = 3_600_000, initialDelayMs = 3_600_000),
                policy = ExistingPolicy.REPLACE
            )
        )
        assertEquals(ExecutionOutcome.Cancelled, engine.awaitOutcome(requireNotNull(queued.executionId)))
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the queued run-now ran after the task was replaced")
    }

    @Test
    fun `a queued run-now is dropped by a close`() = runTest {
        val runner = ParkingRunner()
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        runner.started.await()
        assertEquals(JvmImmediateResult.QUEUED, engine.runNow("job").disposition)

        engine.close()
        runner.release.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(1, runner.runs.get(), "the queued run-now ran after the engine was closed")
    }

    // ── The cancellation selectors ─────────────────────────────────────────────────

    @Test
    fun `a cancel-by-tag never cancels a registration that dropped the tag`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        // The race window between the selection and the transition is narrow, so the race
        // is run many times: the assertion has to hold in every single round.
        repeat(2000) { round ->
            engine.schedule(
                plan(schedule = hourly, tags = setOf("tag"), policy = ExistingPolicy.REPLACE)
            )
            runBlocking {
                val go = CompletableDeferred<Unit>()
                val racers = listOf(
                    async(Dispatchers.Default) {
                        go.await()
                        engine.cancelByTag("tag")
                    },
                    async(Dispatchers.Default) {
                        go.await()
                        engine.schedule(
                            plan(
                                schedule = hourly,
                                tags = emptySet(),
                                policy = ExistingPolicy.REPLACE
                            )
                        )
                    }
                )
                go.complete(Unit)
                racers.awaitAll()
            }

            // The replacement does not carry the tag: whatever the order of the two
            // operations was, the replacement must survive the cancellation.
            assertEquals(
                TaskState.Enqueued,
                engine.observeState("job").first(),
                "round $round: a registration without the tag was cancelled"
            )
        }
    }

    @Test
    fun `a cancel-by-worker-key never cancels a registration that changed its worker`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        repeat(2000) { round ->
            engine.schedule(
                plan(schedule = hourly, workerKey = "first", policy = ExistingPolicy.REPLACE)
            )
            runBlocking {
                val go = CompletableDeferred<Unit>()
                val racers = listOf(
                    async(Dispatchers.Default) {
                        go.await()
                        engine.cancelByWorkerKey("first")
                    },
                    async(Dispatchers.Default) {
                        go.await()
                        engine.schedule(
                            plan(
                                schedule = hourly,
                                workerKey = "second",
                                policy = ExistingPolicy.REPLACE
                            )
                        )
                    }
                )
                go.complete(Unit)
                racers.awaitAll()
            }

            assertEquals(
                TaskState.Enqueued,
                engine.observeState("job").first(),
                "round $round: a registration with another worker was cancelled"
            )
        }
    }

    @Test
    fun `a cancel-all racing a registration leaves one loop`() = runTest {
        val runner = CountingRunner()
        val engine = engineFor(this, runner)
        runBlocking {
            val go = CompletableDeferred<Unit>()
            val racers = listOf(
                async(Dispatchers.Default) {
                    go.await()
                    engine.cancelAll()
                },
                async(Dispatchers.Default) {
                    go.await()
                    engine.schedule(plan(schedule = hourly))
                }
            )
            go.complete(Unit)
            racers.awaitAll()
        }

        advanceTimeBy(2.hours + 1.minutes)
        runCurrent()

        assertTrue(runner.runs.get() <= 2, "the race left more than one loop running: " + runner.runs.get())
    }

    // ── The plan of a running execution ────────────────────────────────────────────

    @Test
    fun `an update during a retry does not change the worker of the running execution`() = runTest {
        val seen = mutableListOf<String>()
        val runner = JvmTaskRunner { _, workerKey, inputJson, _ ->
            seen += "$workerKey/$inputJson"
            if (seen.size == 1) WorkerResult.Retry("again", delayMs = 60_000) else WorkerResult.Success()
        }
        val engine = engineFor(this, runner)
        engine.schedule(
            plan(
                schedule = JvmSchedule.OneShot(delayMs = 0),
                workerKey = "first",
                inputJson = "one"
            )
        )
        runCurrent()
        assertEquals(1, seen.size, "the first attempt did not run")

        // The retry waits in the backoff: the plan is updated in the meantime.
        engine.schedule(
            plan(
                schedule = JvmSchedule.OneShot(delayMs = 0),
                workerKey = "second",
                inputJson = "two",
                policy = ExistingPolicy.UPDATE
            )
        )
        advanceTimeBy(2.minutes)
        runCurrent()

        // The retry belongs to the execution that is in flight: it runs the same worker with
        // the same input, not the worker of the update.
        assertEquals(
            listOf("first/one", "first/one"),
            seen,
            "the retry of an execution ran another worker"
        )
    }

    @Test
    fun `the next execution of a recurring task uses the updated worker`() = runTest {
        val seen = mutableListOf<String>()
        val runner = JvmTaskRunner { _, workerKey, _, _ ->
            seen += workerKey
            WorkerResult.Success()
        }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 60_000), workerKey = "first"))
        runCurrent()
        assertEquals(listOf("first"), seen)

        engine.schedule(
            plan(
                schedule = JvmSchedule.Periodic(intervalMs = 60_000),
                workerKey = "second",
                policy = ExistingPolicy.UPDATE
            )
        )
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(
            listOf("first", "second"),
            seen,
            "the next execution did not use the updated worker"
        )
    }
}
