package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Duration

/**
 * Pure boundary arithmetic for [RecurrenceRule].
 *
 * This is the single owner of the calendar math in the library: a backend asks it *when* the
 * next run is and keeps the timer lifecycle - the delay, the coroutine, the successor - for
 * itself. Nothing here enqueues, persists, retries or starts a worker.
 *
 * ## Pure on purpose
 *
 * Every function takes the current time and the time zone as explicit parameters. None of them
 * reads the system clock or the system default zone, so the same input always produces the
 * same output - on a phone, on a desktop, in a test. That is what makes the behaviour below
 * testable at all: a DST transition can be checked in microseconds instead of by waiting for
 * the wall clock to cross it.
 *
 * ## The three rules that matter
 *
 * 1. **Strictly after.** The next occurrence is always *after* the given instant, never equal
 *    to it. A job whose boundary was 03:00:00 and that computed its successor from a
 *    03:00:00 clock would be handed the same instant back, and the loop around it would spin
 *    at full speed instead of sleeping.
 * 2. **Wall clock, not elapsed time.** The rule names a local time of day, so the arithmetic
 *    compares local date-times. A day that is 23 hours long (DST) still has one 03:00.
 * 3. **No catch-up.** The next occurrence is derived from *now*, so a machine that was asleep
 *    for three days runs the task once at the next boundary - the two missed ones are not
 *    replayed. A scheduler that replayed them would turn a weekend into a burst of work.
 */
object RecurrenceCalculator {

    /**
     * The next wall-clock occurrence of [rule] strictly after [now].
     *
     * The result is a local date-time: the caller decides which zone it is read in, and the
     * same rule can therefore be asked about different zones without being reinterpreted.
     *
     * For a daily rule the result is today's target time if it is still ahead, and tomorrow's
     * otherwise. For a weekly rule it is the next occurrence of the requested weekday - the
     * same weekday next week when today's slot has passed, never the same weekday next year.
     */
    fun nextOccurrence(rule: RecurrenceRule, now: LocalDateTime): LocalDateTime = when (rule) {
        is RecurrenceRule.Daily -> nextDaily(now, rule.hour, rule.minute)
        is RecurrenceRule.Weekly -> nextWeekly(now, rule.dayOfWeek, rule.hour, rule.minute)
    }

    /**
     * The instant of the next occurrence of [rule], strictly after [now] in [zone].
     *
     * Unlike [nextOccurrence] this compares instants, so the result is guaranteed to be in the
     * future even across a daylight-saving change. The difference matters at the ambiguous
     * hour of a fall-back transition: the wall-clock time of the next occurrence can still be
     * ahead in the local calendar while its instant has already passed, and this function moves
     * on to the following occurrence instead of returning an instant in the past.
     */
    fun nextOccurrenceInstant(rule: RecurrenceRule, now: Instant, zone: TimeZone): Instant {
        var candidate = nextOccurrence(rule, now.toLocalDateTime(zone))
        var instant = candidate.toInstant(zone)
        var steps = 0
        while (instant <= now) {
            check(steps < MAX_ROLLOVER_STEPS) {
                "The recurrence of $rule did not find a future occurrence after $now in $zone"
            }
            candidate = nextOccurrence(rule, candidate)
            instant = candidate.toInstant(zone)
            steps++
        }
        return instant
    }

    /**
     * How long it is until the next occurrence of [rule], measured from [now] in [zone].
     *
     * The delay is never negative: a boundary that has just passed is the next one, not a
     * negative wait.
     */
    fun delayUntil(rule: RecurrenceRule, now: Instant, zone: TimeZone): Duration {
        val delta = nextOccurrenceInstant(rule, now, zone) - now
        return if (delta > Duration.ZERO) delta else Duration.ZERO
    }

    /**
     * The instant a local wall-clock time falls on in [zone].
     *
     * Two local times are not always instants, and this is where the daylight-saving policy of
     * the library is defined:
     *
     * - **A local time that does not exist** - the hour a spring-forward transition skips over -
     *   fires at the first instant after the gap. A daily 02:30 job in a zone that jumps from
     *   02:00 to 03:00 runs at 03:30 local on that day: the wall-clock time is shifted forward by
     *   the length of the gap, so the task runs that day, late, rather than not at all.
     * - **A local time that happens twice** - the hour a fall-back transition repeats - fires at
     *   the earlier of the two instants, so the task runs at the first pass of that wall-clock
     *   time and not an hour later than intended.
     *
     * Both cases are decided by the time zone database and are the same on every platform;
     * nothing here reads the system clock or the system zone.
     */
    fun localTimeToInstant(localDateTime: LocalDateTime, zone: TimeZone): Instant =
        localDateTime.toInstant(zone)

    /**
     * The next daily occurrence strictly after [now]: today's target time, or tomorrow's.
     *
     * The comparison is `<=`, not `<`: a clock that reads exactly the target time means the
     * boundary has just been reached, so the next one is a day away.
     */
    private fun nextDaily(now: LocalDateTime, hour: Int, minute: Int): LocalDateTime {
        val todayAt = now.date.atTime(hour, minute)
        return if (todayAt <= now) {
            now.date.plus(1, DateTimeUnit.DAY).atTime(hour, minute)
        } else {
            todayAt
        }
    }

    /**
     * The next weekly occurrence strictly after [now]: the requested weekday, or the same
     * weekday a week later when today's slot has passed.
     */
    private fun nextWeekly(
        now: LocalDateTime,
        dayOfWeek: DayOfWeek,
        hour: Int,
        minute: Int
    ): LocalDateTime {
        val todayAt = now.date.atTime(hour, minute)
        val daysAhead = (dayOfWeek.ordinal - now.date.dayOfWeek.ordinal + 7) % 7
        val date = if (daysAhead == 0 && todayAt > now) {
            now.date
        } else {
            // Same weekday but today's slot has passed -> next week, not next year.
            now.date.plus(if (daysAhead == 0) 7 else daysAhead, DateTimeUnit.DAY)
        }
        return date.atTime(hour, minute)
    }

    /**
     * How many times the calculation may move on to a later occurrence before giving up.
     *
     * One step is enough in practice - the second occurrence of a rule is at least a day away -
     * and the limit exists so that a pathological time zone cannot turn the calculation into an
     * endless loop.
     */
    private const val MAX_ROLLOVER_STEPS = 16
}
