package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger

/**
 * Restores the persisted exact alarms when the user grants the exact-alarm permission.
 *
 * Android 12+ asks the user for the `SCHEDULE_EXACT_ALARM` permission, and the app can
 * only schedule exact alarms once it is granted. Every exact alarm that was scheduled
 * while the permission was missing — or that was lost to a reboot or a force stop — is
 * persisted in [AlarmStore], but nothing armed it: the alarms were simply gone, and the
 * tasks of the app never ran.
 *
 * The system sends `AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`
 * when the permission is granted or revoked (API 31+). This receiver listens for it and
 * runs the same reconciliation as the app start and the boot receiver — one operation,
 * three triggers.
 *
 * It is registered by the library's own manifest, so a host app needs no code for it. The
 * receiver is not exported: the broadcast comes from the system, and no other app may
 * trigger the restoration.
 *
 * On a revocation the reconciliation does nothing: the permission is missing, the alarms
 * stay in the store, and they are restored when the permission is granted again.
 */
internal class ExactAlarmPermissionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED) {
            return
        }

        Logger.i(LogTags.ALARM, "The exact-alarm permission changed — reconciling the persisted alarms")

        // The receiver class of an alarm is stored with it, so the restoration reaches the
        // same receiver the alarm was scheduled for. The default receiver is only the
        // fallback for the records written before the receiver class was stored.
        ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
    }
}
