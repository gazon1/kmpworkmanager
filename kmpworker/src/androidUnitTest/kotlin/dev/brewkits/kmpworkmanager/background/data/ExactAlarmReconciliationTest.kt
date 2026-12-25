package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The regression net of issue #82: the persisted exact alarms and the alarms of AlarmManager
 * have to be reconciled — at the start of the app, at a reboot, at a package replacement and
 * after the user granted the `SCHEDULE_EXACT_ALARM` permission.
 *
 * **What is simulated and what is not.** The tests below drive the real reconciliation
 * ([ExactAlarms.reconcile]) against the real [AlarmStore] and a Robolectric
 * [ShadowAlarmManager]. A force stop is *not* simulated by killing a process — it is
 * simulated by the state it leaves behind: the metadata is still in the store and AlarmManager
 * has no registration for it. That is the state the recovery has to repair, and it is
 * reproducible; whether and when Android actually drops the alarms of a force-stopped app
 * is a platform behaviour that no unit test can observe.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ExactAlarmReconciliationTest {

    // The names are private constants of AlarmStore; they are stable (they are part of the
    // on-disk format) and the malformed-record test has to write a broken row itself.
    private val alarmPrefsName = "dev.brewkits.kmpworkmanager.alarms"
    private val alarmKeyPrefix = "kmp_alarm_"

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val alarmManager: AlarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun scheduledAlarms(): List<ShadowAlarmManager.ScheduledAlarm> =
        Shadows.shadowOf(alarmManager).scheduledAlarms

    /** The host app's own receiver — the fallback of the records without a receiver class. */
    private class TestBootReceiver : AlarmBootReceiver() {
        override fun getAlarmReceiverClass(): Class<out AlarmReceiver> = DefaultAlarmReceiver::class.java
    }

    private class NoopWorker : AndroidWorker {
        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult = WorkerResult.Success()
    }

    private class NoopFactory : AndroidWorkerFactory {
        override fun createWorker(workerClassName: String): AndroidWorker = NoopWorker()
    }

    @Before
    fun setUp() {
        ShadowAlarmManager.reset()
        // The exact-alarm permission is granted unless a test says otherwise. The flag is a
        // static of the shadow, so it has to be set for every test explicitly.
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        context.getSharedPreferences(alarmPrefsName, Context.MODE_PRIVATE).edit().clear().apply()
    }

    @After
    fun tearDown() {
        KmpWorkManager.shutdown()
        KmpWorkManagerRuntime.reset()
    }

    // ---- helpers --------------------------------------------------------------------

    private fun futureIn(hours: Long = 2): Long =
        System.currentTimeMillis() + TimeUnit.HOURS.toMillis(hours)

    private fun metadata(
        id: String,
        atEpochMillis: Long,
        worker: String = "com.example.MyWorker",
        input: String? = null,
        receiver: String? = DefaultAlarmReceiver::class.java.name
    ) = AlarmStore.AlarmMetadata(id, atEpochMillis, worker, input, receiver)

    private fun persist(record: AlarmStore.AlarmMetadata) = AlarmStore.save(context, record)

    /** Waits for a condition instead of sleeping for a guessed duration. */
    private fun awaitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    // ---- startup / force-stop recovery ----------------------------------------------

    /**
     * The state a force stop leaves behind: the metadata is in the store, AlarmManager has no
     * registration. The reconciliation has to arm the alarm again.
     */
    @Test
    fun reconcile_restoresAFutureAlarmThatAlarmManagerForgot() {
        val at = futureIn()
        persist(metadata(id = "task-1", atEpochMillis = at))
        assertTrue(scheduledAlarms().isEmpty(), "precondition: AlarmManager has no registration")

        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(1, restored, "the persisted future alarm must be armed")
        val alarm = scheduledAlarms().single()
        assertEquals(at, alarm.triggerAtMs, "the trigger time must survive the reconciliation")
        assertNotNull(AlarmStore.find(context, "task-1"), "the record must survive the reconciliation")
    }

    /** The identity of the alarm survives: id, worker and input are still in the intent. */
    @Test
    fun reconcile_preservesTheIdentityOfTheAlarm() {
        persist(
            metadata(
                id = "task-identity",
                atEpochMillis = futureIn(),
                worker = "com.example.IdentityWorker",
                input = "{\"a\":1}"
            )
        )

        ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        val operation = scheduledAlarms().single().operation
        val intent = Shadows.shadowOf(operation).savedIntent
        assertEquals("task-identity", intent.getStringExtra(AlarmReceiver.EXTRA_TASK_ID))
        assertEquals("com.example.IdentityWorker", intent.getStringExtra(AlarmReceiver.EXTRA_WORKER_CLASS))
        assertEquals("{\"a\":1}", intent.getStringExtra(AlarmReceiver.EXTRA_INPUT_JSON))
        assertEquals(
            DefaultAlarmReceiver::class.java.name,
            intent.component?.className,
            "the alarm must reach the receiver it was scheduled for"
        )
    }

    /** A second reconciliation must not duplicate the registration nor move the alarm. */
    @Test
    fun reconcile_isIdempotent() {
        val at = futureIn()
        persist(metadata(id = "task-idempotent", atEpochMillis = at))

        ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
        val first = scheduledAlarms().single()

        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(1, restored)
        assertEquals(1, scheduledAlarms().size, "the alarm must not be registered twice")
        assertEquals(at, scheduledAlarms().single().triggerAtMs, "the trigger time must not move")
        assertEquals(first.operation, scheduledAlarms().single().operation, "the identity must not change")
    }

    /** The startup path restores the alarm — the same recovery, run from the initialization. */
    @Test
    fun appInitialization_restoresAPersistedFutureAlarm() {
        val at = futureIn()
        persist(metadata(id = "task-startup", atEpochMillis = at))

        KmpWorkManager.initialize(context = context, workerFactory = NoopFactory())

        assertTrue(
            awaitUntil { scheduledAlarms().any { it.triggerAtMs == at } },
            "the initialization must reconcile the persisted alarms"
        )
    }

    // ---- the permission --------------------------------------------------------------

    /** Without the permission: nothing is armed, and nothing is deleted. */
    @Test
    fun reconcile_withoutThePermission_armsNothingAndKeepsTheRecord() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        persist(metadata(id = "task-no-permission", atEpochMillis = futureIn()))

        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(0, restored)
        assertTrue(scheduledAlarms().isEmpty(), "nothing may be armed without the permission")
        assertNotNull(
            AlarmStore.find(context, "task-no-permission"),
            "a missing permission must never delete a valid future record"
        )
    }

    /** The grant broadcast (API 31+) is what makes the persisted alarms come back. */
    @Test
    fun permissionGrantBroadcast_armsThePersistedAlarms() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val at = futureIn()
        persist(metadata(id = "task-permission", atEpochMillis = at))

        // The broadcast arrives while the permission is still missing: nothing is armed.
        ExactAlarmPermissionReceiver().onReceive(
            context,
            Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
        )
        assertTrue(scheduledAlarms().isEmpty())

        // The user granted the permission — the same broadcast, now with the permission.
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        ExactAlarmPermissionReceiver().onReceive(
            context,
            Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
        )

        assertEquals(1, scheduledAlarms().size, "the persisted alarm must be armed after the grant")
        assertEquals(at, scheduledAlarms().single().triggerAtMs)
    }

    // ---- the lifecycle broadcasts ----------------------------------------------------

    @Test
    fun bootCompletedBroadcast_armsThePersistedAlarms() {
        val at = futureIn()
        persist(metadata(id = "task-boot", atEpochMillis = at))

        TestBootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(1, scheduledAlarms().size, "the boot must restore the persisted alarms")
        assertEquals(at, scheduledAlarms().single().triggerAtMs)
    }

    @Test
    fun packageReplacedBroadcast_armsThePersistedAlarms() {
        val at = futureIn()
        persist(metadata(id = "task-package", atEpochMillis = at))

        TestBootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        assertEquals(1, scheduledAlarms().size, "an app update must restore the persisted alarms")
        assertEquals(at, scheduledAlarms().single().triggerAtMs)
    }

    @Test
    fun lockedBootCompletedBroadcast_armsThePersistedAlarms() {
        val at = futureIn()
        persist(metadata(id = "task-locked-boot", atEpochMillis = at))

        TestBootReceiver().onReceive(
            context,
            Intent("android.intent.action.LOCKED_BOOT_COMPLETED")
        )

        assertEquals(1, scheduledAlarms().size)
        assertEquals(at, scheduledAlarms().single().triggerAtMs)
    }

    /** An unrelated broadcast must not touch the alarms. */
    @Test
    fun unrelatedBroadcast_doesNotArmAnything() {
        persist(metadata(id = "task-unrelated", atEpochMillis = futureIn()))

        TestBootReceiver().onReceive(context, Intent(Intent.ACTION_SCREEN_ON))

        assertTrue(scheduledAlarms().isEmpty())
    }

    // ---- overdue alarms --------------------------------------------------------------

    /**
     * The documented policy: an alarm that was due while the app was not running is dropped,
     * not fired late. A catch-up burst of every missed alarm is the opposite of what the
     * caller asked for.
     */
    @Test
    fun reconcile_dropsAnOverdueAlarmInsteadOfFiringItLate() {
        val overdue = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)
        persist(metadata(id = "task-overdue", atEpochMillis = overdue))

        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(0, restored)
        assertTrue(scheduledAlarms().isEmpty(), "an overdue alarm must not be fired as a catch-up")
        assertNull(
            AlarmStore.find(context, "task-overdue"),
            "the dropped record must be removed — the loss has to be visible"
        )
    }

    /** The overdue record must reach the policy — it must not be pruned by the read. */
    @Test
    fun theStoreHandsOutOverdueRecordsSoThatThePolicyCanDecide() {
        val overdue = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)
        persist(metadata(id = "task-overdue-read", atEpochMillis = overdue))

        val all = AlarmStore.all(context)

        assertEquals(1, all.size, "the read used by the recovery must not prune the overdue rows")
        assertEquals(overdue, all.single().atEpochMillis)
    }

    /** The age-based cleanup stays separate from the recovery. */
    @Test
    fun cleanupStaleAlarms_doesNotEraseTheRecoveryState() {
        val at = futureIn()
        persist(metadata(id = "task-future", atEpochMillis = at))

        AlarmStore.cleanupStaleAlarms(context)

        assertNotNull(AlarmStore.find(context, "task-future"), "a future record is not stale")
        assertEquals(1, ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java))
    }

    // ---- the races --------------------------------------------------------------------

    /** A cancelled alarm must not come back — neither the record nor the registration. */
    @Test
    fun aCancelledAlarmIsNotResurrectedByTheReconciliation() {
        persist(metadata(id = "task-cancelled", atEpochMillis = futureIn()))
        ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
        assertEquals(1, scheduledAlarms().size)

        ExactAlarms.cancel(context, "task-cancelled", DefaultAlarmReceiver::class.java)
        assertTrue(scheduledAlarms().isEmpty(), "the cancellation must remove the registration")
        assertNull(AlarmStore.find(context, "task-cancelled"), "the cancellation must remove the record")

        ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertTrue(scheduledAlarms().isEmpty(), "a cancelled alarm must not be resurrected")
    }

    /**
     * The race itself: the reconciliation lists the records, and the cancellation happens
     * while it is between the listing and the arming.
     *
     * The test drives it deterministically: the main thread holds the lock of the
     * reconciliation, so the reconciling thread gets as far as the listing and then blocks
     * before it arms. The cancellation happens in that window — and the reconciliation must
     * notice that the record is gone instead of arming it from its older snapshot.
     */
    @Test
    fun aCancellationDuringTheReconciliationIsNotResurrected() {
        persist(metadata(id = "task-race-cancel", atEpochMillis = futureIn()))

        val reconciler = Thread {
            ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
        }

        synchronized(ExactAlarms.lock) {
            reconciler.start()
            // Wait until the reconciling thread is blocked on the lock — that is, it has
            // listed the records and is about to arm them.
            val deadline = System.currentTimeMillis() + 10_000
            while (reconciler.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(
                Thread.State.BLOCKED,
                reconciler.state,
                "the reconciling thread must be blocked on the lock of the arming"
            )

            // The cancellation happens while the reconciliation is in flight.
            ExactAlarms.cancel(context, "task-race-cancel", DefaultAlarmReceiver::class.java)
        }
        reconciler.join(10_000)

        assertTrue(scheduledAlarms().isEmpty(), "the cancelled alarm must not be armed")
        assertNull(AlarmStore.find(context, "task-race-cancel"))
    }

    /** A replacement updates the record — the old trigger time must not come back. */
    @Test
    fun aReplacedAlarmIsRestoredWithTheNewTriggerTime() {
        val old = futureIn(hours = 1)
        val new = futureIn(hours = 5)
        persist(metadata(id = "task-replaced", atEpochMillis = old))

        persist(metadata(id = "task-replaced", atEpochMillis = new, input = "{\"v\":2}"))
        ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        val alarm = scheduledAlarms().single()
        assertEquals(new, alarm.triggerAtMs, "the old trigger time must not be restored")
        val intent = Shadows.shadowOf(alarm.operation).savedIntent
        assertEquals("{\"v\":2}", intent.getStringExtra(AlarmReceiver.EXTRA_INPUT_JSON))
    }

    /** The same race as the cancellation, but with a replacement: the old snapshot loses. */
    @Test
    fun aReplacementDuringTheReconciliationIsNotOverwrittenByTheOldSnapshot() {
        val old = futureIn(hours = 1)
        val new = futureIn(hours = 5)
        persist(metadata(id = "task-race-replace", atEpochMillis = old))

        val reconciler = Thread {
            ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
        }

        synchronized(ExactAlarms.lock) {
            reconciler.start()
            val deadline = System.currentTimeMillis() + 10_000
            while (reconciler.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(Thread.State.BLOCKED, reconciler.state)

            persist(metadata(id = "task-race-replace", atEpochMillis = new))
        }
        reconciler.join(10_000)

        // The record changed while the reconciliation was in flight: the old snapshot must
        // not overwrite the replacement.
        assertEquals(new, AlarmStore.find(context, "task-race-replace")?.atEpochMillis)
        assertTrue(
            scheduledAlarms().none { it.triggerAtMs == old },
            "the replaced trigger time must not be armed"
        )
    }

    // ---- malformed state ---------------------------------------------------------------

    /** A broken row is removed with a diagnostic — the other alarms are still restored. */
    @Test
    fun aMalformedRecordIsRemovedAndTheOtherAlarmsAreStillRestored() {
        val prefs = context.getSharedPreferences(alarmPrefsName, Context.MODE_PRIVATE)
        prefs.edit().putString(alarmKeyPrefix + "broken", "{this is not json").apply()
        val at = futureIn()
        persist(metadata(id = "task-valid", atEpochMillis = at))

        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(1, restored, "the valid alarm must be restored")
        assertEquals(at, scheduledAlarms().single().triggerAtMs)
        assertTrue(
            prefs.all.keys.none { it == alarmKeyPrefix + "broken" },
            "the malformed row must be removed"
        )
    }

    // ---- the receiver class ------------------------------------------------------------

    /** A record that names a receiver which cannot be loaded any more falls back. */
    @Test
    fun aRecordWithAnUnloadableReceiverFallsBackToTheReceiverOfTheCaller() {
        persist(
            metadata(
                id = "task-bad-receiver",
                atEpochMillis = futureIn(),
                receiver = "com.example.GoneReceiver"
            )
        )

        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(1, restored, "the alarm must still reach a receiver")
        val intent = Shadows.shadowOf(scheduledAlarms().single().operation).savedIntent
        assertEquals(DefaultAlarmReceiver::class.java.name, intent.component?.className)
    }
}
