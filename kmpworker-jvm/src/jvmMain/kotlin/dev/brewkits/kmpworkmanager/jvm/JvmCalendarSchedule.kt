package dev.brewkits.kmpworkmanager.jvm

import java.time.DayOfWeek

/**
 * Wall-clock recurrence for the JVM backend.
 *
 * ## Why this exists next to [dev.brewkits.kmpworkmanager.background.domain.TaskTrigger.Periodic]
 *
 * A fixed interval and a calendar recurrence are different promises, and conflating them is
 * the classic background-scheduling bug:
 *
 * - `TaskTrigger.Periodic(intervalMs)` means "every *intervalMs* from now". Enqueued at 09:00
 *   it fires at 09:00, 09:15, 09:30 - forever, drifting with every long run and every
 *   suspend. It knows nothing about 03:00.
 * - A calendar recurrence means "every day at 03:00 *in the task's time zone*". The boundary
 *   is re-derived from the clock after every run, so a machine that slept for a day wakes up
 *   and lands on the next boundary instead of replaying the hours it slept through.
 *
 * The SPI trigger set has no calendar variant, so the JVM backend exposes one next to the
 * SPI: [JvmBackend.enqueueCalendar] takes the same normalized request as
 * [JvmBackend.enqueue] and adds the recurrence. Everything else about the request - worker
 * key, input, constraints, tags, deadline, policy - is identical.
 *
 * Both are wall-clock arithmetic on the injected [java.time.Clock] and
 * [java.time.ZoneId]; see [JvmScheduleMath].
 */
sealed interface JvmCalendarSchedule {

    /**
     * Every day at [atHour]:[atMinute] in the backend's time zone.
     *
     * The boundary is strictly after the current instant: a task that just fired at its own
     * boundary is handed the *next* day's boundary, never the one it just used.
     */
    data class Daily(val atHour: Int, val atMinute: Int) : JvmCalendarSchedule {
        init {
            require(atHour in 0..23) { "atHour must be in 0..23, got $atHour" }
            require(atMinute in 0..59) { "atMinute must be in 0..59, got $atMinute" }
        }
    }

    /**
     * Every [dayOfWeek] at [atHour]:[atMinute] in the backend's time zone.
     *
     * The same weekday, one week later, when today's slot has already passed.
     */
    data class Weekly(
        val dayOfWeek: DayOfWeek,
        val atHour: Int,
        val atMinute: Int
    ) : JvmCalendarSchedule {
        init {
            require(atHour in 0..23) { "atHour must be in 0..23, got $atHour" }
            require(atMinute in 0..59) { "atMinute must be in 0..59, got $atMinute" }
        }
    }
}
