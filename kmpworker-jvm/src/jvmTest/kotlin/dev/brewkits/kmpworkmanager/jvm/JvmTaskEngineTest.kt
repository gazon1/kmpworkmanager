package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import java.time.Instant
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

    /**
     * A clock reporting `baseEpochMs` plus however much virtual time the test has advanced.
     *
     * A *frozen* clock looks like it would work here and does not: the loop re-derives its next
     * boundary after every run, so a clock that never advances hands back the same delay forever
     * and the task fires every few minutes until the test's budget runs out. Real time advances,
     * which is why production is fine. The property worth pinning is exactly that: the cadence
     * follows the clock.
     */
    private class VirtualClock(private val baseEpochMs: Long, private val currentTimeMs: () -> Long) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(baseEpochMs + currentTimeMs())
    }

    /**
     * A clock that can jump forward, the way a machine does when it is suspended.
     *
     * The jump is what separates "the loop woke up" from "the loop replayed what it missed".
     */
    private class JumpingClock(private val baseEpochMs: Long, private val currentTimeMs: () -> Long) : Clock() {
        @Volatile
        var jumpMs: Long = 0

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(baseEpochMs + currentTimeMs() + jumpMs)
    }

    private fun engineFor(
        scope: TestScope,
        runner: JvmTaskRunner,
        clock: Clock = Clock.systemUTC(),
        zone: ZoneId = ZoneOffset.UTC
    ) = JvmTaskEngine(
        scope = scope.backgroundScope,
        clock = clock,
        zone = zone,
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

        engine.runNow("job")
        advanceTimeBy(1.minutes)

        assertEquals(beforeNow + 1, runner.runs, "the immediate run did not add exactly one run")
    }

    @Test
    fun `two immediate runs for one task do not double-fire`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner)
        engine.schedule(plan(schedule = hourly))

        assertEquals(JvmImmediateResult.STARTED, engine.runNow("job"))
        assertEquals(JvmImmediateResult.ALREADY_RUNNING, engine.runNow("job"))
        advanceTimeBy(1.minutes)

        assertEquals(1, runner.runs, "the second immediate run was not satisfied by the running one")
    }

    @Test
    fun `an immediate run for an unknown task is reported, not silently ignored`() = runTest {
        val engine = engineFor(this, RecordingRunner { WorkerResult.Success() })

        assertEquals(JvmImmediateResult.UNKNOWN, engine.runNow("never-scheduled"))
    }

    @Test
    fun `cancelling an unscheduled task is a no-op`() = runTest {
        val engine = engineFor(this, RecordingRunner { WorkerResult.Success() })

        assertEquals(false, engine.cancel("never-scheduled"))
    }

    @Test
    fun `a daily schedule fires once per boundary, not in a catch-up burst`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        // Five minutes before the boundary. Without a fixed clock this test would depend on the
        // time of day it runs, and pass or fail by accident.
        // 2026-10-06T02:55Z, five minutes short of a 03:00 boundary.
        val engine = engineFor(
            scope = this,
            runner = runner,
            clock = VirtualClock(1_791_255_300_000L) { testScheduler.currentTime }
        )

        engine.schedule(plan(schedule = JvmSchedule.Calendar(JvmCalendarSchedule.Daily(atHour = 3, atMinute = 0))))
        // Ten minutes: crosses the boundary once, then the clock is past it and the next
        // occurrence is tomorrow. Five hours would still be one run - the loop re-derives its
        // boundary after each run rather than replaying the hours it slept through.
        advanceTimeBy(10.minutes)

        assertEquals(1, runner.runs, "the daily loop fired more than once inside one window")
    }

    @Test
    fun `a daily schedule does not fire again before the next boundary`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(
            scope = this,
            runner = runner,
            clock = VirtualClock(1_791_255_300_000L) { testScheduler.currentTime }
        )

        engine.schedule(plan(schedule = JvmSchedule.Calendar(JvmCalendarSchedule.Daily(atHour = 3, atMinute = 0))))
        advanceTimeBy(10.minutes)
        runCurrent()
        // Five hours later it is the same day, not the next boundary.
        advanceTimeBy(5.hours)

        assertEquals(1, runner.runs, "the daily loop fired again inside the same day")
    }

    @Test
    fun `a machine that slept for days does not wake up with a burst of catch-up runs`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        // Five minutes before the boundary, 2026-10-06T02:55Z.
        val clock = JumpingClock(1_791_255_300_000L) { testScheduler.currentTime }
        val engine = engineFor(scope = this, runner = runner, clock = clock)

        engine.schedule(plan(schedule = JvmSchedule.Calendar(JvmCalendarSchedule.Daily(atHour = 3, atMinute = 0))))
        advanceTimeBy(10.minutes)
        assertEquals(1, runner.runs, "the daily task did not fire on its boundary")

        // The machine slept for three days. The loop must not replay the three boundaries it
        // slept through - it wakes up on the next one.
        clock.jumpMs = 3L * 24 * 3_600_000
        advanceTimeBy(12.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the loop replayed the days it slept through")

        // And it keeps its cadence afterwards: one run per boundary, no more.
        advanceTimeBy(24.hours)
        runCurrent()
        assertEquals(2, runner.runs, "the loop did not keep its one-run-per-boundary cadence")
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
}
