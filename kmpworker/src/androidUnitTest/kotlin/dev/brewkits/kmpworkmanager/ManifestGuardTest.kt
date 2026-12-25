package dev.brewkits.kmpworkmanager

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManifestGuardTest {

    @Test
    fun testLibraryManifestDoesNotExportSensitivePermissions() {
        // Run from kmpworker directory
        val manifestFile = File("src/androidMain/AndroidManifest.xml")
        
        // Fallback for when test is run from project root
        val actualFile = if (manifestFile.exists()) {
            manifestFile
        } else {
            File("kmpworker/src/androidMain/AndroidManifest.xml")
        }

        assertTrue(actualFile.exists(), "Could not find AndroidManifest.xml at ${actualFile.absolutePath}")

        val manifestContent = actualFile.readText()

        val sensitivePermissions = listOf(
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "android.permission.FOREGROUND_SERVICE_CAMERA",
            "android.permission.FOREGROUND_SERVICE_LOCATION",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING",
            "android.permission.CAMERA",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION"
        )

        sensitivePermissions.forEach { permission ->
            assertFalse(
                manifestContent.contains(permission),
                "Library AndroidManifest.xml MUST NOT export sensitive permission: $permission. " +
                        "This must be opt-in for the consumer app to avoid Play Store rejection."
            )
        }
        
        // Also ensure we don't declare a hardcoded foreground service type that could trigger Play Store bots
        assertFalse(
            manifestContent.contains("android:foregroundServiceType="),
            "Library AndroidManifest.xml MUST NOT declare default foregroundServiceType. " +
                    "This must be declared by the consumer app."
        )
    }
}

/**
 * The manifest guard of the exact-alarm recovery path (issue #82).
 *
 * The recovery after a force stop, a reboot or a permission grant depends on a receiver that
 * the system can reach. The library declares it in its own manifest — which is merged into the
 * manifest of the consumer — so the declaration has to be complete: a missing receiver means
 * that the persisted alarms are silently never restored.
 *
 * The merge itself is verified by the root task `verifyExactAlarmRecoveryManifest`, which
 * inspects the merged manifest of the sample app.
 */
class ExactAlarmRecoveryManifestTest {

    private fun libraryManifest(): String {
        val manifestFile = File("src/androidMain/AndroidManifest.xml")
        val actualFile = if (manifestFile.exists()) {
            manifestFile
        } else {
            File("kmpworker/src/androidMain/AndroidManifest.xml")
        }
        assertTrue(actualFile.exists(), "Could not find AndroidManifest.xml at ${actualFile.absolutePath}")
        return actualFile.readText()
    }

    @Test
    fun testLibraryManifestDeclaresThePermissionRecoveryReceiver() {
        val manifest = libraryManifest()

        assertTrue(
            manifest.contains("dev.brewkits.kmpworkmanager.background.data.ExactAlarmPermissionReceiver") ||
                manifest.contains(".background.data.ExactAlarmPermissionReceiver"),
            "The library manifest MUST declare the ExactAlarmPermissionReceiver — without it the " +
                "persisted exact alarms are not restored after the user grants SCHEDULE_EXACT_ALARM."
        )

        assertTrue(
            manifest.contains("android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"),
            "The library manifest MUST listen to the permission-changed broadcast of AlarmManager."
        )
    }

    @Test
    fun testLibraryManifestKeepsTheRecoveryReceiverUnexported() {
        val manifest = libraryManifest()
        val receiverIndex = manifest.indexOf("ExactAlarmPermissionReceiver")
        assertTrue(receiverIndex >= 0, "The ExactAlarmPermissionReceiver is missing from the manifest")

        // The receiver element ends at the next '>' after its name; the attributes of the
        // element are the ones that decide whether another app can trigger the recovery.
        val elementEnd = manifest.indexOf('>', receiverIndex)
        assertTrue(elementEnd > receiverIndex, "The receiver element is malformed")
        val element = manifest.substring(receiverIndex, elementEnd)

        assertTrue(
            element.contains("android:exported=\"false\""),
            "The ExactAlarmPermissionReceiver MUST NOT be exported — the broadcast comes from " +
                "the system, and no other app may trigger the restoration."
        )
    }

    @Test
    fun testLibraryManifestKeepsTheExactAlarmPermission() {
        val manifest = libraryManifest()
        assertTrue(
            manifest.contains("android.permission.SCHEDULE_EXACT_ALARM"),
            "The library manifest MUST declare SCHEDULE_EXACT_ALARM — without it the exact alarms " +
                "cannot be armed at all."
        )
    }
}
