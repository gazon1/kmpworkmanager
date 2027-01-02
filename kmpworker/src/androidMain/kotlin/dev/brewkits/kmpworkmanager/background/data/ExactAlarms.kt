package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import java.util.UUID

/**
 * The outcome of cancelling the registration of an exact alarm.
 *
 * The distinction matters: a cancellation that **failed** is not a cancellation. The
 * registration may still be armed, and the caller decides on the record of the alarm — a
 * record that is removed while its alarm is still armed would leave the alarm without the
 * data the library needs to run the task.
 */
internal enum class AlarmCancellation {

    /** No registration was found — the normal outcome of a repeated cancellation. */
    NOT_REGISTERED,

    /** A registration was found and cancelled. */
    CANCELLED,

    /** The cancellation failed with an exception — a registration may still be armed. */
    FAILED,
}

/**
 * The one place where the persisted exact alarms and the alarms of AlarmManager are brought
 * in line (issue #82).
 *
 * **Why this exists.** AlarmManager forgets its alarms: at a reboot, and at a force stop of
 * the app. The library persists the metadata of every exact alarm ([AlarmStore]) so that the
 * alarms can be restored — but the restoration used to live in the boot receiver only, and
 * only for the boot. An app that was force-stopped and started again kept its metadata and
 * had no alarm: the task was silently lost until the next reboot. The same held after the
 * user granted the `SCHEDULE_EXACT_ALARM` permission — the alarms were still missing, and
 * nothing triggered their restoration.
 *
 * [reconcile] is the single operation that repairs this. It is called from the app
 * initialization, from the boot receiver and from the permission-changed receiver, and it is
 * idempotent: calling it twice restores the same alarms, not twice as many.
 *
 * **The policy of the reconciliation.**
 *
 * - A record whose time is still to come is re-armed — with the same id, the same worker,
 *   the same input and the same trigger time.
 * - A record whose time has passed is **dropped**, not fired. An exact alarm that was due
 *   while the app was not running cannot be delivered at its time any more, and firing it
 *   right now would turn every missed alarm into an immediate burst of work — the opposite
 *   of what the caller asked for. The registration is cancelled **before** the record is
 *   removed: a registration that stayed armed would deliver a broadcast for an alarm whose
 *   record is gone, and the receiver would find no metadata for the task. The record is
 *   removed with a warning so that the loss is visible in the log. This is the same policy
 *   [AlarmStore.getFutureAlarms] has always applied to the records it pruned.
 * - A malformed record is removed with a diagnostic; it can neither be restored nor
 *   interpreted. Every other record is restored regardless.
 * - A record is **never** removed because the exact-alarm permission is missing at that
 *   moment: the permission can be granted again, and the alarm with it.
 *
 * **The races.** A cancellation or a replacement that happens while the reconciliation is
 * running must not be undone by it. The whole critical cycle of the reconciliation runs
 * under [lock] — the same lock the scheduler takes when it schedules or cancels an alarm:
 * the snapshot, the re-read of the record, the cleanup of an overdue record and the arming.
 * A record that was cancelled or replaced while the reconciliation was running is either
 * gone or changed, and the reconciliation acts on what it reads under the lock — never on
 * a snapshot that was taken before the concurrent change. The lock is **process-local**: it
 * protects against the races inside one process, it does not make the reconciliation safe
 * across processes.
 */
internal object ExactAlarms {

    /**
     * Held while the store and AlarmManager are brought in line.
     *
     * Without it, a reconciliation could re-arm an alarm that was cancelled (or replaced by
     * a different trigger time) after the reconciliation had read the list of the records,
     * and it could delete the record of a replacement that was scheduled while the
     * reconciliation was busy with the record it had listed before.
     *
     * The scheduler takes the same lock when it arms and when it cancels an alarm, and the
     * whole critical cycle of the reconciliation runs under it — not only the arming.
     */
    val lock = Any()

    /** Whether the app may schedule exact alarms right now. */
    fun canSchedule(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager(context).canScheduleExactAlarms()
        } else {
            true
        }

