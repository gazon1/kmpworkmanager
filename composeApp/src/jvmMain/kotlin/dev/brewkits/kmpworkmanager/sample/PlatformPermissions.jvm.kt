package dev.brewkits.kmpworkmanager.sample

import androidx.compose.runtime.Composable

/**
 * The desktop JVM has no runtime-permission model, so there is nothing to request and
 * nothing to check: the permission is granted by construction.
 */
@Composable
actual fun rememberExactAlarmPermissionState(): ExactAlarmPermissionState = ExactAlarmPermissionState(
    hasPermission = true,
    shouldShowRequest = false,
    requestPermission = {}
)

/**
 * The desktop JVM has no runtime-permission model, so there is nothing to request and
 * nothing to check: the permission is granted by construction.
 */
@Composable
actual fun rememberNotificationPermissionState(onPermissionResult: (Boolean) -> Unit): NotificationPermissionState {
    onPermissionResult(true)
    return NotificationPermissionState(
        hasPermission = true,
        shouldShowRequest = false,
        requestPermission = {}
    )
}

