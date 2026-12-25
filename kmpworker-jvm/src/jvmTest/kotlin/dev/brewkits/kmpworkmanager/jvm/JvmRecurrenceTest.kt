package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceRule
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import java.time.Instant as JavaInstant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The calendar recurrence of the JVM backend, tested at the orchestration layer.
 *
 * The arithmetic itself is tested in Core, where it is pure. What is tested here is the part
 * that belongs to a backend: the timer lifecycle around it.
 *
 * ## The clock is the test's clock
 *
 * A wall-clock schedule needs a wall clock. The engine asks its injected [Clock] for "now" and
 * waits for the boundary Core calculates. The clock used here follows the test scheduler's
 * virtual time, so the boundary the engine waits for and the moment the test advances to are
 * the same moment - no sleeping, no guessing, no real time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JvmRecurrenceTest {

    /** A clock that reads the test scheduler's virtual time, plus an offset the test can jump. */
    private class VirtualClock(
        private val scheduler: TestCoroutineScheduler,
        private val baseMs: Long = 0L
    ) : Clock() {
        /** A jump forward: what a machine that was asleep looks like from the clock's side. */
        var offsetMs: Long = 0L

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): JavaInstant = JavaInstant.ofEpochMilli(millis())

        override fun millis(): Long = baseMs + scheduler.currentTime + offsetMs
    }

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
     * A worker that waits for a gate before it finishes - a run that is still in flight.
     *
     * The gate is released by the test, so the run can be held open for as long as the test
     * needs it: no sleeping, no guessing how long a worker takes.
     */
    private class GateRunner(private val gate: CompletableDeferred<Unit>, private val clock: Clock) : JvmTaskRunner {
        var runs: Int = 0
            private set

        var lastRunAtMs: Long = 0
            private set

        override suspend fun run(
            taskId: String,
            workerKey: String,
            inputJson: String?,
            attempt: Int
        ): WorkerResult {
            runs++
            lastRunAtMs = clock.millis()
            gate.await()
            return WorkerResult.Success()
        }
    }

    private val utc: TimeZone = TimeZone.UTC
    private val berlin: TimeZone = TimeZone.of("Europe/Berlin")

    private fun epochMs(text: String): Long = Instant.parse(text).toEpochMilliseconds()

    private fun engineFor(
        scope: TestScope,
        runner: JvmTaskRunner,
        clock: Clock
    ) = JvmTaskEngine(
        scope = scope.backgroundScope,
        clock = clock,
        logger = BackendLogger { _, _, _, _ -> },
        runner = runner
    )

    private fun plan(
        id: String = "job",
        rule: RecurrenceRule,
        zone: TimeZone,
        policy: ExistingPolicy = ExistingPolicy.REPLACE
    ) = JvmSinglePlan(
        id = id,
        workerKey = "worker",
        inputJson = null,
        schedule = JvmSchedule.Recurrence(rule, zone),
        constraints = Constraints(),
        tags = emptySet(),
        deadlineEpochMillis = null,
        policy = policy
    )

    @Test
    fun `a daily task runs at its wall-clock boundary`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        // One minute before the boundary nothing has run.
        advanceTimeBy(2.hours + 59.minutes)
        runCurrent()
        assertEquals(0, runner.runs, "the task ran before its boundary")

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task did not run at its boundary")
    }

    @Test
    fun `the boundary is derived again after the run`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))

        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs)

        // The next boundary is the next day at the same wall-clock time, not 24 hours after the
        // run: a calendar schedule follows the clock, an interval follows the last run.
        advanceTimeBy(23.hours + 59.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task ran before the next boundary")

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(2, runner.runs, "the task did not run at the next boundary")
    }

    @Test
    fun `a long run does not shift the wall-clock boundary`() = runTest {
        // The worker takes two hours, so the run that started at 03:00 ends at 05:00. The next
        // boundary is still 03:00 the next day - 22 hours later, not the 24 hours an interval
        // would have produced.
        val runner = RecordingRunner {
            delay(2.hours)
            WorkerResult.Success()
        }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))

        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs)

        advanceTimeBy(2.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the long run finished late")

        // 22 hours after the start of the first run is the next 03:00.
        advanceTimeBy(22.hours)
        runCurrent()
        assertEquals(2, runner.runs, "the boundary moved with the long run")
    }

    @Test
    fun `a boundary that was missed while the machine slept is not replayed`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        // The machine is asleep for three days: the clock jumps, the timer does not fire in the
        // meantime.
        clock.offsetMs = 3.days.inWholeMilliseconds
        advanceTimeBy(3.hours)
        runCurrent()

        // The one run that the pending timer produced - not the three that were missed.
        assertEquals(1, runner.runs, "the missed boundaries were replayed")

        // The next boundary is the next 03:00, counted from the moment the run happened.
        advanceTimeBy(23.hours + 59.minutes)
        runCurrent()
        assertEquals(1, runner.runs)
        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(2, runner.runs)
    }

    @Test
    fun `a task that lands on the skipped hour still runs that day`() = runTest {
        // Europe/Berlin jumps from 02:00 to 03:00 on 2026-03-29, so the local times between
        // 02:00 and 03:00 do not exist that day. A daily 02:30 task runs at 03:30 local that
        // day - the wall-clock time is shifted forward by the length of the gap.
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler, baseMs = epochMs("2026-03-29T00:30:00Z"))
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(2, 30), zone = berlin))
        runCurrent()

        // One hour later it is 01:30 UTC - the boundary behind the gap.
        advanceTimeBy(59.minutes)
        runCurrent()
        assertEquals(0, runner.runs, "the task ran before the boundary behind the gap")

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task did not run behind the skipped hour")
    }

    @Test
    fun `a task that lands on the repeated hour runs at the first pass`() = runTest {
        // Europe/Berlin repeats 02:00 to 03:00 on 2026-10-25, so 02:30 local happens twice:
        // 00:30 UTC and 01:30 UTC. The task runs at the earlier one.
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler, baseMs = epochMs("2026-10-24T23:00:00Z"))
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(2, 30), zone = berlin))
        runCurrent()

        advanceTimeBy(1.hours + 29.minutes)
        runCurrent()
        assertEquals(0, runner.runs, "the task ran before the boundary")

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task did not run at the first pass of the repeated hour")

        // The second pass of 02:30 is 01:30 UTC - an hour later. The next boundary is the next
        // day at 02:30 local, which is 01:30 UTC on the 26th. A whole day later the task still
        // has not run: the repeated hour was not taken as a second boundary.
        advanceTimeBy(24.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the task ran at the second pass of the repeated hour")

        advanceTimeBy(59.minutes)
        runCurrent()
        assertEquals(2, runner.runs, "the task did not run at the next day's boundary")
    }

    @Test
    fun `the zone of the request decides the boundary`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler, baseMs = epochMs("2026-10-06T00:00:00Z"))
        val engine = engineFor(this, runner, clock)

        // 03:00 in Berlin is 01:00 UTC in October.
        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = berlin))

        advanceTimeBy(59.minutes)
        runCurrent()
        assertEquals(0, runner.runs)

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task did not run at the Berlin boundary")
    }

    @Test
    fun `a changed zone moves the boundary`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler, baseMs = epochMs("2026-10-06T00:00:00Z"))
        val engine = engineFor(this, runner, clock)

        // Armed in UTC: the boundary is 03:00 UTC.
        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        // Armed again in Berlin: the boundary is 01:00 UTC. The old generation is replaced.
        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = berlin))
        runCurrent()

        advanceTimeBy(59.minutes)
        runCurrent()
        assertEquals(0, runner.runs, "the task ran before the new boundary")

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task did not run at the new boundary")

        // The old boundary must not fire any more.
        advanceTimeBy(2.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the replaced boundary fired as well")
    }

    @Test
    fun `keep keeps the existing boundary`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        // A second arming under KEEP keeps the loop and its timer - the boundary does not move
        // to the other rule that was asked for.
        engine.schedule(
            plan(rule = RecurrenceRule.Daily(5, 0), zone = utc, policy = ExistingPolicy.KEEP)
        )
        runCurrent()

        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the kept task did not run at its original boundary")
    }

    @Test
    fun `a cancelled recurrence runs no more`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        engine.cancel("job")

        advanceTimeBy(3.days)
        runCurrent()
        assertEquals(0, runner.runs, "a cancelled recurrence ran anyway")
    }

    @Test
    fun `a weekly rule runs on its weekday`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        // 2026-10-05 is a Monday.
        val clock = VirtualClock(testScheduler, baseMs = epochMs("2026-10-05T08:00:00Z"))
        val engine = engineFor(this, runner, clock)

        engine.schedule(
            plan(rule = RecurrenceRule.Weekly(kotlinx.datetime.DayOfWeek.MONDAY, 9, 0), zone = utc)
        )
        runCurrent()

        advanceTimeBy(59.minutes)
        runCurrent()
        assertEquals(0, runner.runs)

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the weekly task did not run on Monday")

        // The next boundary is the Monday of next week - seven days later, not six.
        advanceTimeBy(7.days)
        runCurrent()
        assertEquals(2, runner.runs, "the weekly task did not run on the next Monday")
    }

    @Test
    fun `the history of a recurrence run is a success`() = runTest {
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        advanceTimeBy(3.hours)
        runCurrent()

        val history = engine.history(10)
        assertEquals(1, history.size)
        assertEquals(ExecutionStatus.SUCCESS, history.first().status)
        assertTrue(history.first().completedSteps >= 1)
    }

    @Test
    fun `a recurrence stays armed after its run`() = runTest {
        // A calendar task is not finished by its first run: the next boundary is a day away,
        // so the task goes back to the enqueued state instead of the succeeded one. The state
        // is read synchronously - an observation that suspends would let the scheduler move on
        // and report the state of the next run instead of the one that just finished.
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))

        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs)

        val armed = engine.query(emptySet(), emptySet(), setOf(TaskState.Kind.ENQUEUED))
        assertEquals(listOf("job"), armed.map { it.id }, "the recurrence is no longer armed")
    }

    @Test
    fun `the next occurrence is not lost while the worker is still running`() = runTest {
        // The successor is derived after the run - but a run that is still in flight must not
        // cost the task its next occurrence either. The worker is held open across the
        // boundary it was started at, and the next boundary still comes.
        val gate = CompletableDeferred<Unit>()
        val clock = VirtualClock(testScheduler)
        val runner = GateRunner(gate, clock)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the task did not run at its boundary")
        assertEquals(epochMs("1970-01-01T03:00:00Z"), runner.lastRunAtMs)

        // The worker is still running. Nothing else may start, and nothing may be lost.
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "a second execution started while the worker was running")

        gate.complete(Unit)
        runCurrent()

        // The next boundary is the next 03:00 - a day later, not an interval after the run
        // and not a lost occurrence.
        val boundary = epochMs("1970-01-02T03:00:00Z")
        advanceTimeBy((boundary - clock.millis() - 1).milliseconds)
        runCurrent()
        assertEquals(1, runner.runs, "the task ran before its next boundary")

        advanceTimeBy(2.milliseconds)
        runCurrent()
        assertEquals(2, runner.runs, "the next occurrence was lost while the worker was running")
    }

    @Test
    fun `a keep arriving while the worker is running keeps the next occurrence`() = runTest {
        // The successor scheduling has to cooperate with the arming policy: a KEEP that
        // arrives while the worker is still running must not take the loop - and with it the
        // next occurrence - away.
        val gate = CompletableDeferred<Unit>()
        val clock = VirtualClock(testScheduler)
        val runner = GateRunner(gate, clock)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the task did not run at its boundary")

        // A second arming under KEEP, with another rule, while the worker is still running.
        engine.schedule(
            plan(rule = RecurrenceRule.Daily(5, 0), zone = utc, policy = ExistingPolicy.KEEP)
        )
        runCurrent()
        assertEquals(1, runner.runs, "the kept task ran at the other rule's boundary")

        gate.complete(Unit)
        runCurrent()

        // The original boundary is still the one that comes next.
        val boundary = epochMs("1970-01-02T03:00:00Z")
        advanceTimeBy((boundary - clock.millis() - 1).milliseconds)
        runCurrent()
        assertEquals(1, runner.runs, "the task ran before its next boundary")

        advanceTimeBy(2.milliseconds)
        runCurrent()
        assertEquals(2, runner.runs, "the next occurrence was lost by the keep")
    }

    @Test
    fun `a periodic task keeps its interval instead of moving to a wall-clock boundary`() = runTest {
        // The two schedules are two different intentions. A periodic task counts elapsed time:
        // armed at 09:07 it runs a day later at 09:07, and it never drifts to a "daily at
        // 03:00" boundary - the calendar calculator is never asked about it at all.
        val clock = VirtualClock(testScheduler, baseMs = epochMs("2026-10-06T09:07:00Z"))
        val runner = RecordingRunner { WorkerResult.Success() }
        val engine = engineFor(this, runner, clock)

        engine.schedule(
            JvmSinglePlan(
                id = "job",
                workerKey = "worker",
                inputJson = null,
                schedule = JvmSchedule.Periodic(
                    intervalMs = 24.hours.inWholeMilliseconds,
                    runImmediately = false
                ),
                constraints = Constraints(),
                tags = emptySet(),
                deadlineEpochMillis = null,
                policy = ExistingPolicy.REPLACE
            )
        )
        runCurrent()

        advanceTimeBy(23.hours + 59.minutes)
        runCurrent()
        assertEquals(0, runner.runs, "the periodic task ran before its interval")

        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the periodic task did not run after its interval")
        assertEquals(
            epochMs("2026-10-07T09:07:00Z"),
            clock.millis(),
            "the periodic task moved to a calendar boundary"
        )
    }

    @Test
    fun `a wall clock that jumps forward does not replay the boundaries it passed`() = runTest {
        // The wall clock and the coroutine timer are two different things. The clock can jump
        // - a machine that was suspended, an NTP correction - while the timer that was armed
        // is still waiting. The backend does not turn that jump into a burst: the timer that
        // was already pending fires once, and the boundaries the clock passed are gone.
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        // The wall clock jumps three days and one hour forward. The timer was armed for 03:00
        // and is still waiting for it.
        clock.offsetMs = 3.days.inWholeMilliseconds + 1.hours.inWholeMilliseconds
        runCurrent()
        assertEquals(0, runner.runs, "the jump replayed the boundaries it passed")

        // The pending timer fires once - one run, not four.
        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs, "the pending timer did not fire exactly once")

        // The run happened an hour after the wall-clock boundary of that day: the timer that
        // was already pending cannot be moved back, so the run is late. What it must not do
        // is produce a second run for the boundary that was passed.
        assertEquals(
            epochMs("1970-01-04T04:00:00Z"),
            clock.millis(),
            "the run happened at another moment than the one the pending timer produced"
        )
    }

    @Test
    fun `the boundary after a late run is derived from the current clock`() = runTest {
        // The next boundary is calculated from the clock when the run is over - not from the
        // boundary that was pending when the timer was armed. A machine that slept does not
        // come back with a backlog: the next boundary is the next one after the run.
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        clock.offsetMs = 3.days.inWholeMilliseconds + 1.hours.inWholeMilliseconds
        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runner.runs)

        // The clock says 1970-01-04T04:00, so the next boundary is 1970-01-05T03:00 - 23
        // hours later, not the 24 hours an interval would have produced.
        advanceTimeBy(22.hours + 59.minutes)
        runCurrent()
        assertEquals(1, runner.runs, "the task ran before the next boundary")

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(2, runner.runs, "the next boundary was not derived from the current clock")
    }

    @Test
    fun `a run-now does not move the wall-clock boundary`() = runTest {
        // A run-now is a delivery on request; it does not touch the calendar. The boundary
        // stays where it was.
        val runner = RecordingRunner { WorkerResult.Success() }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        assertEquals(JvmImmediateResult.STARTED, engine.runNow("job").disposition)
        runCurrent()
        assertEquals(1, runner.runs, "the run-now did not run the worker")

        // The boundary of the day is still the boundary of the day.
        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(2, runner.runs, "the boundary moved because of the run-now")
    }

    @Test
    fun `a run-now during a recurrence run is queued and the boundary stays`() = runTest {
        // The recurring worker is still reading its data, so the run-now is queued behind it
        // and runs exactly once afterwards. The calendar boundary is not moved by either of
        // the two runs.
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        val runner = JvmTaskRunner { _, _, _, _ ->
            runs++
            if (runs == 1) gate.await()
            WorkerResult.Success()
        }
        val clock = VirtualClock(testScheduler)
        val engine = engineFor(this, runner, clock)

        engine.schedule(plan(rule = RecurrenceRule.Daily(3, 0), zone = utc))
        runCurrent()

        advanceTimeBy(3.hours)
        runCurrent()
        assertEquals(1, runs, "the task did not run at its boundary")

        // The recurring run is still in flight: the run-now is queued behind it.
        assertEquals(JvmImmediateResult.QUEUED, engine.runNow("job").disposition)
        runCurrent()
        assertEquals(1, runs, "the queued run started next to the running one")

        gate.complete(Unit)
        runCurrent()
        assertEquals(2, runs, "the queued run did not start after the recurring run")

        // The next boundary is still the next 03:00.
        advanceTimeBy(23.hours + 59.minutes)
        runCurrent()
        assertEquals(2, runs, "the task ran before the next boundary")

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(3, runs, "the next boundary was lost")
    }
}
