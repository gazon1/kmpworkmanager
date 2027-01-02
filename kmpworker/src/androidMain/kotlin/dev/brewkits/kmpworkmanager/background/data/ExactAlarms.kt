package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger

/**
 * The outcome of cancelling the registration of an exact alarm.
 *
 * The distinction matters: a cancellation that **failed** is not a cancellation. The
 * registration may still be armed, and the caller decides on the record of the alarm — a
 * record that is removed while its alarm is still armed would leave the alarm without the
 * data the library needs to run the task.
 */
internal enum class AlarmCancellation {

    /**
     * The registration is gone: it was cancelled, or there was none to cancel.
     *
     * The two cases are the same for every caller — a repeated cancellation of an alarm
     * that is not registered any more is the normal, idempotent outcome, not a failure.
     */
    CANCELLED,

    /** The cancellation failed with an exception — a registration may still be armed. */
    FAILED,
}

/**
 * The one place where the persisted exact alarms and the alarms of AlarmManager are brought
 * in line (issue #82).
 *
 * **What this owns.** An exact alarm is one logical entity that lives in three places at
 * once: its metadata in [AlarmStore], its registration in AlarmManager and — when its
 * input does not fit into the extras of a broadcast — its input file in the cache
 * directory. This object is the only place that creates that entity, that cancels it and
 * that restores it, so that the three parts can never drift apart.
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
 *   removed with a warning so that the loss is visible in the log.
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

    /**
     * Hard ceiling on the `inputJson` an exact alarm persists in [AlarmStore].
     *
     * Unlike the Intent-extra path (which spills anything over
     * [NativeTaskScheduler.OVERFLOW_THRESHOLD_BYTES] to a `cacheDir` file — see [arm]),
     * [AlarmStore] always writes the FULL `inputJson` string into `SharedPreferences` so
     * the value survives a reboot even if `cacheDir` is cleared. That design has no upper
     * bound of its own — an unusually large `inputJson` would be written as-is, growing the
     * single `SharedPreferences` XML file every exact-alarm task shares (bloating
     * parse/write time for ALL of them, not just the large one). 200 KB is generous for the
     * input-JSON use case this trigger type targets (a small payload describing what to do)
     * while still catching a clearly-pathological value before it reaches persistent storage.
     */
    private const val MAX_PERSISTED_INPUT_JSON_BYTES = 200_000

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
     * Schedules an exact alarm — the whole lifecycle of the alarm, under [lock].
     *
     * The decision and the action are one atomic step: the `KEEP` policy asks "is there
     * already an alarm for this id?", and the answer is only meaningful together with the
     * action that follows it. Decided outside the lock, the answer would be a snapshot that
     * another scheduling can invalidate in the window between the question and the action:
     * a concurrent `REPLACE` saves its metadata and registers its PendingIntent, and the
     * `KEEP` request — which saw nothing — would then cancel that PendingIntent and
     * overwrite that metadata. A `KEEP` would have turned into a `REPLACE`, and the request
     * that arrived second would have won. Two concurrent `KEEP` requests race the same way:
     * both can see nothing and both write.
     *
     * Inside the lock the question and the action are atomic: a scheduling either happens
     * completely before the critical section (and the `KEEP` request sees its record and
     * keeps it) or completely after it (and the `REPLACE` request replaces the alarm the
     * `KEEP` request has just registered — which is what a `REPLACE` is for). The lock is
     * **process-local**: it protects against the races inside one process, it says nothing
     * about a second process.
     *
     * The order of the checks is the order they have always had: the `KEEP` guard comes
     * first, so a `KEEP` request for an id that is already armed is accepted without a
     * permission, without a payload check and without a receiver — it changes nothing at all.
     */
    fun schedule(
        context: Context,
        id: String,
        atEpochMillis: Long,
        workerClassName: String,
        inputJson: String?,
        receiverClass: Class<out AlarmReceiver>?,
        policy: ExistingPolicy
    ): ScheduleResult = synchronized(lock) {
        // The record of the alarm, read once: it answers the KEEP question, and it names
        // the receiver the previous registration was made with.
        val previous = AlarmStore.find(context, id)

        if (policy == ExistingPolicy.KEEP && previous != null && previous.atEpochMillis > System.currentTimeMillis()) {
            Logger.i(
                LogTags.ALARM,
                "Exact alarm '$id' already exists and the policy is KEEP — keeping the existing alarm " +
                    "(its worker, its input and its trigger time stay untouched)."
            )
            return@synchronized ScheduleResult.ACCEPTED
        }

        val canSchedule = canSchedule(context)
        Logger.i(LogTags.ALARM, "Package: ${context.packageName}, canSchedule: $canSchedule")
        if (!canSchedule) {
            Logger.e(
                LogTags.ALARM,
                "SCHEDULE_EXACT_ALARM permission not granted — rejecting exact alarm for '$id'"
            )
            return@synchronized ScheduleResult.REJECTED_OS_POLICY
        }

        val inputBytes = inputJson?.encodeToByteArray()?.size ?: 0
        if (inputBytes > MAX_PERSISTED_INPUT_JSON_BYTES) {
            Logger.e(
                LogTags.ALARM,
                "Rejecting exact alarm '$id': inputJson ($inputBytes bytes) exceeds the " +
                    "$MAX_PERSISTED_INPUT_JSON_BYTES byte limit for AlarmStore persistence. " +
                    "Exact alarms persist their full input to SharedPreferences for reboot-survival; " +
                    "use a smaller payload or a different trigger type for large inputs."
            )
            return@synchronized ScheduleResult.REJECTED_OS_POLICY
        }

        if (receiverClass == null) {
            Logger.e(LogTags.ALARM, "No alarm receiver class — rejecting exact alarm for '$id'")
            return@synchronized ScheduleResult.REJECTED_OS_POLICY
        }

        // The previous registration is cancelled before the new one is created: two
        // registrations of one task would fire twice, the older one with a trigger time
        // that was replaced long ago.
        //
        // The previous registration has to be cancelled with the receiver it was registered
        // with: the component of a PendingIntent is part of its identity, so a receiver that
        // changed (an app update that renamed the receiver) leaves the old registration
        // alive. The record read above names that receiver.
        val cancellation = cancelAndRelease(context, id, previous?.receiverClassName, receiverClass)
        if (cancellation == AlarmCancellation.FAILED) {
            // The previous registration may still be armed. A new registration on top of
            // it would leave two alarms for one logical task, and the old one would fire
            // with the trigger time that was replaced long ago. The record of the previous
            // alarm stays as it is: the alarm that is still registered keeps the data it
            // needs, and the reconciliation restores it at the next start.
            Logger.e(
                LogTags.ALARM,
                "The replacement of alarm '$id' is refused — the previous alarm is kept."
            )
            return@synchronized ScheduleResult.REJECTED_OS_POLICY
        }

        val metadata = AlarmStore.AlarmMetadata(
            id = id,
            atEpochMillis = atEpochMillis,
            workerClassName = workerClassName,
            inputJson = inputJson,
            // The receiver of the alarm is stored with it: the reconciliation has to rebuild
            // the very same PendingIntent, and a host app may have its own receiver.
            receiverClassName = receiverClass.name
        )

        // Save BEFORE arming, on purpose: the alarm can fire the instant it is set, and the
        // receiver needs the metadata to already be there. The cost of that ordering is that
        // a failure to arm leaves the record behind — so it is rolled back below.
        //
        // Arming can still fail after canScheduleExactAlarms() returned true, and it used to
        // throw straight out of the public enqueue() — a caller that reasonably expects a
        // ScheduleResult got a crash, and AlarmStore was left claiming an alarm AlarmManager
        // never accepted. See the rollback below.
        AlarmStore.save(context, metadata)

        if (arm(context, metadata, receiverClass)) {
            return@synchronized ScheduleResult.ACCEPTED
        }

        // AlarmManager refused the alarm (or the PendingIntent could not be created): the
        // store must not claim an alarm that AlarmManager does not hold — the KEEP guard
        // above would otherwise honour the phantom forever and silently swallow every
        // later attempt to schedule the same id.
        Logger.e(LogTags.ALARM, "AlarmManager refused exact alarm '$id' — rolling back stored metadata")
        val rollback = cancelAndRelease(context, id, metadata.receiverClassName, receiverClass)
        if (rollback == AlarmCancellation.FAILED) {
            // The registration of the refused alarm could not be cancelled: it may still be
            // armed, so the record has to survive. An armed alarm without its record would
            // fire without the data of the task — the record, on the other hand, is
            // recoverable: the reconciliation restores the alarm at the next start of the app.
            Logger.e(
                LogTags.ALARM,
                "The record of the refused alarm '$id' is kept — the reconciliation restores it."
            )
        }
        ScheduleResult.REJECTED_OS_POLICY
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
     * @return the outcome of the cancellation.
     */
    fun cancel(
        context: Context,
        id: String,
        receiverClass: Class<out AlarmReceiver>?
    ): AlarmCancellation = synchronized(lock) {
        val stored = AlarmStore.find(context, id)
        cancelAndRelease(context, id, stored?.receiverClassName, receiverClass)
    }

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
            // find no metadata for the task, and the task would be lost. The record and
            // the overflow file of the input are released only after the cancellation was
            // confirmed - a cancellation that failed keeps both, because the alarm may
            // still be armed and an armed alarm without its input is a broken alarm.
            val cancellation = cancelAndRelease(
                context,
                current.id,
                current.receiverClassName,
                receiverClass
            )
            if (cancellation == AlarmCancellation.FAILED) {
                return false
            }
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

        // The record is read once more, right before the arming: the receiver of a task
        // that has run removes its record without taking the lock, so a record can
        // disappear between the snapshot and the arming. An alarm that is armed for a
        // record that is gone would fire without the data of its task.
        val fresh = AlarmStore.find(context, current.id)
        if (fresh == null || fresh != current) {
            Logger.d(LogTags.ALARM, "Alarm '${current.id}' changed meanwhile — not restored")
            return false
        }

        if (!arm(context, fresh, receiverClass)) {
            return false
        }

        // The record has to name the receiver the alarm is really registered with: a
        // cancellation looks the PendingIntent up by the component of the record. A record
        // that named a receiver which cannot be loaded any more (the host app renamed it)
        // was restored with the fallback — the record is updated to say so, otherwise the
        // cancellation would look for a component that was never registered.
        if (fresh.receiverClassName != receiverClass.name) {
            AlarmStore.save(context, fresh.copy(receiverClassName = receiverClass.name))
        }

        Logger.i(
            LogTags.ALARM,
            "Restored alarm '${fresh.id}' → ${fresh.atEpochMillis}ms " +
                "(worker: ${fresh.workerClassName})"
        )
        return true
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
        val intent = alarmIntent(context, metadata.id, receiverClass.name)
            .putExtra(AlarmReceiver.EXTRA_WORKER_CLASS, metadata.workerClassName)

        val inputJson = metadata.inputJson
        if (inputJson != null) {
            if (inputJson.encodeToByteArray().size <= NativeTaskScheduler.OVERFLOW_THRESHOLD_BYTES) {
                intent.putExtra(AlarmReceiver.EXTRA_INPUT_JSON, inputJson)
            } else {
                // A large input does not fit into the extras of a broadcast (the Binder
                // transaction limit is around 1 MB and a crash of the system server takes
                // the whole device with it), so it is spilled to a file in the cache
                // directory — the same way the WorkManager path does it.
                val path = OverflowFileRegistry.spill(context, metadata.id, inputJson)
                if (path == null) {
                    Logger.e(LogTags.ALARM, "Failed to spill the input of alarm '${metadata.id}' to a file")
                    return false
                }
                intent.putExtra(AlarmReceiver.EXTRA_INPUT_JSON_FILE, path)
            }
        }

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
     * Cancels the registration of an alarm and releases what belongs to it.
     *
     * The registration is cancelled first; the record and the overflow file of the input
     * are released only when the registration is confirmed gone. A cancellation that failed
     * may leave the alarm armed — an armed alarm whose record or whose input is gone would
     * fire without the data the library needs to run the task.
     *
     * This is the one place that releases the resources of an alarm: the cancellation of a
     * task, the replacement of an alarm and the cleanup of an overdue record all go through
     * it, so the rule "an armed alarm keeps its data" cannot be broken in one of them only.
     *
     * @return [AlarmCancellation.FAILED] when the registration may still be armed.
     */
    private fun cancelAndRelease(
        context: Context,
        id: String,
        storedReceiverClassName: String?,
        receiverClass: Class<out AlarmReceiver>?
    ): AlarmCancellation {
        val outcome = cancelRegistration(context, id, storedReceiverClassName, receiverClass)
        if (outcome == AlarmCancellation.FAILED) {
            Logger.e(
                LogTags.ALARM,
                "The registration of alarm '$id' could not be cancelled — its record and its " +
                    "input file are kept: the alarm may still be armed."
            )
        } else {
            AlarmStore.remove(context, id)
            OverflowFileRegistry.consumeAndDelete(context, id)
        }
        return outcome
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
     */
    @Suppress("TooGenericExceptionCaught") // The exact type varies by API level and OEM.
    private fun cancelRegistration(
        context: Context,
        id: String,
        storedReceiverClassName: String?,
        receiverClass: Class<out AlarmReceiver>?
    ): AlarmCancellation {
        val candidates = LinkedHashSet<String>()
        storedReceiverClassName?.let { candidates.add(it) }
        receiverClass?.let { candidates.add(it.name) }
        candidates.add(DefaultAlarmReceiver::class.java.name)
        var failed = false
        for (candidate in candidates) {
            try {
                val existing = PendingIntent.getBroadcast(
                    context,
                    PendingIntentCodes.forTaskId(id),
                    alarmIntent(context, id, candidate),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                if (existing != null) {
                    alarmManager(context).cancel(existing)
                    existing.cancel()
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
        return if (failed) AlarmCancellation.FAILED else AlarmCancellation.CANCELLED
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

/**
 * The intent of an alarm: the component of the receiver and the id of the task.
 *
 * The component is part of the identity of a PendingIntent — a PendingIntent that was
 * registered for one receiver is not the PendingIntent of another one, even with the
 * same request code. The intent is therefore built in one place, for the arming and
 * for the lookup of the registration alike, so that the two can never drift apart.
 *
 * The receiver is named, not loaded: a record may name a receiver that cannot be loaded
 * any more, and its registration still has to be found.
 */
private fun alarmIntent(context: Context, id: String, receiverClassName: String): Intent =
    Intent()
        .setClassName(context.packageName, receiverClassName)
        .putExtra(AlarmReceiver.EXTRA_TASK_ID, id)
