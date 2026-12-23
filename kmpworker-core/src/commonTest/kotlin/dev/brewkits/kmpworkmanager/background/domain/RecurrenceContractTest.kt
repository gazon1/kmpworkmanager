package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.datetime.DayOfWeek
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The boundary between the two schedules.
 *
 * Sing's `JobScheduleMath` answered "no boundary" for the two schedules that have none: a
 * run-on-demand job and a periodic job. The port keeps that answer, and it keeps it in the
 * only way a type-safe port can: the calculator is asked about a **calendar rule**, and an
 * interval trigger is not one.
 *
 * The distinction is not cosmetic. A periodic trigger counts elapsed time - it names no
 * wall-clock time, so it cannot name a day either - and the calendar rule names a local time
 * of day. `Periodic(24h)` is not "daily at 03:00": one of them drifts with the daylight
 * saving change, the other does not.
 */
class RecurrenceContractTest {

    @Test
    fun `a periodic trigger has no calendar boundary`() {
        // The interval trigger is not a calendar rule, and the calendar rule is not an SPI
        // trigger: the calculator has no answer for an interval, because an interval names
        // no local time to compute a boundary from.
        val periodic: Any = TaskTrigger.Periodic(intervalMs = 24 * 60 * 60 * 1000L)
        assertFalse(periodic is RecurrenceRule, "the interval trigger turned into a calendar rule")

        val rule: Any = RecurrenceRule.Daily(3, 0)
        assertFalse(rule is TaskTrigger, "the calendar rule turned into an SPI trigger")
    }

    @Test
    fun `a weekly rule names a weekday and a time of day`() {
        // The weekly rule is the only one that carries a weekday; the daily one is the same
        // rule for every day of the week.
        val weekly = RecurrenceRule.Weekly(DayOfWeek.MONDAY, 9, 0)
        assertEquals(DayOfWeek.MONDAY, weekly.dayOfWeek)
        assertEquals(9, weekly.hour)
        assertEquals(0, weekly.minute)

        val daily = RecurrenceRule.Daily(9, 0)
        assertEquals(9, daily.hour)
        assertEquals(0, daily.minute)
    }
}
