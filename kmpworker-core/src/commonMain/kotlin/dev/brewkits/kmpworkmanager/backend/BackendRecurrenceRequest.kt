package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceRule
import kotlinx.datetime.TimeZone

/**
 * A task that repeats at a wall-clock time - "every day at 03:00", "every Monday at 09:00".
 *
 * ## Why this is a separate request
 *
 * The SPI v1 trigger set (`OneTime`, `Exact`, `Windowed`, `Periodic`, `ContentUri`) has no
 * calendar trigger, and this request does not change it: the trigger contract stays as it is,
 * and a backend that supports calendar recurrence takes this request instead of a
 * [BackendTaskRequest]. The decision is recorded in
 * `docs/decisions/2026-12-23-core-calendar-recurrence.md`.
 *
 * ## The time zone is part of the request
 *
 * A wall-clock time without a zone is not a time. The zone is therefore explicit here rather
 * than taken from the machine: the same request produces the same boundary on every machine,
 * and a consumer that wants the schedule to follow a different zone re-arms the task with the
 * new zone instead of relying on whatever the host happens to use.
 *
 * @property id The identity of the task. One task id owns one recurring loop.
 * @property rule The wall-clock recurrence.
 * @property zone The time zone the rule is read in.
 * @property workerKey The worker to run.
 * @property inputJson Optional JSON input handed to the worker.
 * @property constraints System constraints for the run.
 * @property tags Tags for group cancellation.
 * @property deadlineEpochMillis Optional Unix epoch millisecond deadline.
 * @property policy What happens when a task with the same id is already registered.
 */
data class BackendRecurrenceRequest(
    val id: String,
    val rule: RecurrenceRule,
    val zone: TimeZone,
    val workerKey: String,
    val inputJson: String? = null,
    val constraints: Constraints = Constraints(),
    val tags: Set<String> = emptySet(),
    val deadlineEpochMillis: Long? = null,
    val policy: ExistingPolicy = ExistingPolicy.REPLACE
)
