package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import java.time.Instant as JavaInstant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The scheduler engine, tested at the only seam that matters: what happens to work over time.
 *
 * This is the port of the desktop executor test that ships with the Sing repository. The
 * behavioural assertions are kept; the Sing-specific types (job catalogue, crash reporting
 * port, job outcomes) are replaced by the library's own worker results.
 *
 * ## Why bounded `advanceTimeBy`, never `advanceUntilIdle`
 *
 * Every loop here re-arms itself. `advanceUntilIdle()` on a self-rescheduling loop never
 * reaches idle - that is not a slow test, it is a non-terminating one. So time is advanced by a
 * bounded amount and the count is asserted against that bound.
 *
 * ## Why `backgroundScope`, not a scope built in the test body
 *
 * A scope constructed inside the test body is not owned by the test: the loop outlives the
 * assertion and the next test inherits it. `backgroundScope` is cancelled when the test body
 * finishes, which is the lifecycle a long-lived service actually has.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JvmTaskEngineTest {

    /** A worker that records how often it ran and answers with whatever the test wants. */
    private class RecordingRunner(private val onRun: suspend (Int) -> WorkerResult) : JvmTaskRunner {
        var runs: Int = 0
            private set

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs++
            return onRun(runs)
        }
    }

    /** A worker that takes its time, so the cadence can be observed from the end of a run. */
    private class SlowRunner(private val duration: kotlin.time.Duration) : JvmTaskRunner {
        var runs: Int = 0
            private set

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs++
            kotlinx.coroutines.delay(duration)
            return WorkerResult.Success()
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

    private fun plan(
        id: String = "job",
        schedule: JvmSchedule,
        policy: ExistingPolicy = ExistingPolicy.KEEP
    ) = JvmSinglePlan(
        id = id,
        workerKey = "worker",
        inputJson = null,
        schedule = schedule,
        constraints = Constraints(),
        tags = emptySet(),
        deadlineEpochMillis = null,
        policy = policy
    )

    private val hourly = JvmSchedule.Periodic(intervalMs = 3_600_000, initialDelayMs = 3_600_000)

    /**
     * A clock the test moves by hand.
     *
     * A deadline is measured against the clock the backend was given, not against the wall
     * clock of the machine the test runs on: a test that leans on the wall clock fails on a
     * slow machine and passes on a fast one.
     */
    private class MovableClock(private val baseMs: Long) : Clock() {
        @Volatile
        var offsetMs: Long = 0L

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): JavaInstant = JavaInstant.ofEpochMilli(millis())

        override fun millis(): Long = baseMs + offsetMs
    }

    /** A runner that records which worker ran, so a chain can be watched step by step. */
    private class ChainRunner(private val onRun: suspend (String, Int) -> WorkerResult) : JvmTaskRunner {
        val runs: MutableList<String> = mutableListOf()

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs += workerKey
            return onRun(workerKey, attempt)
        }
    }

    /**
     * The chain under test: three stages, each one depending on the one before it.
     *
     * The stage in the middle is the worker under test - the one whose deadline may pass
     * while it waits in its backoff. The stage behind it must not run any more then.
     */
    private fun chainPlan(
        first: JvmChainStep = JvmChainStep("first"),
        second: JvmChainStep = JvmChainStep("second"),
        third: JvmChainStep = JvmChainStep("third")
    ) = JvmChainPlan(
        id = "chain",
        steps = listOf(listOf(first), listOf(second), listOf(third)),
        tags = emptySet(),
        deadlineEpochMillis = null,
        policy = ExistingPolicy.KEEP
    )

    /** The wall clock of the chain tests: an arbitrary, fixed point in time. */
    private val chainBase = 1_000_000L

    @Test
    fun `scheduling the same task twice runs one loop, not two`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = hourly))
        engine.schedule(plan(schedule = hourly))

        advanceTimeBy(2.hours + 1.minutes)

        // Two hours at one per hour means two runs. Two loops would make it four, which is
        // exactly the doubling that KEEP exists to prevent.
        assertEquals(2, runner.runs, "a second schedule() started a second loop")
    }

    @Test
    fun `a worker that throws does not kill the loop`() = runTest {
        val runner = RecordingRunner { attempt ->
            if (attempt < 3) throw IllegalStateException("boom $attempt") else WorkerResult.Success()
        }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = hourly))
        advanceTimeBy(3.hours + 1.minutes)

        // This is the regression that matters. An unguarded body takes the loop down with it,
        // and every later run is silently lost for the rest of the session.
        assertEquals(3, runner.runs, "the loop died with the first throw instead of surviving it")
    }

    @Test
    fun `a worker that fails does not kill the loop`() = runTest {
        val runner = RecordingRunner { WorkerResult.Failure("nope") }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = hourly))
        advanceTimeBy(3.hours + 1.minutes)

        assertEquals(3, runner.runs)
    }

    @Test
    fun `cancel stops the loop`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = hourly))
        advanceTimeBy(90.minutes)
        val beforeCancel = runner.runs

        engine.cancel("job")
        advanceTimeBy(5.hours)

        assertEquals(beforeCancel, runner.runs, "the loop kept running after cancel()")
    }

    @Test
    fun `rescheduling after cancel re-arms`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = hourly))
        engine.cancel("job")
        advanceTimeBy(2.hours)
        val afterCancel = runner.runs

        engine.schedule(plan(schedule = hourly, policy = ExistingPolicy.REPLACE))
        // Past the boundary, not exactly on it: a tick scheduled for t=2h has not run at t=2h,
        // and asserting on the boundary is asserting on scheduler internals.
        advanceTimeBy(2.hours + 1.minutes)

        assertEquals(afterCancel + 2, runner.runs, "schedule() after cancel() did not re-arm")
    }

    @Test
    fun `keep does not reset an existing schedule`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        val immediate = JvmSchedule.Periodic(intervalMs = 3_600_000)

        engine.schedule(plan(schedule = immediate))
        advanceTimeBy(30.minutes)
        // The second enqueue must not restart the clock of the running loop.
        engine.schedule(plan(schedule = immediate, policy = ExistingPolicy.KEEP))
        advanceTimeBy(29.minutes)

        assertEquals(1, runner.runs, "KEEP restarted the existing loop")
    }

    @Test
    fun `replace restarts the schedule of an existing task`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        val immediate = JvmSchedule.Periodic(intervalMs = 3_600_000)

        engine.schedule(plan(schedule = immediate))
        advanceTimeBy(30.minutes)
        engine.schedule(plan(schedule = immediate, policy = ExistingPolicy.REPLACE))
        advanceTimeBy(1.minutes)

        assertEquals(2, runner.runs, "REPLACE did not restart the loop")
    }

    @Test
    fun `an immediate run does not disturb the periodic schedule`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        advanceTimeBy(30.minutes)
        val beforeNow = runner.runs

        engine.runNow("job").disposition
        advanceTimeBy(1.minutes)

        assertEquals(beforeNow + 1, runner.runs, "the immediate run did not add exactly one run")
    }

    @Test
    fun `two immediate runs for one task do not double-fire`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        assertEquals(JvmImmediateResult.STARTED, engine.runNow("job").disposition)
        assertEquals(JvmImmediateResult.ALREADY_RUNNING, engine.runNow("job").disposition)
        advanceTimeBy(1.minutes)

        assertEquals(1, runner.runs, "the second immediate run was not satisfied by the running one")
    }

    @Test
    fun `an immediate run for an unknown task is reported, not silently ignored`() = runTest {
        val engine = engineFor(this, RecordingRunner { WorkerResult.Success() })

        assertEquals(JvmImmediateResult.UNKNOWN, engine.runNow("never-scheduled").disposition)
    }

    @Test
    fun `cancelling an unscheduled task is a no-op`() = runTest {
        val engine = engineFor(this, RecordingRunner { WorkerResult.Success() })

        assertEquals(false, engine.cancel("never-scheduled"))
    }

    @Test
    fun `a periodic task without a flex window runs every interval`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000)))
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the immediate first run did not happen")

        advanceTimeBy(58.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task ran before its interval elapsed")
        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(2, runner.runs, "the task did not run after its interval")
    }

    @Test
    fun `a periodic task with a flex window runs in the second half of the window`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        // One hour period, fifteen minutes of flex: the window is the last quarter of the
        // period, and the run lands in its second half - 52 minutes and 30 seconds in.
        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000, flexMs = 900_000)))
        advanceTimeBy(52.minutes)
        runCurrent()
        // Only the immediate first run so far: the flex window has not been reached yet.
        assertEquals(1, runner.runs, "the task ran before its flex window")
        advanceTimeBy(30.seconds)
        runCurrent()
        assertEquals(2, runner.runs, "the task did not run in the second half of the flex window")
    }

    @Test
    fun `the first deferred run of a periodic task waits for the flex window`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(
            plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000, flexMs = 900_000, runImmediately = false))
        )
        advanceTimeBy(52.minutes)
        runCurrent()
        assertEquals(0, runner.runs, "the deferred task ran before its first period")
        advanceTimeBy(30.seconds)
        runCurrent()
        assertEquals(1, runner.runs, "the deferred task did not run in its flex window")
    }

    @Test
    fun `a deferred periodic task without a flex window waits a full interval`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(
            plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000, runImmediately = false))
        )
        advanceTimeBy(59.minutes)
        runCurrent()
        assertEquals(0, runner.runs, "the deferred task ran before its first interval")
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the deferred task did not run after its first interval")
    }

    @Test
    fun `a long run shifts the next run instead of producing a catch-up burst`() = runTest {
        val runner = SlowRunner(10.minutes)
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = JvmSchedule.Periodic(intervalMs = 3_600_000, flexMs = 900_000)))
        advanceTimeBy(2.hours)
        runCurrent()

        // The first run occupies ten minutes, so the second one is due at 62 minutes and the
        // third at 125 - outside the budget. A catch-up burst would have produced more.
        assertEquals(2, runner.runs, "the loop replayed the periods it could not keep up with")
    }

    @Test
    fun `a successful task records its one completed step and no failing step`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        advanceTimeBy(1.minutes)

        val record = engine.history(10).single()
        assertEquals(ExecutionStatus.SUCCESS, record.status)
        assertEquals(1, record.completedSteps, "the successful task did not record its completed step")
        assertEquals(null, record.failedStep, "a successful task recorded a failing step")
    }

    @Test
    fun `a failed task records no completed step and the failing first step`() = runTest {
        val runner = RecordingRunner { WorkerResult.Failure("nope") }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        advanceTimeBy(1.minutes)

        val record = engine.history(10).single()
        assertEquals(ExecutionStatus.FAILURE, record.status)
        assertEquals(0, record.completedSteps, "a failed task recorded a completed step")
        assertEquals(0, record.failedStep, "a failed task recorded no failing step")
    }

    @Test
    fun `closing the engine stops its loops`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)

        engine.schedule(plan(schedule = hourly))
        advanceTimeBy(90.minutes)
        val beforeClose = runner.runs

        engine.close()
        advanceTimeBy(5.hours)

        assertEquals(beforeClose, runner.runs, "the loop kept running after close()")
    }

    // ── A terminal registration is not an active schedule ──────────────────────────

    @Test
    fun `a finished task is armed again by a keep`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runCurrent()
        assertEquals(1, runner.runs)

        // The task is over: a KEEP keeps an *active* registration, not a finished one.
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0), policy = ExistingPolicy.KEEP))
        runCurrent()

        assertEquals(2, runner.runs, "the finished task was not armed again")
    }

    @Test
    fun `a failed task is armed again by a keep`() = runTest {
        val runner = RecordingRunner { WorkerResult.Failure("nope") }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runCurrent()
        assertEquals(1, runner.runs)

        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0), policy = ExistingPolicy.KEEP))
        runCurrent()

        assertEquals(2, runner.runs, "the failed task was not armed again")
    }

    @Test
    fun `a cancelled task is armed again by a keep`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))
        engine.cancel("job")

        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0), policy = ExistingPolicy.KEEP))
        runCurrent()

        assertEquals(1, runner.runs, "the cancelled task was not armed again")
    }

    @Test
    fun `a finished task is armed again by an update`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0)))
        runCurrent()
        assertEquals(1, runner.runs)

        engine.schedule(plan(schedule = JvmSchedule.OneShot(delayMs = 0), policy = ExistingPolicy.UPDATE))
        runCurrent()

        assertEquals(2, runner.runs, "the finished task was not armed again")
    }

    @Test
    fun `an active recurring task keeps its timer under a keep`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        advanceTimeBy(30.minutes)
        runCurrent()
        engine.schedule(plan(schedule = hourly, policy = ExistingPolicy.KEEP))
        advanceTimeBy(29.minutes)
        runCurrent()

        // The first run of the recurring task is at the end of the first hour - the KEEP did
        // not push it back.
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the KEEP moved the timer of the recurring task")
    }

    // ── The plan of a running execution ────────────────────────────────────────────

    @Test
    fun `the plan of an execution does not change while it retries`() = runTest {
        val seen = mutableListOf<String>()
        val runner = JvmTaskRunner { _, workerKey, inputJson, _ ->
            seen += "$workerKey/$inputJson"
            if (seen.size == 1) WorkerResult.Retry("again", delayMs = 60_000) else WorkerResult.Success()
        }
        val engine = engineFor(this, runner)
        engine.schedule(
            JvmSinglePlan(
                id = "job",
                workerKey = "first",
                inputJson = "one",
                schedule = JvmSchedule.OneShot(delayMs = 0),
                constraints = Constraints(),
                tags = emptySet(),
                deadlineEpochMillis = null,
                policy = ExistingPolicy.KEEP
            )
        )
        runCurrent()
        assertEquals(1, seen.size)

        // The update arrives while the retry waits in the backoff.
        engine.schedule(
            JvmSinglePlan(
                id = "job",
                workerKey = "second",
                inputJson = "two",
                schedule = JvmSchedule.OneShot(delayMs = 0),
                constraints = Constraints(),
                tags = emptySet(),
                deadlineEpochMillis = null,
                policy = ExistingPolicy.UPDATE
            )
        )
        advanceTimeBy(2.minutes)
        runCurrent()

        assertEquals(
            listOf("first/one", "first/one"),
            seen,
            "the retry of an execution ran another worker"
        )
    }

    // ── The deadline of a run-now ──────────────────────────────────────────────────

    @Test
    fun `a run-now of a task whose deadline passed is refused`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        engine.schedule(
            JvmSinglePlan(
                id = "job",
                workerKey = "worker",
                inputJson = null,
                schedule = JvmSchedule.OneShot(delayMs = 0),
                constraints = Constraints(),
                tags = emptySet(),
                deadlineEpochMillis = 1L,
                policy = ExistingPolicy.KEEP
            )
        )
        runCurrent()
        assertEquals(0, runner.runs, "a task past its deadline ran")

        assertEquals(
            JvmImmediateResult.DEADLINE_PASSED,
            engine.runNow("job").disposition,
            "a run-now started a task past its deadline"
        )
        runCurrent()
        assertEquals(0, runner.runs, "a run-now started a task past its deadline")
    }

    @Test
    fun `a chain worker whose retry backoff crosses its deadline is not run again`() = runTest {
        val clock = MovableClock(chainBase)
        val runner = ChainRunner { key, _ ->
            if (key == "second") WorkerResult.Retry(reason = "later", delayMs = 5_000) else WorkerResult.Success()
        }
        val engine = engineFor(this, runner, clock)
        engine.schedule(
            chainPlan(second = JvmChainStep("second", deadlineMs = chainBase + 10_000))
        )

        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(listOf("first", "second"), runner.runs, "the first attempt did not run")

        // The deadline passes while the worker waits in its backoff.
        clock.offsetMs = 20_000
        advanceTimeBy(10.seconds)
        runCurrent()

        assertEquals(
            listOf("first", "second"),
            runner.runs,
            "the expired chain worker was run again, or a stage behind it ran"
        )
        val record = engine.history(10).single()
        assertEquals(ExecutionStatus.SKIPPED, record.status)
        assertEquals(null, record.failedStep, "a skipped step is not a failed step")
        assertEquals(1, record.completedSteps, "the history counts the wrong number of completed steps")
        assertEquals(3, record.totalSteps)
    }

    @Test
    fun `a chain worker whose retryable failure crosses its deadline is not run again`() = runTest {
        val clock = MovableClock(chainBase)
        val runner = ChainRunner { key, _ ->
            if (key == "second") {
                WorkerResult.Failure("boom", shouldRetry = true)
            } else {
                WorkerResult.Success()
            }
        }
        val engine = engineFor(this, runner, clock)
        engine.schedule(
            chainPlan(second = JvmChainStep("second", deadlineMs = chainBase + 10_000))
        )

        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(listOf("first", "second"), runner.runs, "the first attempt did not run")

        clock.offsetMs = 20_000
        advanceTimeBy(60.seconds)
        runCurrent()

        assertEquals(
            listOf("first", "second"),
            runner.runs,
            "the expired chain worker was run again, or a stage behind it ran"
        )
        assertEquals(ExecutionStatus.SKIPPED, engine.history(10).single().status)
    }

    @Test
    fun `a chain worker is not run again when the deadline is reached exactly`() = runTest {
        val clock = MovableClock(chainBase)
        val runner = ChainRunner { key, _ ->
            if (key == "second") WorkerResult.Retry(reason = "later", delayMs = 5_000) else WorkerResult.Success()
        }
        val engine = engineFor(this, runner, clock)
        engine.schedule(
            chainPlan(second = JvmChainStep("second", deadlineMs = chainBase + 10_000))
        )

        advanceTimeBy(1.seconds)
        runCurrent()

        // now == deadline is already too late: the work would be stale.
        clock.offsetMs = 10_000
        advanceTimeBy(10.seconds)
        runCurrent()

        assertEquals(listOf("first", "second"), runner.runs, "the expired chain worker was run again")
    }

    @Test
    fun `a chain whose retries finish before the deadline completes`() = runTest {
        val clock = MovableClock(chainBase)
        val runner = ChainRunner { key, attempt ->
            if (key == "second" && attempt == 0) {
                WorkerResult.Retry(reason = "later", delayMs = 5_000, attemptCap = 2)
            } else {
                WorkerResult.Success()
            }
        }
        val engine = engineFor(this, runner, clock)
        engine.schedule(
            chainPlan(second = JvmChainStep("second", deadlineMs = chainBase + 600_000))
        )

        advanceTimeBy(10.seconds)
        runCurrent()

        assertEquals(listOf("first", "second", "second", "third"), runner.runs)
        val record = engine.history(10).single()
        assertEquals(ExecutionStatus.SUCCESS, record.status)
        assertEquals(3, record.completedSteps)
        assertEquals(null, record.failedStep)
    }

    @Test
    fun `the deadline of a chain step is not the deadline of the whole chain`() = runTest {
        val clock = MovableClock(chainBase)
        val runner = ChainRunner { _, _ -> WorkerResult.Success() }
        val engine = engineFor(this, runner, clock)
        engine.schedule(
            chainPlan(second = JvmChainStep("second", deadlineMs = chainBase + 600_000))
        )

        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(listOf("first", "second", "third"), runner.runs, "the chain stopped at the step deadline")
        assertEquals(ExecutionStatus.SUCCESS, engine.history(10).single().status)
    }

}
