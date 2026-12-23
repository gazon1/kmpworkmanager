package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The arithmetic that decides when a recurring task next runs.
 *
 * The cases below are the ones the Sing scheduler shipped with - before/equal/after a boundary,
 * a weekday rollover, a month and a year rollover, a leap day - migrated unchanged, plus the
 * daylight-saving cases that Sing did not have: a spring-forward gap and a fall-back
 * ambiguity, in a named zone.
 *
 * Every input is written out. Nothing here reads the system clock, so the same test runs the
 * same way on every machine and every time.
 */
class RecurrenceCalculatorTest {

    private val berlin: TimeZone = TimeZone.of("Europe/Berlin")
    private val utc: TimeZone = TimeZone.UTC

    private fun at(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int = 0
    ): LocalDateTime = LocalDate(year, month, day).atTime(hour, minute)

    private fun instantOf(text: String): Instant = Instant.parse(text)

    // -- Daily --------------------------------------------------------------------

    @Test
    fun `a daily rule before the boundary fires today`() {
        assertEquals(
            at(2026, 10, 6, 3, 0),
            RecurrenceCalculator.nextOccurrence(RecurrenceRule.Daily(3, 0), at(2026, 10, 6, 0, 5))
        )
    }

    @Test
    fun `a daily rule exactly on the boundary fires tomorrow`() {
        // Strictly after: equality means the boundary has just been reached.
        assertEquals(
            at(2026, 10, 7, 3, 0),
            RecurrenceCalculator.nextOccurrence(RecurrenceRule.Daily(3, 0), at(2026, 10, 6, 3, 0))
        )
    }

    @Test
    fun `a daily rule after the boundary fires tomorrow`() {
        assertEquals(
            at(2026, 10, 7, 3, 0),
            RecurrenceCalculator.nextOccurrence(RecurrenceRule.Daily(3, 0), at(2026, 10, 6, 23, 59))
        )
    }

    @Test
    fun `a daily rule rolls over the month`() {
        assertEquals(
            at(2026, 11, 1, 3, 0),
            RecurrenceCalculator.nextOccurrence(RecurrenceRule.Daily(3, 0), at(2026, 10, 31, 4, 0))
        )
    }

    @Test
    fun `a daily rule rolls over the year`() {
        assertEquals(
            at(2027, 1, 1, 3, 0),
            RecurrenceCalculator.nextOccurrence(RecurrenceRule.Daily(3, 0), at(2026, 12, 31, 23, 0))
        )
    }

    @Test
    fun `a daily rule rolls over a leap day`() {
        assertEquals(
            at(2028, 3, 1, 3, 0),
            RecurrenceCalculator.nextOccurrence(RecurrenceRule.Daily(3, 0), at(2028, 2, 29, 4, 0))
        )
    }

    // -- Weekly -------------------------------------------------------------------

    @Test
    fun `a weekly rule before the boundary fires today`() {
        assertEquals(
            at(2026, 10, 5, 9, 0),
            RecurrenceCalculator.nextOccurrence(
                RecurrenceRule.Weekly(DayOfWeek.MONDAY, 9, 0),
                at(2026, 10, 5, 8, 0)
            )
        )
    }

    @Test
    fun `a weekly rule exactly on the boundary fires next week`() {
        assertEquals(
            at(2026, 10, 12, 9, 0),
            RecurrenceCalculator.nextOccurrence(
                RecurrenceRule.Weekly(DayOfWeek.MONDAY, 9, 0),
                at(2026, 10, 5, 9, 0)
            )
        )
    }

    @Test
    fun `a weekly rule from another weekday counts the days ahead`() {
        // Tuesday to next Monday is six days, not seven.
        assertEquals(
            at(2026, 10, 12, 9, 0),
            RecurrenceCalculator.nextOccurrence(
                RecurrenceRule.Weekly(DayOfWeek.MONDAY, 9, 0),
                at(2026, 10, 6, 8, 0)
            )
        )
    }

    @Test
    fun `a weekly rule on sunday rolls forward inside the same week`() {
        assertEquals(
            at(2026, 10, 11, 9, 0),
            RecurrenceCalculator.nextOccurrence(
                RecurrenceRule.Weekly(DayOfWeek.SUNDAY, 9, 0),
                at(2026, 10, 5, 10, 0)
            )
        )
    }

    @Test
    fun `a weekly rule stays on its weekday across repeated hops`() {
        val rule = RecurrenceRule.Weekly(DayOfWeek.THURSDAY, 3, 0)
        var now = at(2026, 10, 6, 12, 0)
        repeat(10) {
            val next = RecurrenceCalculator.nextOccurrence(rule, now)
            assertEquals(DayOfWeek.THURSDAY, next.date.dayOfWeek, "wrong weekday for $now")
            assertTrue(next > now, "the next occurrence $next is not after $now")
            now = next
        }
    }

    // -- The delay is always positive ----------------------------------------------

    @Test
    fun `the delay to a future boundary is positive`() {
        val cases = listOf(
            Triple(RecurrenceRule.Daily(3, 0), at(2026, 10, 6, 3, 0), utc),
            Triple(RecurrenceRule.Daily(3, 0), at(2026, 10, 6, 2, 59), utc),
            Triple(RecurrenceRule.Daily(3, 0), at(2026, 10, 6, 23, 59), utc),
            Triple(RecurrenceRule.Daily(3, 0), at(2026, 10, 6, 0, 0), utc),
            Triple(RecurrenceRule.Weekly(DayOfWeek.WEDNESDAY, 3, 0), at(2026, 10, 6, 3, 0), utc),
            Triple(RecurrenceRule.Weekly(DayOfWeek.WEDNESDAY, 3, 0), at(2026, 10, 6, 2, 59), utc),
            Triple(RecurrenceRule.Weekly(DayOfWeek.WEDNESDAY, 3, 0), at(2026, 10, 6, 23, 59), utc),
            Triple(RecurrenceRule.Weekly(DayOfWeek.WEDNESDAY, 3, 0), at(2026, 10, 6, 0, 0), utc)
        )
        cases.forEach { (rule, localNow, zone) ->
            val now = localNow.toInstant(zone)
            val delay = RecurrenceCalculator.delayUntil(rule, now, zone)
            assertTrue(delay > Duration.ZERO, "$rule at $localNow produced $delay")
        }
    }

