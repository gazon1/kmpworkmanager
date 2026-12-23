package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.datetime.DayOfWeek

/**
 * A wall-clock recurrence: "every day at 03:00", "every Monday at 09:00".
 *
 * ## Why this is not `Periodic`
 *
 * A fixed interval and a wall-clock time are two different intentions, and only one of them
 * can be expressed as an interval:
 *
 * - `Periodic(24h)` means "every 24 hours from the moment the task was armed". Armed at
 *   09:00, it runs at 09:00 - and it keeps drifting, because 24 hours of elapsed time is not
 *   the same thing as the same time of day across a daylight-saving change.
 * - `RecurrenceRule.Daily(3, 0)` means "at 03:00 local time, every day". The gap a DST
 *   change opens is absorbed by the wall clock, not by the interval.
 *
 * The arithmetic that turns a rule into the next boundary lives in [RecurrenceCalculator] and
 * is platform-neutral: a backend asks it *when* the next run is and keeps the timer
 * lifecycle for itself.
 *
 * ## Where the time zone comes from
 *
 * A rule names a wall-clock time, and a wall-clock time is meaningless without a zone. The
 * zone is therefore never guessed: it travels with the request that carries the rule (see
 * `BackendRecurrenceRequest`) and is passed to every calculation. A rule is never silently
 * reinterpreted in the machine's current zone.
 */
sealed interface RecurrenceRule {
    /** The local hour of day the task runs at, `0..23`. */
    val hour: Int

    /** The local minute of the hour the task runs at, `0..59`. */
    val minute: Int

    /**
     * Every day at [hour]:[minute] in the task's time zone.
     *
     * @throws IllegalArgumentException if [hour] or [minute] is not a valid wall-clock time.
     */
    data class Daily(override val hour: Int, override val minute: Int) : RecurrenceRule {
        init {
            validateRecurrenceTime(hour, minute)
        }
    }

    /**
     * Every [dayOfWeek] at [hour]:[minute] in the task's time zone.
     *
     * @throws IllegalArgumentException if [hour] or [minute] is not a valid wall-clock time.
     */
    data class Weekly(
        val dayOfWeek: DayOfWeek,
        override val hour: Int,
        override val minute: Int
    ) : RecurrenceRule {
        init {
            validateRecurrenceTime(hour, minute)
        }
    }
}

/**
 * Validates the wall-clock time of a recurrence rule at the public boundary.
 *
 * The check lives at construction time on purpose: a rule with an impossible hour would
 * otherwise be accepted by the API and turn into a task that never runs - or, worse, into a
 * task that runs at a boundary nobody asked for.
 *
 * @throws IllegalArgumentException if [hour] is outside `0..23` or [minute] outside `0..59`.
 */
internal fun validateRecurrenceTime(hour: Int, minute: Int) {
    require(hour in 0..23) { "hour must be in 0..23, got $hour" }
    require(minute in 0..59) { "minute must be in 0..59, got $minute" }
}