    private fun alarmManager(context: Context): AlarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /**
     * Brings the persisted exact alarms and the alarms of AlarmManager in line.
     *
     * Safe to call at any time and from any thread: it does nothing when the permission is
     * missing, restores the alarms that are still to come, and drops the ones that are
     * overdue.
     *
     * @param fallbackReceiverClass the receiver of the alarms whose record does not name one
     *   (the records written before the receiver class was stored).
     * @return the number of alarms that were armed.
     */
    fun reconcile(context: Context, fallbackReceiverClass: Class<out AlarmReceiver>? = null): Int {
        if (!canSchedule(context)) {
            // The permission is missing: the records stay. They are restored once the user
            // grants the permission (the permission-changed broadcast) or on the next start
            // of the app. Deleting them here would lose the tasks of every app that asks
            // for the permission at runtime.
            Logger.w(
                LogTags.ALARM,
                "SCHEDULE_EXACT_ALARM is not granted — the persisted alarms are kept and " +
                    "restored once the permission is available."
            )
            return 0
        }

        // The whole critical cycle runs under [lock]: the snapshot, the re-read of every
        // record, the cleanup of an overdue record and the arming. The scheduler saves and
        // cancels under the same lock, so a record cannot be replaced or removed between
        // the snapshot and the action on it — and the destructive cleanup of [AlarmStore.all]
        // cannot delete a value that a concurrent scheduling has just written.
        return synchronized(lock) {
            val candidates = AlarmStore.all(context)
            if (candidates.isEmpty()) {
                Logger.d(LogTags.ALARM, "No persisted alarms to reconcile")
                return@synchronized 0
            }

            var restored = 0
            for (candidate in candidates) {
                if (reconcileOne(context, candidate, fallbackReceiverClass)) {
                    restored++
                }
            }
            restored
        }
    }

    /**
     * Reconciles one persisted record.
     *
     * The caller holds [lock]: the record is read again, the overdue cleanup and the
     * arming all happen under the same lock, so a cancellation or a replacement that runs
     * at the same time happens completely before (and the record is gone or changed) or
     * completely after (and it removes or replaces the alarm that was just armed).
     *
     * @return whether the alarm was armed.
     */
    private fun reconcileOne(
        context: Context,
        candidate: AlarmStore.AlarmMetadata,
        fallbackReceiverClass: Class<out AlarmReceiver>?
    ): Boolean {
        // Re-read the record: one that was cancelled (removed) or replaced (a
        // different trigger time, worker or input) in the meantime must not be
        // restored from the older snapshot.
        val current = AlarmStore.find(context, candidate.id)
        if (current == null) {
            Logger.d(LogTags.ALARM, "Alarm '${candidate.id}' was cancelled meanwhile — not restored")
            return false
        }
        if (current != candidate) {
            Logger.d(LogTags.ALARM, "Alarm '${candidate.id}' was replaced meanwhile — not restored")
            return false
        }

        // The receiver the alarm is (or would be) registered with. The overdue cleanup
        // below needs it too: it cancels the registration of the very alarm it drops.
        val receiverClass = resolveReceiverClass(current, fallbackReceiverClass)

        if (current.atEpochMillis <= System.currentTimeMillis()) {
            // Documented policy: an overdue alarm is dropped, not fired as a catch-up.
            //
            // The registration is cancelled FIRST. A registration that stayed armed would
            // deliver a broadcast for an alarm whose record is gone: the receiver would
            // find no metadata for the task, and the task would be lost. The record is
            // removed only after the cancellation was confirmed - a cancellation that
            // failed keeps the record and its overflow file, because the alarm may still
            // be armed and an armed alarm without its input is a broken alarm.
            val cancellation = cancelRegisteredPendingIntents(
                context,
                current.id,
                storedReceiverClassName = current.receiverClassName,
                receiverClass = receiverClass
            )
            if (cancellation == AlarmCancellation.FAILED) {
                Logger.e(
                    LogTags.ALARM,
                    "Alarm '${current.id}' was due at ${current.atEpochMillis}ms and is overdue — " +
                        "its registration could not be cancelled, so the record is kept: the alarm " +
                        "may still be armed."
                )
                return false
            }
            AlarmStore.remove(context, current.id)
            // The overflow file of the alarm is released together with its record: the
            // registration is gone, so nothing can read the file any more.
            OverflowFileRegistry.consumeAndDelete(context, current.id)
            Logger.w(
                LogTags.ALARM,
                "Alarm '${current.id}' was due at ${current.atEpochMillis}ms and is overdue — " +
                    "dropped instead of fired late."
            )
            return false
        }

        if (receiverClass == null) {
            Logger.w(
                LogTags.ALARM,
                "Alarm '${current.id}' names no receiver class and no fallback is available — not restored"
            )
            return false
        }

        if (!armIfStillWanted(context, current, receiverClass)) {
            return false
        }

        // The record has to name the receiver the alarm is really registered with: a
        // cancellation looks the PendingIntent up by the component of the record. A record
        // that named a receiver which cannot be loaded any more (the host app renamed it)
        // was restored with the fallback — the record is updated to say so, otherwise the
        // cancellation would look for a component that was never registered.
        if (current.receiverClassName != receiverClass.name) {
            AlarmStore.save(context, current.copy(receiverClassName = receiverClass.name))
        }

        Logger.i(
            LogTags.ALARM,
            "Restored alarm '${current.id}' → ${current.atEpochMillis}ms " +
                "(worker: ${current.workerClassName})"
        )
        return true
    }

