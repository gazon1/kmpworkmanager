package dev.brewkits.kmpworkmanager.background.domain

/**
 * iOS-specific behavior for TaskTrigger.Exact alarms.
 */
enum class ExactAlarmIOSBehavior {
    SHOW_NOTIFICATION,
    ATTEMPT_BACKGROUND_RUN,
    THROW_ERROR
}
