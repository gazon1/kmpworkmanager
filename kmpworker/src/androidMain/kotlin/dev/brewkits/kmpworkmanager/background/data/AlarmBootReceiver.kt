package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags

/**
 * Abstract BroadcastReceiver that reschedules exact alarms after device reboot.
 *
 * AlarmManager alarms do NOT survive reboots. Without this receiver, exact alarms
 * scheduled via [NativeTaskScheduler] are silently lost when the device restarts.
 * [NativeTaskScheduler] automatically persists alarm metadata to [AlarmStore] at
 * schedule time. This receiver reads that metadata on boot and restores all alarms
 * whose scheduled time has not yet passed.
 *
 * **Usage:**
 * 1. Extend this class in your app and implement [getAlarmReceiverClass]:
 * ```kotlin
 * class MyAlarmBootReceiver : AlarmBootReceiver() {
 *     override fun getAlarmReceiverClass() = MyAlarmReceiver::class.java
 * }
 * ```
 *
 * 2. Register in AndroidManifest.xml:
 * ```xml
 * <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
 *
 * <receiver
 *     android:name=".MyAlarmBootReceiver"
 *     android:enabled="true"
 *     android:exported="false">
 *     <intent-filter>
 *         <action android:name="android.intent.action.BOOT_COMPLETED" />
 *         <action android:name="android.intent.action.LOCKED_BOOT_COMPLETED" />
 *         <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
 *         <action android:name="android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" />
 *     </intent-filter>
 * </receiver>
 * ```
 *
 * The last action is the one the system sends when the user grants or revokes the
 * `SCHEDULE_EXACT_ALARM` permission (API 31+). Without it the alarms that could not be
 * armed while the permission was missing stay unarmed until the next start of the app.
 * The library itself registers an internal receiver for that action, so the restoration
 * after a permission grant works without any host-app code — this action only matters for
 * a host app that wants the restoration to happen while its own receiver is there anyway.
 *
 * **Note on `MY_PACKAGE_REPLACED`:** [onReceive] already handles this action (an app update
 * can reset AlarmManager state on some OEMs the same way a reboot does) — it was previously
 * missing from this manifest example, so a host app that copied only what was shown here
 * never actually registered for it and this receiver's "App updated" restore path silently
 * never ran.
 *
 * **Note on `LOCKED_BOOT_COMPLETED` — read this before relying on it:**
 * On API 24+, `BOOT_COMPLETED` is not delivered until the user unlocks the device, and
 * `LOCKED_BOOT_COMPLETED` fires earlier. Registering it is harmless (pre-API 24 devices
 * ignore it), but **as this library stands it does not buy you a pre-unlock restore**, and
 * the snippet above is deliberately not `directBootAware`. Two things would have to change
 * together, and neither is a manifest edit the host app can make alone:
 *
 *  1. The receiver would need `android:directBootAware="true"`. Without it the system does
 *     not start the component before first unlock, so `LOCKED_BOOT_COMPLETED` never arrives
 *     no matter what the intent-filter says.
 *  2. [AlarmStore] would have to move to device-protected storage. It reads and writes
 *     through `context.getSharedPreferences(...)` on the credential-encrypted context, which
 *     is simply not readable before first unlock — so a direct-boot-aware receiver would wake
 *     up and find no alarms to restore.
 *
 * What you actually get today: alarms are restored at `BOOT_COMPLETED`, i.e. after the first
 * unlock. For the overwhelming majority of apps that is the right trade — moving alarm
 * metadata to device-protected storage means it is no longer protected by the user's
 * credential, which is a real decision, not a checkbox. If you need pre-unlock restore, file
 * an issue describing the use case.
 *
 * **Note on SCHEDULE_EXACT_ALARM permission:**
 * This receiver skips the rescheduling if [AlarmManager.canScheduleExactAlarms] returns
 * false (permission revoked after reboot). The alarm metadata is NOT removed — it remains
 * in [AlarmStore], so the alarms are restored as soon as the permission is available again
 * (the permission-changed broadcast, or the next start of the app).
 *
 * **The restoration itself** is [ExactAlarms.reconcile] — the same operation the app runs
 * at its start. It is shared on purpose: a second implementation of "read the store and
 * arm the alarms" is a second implementation of "when is an alarm overdue" and of "which
 * PendingIntent belongs to which alarm", and the two would drift apart.
 */
abstract class AlarmBootReceiver : BroadcastReceiver() {

    /**
     * Return the same [AlarmReceiver] subclass that your [NativeTaskScheduler] uses.
     * This is needed to reconstruct the correct [PendingIntent] for each alarm.
     */
    abstract fun getAlarmReceiverClass(): Class<out AlarmReceiver>

    final override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action !in RESTORING_ACTIONS) {
            return
        }

        Logger.i(LogTags.ALARM, "$action: checking for alarms to restore")

        // Clean up any zombie overflow files from previous crashed sessions
        NativeTaskScheduler.cleanupZombieInputFiles(context)

        // The restoration is the same operation the app runs at its start and after the
        // user grants the exact-alarm permission: one reconciliation of the persisted
        // metadata with AlarmManager. It is idempotent, so a boot that follows a start
        // that followed a permission grant does not arm anything twice.
        ExactAlarms.reconcile(context, getAlarmReceiverClass())
    }

    private companion object {
        /**
         * The broadcasts that mean "the alarms of AlarmManager may be gone — restore them".
         *
         * - `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED`: the device rebooted, AlarmManager
         *   forgot every alarm.
         * - `MY_PACKAGE_REPLACED`: the app was updated, which some OEMs treat like a reboot.
         * - `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` (API 31+): the user
         *   granted or revoked the exact-alarm permission. When it was granted, the alarms
         *   that could not be armed before are armed now.
         */
        val RESTORING_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )
    }
}
