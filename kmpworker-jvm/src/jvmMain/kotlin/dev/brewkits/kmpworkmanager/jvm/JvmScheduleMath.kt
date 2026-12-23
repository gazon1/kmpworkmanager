package dev.brewkits.kmpworkmanager.jvm

import java.time.Duration
import java.time.LocalDateTime
import java.time.ZonedDateTime

/**
 * Pure boundary arithmetic for [JvmCalendarSchedule].
 *
 * Split out from the scheduler so the interesting part - "which day is the next Monday, and
 * what happens at 23:59" - is testable without a scheduler, a coroutine scope, or a running
 * process. Every function takes the current time as a parameter; none reads a clock.
 *
 * "Strictly after" is load-bearing throughout. A 03:00 task whose next boundary were
 * computed from a 03:00:00 clock would be handed 03:00:00 again and spin - the loop around it
 * would burn a core rather than fail loudly.
 *
 * The arithmetic is wall-clock arithmetic: the *day* and *time of day* are compared as local
 * fields, exactly as a user means "every day at 03:00". Only the resulting boundary is
 * converted to an instant, which is where the time zone rules (including a skipped hour on
 * the spring-forward day) apply.
 *
 * ## Why this is internal
 *
 * The calendar recurrence contract belongs to Core, not to a backend - see
 * [#9](https://github.com/gazon1/kmpworkmanager/issues/9), which moves the calendar recurrence
 * arithmetic and its contract into the platform-neutral Core. This copy is therefore an
 * *internal* implementation detail of the JVM backend: it is not published, so it cannot
 * become a second public calendar contract competing with the one Core will own, and it can be
 * replaced by the Core helper without an API break.
 *
 * The integration boundary is explicit: when the Core recurrence contract lands, this object
 * is deleted and the backend calls the Core helper instead. Nothing else in the backend may
 * depend on the arithmetic directly - the backend owns the timer lifecycle, Core will own the
 * arithmetic, exactly as [#9](https://github.com/gazon1/kmpworkmanager/issues/9) requires.
 */
internal object JvmScheduleMath {

    /** The first firing of [schedule] strictly after [now], in [now]'s zone. */
    fun nextOccurrence(schedule: JvmCalendarSchedule, now: ZonedDateTime): ZonedDateTime? =
        when (schedule) {
            is JvmCalendarSchedule.Daily -> nextDaily(now, schedule.atHour, schedule.atMinute)
            is JvmCalendarSchedule.Weekly -> nextWeekly(
                now = now,
                dayOfWeek = schedule.dayOfWeek,
                atHour = schedule.atHour,
                atMinute = schedule.atMinute
            )
        }

    /**
     * How long to sleep from [now] until [schedule] next fires.
     *
     * Never negative: a caller can loop on this without special-casing an elapsed boundary.
     */
    fun delayUntil(schedule: JvmCalendarSchedule, now: ZonedDateTime): Duration {
        val next = nextOccurrence(schedule, now) ?: return Duration.ZERO
        val delta = Duration.between(now.toInstant(), next.toInstant())
        return if (delta.isNegative) Duration.ZERO else delta
    }

    private fun nextDaily(now: ZonedDateTime, atHour: Int, atMinute: Int): ZonedDateTime {
        val local = now.toLocalDateTime()
        val todayAt = local.toLocalDate().atTime(atHour, atMinute)
        // LocalDateTime compares wall-clock fields, which is what a wall-clock schedule means.
        // Strictly after: a task that just fired at its own boundary must not be handed that
        // same instant back, or the loop around it spins at full speed instead of sleeping.
        val nextLocal: LocalDateTime = if (!todayAt.isAfter(local)) {
            local.toLocalDate().plusDays(1).atTime(atHour, atMinute)
        } else {
            todayAt
        }
        return nextLocal.atZone(now.zone)
    }

    private fun nextWeekly(
        now: ZonedDateTime,
        dayOfWeek: java.time.DayOfWeek,
        atHour: Int,
        atMinute: Int
    ): ZonedDateTime {
        val local = now.toLocalDateTime()
        val todayAt = local.toLocalDate().atTime(atHour, atMinute)
        val daysAhead = (dayOfWeek.value - local.dayOfWeek.value + 7) % 7
        // Strictly after for the same reason as the daily case: equality is "already fired".
        val date = if (daysAhead == 0 && todayAt.isAfter(local)) {
            local.toLocalDate()
        } else {
            // Same weekday but today's slot has passed: next week, not next year.
            local.toLocalDate().plusDays(if (daysAhead == 0) 7L else daysAhead.toLong())
        }
        return date.atTime(atHour, atMinute).atZone(now.zone)
    }
}
