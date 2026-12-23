package dev.brewkits.kmpworkmanager.jvm

import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The arithmetic that decides when a recurring task next runs.
 *
 * This is the port of the schedule-math test that ships with the Sing desktop executor, and it
 * keeps the property that test was written for: **strictly after**. A "daily at 03:00" task
 * that computed its next boundary from a 03:00:00 clock would be handed 03:00:00 again; the
 * loop wrapping this would then spin forever rather than fail. Every boundary case below is
 * that one.
 *
 * It is pure on purpose - no clock, no scope, no scheduler - so it can be checked exhaustively
 * in microseconds instead of through a running loop.
 */
class JvmScheduleMathTest {
    companion object {
        private val utc: ZoneId = ZoneOffset.UTC

        private fun at(
            year: Int,
            month: Int,
            day: Int,
            hour: Int,
            minute: Int = 0
        ): ZonedDateTime = LocalDateTime.of(year, month, day, hour, minute).atZone(utc)
    }

    @Test
    fun `next occurrence is strictly after the given instant`() {
        val cases = listOf(
            // Daily
            Triple(JvmCalendarSchedule.Daily(3, 0), at(2026, 10, 6, 0, 5), at(2026, 10, 6, 3, 0)),
            // Strictly after: equal is not "now", so it rolls to tomorrow.
            Triple(JvmCalendarSchedule.Daily(3, 0), at(2026, 10, 6, 3, 0), at(2026, 10, 7, 3, 0)),
            Triple(JvmCalendarSchedule.Daily(3, 0), at(2026, 10, 6, 23, 59), at(2026, 10, 7, 3, 0)),
            Triple(JvmCalendarSchedule.Daily(3, 0), at(2026, 10, 6, 2, 59), at(2026, 10, 6, 3, 0)),
            Triple(JvmCalendarSchedule.Daily(3, 0), at(2026, 10, 31, 4, 0), at(2026, 11, 1, 3, 0)),
            // Weekly
            Triple(JvmCalendarSchedule.Weekly(DayOfWeek.MONDAY, 9, 0), at(2026, 10, 5, 8, 0), at(2026, 10, 5, 9, 0)),
            Triple(JvmCalendarSchedule.Weekly(DayOfWeek.MONDAY, 9, 0), at(2026, 10, 5, 9, 0), at(2026, 10, 12, 9, 0)),
            // Tuesday to next Monday is six days, not seven.
            Triple(JvmCalendarSchedule.Weekly(DayOfWeek.MONDAY, 9, 0), at(2026, 10, 6, 8, 0), at(2026, 10, 12, 9, 0)),
            Triple(JvmCalendarSchedule.Weekly(DayOfWeek.SUNDAY, 9, 0), at(2026, 10, 5, 10, 0), at(2026, 10, 11, 9, 0)),
            // Calendar edges
            Triple(JvmCalendarSchedule.Daily(3, 0), at(2026, 12, 31, 23, 0), at(2027, 1, 1, 3, 0)),
            Triple(JvmCalendarSchedule.Daily(3, 0), at(2028, 2, 29, 4, 0), at(2028, 3, 1, 3, 0))
        )
        cases.forEach { (schedule, now, expected) ->
            assertEquals(expected, JvmScheduleMath.nextOccurrence(schedule, now), "wrong boundary for $schedule at $now")
        }
    }

    @Test
    fun `delay until the boundary is always positive`() {
        val cases = listOf(
            JvmCalendarSchedule.Daily(3, 0) to at(2026, 10, 6, 3, 0),
            JvmCalendarSchedule.Daily(3, 0) to at(2026, 10, 6, 2, 59),
            JvmCalendarSchedule.Daily(3, 0) to at(2026, 10, 6, 23, 59),
            JvmCalendarSchedule.Daily(3, 0) to at(2026, 10, 6, 0, 0),
            JvmCalendarSchedule.Weekly(DayOfWeek.WEDNESDAY, 3, 0) to at(2026, 10, 6, 3, 0),
            JvmCalendarSchedule.Weekly(DayOfWeek.WEDNESDAY, 3, 0) to at(2026, 10, 6, 2, 59),
            JvmCalendarSchedule.Weekly(DayOfWeek.WEDNESDAY, 3, 0) to at(2026, 10, 6, 23, 59),
            JvmCalendarSchedule.Weekly(DayOfWeek.WEDNESDAY, 3, 0) to at(2026, 10, 6, 0, 0)
        )
        cases.forEach { (schedule, now) ->
            val delay = JvmScheduleMath.delayUntil(schedule, now)
            assertTrue(delay > Duration.ZERO, "$schedule at $now produced $delay - a non-positive delay would spin")
        }
    }

    @Test
    fun `a skipped local hour still produces a usable delay`() {
        // Europe/Berlin springs forward on 2026-03-29: the local hour 02:00 does not exist that
        // day. A daily task at 02:30 must still be scheduled on the far side of the gap.
        val berlin = ZoneId.of("Europe/Berlin")
        val now = LocalDateTime.of(2026, 3, 29, 1, 30).atZone(berlin)
        val delay = JvmScheduleMath.delayUntil(JvmCalendarSchedule.Daily(2, 30), now)
        assertTrue(delay > Duration.ZERO, "the skipped hour produced a non-positive delay")
        val next = JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(2, 30), now)
        assertTrue(next != null && next.toInstant().isAfter(now.toInstant()), "the boundary is not after the instant")
    }

    @Test
    fun `a weekly next occurrence lands on the requested weekday`() {
        val cases = listOf(
            JvmCalendarSchedule.Weekly(DayOfWeek.MONDAY, 9, 0) to at(2026, 10, 5, 8, 0),
            JvmCalendarSchedule.Weekly(DayOfWeek.MONDAY, 9, 0) to at(2026, 10, 5, 9, 0),
            JvmCalendarSchedule.Weekly(DayOfWeek.MONDAY, 9, 0) to at(2026, 10, 6, 8, 0),
            JvmCalendarSchedule.Weekly(DayOfWeek.SUNDAY, 9, 0) to at(2026, 10, 5, 10, 0)
        )
        cases.forEach { (schedule, now) ->
            val next = JvmScheduleMath.nextOccurrence(schedule, now)
            assertEquals(schedule.dayOfWeek, next?.dayOfWeek, "wrong weekday for $now")
            assertTrue(next != null && next.toInstant().isAfter(now.toInstant()), "next occurrence $next is not after $now")
        }
    }

    @Test
    fun `a weekly next occurrence stays on the weekday across repeated hops`() {
        val target = DayOfWeek.THURSDAY
        var now = at(2026, 10, 6, 12, 0)
        repeat(10) {
            val next = JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Weekly(target, 3, 0), now)!!
            assertEquals(target, next.dayOfWeek, "wrong weekday for $now")
            assertTrue(next.toInstant().isAfter(now.toInstant()), "next occurrence $next is not after $now")
            now = next
        }
    }
}
