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
 *
 * ## The time zone is part of the contract
 *
 * A wall-clock recurrence means "every day at 03:00 *in this zone*". The arithmetic therefore
 * compares local fields and converts the boundary to an instant only at the end - which is
 * where the daylight-saving rules of the zone apply. The cases below pin down what those
 * rules do to a daily task: a local time that does not exist, an ambiguous local time, and
 * the day whose length is not 24 hours.
 */
class JvmScheduleMathTest {
    companion object {
        private val utc: ZoneId = ZoneOffset.UTC

        /** Europe/Berlin: the zone the daylight-saving cases below are stated in. */
        private val berlin: ZoneId = ZoneId.of("Europe/Berlin")

        private fun at(
            year: Int,
            month: Int,
            day: Int,
            hour: Int,
            minute: Int = 0
        ): ZonedDateTime = LocalDateTime.of(year, month, day, hour, minute).atZone(utc)

        private fun local(
            zone: ZoneId,
            year: Int,
            month: Int,
            day: Int,
            hour: Int,
            minute: Int = 0
        ): ZonedDateTime = LocalDateTime.of(year, month, day, hour, minute).atZone(zone)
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

    // ── The calendar edges ───────────────────────────────────────────────────────

    @Test
    fun `a daily boundary crosses the month and the year`() {
        assertEquals(
            at(2026, 2, 1, 3, 0),
            JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), at(2026, 1, 31, 23, 0)),
            "the boundary did not cross the month boundary"
        )
        assertEquals(
            at(2027, 1, 1, 3, 0),
            JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), at(2026, 12, 31, 23, 0)),
            "the boundary did not cross the year boundary"
        )
        assertEquals(
            at(2026, 10, 1, 3, 0),
            JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), at(2026, 9, 30, 23, 0)),
            "the boundary did not cross the month boundary"
        )
    }

    @Test
    fun `a weekly boundary crosses the month`() {
        // Friday 2026-01-30 to Monday 2026-02-02: three days, and a new month.
        assertEquals(
            at(2026, 2, 2, 9, 0),
            JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Weekly(DayOfWeek.MONDAY, 9, 0), at(2026, 1, 30, 23, 0)),
            "the weekly boundary did not cross the month boundary"
        )
    }

    @Test
    fun `a daily boundary knows the leap day`() {
        // 2028 is a leap year: the 29th of February exists, and the day after it is March.
        assertEquals(
            at(2028, 2, 29, 3, 0),
            JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), at(2028, 2, 28, 4, 0)),
            "the leap day was skipped"
        )
        assertEquals(
            at(2028, 3, 1, 3, 0),
            JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), at(2028, 2, 29, 4, 0)),
            "the boundary after the leap day is wrong"
        )
        // 2026 is not a leap year, so the 29th of February does not exist at all.
        assertEquals(
            at(2026, 3, 1, 3, 0),
            JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), at(2026, 2, 28, 4, 0)),
            "a non-leap year produced a 29th of February"
        )
    }

    @Test
    fun `the boundary after a long suspend is the next one, not the missed ones`() {
        // Three days past the 03:00 boundary. The next boundary is tomorrow's - the days that
        // were slept through are not replayed one after the other.
        val now = at(2026, 10, 10, 12, 0)
        val next = JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), now)!!
        assertEquals(at(2026, 10, 11, 3, 0), next, "the boundary is not the next one")
        assertEquals(
            Duration.ofHours(15),
            JvmScheduleMath.delayUntil(JvmCalendarSchedule.Daily(3, 0), now),
            "the delay covers the days that were slept through"
        )
    }

    @Test
    fun `the same schedule in two zones is two different instants`() {
        val schedule = JvmCalendarSchedule.Daily(3, 0)
        val nowUtc = at(2026, 10, 10, 0, 0)
        val nowBerlin = local(berlin, 2026, 10, 10, 0, 0)
        assertEquals(
            at(2026, 10, 10, 3, 0).toInstant(),
            JvmScheduleMath.nextOccurrence(schedule, nowUtc)!!.toInstant(),
            "the UTC boundary is wrong"
        )
        assertEquals(
            local(berlin, 2026, 10, 10, 3, 0).toInstant(),
            JvmScheduleMath.nextOccurrence(schedule, nowBerlin)!!.toInstant(),
            "the Berlin boundary is wrong"
        )
    }

    // ── Daylight saving ──────────────────────────────────────────────────────────

    @Test
    fun `a local time that does not exist is resolved to the far side of the gap`() {
        // Europe/Berlin springs forward on 2026-03-29: 02:00 becomes 03:00, so 02:30 does
        // not exist that day. The boundary moves to 03:30 local - still the far side of the
        // gap, still in the future, and never a negative delay.
        val now = local(berlin, 2026, 3, 29, 1, 30)
        val next = JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(2, 30), now)!!

        assertEquals(
            local(berlin, 2026, 3, 29, 3, 30).toInstant(),
            next.toInstant(),
            "the boundary was not moved to the far side of the gap"
        )
        assertTrue(next.toInstant().isAfter(now.toInstant()), "the boundary is not in the future")
        // The hour before the gap is still the old offset, so the boundary an hour ahead is
        // the first instant of the shifted hour - never a negative or zero delay.
        assertEquals(
            Duration.ofHours(1),
            JvmScheduleMath.delayUntil(JvmCalendarSchedule.Daily(2, 30), now),
            "the delay across the gap is wrong"
        )
    }

    @Test
    fun `an ambiguous local time is resolved to the earlier of the two offsets`() {
        // Europe/Berlin falls back on 2026-10-25: 03:00 becomes 02:00, so 02:30 happens
        // twice that day. The boundary is the first of the two - the earlier offset - and the
        // delay to it is the two hours that separate the two occurrences.
        val now = local(berlin, 2026, 10, 25, 0, 30)
        val next = JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(2, 30), now)!!

        assertEquals(
            local(berlin, 2026, 10, 25, 2, 30).toInstant(),
            next.toInstant(),
            "the ambiguous boundary did not resolve to the earlier offset"
        )
        assertTrue(next.toInstant().isAfter(now.toInstant()), "the boundary is not in the future")
        assertEquals(
            Duration.ofHours(2),
            JvmScheduleMath.delayUntil(JvmCalendarSchedule.Daily(2, 30), now),
            "the delay to the ambiguous boundary is wrong"
        )
    }

    @Test
    fun `a day around a daylight switch is not 24 hours long`() {
        // The spring-forward day is 23 hours long, the fall-back day 25. A wall-clock
        // recurrence follows the clock on the wall, so its delay is not a fixed 24 hours -
        // which is exactly what separates it from a periodic 24 hour interval.
        assertEquals(
            Duration.ofHours(23),
            JvmScheduleMath.delayUntil(
                JvmCalendarSchedule.Daily(3, 0),
                local(berlin, 2026, 3, 28, 3, 0)
            ),
            "the spring-forward day is not 23 hours long"
        )
        assertEquals(
            Duration.ofHours(25),
            JvmScheduleMath.delayUntil(
                JvmCalendarSchedule.Daily(3, 0),
                local(berlin, 2026, 10, 24, 3, 0)
            ),
            "the fall-back day is not 25 hours long"
        )
        // Away from a switch, the very same schedule is 24 hours long.
        assertEquals(
            Duration.ofHours(24),
            JvmScheduleMath.delayUntil(
                JvmCalendarSchedule.Daily(3, 0),
                local(berlin, 2026, 6, 1, 3, 0)
            ),
            "an ordinary day is not 24 hours long"
        )
    }

    @Test
    fun `a boundary is in the future on both daylight switch days`() {
        val cases = listOf(
            // The switch days themselves, and the days around them.
            local(berlin, 2026, 3, 29, 0, 0),
            local(berlin, 2026, 3, 29, 2, 30),
            local(berlin, 2026, 3, 29, 3, 30),
            local(berlin, 2026, 3, 30, 1, 0),
            local(berlin, 2026, 10, 25, 0, 0),
            local(berlin, 2026, 10, 25, 2, 30),
            local(berlin, 2026, 10, 25, 3, 30),
            local(berlin, 2026, 10, 26, 1, 0)
        )
        cases.forEach { now ->
            val delay = JvmScheduleMath.delayUntil(JvmCalendarSchedule.Daily(3, 0), now)
            assertTrue(delay > Duration.ZERO, "the delay at $now was $delay - not in the future")
            val next = JvmScheduleMath.nextOccurrence(JvmCalendarSchedule.Daily(3, 0), now)!!
            assertTrue(
                next.toInstant().isAfter(now.toInstant()),
                "the boundary $next is not after $now"
            )
        }
    }
}