    /**
     * Arms one persisted alarm — but only if it is still the record that was listed.
     *
     * The lock is already held by [reconcile]: the re-read and the arming are one atomic
     * step with respect to the scheduler.
     */
    private fun armIfStillWanted(
        context: Context,
        metadata: AlarmStore.AlarmMetadata,
        receiverClass: Class<out AlarmReceiver>
    ): Boolean {
        val current = AlarmStore.find(context, metadata.id)
        if (current == null || current != metadata) return false
        if (metadata.atEpochMillis <= System.currentTimeMillis()) return false
        return arm(context, metadata, receiverClass)
    }

    /**
     * Arms one alarm in AlarmManager.
     *
     * The [PendingIntent] is built from the same id, the same receiver and the same extras
     * as the original scheduling, so the alarm keeps its identity: a repeated arming
     * replaces the registration instead of adding a second one.
     *
     * @return whether AlarmManager accepted the alarm.
     */
    @Suppress("TooGenericExceptionCaught") // The exact type varies by API level and OEM.
    fun arm(
        context: Context,
        metadata: AlarmStore.AlarmMetadata,
        receiverClass: Class<out AlarmReceiver>
    ): Boolean {
        val intent = buildIntent(
            context,
            metadata.id,
            metadata.workerClassName,
            metadata.inputJson,
            receiverClass
        ) ?: return false

        return try {
            // The whole arming is one guarded operation: the creation of the PendingIntent
            // is part of it. A failure of the creation used to escape the try block and
            // travel out of the scheduler, which left the caller without a result and the
            // store with a record of an alarm that was never registered.
            //
            // There is no suspending code in this path, so a CancellationException cannot
            // occur here — the catch is limited to Exception on purpose.
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                PendingIntentCodes.forTaskId(metadata.id),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val alarmManager = alarmManager(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    metadata.atEpochMillis,
                    pendingIntent
                )
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, metadata.atEpochMillis, pendingIntent)
            }
            true
        } catch (e: Exception) {
            // The exact type varies by API level and OEM (a revoked SCHEDULE_EXACT_ALARM,
            // vendor alarm quotas, ...) — the other alarms go on.
            Logger.e(LogTags.ALARM, "Failed to arm alarm '${metadata.id}'", e)
            false
        }
    }

    /**
     * Cancels an alarm: the registration in AlarmManager and the record in the store.
     *
     * Both are removed under [lock], so a reconciliation that is running at the same time
     * cannot re-create the alarm from an older snapshot.
     *
     * **The receiver of the registration.** The component of a PendingIntent is part of
     * its identity: a PendingIntent that was registered for `OldAlarmReceiver` is not the
     * PendingIntent of `NewAlarmReceiver`, even when the request code and the task id are
     * the same. A cancellation that only looked at the receiver of the current version of
     * the app would therefore leave the registration of an alarm whose receiver changed
     * (an app update that renamed the receiver) alive — and that alarm could fire after it
     * was cancelled. The record is read first: it names the receiver the alarm was
     * registered with.
     *
     * The registration is cancelled **before** the record is removed: a record must never
     * claim an alarm that is still armed, and a cancellation that failed to find the
     * registration must not pretend that the alarm is gone.
     *
     * A cancellation that **failed** is not a cancellation: the record stays, because the
     * registration may still be armed, and an armed alarm without its record would fire
     * without the data the library needs to run the task. The record is recoverable — the
     * reconciliation restores it at the next start of the app.
     *
     * @return the outcome of the cancellation.
     */
    fun cancel(
        context: Context,
        id: String,
        receiverClass: Class<out AlarmReceiver>?
    ): AlarmCancellation =
        synchronized(lock) {
            val metadata = AlarmStore.find(context, id)
            val outcome = cancelRegisteredPendingIntents(
                context,
                id,
                storedReceiverClassName = metadata?.receiverClassName,
                receiverClass = receiverClass
            )
            if (outcome == AlarmCancellation.FAILED) {
                Logger.e(
                    LogTags.ALARM,
                    "The registration of alarm '$id' could not be cancelled — the record is kept, " +
                        "the alarm may still be armed."
                )
            } else {
                AlarmStore.remove(context, id)
            }
            outcome
        }

    /**
     * Cancels the [PendingIntent] of an alarm in AlarmManager — every component the alarm
     * may have been registered with — without touching the store.
     *
     * The candidates are:
     *
     * - the receiver stored with the record: the receiver the alarm was registered with;
     * - the receiver of the caller: the receiver of the current version of the app;
     * - the default receiver of the library: the fallback a record whose receiver class
     *   cannot be loaded any more was restored with.
     *
     * A candidate that was never registered is a no-op — the lookup uses `FLAG_NO_CREATE`,
     * so it creates nothing.
     *
     * The receiver is looked up by **name**: a record may name a receiver that cannot be
     * loaded any more, and the registration of that receiver still has to be found. The
     * component of the lookup intent is the one the registration was created with — the
     * package of the app and the name of the receiver class.
     *
     * A failure is **not** swallowed into a success: the caller has to know that a
     * registration may still be armed, because it decides on the record of the alarm.
     *
     * @return the outcome of the cancellation.
     */
    @Suppress("TooGenericExceptionCaught") // The exact type varies by API level and OEM.
    fun cancelRegisteredPendingIntents(
        context: Context,
        id: String,
        storedReceiverClassName: String? = null,
        receiverClass: Class<out AlarmReceiver>? = null
    ): AlarmCancellation {
        val candidates = LinkedHashSet<String>()
        storedReceiverClassName?.let { candidates.add(it) }
        receiverClass?.let { candidates.add(it.name) }
        candidates.add(DefaultAlarmReceiver::class.java.name)
        var cancelled = false
        var failed = false
        for (candidate in candidates) {
            try {
                // The component of the registration is the package of the context (the app)
                // and the name of the receiver class — the very component the PendingIntent
                // was created with (`Intent(context, receiverClass)`). The class itself does
                // not have to exist any more: a record may name a receiver the app does not
                // have any more, and its registration still has to be found.
                val intent = Intent()
                    .setClassName(context.packageName, candidate)
                    .putExtra(AlarmReceiver.EXTRA_TASK_ID, id)
                val existing = PendingIntent.getBroadcast(
                    context,
                    PendingIntentCodes.forTaskId(id),
                    intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                if (existing != null) {
                    alarmManager(context).cancel(existing)
                    existing.cancel()
                    cancelled = true
                    Logger.d(LogTags.ALARM, "Cancelled AlarmManager PendingIntent for '$id'")
                }
            } catch (e: Exception) {
                // The registration may still be armed — the caller has to know that.
                failed = true
                Logger.w(
                    LogTags.ALARM,
                    "Failed to cancel AlarmManager PendingIntent for '$id' — it may still be armed",
                    e
                )
            }
        }
        return when {
            failed -> AlarmCancellation.FAILED
            cancelled -> AlarmCancellation.CANCELLED
            else -> AlarmCancellation.NOT_REGISTERED
        }
    }

    /**
     * The intent of an alarm: the id, the worker, the input and the receiver.
     *
     * A large input does not fit into the extras of a broadcast (the Binder transaction
     * limit is around 1 MB and a crash of the system server takes the whole device with it),
     * so it is spilled to a file in the cache directory — the same way the scheduling path
     * does it.
     */
    @Suppress("TooGenericExceptionCaught") // The cache directory can fail in many ways.
    fun buildIntent(
        context: Context,
        id: String,
        workerClassName: String,
        inputJson: String?,
        receiverClass: Class<out AlarmReceiver>
    ): Intent? {
        val intent = Intent(context, receiverClass).apply {
            putExtra(AlarmReceiver.EXTRA_TASK_ID, id)
            putExtra(AlarmReceiver.EXTRA_WORKER_CLASS, workerClassName)
        }
        if (inputJson == null) return intent

        val bytes = inputJson.encodeToByteArray()
        if (bytes.size <= NativeTaskScheduler.OVERFLOW_THRESHOLD_BYTES) {
            intent.putExtra(AlarmReceiver.EXTRA_INPUT_JSON, inputJson)
            return intent
        }

        val file = java.io.File(context.cacheDir, "kmp_input_${UUID.randomUUID()}.json")
        return try {
            file.bufferedWriter().use { it.write(inputJson) }
            // Register so that a cancel of the task can delete the file.
            OverflowFileRegistry.register(context, id, file.absolutePath)
            intent.putExtra(AlarmReceiver.EXTRA_INPUT_JSON_FILE, file.absolutePath)
            intent
        } catch (e: Exception) {
            Logger.e(LogTags.ALARM, "Failed to spill the input of alarm '$id' to a file", e)
            null
        }
    }

    /**
     * The receiver of an alarm: the one that was stored with it, or the fallback.
     *
     * A record that names a receiver class that cannot be loaded any more (the host app
     * renamed it) falls back to the receiver of the caller — the alarm still reaches a
     * receiver that runs the worker.
     */
    @Suppress("TooGenericExceptionCaught") // A missing class throws several different types.
    private fun resolveReceiverClass(
        metadata: AlarmStore.AlarmMetadata,
        fallback: Class<out AlarmReceiver>?
    ): Class<out AlarmReceiver>? {
        val name = metadata.receiverClassName ?: return fallback
        return try {
            Class.forName(name).asSubclass(AlarmReceiver::class.java)
        } catch (e: Exception) {
            Logger.w(
                LogTags.ALARM,
                "Alarm '${metadata.id}' names the receiver '$name', which cannot be loaded — " +
                    "using the fallback receiver.",
                e
            )
            fallback
        }
    }
}