    @Test
    fun `the next occurrence is strictly after the instant it was asked about`() {
        val rule = RecurrenceRule.Daily(3, 0)
        val now = instantOf("2026-10-06T00:00:00Z")
        val next = RecurrenceCalculator.nextOccurrenceInstant(rule, now, utc)
        assertTrue(next > now, "$next is not after $now")
        assertEquals(instantOf("2026-10-06T03:00:00Z"), next)
    }

    // -- Daylight saving ------------------------------------------------------------

    @Test
    fun `a daily rule that lands on a skipped hour fires after the gap`() {
        // Europe/Berlin jumps from 02:00 to 03:00 on 2026-03-29, so the local times between
        // 02:00 and 03:00 do not exist on that day. The occurrence fires at the first instant
        // after the gap: the wall-clock time is shifted forward by the length of the gap, so
        // 02:30 local becomes 03:30 local, which is 01:30 UTC.
        val now = instantOf("2026-03-29T00:30:00Z")
        val next = RecurrenceCalculator.nextOccurrenceInstant(RecurrenceRule.Daily(2, 30), now, berlin)

        assertEquals(instantOf("2026-03-29T01:30:00Z"), next)
        assertEquals(at(2026, 3, 29, 3, 30), next.toLocalDateTime(berlin))
        assertTrue(next > now, "$next is not after $now")
    }

    @Test
    fun `a daily rule that lands on a repeated hour fires at the first of the two instants`() {
        // Europe/Berlin repeats 02:00 to 03:00 on 2026-10-25, so 02:30 local happens twice:
        // 00:30 UTC (CEST) and 01:30 UTC (CET). The earlier instant wins.
        val now = instantOf("2026-10-24T23:00:00Z")
        val next = RecurrenceCalculator.nextOccurrenceInstant(RecurrenceRule.Daily(2, 30), now, berlin)

        assertEquals(instantOf("2026-10-25T00:30:00Z"), next)
        assertEquals(at(2026, 10, 25, 2, 30), next.toLocalDateTime(berlin))
        assertTrue(next > now, "$next is not after $now")
    }

    @Test
    fun `a daily rule does not return an instant that already passed`() {
        // The second 02:30 of the fall-back day is 01:30 UTC. A rule for 02:45 would map to
        // 00:45 UTC - the earlier of the two instants - which is already in the past, so the
        // calculation moves on to the next day instead of handing back a past instant.
        val now = instantOf("2026-10-25T01:30:00Z")
        val next = RecurrenceCalculator.nextOccurrenceInstant(RecurrenceRule.Daily(2, 45), now, berlin)

        assertTrue(next > now, "$next is not after $now")
        assertEquals(at(2026, 10, 26, 2, 45), next.toLocalDateTime(berlin))
    }

    @Test
    fun `the delay across a skipped hour is positive`() {
        // The boundary behind the gap is still a usable delay - never zero, never negative.
        val now = instantOf("2026-03-29T00:30:00Z")
        val delay = RecurrenceCalculator.delayUntil(RecurrenceRule.Daily(2, 30), now, berlin)
        assertTrue(delay > Duration.ZERO, "the delay across the gap was $delay")
    }

    // -- The zone is explicit --------------------------------------------------------

    @Test
    fun `the same rule in two zones has two different boundaries`() {
        val rule = RecurrenceRule.Daily(3, 0)
        val now = instantOf("2026-10-06T00:00:00Z")

        val inUtc = RecurrenceCalculator.nextOccurrenceInstant(rule, now, utc)
        val inBerlin = RecurrenceCalculator.nextOccurrenceInstant(rule, now, berlin)

        assertEquals(instantOf("2026-10-06T03:00:00Z"), inUtc)
        // Berlin is two hours ahead of UTC in October, so 03:00 local is 01:00 UTC.
        assertEquals(instantOf("2026-10-06T01:00:00Z"), inBerlin)
    }

    // -- Missed occurrences are not replayed ----------------------------------------

    @Test
    fun `a long gap does not replay the missed occurrences`() {
        // The machine was asleep from the 6th to the 9th. The next occurrence is the next
        // boundary - one run, not the three that were missed.
        val now = instantOf("2026-10-09T12:00:00Z")
        val next = RecurrenceCalculator.nextOccurrenceInstant(RecurrenceRule.Daily(3, 0), now, utc)

        assertEquals(instantOf("2026-10-10T03:00:00Z"), next)
    }

    // -- The rule is validated at the boundary ---------------------------------------

    @Test
    fun `an invalid hour is rejected when the rule is built`() {
        assertFailsWith<IllegalArgumentException> { RecurrenceRule.Daily(24, 0) }
        assertFailsWith<IllegalArgumentException> { RecurrenceRule.Daily(-1, 0) }
        assertFailsWith<IllegalArgumentException> { RecurrenceRule.Weekly(DayOfWeek.MONDAY, 3, 60) }
    }

    @Test
    fun `a valid rule survives the boundary`() {
        assertEquals(23, RecurrenceRule.Daily(23, 59).hour)
        assertEquals(59, RecurrenceRule.Weekly(DayOfWeek.SUNDAY, 0, 59).minute)
    }
}
