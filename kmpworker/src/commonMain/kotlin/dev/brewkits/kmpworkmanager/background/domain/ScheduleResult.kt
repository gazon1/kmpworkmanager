package dev.brewkits.kmpworkmanager.background.domain

/**
 * Result of a task scheduling operation.
 */
enum class ScheduleResult {
    ACCEPTED,
    REJECTED_OS_POLICY,
    DEADLINE_ALREADY_PASSED,
    THROTTLED
}
