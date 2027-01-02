package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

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
        FailingCancellationShadow.failNextCancellation = false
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

    /**
     * The shared preferences of the alarm store, with a pause between the read of a record
     * and the action on it.
     *
     * The reconciliation reads a record twice: once for the snapshot and once right before
     * it acts on it. The pause sits between those two reads — the window in which a
     * concurrent scheduling of the same id could be overtaken by the cleanup of an overdue
     * record. It is the only place where the test can take hold of the reconciliation, and
     * it does not change a single line of production code.
     *
     * The pause only happens for the thread that is being observed ([pausedThread]), so the
     * test itself is never blocked by it.
     */
    private inner class PausingPreferences(
        private val delegate: SharedPreferences,
        private val pausedKey: String,
        private val pausedThread: () -> Thread?
    ) : SharedPreferences by delegate {

        private val reached = CountDownLatch(1)
        private val resume = CountDownLatch(1)

        override fun getString(key: String, defValue: String?): String? {
            // The value is read first: the reconciliation has to see the *old* record and
            // only then is it paused — that is the window the race needs.
            val value = delegate.getString(key, defValue)
            if (key == pausedKey && Thread.currentThread() === pausedThread()) {
                reached.countDown()
                resume.await(30, TimeUnit.SECONDS)
            }
            return value
        }

        /** Waits until the observed thread has read the record and is paused. */
        fun awaitPaused(timeoutMs: Long = 10_000): Boolean =
            reached.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** Lets the observed thread continue. */
        fun resume() = resume.countDown()
    }

    /** A context whose alarm preferences are the [PausingPreferences] above. */
    private inner class PausingContext(
        base: Context,
        private val preferences: SharedPreferences
    ) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == alarmPrefsName) preferences else super.getSharedPreferences(name, mode)
    }

    /**
     * The shared preferences of the alarm store, with a pause in the read of the records
     * and a log of the writes.
     *
     * The pause is the window the race of the KEEP policy needs: the scheduling request
     * reads the record of the id and is held there, so a concurrent scheduling of the same
     * id happens exactly between the question ("is there already an alarm for this id?")
     * and the action ("save the metadata and arm the alarm"). The pause sits on the
     * observed thread only, so the test itself is never blocked by it.
     *
     * The writes are logged so that a test can prove that a request did not touch the
     * store at all - the observable difference between "kept the existing alarm" and
     * "wrote its own alarm over it".
     */
    private inner class PausingReaderPreferences(
        private val delegate: SharedPreferences,
        private val pausedKey: String,
        private val pausedThread: () -> Thread?
    ) : SharedPreferences by delegate {

        private val reached = CountDownLatch(1)
        private val resume = CountDownLatch(1)
        private val pausedOnce = AtomicBoolean(false)
        private val writes = Collections.synchronizedList(mutableListOf<String>())

        override fun getString(key: String, defValue: String?): String? {
            // The value is read first: the request has to see the state of the store as it
            // was before the concurrent scheduling.
            val value = delegate.getString(key, defValue)
            if (key == pausedKey &&
                Thread.currentThread() === pausedThread() &&
                pausedOnce.compareAndSet(false, true)
            ) {
                reached.countDown()
                resume.await(30, TimeUnit.SECONDS)
            }
            return value
        }

        override fun edit(): SharedPreferences.Editor = RecordingEditor(delegate.edit())

        /** Waits until the observed thread has read the records and is paused. */
        fun awaitPaused(timeoutMs: Long = 10_000): Boolean =
            reached.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** Lets the observed thread continue. */
        fun resume() = resume.countDown()

        /** The records that were written to the store, in the order of the writes. */
        fun writtenRecords(): List<String> = writes.toList()

        private inner class RecordingEditor(
            private val delegate: SharedPreferences.Editor
        ) : SharedPreferences.Editor by delegate {
            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                if (key.startsWith(alarmKeyPrefix)) writes.add(value ?: "")
                return delegate.putString(key, value)
            }
        }
    }

    /** A scheduler on the given context - the exact alarms need a WorkManager around. */
    private fun newScheduler(ctx: Context): NativeTaskScheduler {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        return NativeTaskScheduler(ctx)
    }

    /**
     * The registry entry of the overflow file of a task.
     *
     * The registry files the entry under the percent-encoded id - the ids of the tests
     * below consist of letters, digits and dashes only, and those are encoded as they are.
     */
    private fun overflowEntryFile(id: String): File =
        File(File(context.cacheDir, "overflow_registry"), id + ".path")

    /** The path of the overflow file of a task, or `null` when the task has none. */
    private fun overflowPath(id: String): String? {
        val entry = overflowEntryFile(id)
        return if (entry.exists()) entry.readText() else null
    }

    /**
     * An input that does not fit into the extras of an intent: the scheduling path spills
     * it into a file of the cache directory (above [NativeTaskScheduler.OVERFLOW_THRESHOLD_BYTES]).
     */
    private fun overflowingInput(): String = "{\"payload\":\"" + "x".repeat(20_000) + "\"}"

    /**
     * Waits until the observed thread has either finished or is waiting for the lock of the
     * reconciliation.
     *
     * @return whether the thread has finished.
     */
    private fun awaitFinishedOrBlocked(thread: Thread, finished: CountDownLatch): Boolean {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (finished.count == 0L) return true
            if (thread.state == Thread.State.BLOCKED) return false
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5))
        }
        fail(
            "the concurrent thread neither finished nor waited for the lock of the reconciliation — " +
                "it was ${thread.state}"
        )
    }

    /**
     * Waits until the observed thread is waiting for the lock of the reconciliation.
     *
     * The lock is the synchronization primitive of the race: the thread that holds it
     * decides when the other one gets its turn. The state of the thread is only read to
     * prove that the other one really is waiting — the wait itself is bounded, and a
     * thread that never blocks fails the test instead of passing it.
     */
    private fun awaitBlocked(thread: Thread, timeoutMs: Long = 30_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (thread.state == Thread.State.BLOCKED) return
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5))
        }
        fail("the reconciling thread must wait for the lock — it was ${thread.state}")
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

        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val reconciler = Thread({
            started.countDown()
            ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
            finished.countDown()
        }, "reconciliation")

        synchronized(ExactAlarms.lock) {
            reconciler.start()
            assertTrue(started.await(30, TimeUnit.SECONDS), "the reconciling thread must start")
            // The reconciliation cannot get past the lock while it is held here: it is at
            // the beginning of its critical cycle — it lists the records, cleans up the
            // overdue ones and arms them.
            awaitBlocked(reconciler)

            // The cancellation happens while the reconciliation is in flight.
            ExactAlarms.cancel(context, "task-race-cancel", DefaultAlarmReceiver::class.java)
        }
        assertTrue(
            finished.await(30, TimeUnit.SECONDS),
            "the reconciliation must finish — a test that passes because the reconciliation hung is worthless"
        )
        reconciler.join(30_000)
        assertFalse(reconciler.isAlive, "the reconciling thread must have finished")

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

        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val reconciler = Thread({
            started.countDown()
            ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
            finished.countDown()
        }, "reconciliation")

        synchronized(ExactAlarms.lock) {
            reconciler.start()
            assertTrue(started.await(30, TimeUnit.SECONDS), "the reconciling thread must start")
            awaitBlocked(reconciler)

            persist(metadata(id = "task-race-replace", atEpochMillis = new))
        }
        assertTrue(
            finished.await(30, TimeUnit.SECONDS),
            "the reconciliation must finish — a test that passes because the reconciliation hung is worthless"
        )
        reconciler.join(30_000)
        assertFalse(reconciler.isAlive, "the reconciling thread must have finished")

        // The record changed while the reconciliation was in flight: the old snapshot must
        // not overwrite the replacement.
        val stored = AlarmStore.find(context, "task-race-replace")
        assertNotNull(stored, "the replacement must survive the reconciliation")
        assertEquals(new, stored?.atEpochMillis, "the replacement must keep its trigger time")
        assertTrue(
            scheduledAlarms().none { it.triggerAtMs == old },
            "the replaced trigger time must not be armed"
        )
        assertTrue(
            scheduledAlarms().all { it.triggerAtMs == new },
            "only the replacement may be registered in AlarmManager"
        )
    }

    /**
     * The race the cleanup of an overdue record has to lose.
     *
     * The reconciliation lists an overdue record and is about to delete it, and a
     * concurrent scheduling replaces the very same id with a future alarm. The deletion
     * must not take the replacement with it: AlarmManager would hold a registration whose
     * metadata is gone, and the task could no longer find its data when the alarm fires.
     *
     * The window is deterministic: the shared preferences of the store pause the
     * reconciliation right after it has read the record and before it acts on it, so the
     * concurrent scheduling happens exactly in the window — and the test does not depend on
     * the scheduling of the threads.
     */
    @Test
    fun anOverdueSnapshotMustNotDeleteAConcurrentReplacement() {
        val id = "task-race-overdue"
        val overdue = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)
        val replacementAt = futureIn(hours = 2)
        persist(metadata(id = id, atEpochMillis = overdue))

        val reconcilerThread = AtomicReference<Thread>()
        val preferences = PausingPreferences(
            context.getSharedPreferences(alarmPrefsName, Context.MODE_PRIVATE),
            alarmKeyPrefix + id
        ) { reconcilerThread.get() }
        val pausingContext = PausingContext(context, preferences)

        val reconciler = Thread({
            ExactAlarms.reconcile(pausingContext, DefaultAlarmReceiver::class.java)
        }, "reconciliation")
        reconcilerThread.set(reconciler)

        val replacementDone = CountDownLatch(1)
        val scheduler = Thread({
            // The critical section of the scheduler: the metadata is saved before the
            // alarm is armed.
            synchronized(ExactAlarms.lock) {
                val replacement = metadata(id = id, atEpochMillis = replacementAt, input = "{\"v\":2}")
                AlarmStore.save(pausingContext, replacement)
                ExactAlarms.arm(pausingContext, replacement, DefaultAlarmReceiver::class.java)
            }
            replacementDone.countDown()
        }, "scheduler")

        reconciler.start()
        assertTrue(
            preferences.awaitPaused(),
            "the reconciliation must read the overdue record before the concurrent scheduling"
        )

        scheduler.start()
        // The concurrent scheduling either finishes (the reconciliation does not hold the
        // lock) or it waits for the lock of the reconciliation. It must never be lost and
        // it must never do anything else.
        awaitFinishedOrBlocked(scheduler, replacementDone)

        // The reconciliation continues with the record it has read.
        preferences.resume()

        reconciler.join(30_000)
        scheduler.join(30_000)
        assertFalse(reconciler.isAlive, "the reconciling thread must have finished")
        assertFalse(scheduler.isAlive, "the scheduling thread must have finished")

        // The replacement survives the cleanup of the overdue record ...
        val stored = AlarmStore.find(context, id)
        assertNotNull(stored, "the concurrent replacement must not be deleted by the overdue cleanup")
        assertEquals(
            replacementAt,
            stored?.atEpochMillis,
            "the replacement must keep its trigger time"
        )

        // ... and AlarmManager holds the registration of the replacement, not of the
        // overdue record.
        val alarm = scheduledAlarms().singleOrNull()
        assertNotNull(alarm, "the replacement must be registered in AlarmManager")
        assertEquals(replacementAt, alarm?.triggerAtMs, "the registration must carry the new trigger time")
        assertTrue(
            scheduledAlarms().none { it.triggerAtMs == overdue },
            "the overdue alarm must not be restored"
        )
    }

    // ---- the KEEP policy against a concurrent scheduling ------------------------------

    /**
     * A KEEP request must never take the alarm away from the task that owns it.
     *
     * The race: the KEEP request asks the store whether there is already an alarm for
     * the id - and the answer was taken outside the critical section of the scheduling. A
     * concurrent REPLACE request can slip into the window between that question and the
     * action of the KEEP request: it saves its metadata and registers its PendingIntent,
     * and the KEEP request - which saw nothing - then cancels that PendingIntent and
     * overwrites that metadata. The KEEP request would have turned into a REPLACE, and
     * the request that arrived second would have won.
     *
     * The window is deterministic: the shared preferences of the store pause the KEEP
     * request in the read of the records, so the concurrent scheduling happens exactly in
     * the window - and the test does not depend on the scheduling of the threads.
     */
    @Test
    fun keepDoesNotOverwriteAnAlarmThatWasScheduledConcurrently() {
        val id = "task-keep-race"
        val keepAt = futureIn(hours = 1)
        val replaceAt = futureIn(hours = 5)

        val keeperThread = AtomicReference<Thread>()
        val preferences = PausingReaderPreferences(
            context.getSharedPreferences(alarmPrefsName, Context.MODE_PRIVATE),
            alarmKeyPrefix + id
        ) { keeperThread.get() }
        val scheduler = newScheduler(PausingContext(context, preferences))

        val keeperResult = AtomicReference<ScheduleResult>()
        val keeperDone = CountDownLatch(1)
        val keeper = Thread({
            keeperResult.set(
                runBlocking {
                    scheduler.enqueue(
                        id = id,
                        trigger = TaskTrigger.Exact(atEpochMillis = keepAt),
                        workerClassName = "com.example.KeepWorker",
                        inputJson = "{\"keep\":1}",
                        policy = ExistingPolicy.KEEP
                    )
                }
            )
            keeperDone.countDown()
        }, "keeper")
        keeperThread.set(keeper)

        val replacerDone = CountDownLatch(1)
        val replacer = Thread({
            runBlocking {
                scheduler.enqueue(
                    id = id,
                    trigger = TaskTrigger.Exact(atEpochMillis = replaceAt),
                    workerClassName = "com.example.ReplaceWorker",
                    inputJson = "{\"replace\":2}",
                    policy = ExistingPolicy.REPLACE
                )
            }
            replacerDone.countDown()
        }, "replacer")

        keeper.start()
        assertTrue(
            preferences.awaitPaused(),
            "the KEEP request must reach the check of the existing alarm"
        )

        replacer.start()
        // The concurrent request either finishes (the KEEP request does not hold the lock)
        // or it waits for the lock of the KEEP request. It must never be lost.
        awaitFinishedOrBlocked(replacer, replacerDone)

        preferences.resume()

        assertTrue(
            keeperDone.await(30, TimeUnit.SECONDS),
            "the KEEP request must finish - a test that passes because a thread hung is worthless"
        )
        assertTrue(
            replacerDone.await(30, TimeUnit.SECONDS),
            "the REPLACE request must finish - a test that passes because a thread hung is worthless"
        )
        keeper.join(30_000)
        replacer.join(30_000)
        assertFalse(keeper.isAlive, "the KEEP thread must have finished")
        assertFalse(replacer.isAlive, "the REPLACE thread must have finished")

        assertEquals(ScheduleResult.ACCEPTED, keeperResult.get(), "the KEEP request must be accepted")

        // The REPLACE request owns the alarm: the KEEP request must not have taken it
        // away from it.
        val stored = AlarmStore.find(context, id)
        assertNotNull(stored, "the alarm of the id must survive")
        assertEquals(
            replaceAt,
            stored?.atEpochMillis,
            "the KEEP request must not overwrite the metadata of the concurrent request"
        )
        assertEquals("com.example.ReplaceWorker", stored?.workerClassName, "the worker must not change")
        assertEquals("{\"replace\":2}", stored?.inputJson, "the input must not change")

        val alarm = requireNotNull(scheduledAlarms().singleOrNull()) {
            "the alarm must be registered in AlarmManager"
        }
        assertEquals(
            replaceAt,
            alarm.triggerAtMs,
            "the registration must carry the trigger time of the concurrent request"
        )
        val intent = Shadows.shadowOf(alarm.operation).savedIntent
        assertEquals("com.example.ReplaceWorker", intent.getStringExtra(AlarmReceiver.EXTRA_WORKER_CLASS))
        assertEquals("{\"replace\":2}", intent.getStringExtra(AlarmReceiver.EXTRA_INPUT_JSON))
        assertTrue(
            scheduledAlarms().none { it.triggerAtMs == keepAt },
            "the KEEP request must not arm its own trigger time"
        )
    }

    /**
     * Two concurrent KEEP requests must not overwrite each other.
     *
     * Both requests ask the same question - "is there already an alarm for this id?" - and
     * both can see the same empty store and both write. Only one of them may write: the
     * other one keeps the alarm that is already there. The number of writes to the store
     * is the observable difference between "the second request kept the alarm of the
     * first" and "the second request overwrote it".
     */
    @Test
    fun twoConcurrentKeepRequestsDoNotOverwriteEachOther() {
        val id = "task-keep-keep"
        val firstAt = futureIn(hours = 1)
        val secondAt = futureIn(hours = 5)

        val firstThread = AtomicReference<Thread>()
        val preferences = PausingReaderPreferences(
            context.getSharedPreferences(alarmPrefsName, Context.MODE_PRIVATE),
            alarmKeyPrefix + id
        ) { firstThread.get() }
        val scheduler = newScheduler(PausingContext(context, preferences))

        val firstResult = AtomicReference<ScheduleResult>()
        val firstDone = CountDownLatch(1)
        val first = Thread({
            firstResult.set(
                runBlocking {
                    scheduler.enqueue(
                        id = id,
                        trigger = TaskTrigger.Exact(atEpochMillis = firstAt),
                        workerClassName = "com.example.FirstWorker",
                        inputJson = "{\"first\":1}",
                        policy = ExistingPolicy.KEEP
                    )
                }
            )
            firstDone.countDown()
        }, "first-keeper")
        firstThread.set(first)

        val secondResult = AtomicReference<ScheduleResult>()
        val secondDone = CountDownLatch(1)
        val second = Thread({
            secondResult.set(
                runBlocking {
                    scheduler.enqueue(
                        id = id,
                        trigger = TaskTrigger.Exact(atEpochMillis = secondAt),
                        workerClassName = "com.example.SecondWorker",
                        inputJson = "{\"second\":2}",
                        policy = ExistingPolicy.KEEP
                    )
                }
            )
            secondDone.countDown()
        }, "second-keeper")

        first.start()
        assertTrue(
            preferences.awaitPaused(),
            "the first KEEP request must reach the check of the existing alarm"
        )

        second.start()
        awaitFinishedOrBlocked(second, secondDone)

        preferences.resume()

        assertTrue(
            firstDone.await(30, TimeUnit.SECONDS),
            "the first KEEP request must finish - a test that passes because a thread hung is worthless"
        )
        assertTrue(
            secondDone.await(30, TimeUnit.SECONDS),
            "the second KEEP request must finish - a test that passes because a thread hung is worthless"
        )
        first.join(30_000)
        second.join(30_000)
        assertFalse(first.isAlive, "the first KEEP thread must have finished")
        assertFalse(second.isAlive, "the second KEEP thread must have finished")

        assertEquals(ScheduleResult.ACCEPTED, firstResult.get(), "the first KEEP request must be accepted")
        assertEquals(ScheduleResult.ACCEPTED, secondResult.get(), "the second KEEP request must be accepted")

        // Only one of the two requests may write to the store - the other one keeps the
        // alarm that is already there. Two writes mean that one KEEP request overwrote the
        // alarm of the other one.
        assertEquals(
            1,
            preferences.writtenRecords().size,
            "only one of the two KEEP requests may write to the store - the other one keeps the existing alarm"
        )

        val stored = AlarmStore.find(context, id)
        assertNotNull(stored, "the alarm of the id must survive")
        assertEquals(
            firstAt,
            stored?.atEpochMillis,
            "the alarm that was registered first must keep its trigger time"
        )
        assertEquals("com.example.FirstWorker", stored?.workerClassName, "the worker must not change")
        assertEquals("{\"first\":1}", stored?.inputJson, "the input must not change")

        val alarm = requireNotNull(scheduledAlarms().singleOrNull()) {
            "the alarm must be registered in AlarmManager"
        }
        assertEquals(firstAt, alarm.triggerAtMs, "the registration must not move")
        assertTrue(
            scheduledAlarms().none { it.triggerAtMs == secondAt },
            "the second request must not arm its own trigger time"
        )
    }

    /** A KEEP request of an alarm that is already there changes nothing. */
    @Test
    fun keepKeepsTheExistingTriggerTimeAndInput() {
        val id = "task-keep-existing"
        val at = futureIn(hours = 3)
        val existing = metadata(
            id = id,
            atEpochMillis = at,
            worker = "com.example.ExistingWorker",
            input = "{\"v\":1}"
        )
        persist(existing)
        assertTrue(
            ExactAlarms.arm(context, existing, DefaultAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )

        val scheduler = newScheduler(context)
        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn(hours = 9)),
                workerClassName = "com.example.OtherWorker",
                inputJson = "{\"v\":2}",
                policy = ExistingPolicy.KEEP
            )
        }

        assertEquals(ScheduleResult.ACCEPTED, result, "a KEEP request of an existing alarm is accepted")

        val stored = AlarmStore.find(context, id)
        assertNotNull(stored, "the record of the alarm must survive")
        assertEquals(at, stored?.atEpochMillis, "the trigger time of the existing alarm must not move")
        assertEquals("com.example.ExistingWorker", stored?.workerClassName, "the worker must not change")
        assertEquals("{\"v\":1}", stored?.inputJson, "the input must not change")

        val alarm = requireNotNull(scheduledAlarms().singleOrNull()) {
            "the alarm must stay registered in AlarmManager"
        }
        assertEquals(at, alarm.triggerAtMs, "the registration must not move")
        val intent = Shadows.shadowOf(alarm.operation).savedIntent
        assertEquals("com.example.ExistingWorker", intent.getStringExtra(AlarmReceiver.EXTRA_WORKER_CLASS))
        assertEquals("{\"v\":1}", intent.getStringExtra(AlarmReceiver.EXTRA_INPUT_JSON))
    }

    /** A REPLACE request still replaces the metadata and the registration. */
    @Test
    fun replaceReplacesTheMetadataAndTheRegistration() {
        val id = "task-replace-existing"
        val old = futureIn(hours = 1)
        val new = futureIn(hours = 5)
        val existing = metadata(
            id = id,
            atEpochMillis = old,
            worker = "com.example.OldWorker",
            input = "{\"v\":1}"
        )
        persist(existing)
        assertTrue(
            ExactAlarms.arm(context, existing, DefaultAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )

        val scheduler = newScheduler(context)
        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = new),
                workerClassName = "com.example.NewWorker",
                inputJson = "{\"v\":2}",
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.ACCEPTED, result, "a REPLACE request is accepted")

        val stored = AlarmStore.find(context, id)
        assertNotNull(stored, "the record of the alarm must survive")
        assertEquals(new, stored?.atEpochMillis, "the trigger time must be replaced")
        assertEquals("com.example.NewWorker", stored?.workerClassName, "the worker must be replaced")
        assertEquals("{\"v\":2}", stored?.inputJson, "the input must be replaced")

        val alarm = requireNotNull(scheduledAlarms().singleOrNull()) {
            "the alarm must be registered exactly once"
        }
        assertEquals(new, alarm.triggerAtMs, "the registration must carry the new trigger time")
        assertTrue(
            scheduledAlarms().none { it.triggerAtMs == old },
            "the old trigger time must not stay registered"
        )
        val intent = Shadows.shadowOf(alarm.operation).savedIntent
        assertEquals("com.example.NewWorker", intent.getStringExtra(AlarmReceiver.EXTRA_WORKER_CLASS))
        assertEquals("{\"v\":2}", intent.getStringExtra(AlarmReceiver.EXTRA_INPUT_JSON))
    }

    // ---- the receiver of a cancelled or replaced alarm -----------------------------------

    /**
     * The receiver the alarm was registered with — the one of the previous version of the app.
     */
    private class FirstAlarmReceiver : AlarmReceiver()

    /**
     * The receiver the current version of the app uses.
     *
     * The component of a PendingIntent is part of its identity: a PendingIntent that was
     * registered for [FirstAlarmReceiver] is not the PendingIntent of [SecondAlarmReceiver],
     * even when the request code and the task id are the same.
     */
    private class SecondAlarmReceiver : AlarmReceiver()

    /** A scheduler whose alarms reach another receiver than the default one. */
    private class ReceiverScheduler(
        context: Context,
        private val receiver: Class<out AlarmReceiver>?
    ) : NativeTaskScheduler(context) {
        override fun getAlarmReceiverClass(): Class<out AlarmReceiver>? = receiver
    }

    /** A scheduler on the given context with a receiver of its own. */
    private fun newScheduler(ctx: Context, receiver: Class<out AlarmReceiver>?): NativeTaskScheduler {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        return ReceiverScheduler(ctx, receiver)
    }

    /** The component of the intent of a registration. */
    private fun receiverOf(alarm: ShadowAlarmManager.ScheduledAlarm): String? =
        Shadows.shadowOf(alarm.operation).savedIntent.component?.className

    /**
     * A cancellation has to remove the registration of the receiver the alarm was actually
     * registered with.
     *
     * The app was updated and its receiver changed: the alarm is still registered for the
     * old receiver, and a cancellation that only looks at the current receiver does not
     * find it — the alarm stays armed and can fire after it was cancelled.
     */
    @Test
    fun cancelRemovesThePendingIntentOfTheReceiverTheAlarmWasRegisteredWith() {
        val id = "task-cancel-other-receiver"
        val at = futureIn()
        val record = metadata(
            id = id,
            atEpochMillis = at,
            worker = "com.example.OldWorker",
            receiver = FirstAlarmReceiver::class.java.name
        )
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, FirstAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )
        assertEquals(1, scheduledAlarms().size, "precondition: exactly one registration")
        assertEquals(
            FirstAlarmReceiver::class.java.name,
            receiverOf(scheduledAlarms().single()),
            "precondition: the alarm reaches the old receiver"
        )

        // The current version of the app uses another receiver.
        val scheduler = newScheduler(context, SecondAlarmReceiver::class.java)
        scheduler.cancel(id)

        assertNull(
            AlarmStore.find(context, id),
            "the cancellation must remove the record of the alarm"
        )
        assertTrue(
            scheduledAlarms().isEmpty(),
            "the registration of the old receiver must be removed - a cancelled alarm must not fire"
        )
    }

    /**
     * A replacement has to cancel the registration of the previous receiver as well.
     *
     * Otherwise the old alarm stays armed next to the new one: two alarms for one task,
     * and the old one fires with a trigger time that was replaced long ago.
     */
    @Test
    fun replaceCancelsThePendingIntentOfThePreviousReceiver() {
        val id = "task-replace-other-receiver"
        val old = futureIn(hours = 1)
        val new = futureIn(hours = 5)
        val record = metadata(
            id = id,
            atEpochMillis = old,
            worker = "com.example.OldWorker",
            receiver = FirstAlarmReceiver::class.java.name
        )
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, FirstAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )
        assertEquals(1, scheduledAlarms().size, "precondition: exactly one registration")

        val scheduler = newScheduler(context, SecondAlarmReceiver::class.java)
        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = new),
                workerClassName = "com.example.NewWorker",
                inputJson = "{\"v\":2}",
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.ACCEPTED, result, "a REPLACE request is accepted")

        val alarm = requireNotNull(scheduledAlarms().singleOrNull()) {
            "exactly one alarm must be registered - the old receiver must not stay armed: " +
                scheduledAlarms().joinToString { it.triggerAtMs.toString() }
        }
        assertEquals(new, alarm.triggerAtMs, "the registration must carry the new trigger time")
        assertEquals(
            SecondAlarmReceiver::class.java.name,
            receiverOf(alarm),
            "the new alarm must reach the receiver of the current version of the app"
        )

        val stored = AlarmStore.find(context, id)
        assertNotNull(stored, "the record of the alarm must survive")
        assertEquals(new, stored?.atEpochMillis, "the trigger time must be replaced")
        assertEquals("com.example.NewWorker", stored?.workerClassName, "the worker must be replaced")
    }

    /**
     * A record that names a receiver that cannot be loaded any more is restored with the
     * fallback of the reconciliation — and the cancellation has to remove *that*
     * registration, even when the scheduler of the current version of the app uses another
     * receiver.
     */
    @Test
    fun cancelRemovesTheRegistrationThatTheReconciliationCreatedWithTheFallback() {
        val id = "task-fallback-receiver"
        persist(
            metadata(
                id = id,
                atEpochMillis = futureIn(),
                receiver = "com.example.GoneReceiver"
            )
        )

        // The reconciliation falls back to the receiver of its caller.
        assertEquals(1, ExactAlarms.reconcile(context, FirstAlarmReceiver::class.java))
        assertEquals(
            FirstAlarmReceiver::class.java.name,
            receiverOf(scheduledAlarms().single()),
            "the restored alarm must reach the fallback receiver"
        )

        val scheduler = newScheduler(context, SecondAlarmReceiver::class.java)
        scheduler.cancel(id)

        assertNull(AlarmStore.find(context, id), "the record of the alarm must be removed")
        assertTrue(
            scheduledAlarms().isEmpty(),
            "the registration of the fallback receiver must be removed"
        )
    }

    /**
     * A record written before the receiver class was stored is restored with the fallback
     * of the reconciliation — and its registration is cancelled the same way.
     */
    @Test
    fun aRecordWithoutARceiverClassIsCancelledThroughTheFallbackOfTheReconciliation() {
        val id = "task-legacy-record"
        persist(metadata(id = id, atEpochMillis = futureIn(), receiver = null))

        assertEquals(1, ExactAlarms.reconcile(context, FirstAlarmReceiver::class.java))
        assertEquals(
            FirstAlarmReceiver::class.java.name,
            receiverOf(scheduledAlarms().single()),
            "the restored alarm must reach the fallback receiver"
        )

        val scheduler = newScheduler(context, SecondAlarmReceiver::class.java)
        scheduler.cancel(id)

        assertNull(AlarmStore.find(context, id), "the record of the alarm must be removed")
        assertTrue(
            scheduledAlarms().isEmpty(),
            "the registration of the fallback receiver must be removed"
        )
    }

    /** A second cancellation of the same id does nothing and does not fail. */
    @Test
    fun aRepeatedCancelIsIdempotent() {
        val id = "task-cancel-twice"
        val record = metadata(
            id = id,
            atEpochMillis = futureIn(),
            receiver = FirstAlarmReceiver::class.java.name
        )
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, FirstAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )

        val scheduler = newScheduler(context, SecondAlarmReceiver::class.java)
        scheduler.cancel(id)
        scheduler.cancel(id)

        assertNull(AlarmStore.find(context, id), "the record must stay removed")
        assertTrue(scheduledAlarms().isEmpty(), "no registration may survive the cancellation")
    }

    /** The cancellation with an unchanged receiver keeps working as before. */
    @Test
    fun cancelWithTheSameReceiverRemovesTheRegistration() {
        val id = "task-cancel-same-receiver"
        val at = futureIn()
        val record = metadata(
            id = id,
            atEpochMillis = at,
            receiver = FirstAlarmReceiver::class.java.name
        )
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, FirstAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )

        val scheduler = newScheduler(context, FirstAlarmReceiver::class.java)
        scheduler.cancel(id)

        assertNull(AlarmStore.find(context, id), "the record of the alarm must be removed")
        assertTrue(scheduledAlarms().isEmpty(), "the registration must be removed")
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

    // ---- the failures of the operations against AlarmManager ---------------------------

    /**
     * The system refuses the cancellation of a registration.
     *
     * A cancellation that failed is not a cancellation: the registration may still be
     * armed, so the record of the alarm has to survive it.
     *
     * The flag is needed because the shadow of the alarm manager drops the previous
     * registration of the same PendingIntent when a new alarm is set — the failure has
     * to hit the cancellation of the scheduler, not that one.
     */
    @Implements(AlarmManager::class)
    class FailingCancellationShadow : ShadowAlarmManager() {
        companion object {
            /** The next cancellation of a registration fails. */
            @JvmStatic
            var failNextCancellation: Boolean = false
        }

        @Implementation
        protected override fun cancel(operation: PendingIntent?) {
            if (failNextCancellation) {
                failNextCancellation = false
                throw IllegalStateException("the system refused the cancellation")
            }
            super.cancel(operation)
        }
    }

    /**
     * The system refuses the registration of an alarm.
     *
     * The rollback of the refused alarm can still cancel the registration — the record is
     * removed again.
     */
    @Implements(AlarmManager::class)
    class FailingRegistrationShadow : ShadowAlarmManager() {
        @Implementation
        protected override fun setExactAndAllowWhileIdle(
            type: Int,
            triggerAtTime: Long,
            operation: PendingIntent?
        ) {
            throw IllegalStateException("the system refused the registration")
        }
    }

    /**
     * The system refuses the registration of an alarm **and** the rollback cannot cancel
     * the registration either.
     *
     * The record survives then: the alarm may still be armed, and a record is recoverable
     * — the reconciliation restores the alarm at the next start of the app.
     */
    @Implements(AlarmManager::class)
    class FailingRegistrationAndCancellationShadow : ShadowAlarmManager() {
        private var cancellationFails = false

        @Implementation
        protected override fun setExactAndAllowWhileIdle(
            type: Int,
            triggerAtTime: Long,
            operation: PendingIntent?
        ) {
            // The registration is refused — and the rollback cannot cancel it either.
            cancellationFails = true
            throw IllegalStateException("the system refused the registration")
        }

        @Implementation
        protected override fun cancel(operation: PendingIntent?) {
            if (cancellationFails) {
                cancellationFails = false
                throw IllegalStateException("the system refused the cancellation")
            }
            super.cancel(operation)
        }
    }

    /**
     * The system refuses the creation of the PendingIntent.
     *
     * The lookup of an existing registration still answers "there is none" — only the
     * creation of a new one fails.
     */
    @Implements(PendingIntent::class)
    class FailingPendingIntentShadow {
        companion object {
            @JvmStatic
            @Implementation
            fun getBroadcast(
                context: Context?,
                requestCode: Int,
                intent: Intent?,
                flags: Int
            ): PendingIntent? {
                if (flags and PendingIntent.FLAG_NO_CREATE != 0) return null
                throw IllegalStateException("the system refused the creation of the PendingIntent")
            }
        }
    }

    /**
     * A cancellation that failed must not remove the record of the alarm.
     *
     * The registration may still be armed: a record that is removed anyway would leave an
     * alarm that fires without the data of its task.
     */
    @Test
    @Config(shadows = [FailingCancellationShadow::class])
    fun aFailedCancellationDoesNotRemoveTheRecordOfTheAlarm() {
        val id = "task-failed-cancel"
        val at = futureIn()
        val record = metadata(id = id, atEpochMillis = at, worker = "com.example.OldWorker")
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, DefaultAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )
        assertEquals(1, scheduledAlarms().size, "precondition: exactly one registration")

        val scheduler = newScheduler(context)
        FailingCancellationShadow.failNextCancellation = true
        scheduler.cancel(id)

        val kept = AlarmStore.find(context, id)
        assertNotNull(
            kept,
            "a failed cancellation must not remove the record — the registration may still be armed"
        )
        assertEquals(at, kept.atEpochMillis, "the record must be the one of the registered alarm")
        assertEquals("com.example.OldWorker", kept.workerClassName)
        assertEquals(
            1,
            scheduledAlarms().size,
            "the registration is still armed — the cancellation failed, nothing was cancelled"
        )
    }

    /**
     * A replacement whose previous registration cannot be cancelled is refused.
     *
     * The previous alarm stays as it is: its record describes the alarm that is still
     * armed, and no second alarm is created next to it.
     */
    @Test
    @Config(shadows = [FailingCancellationShadow::class])
    fun aFailedCancellationOfThePreviousRegistrationRefusesTheReplacement() {
        val id = "task-failed-replace"
        val old = futureIn(hours = 1)
        val record = metadata(id = id, atEpochMillis = old, worker = "com.example.OldWorker")
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, DefaultAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )
        assertEquals(1, scheduledAlarms().size, "precondition: exactly one registration")

        val scheduler = newScheduler(context)
        FailingCancellationShadow.failNextCancellation = true
        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn(hours = 5)),
                workerClassName = "com.example.NewWorker",
                inputJson = "{\"v\":2}",
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result, "the replacement must be refused")
        val kept = AlarmStore.find(context, id)
        assertNotNull(kept, "the record of the previous alarm must survive the refused replacement")
        assertEquals(old, kept.atEpochMillis, "the record must be the one of the previous alarm")
        assertEquals("com.example.OldWorker", kept.workerClassName, "the worker must be the previous one")
        assertEquals(
            1,
            scheduledAlarms().size,
            "the previous registration must survive — a second alarm must not be created"
        )
        assertEquals(
            old,
            scheduledAlarms().single().triggerAtMs,
            "the previous trigger time must survive the refused replacement"
        )
    }

    /** A cancellation without a registration is the normal, idempotent case. */
    @Test
    fun aCancellationWithoutARegistrationRemovesTheRecord() {
        val id = "task-cancel-without-registration"
        persist(metadata(id = id, atEpochMillis = futureIn()))
        assertTrue(scheduledAlarms().isEmpty(), "precondition: AlarmManager has no registration")

        val scheduler = newScheduler(context)
        scheduler.cancel(id)

        assertNull(AlarmStore.find(context, id), "a cancellation without a registration removes the record")
        assertTrue(scheduledAlarms().isEmpty(), "no registration may appear out of a cancellation")
    }

    /** A second cancellation after a successful one is safe and changes nothing. */
    @Test
    fun aRepeatedCancelAfterASuccessfulCancellationIsSafe() {
        val id = "task-cancel-twice"
        val record = metadata(id = id, atEpochMillis = futureIn())
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, DefaultAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )

        val scheduler = newScheduler(context)
        scheduler.cancel(id)
        scheduler.cancel(id)

        assertNull(AlarmStore.find(context, id), "the record must be gone")
        assertTrue(scheduledAlarms().isEmpty(), "no registration may survive the cancellation")
    }

    /**
     * The creation of the PendingIntent fails: the failure is reported, not thrown, and it
     * leaves no registration and no record behind.
     */
    @Test
    @Config(shadows = [FailingPendingIntentShadow::class])
    fun aFailedCreationOfThePendingIntentLeavesNoUncontrolledState() {
        val id = "task-failed-creation"
        val scheduler = newScheduler(context)

        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn()),
                workerClassName = "com.example.NewWorker",
                inputJson = null,
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(
            ScheduleResult.REJECTED_OS_POLICY,
            result,
            "the failure of the creation must be reported as a result, not thrown out of the scheduler"
        )
        assertTrue(scheduledAlarms().isEmpty(), "no registration may survive the failed creation")
        assertNull(AlarmStore.find(context, id), "no record may survive the failed creation")
    }

    /**
     * The registration of the new alarm is refused: the rollback removes the record again,
     * so the store does not claim an alarm that AlarmManager does not hold.
     */
    @Test
    @Config(shadows = [FailingRegistrationShadow::class])
    fun aFailedRegistrationOfTheNewAlarmLeavesNoPhantomRecord() {
        val id = "task-failed-registration"
        val scheduler = newScheduler(context)

        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn()),
                workerClassName = "com.example.NewWorker",
                inputJson = null,
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result, "the refused alarm must be reported")
        assertTrue(scheduledAlarms().isEmpty(), "no registration may survive the refused registration")
        assertNull(
            AlarmStore.find(context, id),
            "the record of the refused alarm must be rolled back — the store must not claim an alarm"
        )
    }

    /**
     * The registration is refused **and** the rollback cannot cancel the registration: the
     * record survives, because the alarm may still be armed — and a record is recoverable,
     * the reconciliation restores the alarm at the next start of the app.
     */
    @Test
    @Config(shadows = [FailingRegistrationAndCancellationShadow::class])
    fun aFailedRollbackKeepsTheRecordSoThatTheReconciliationCanRestoreTheAlarm() {
        val id = "task-failed-rollback"
        val at = futureIn()
        val scheduler = newScheduler(context)

        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = at),
                workerClassName = "com.example.NewWorker",
                inputJson = null,
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result, "the refused alarm must be reported")
        assertTrue(scheduledAlarms().isEmpty(), "the registration itself was refused")
        assertNotNull(
            AlarmStore.find(context, id),
            "the record must survive a rollback that could not cancel the registration"
        )
    }

    // ---- the resources of an exact alarm -----------------------------------------------

    /**
     * An overdue alarm is dropped - but its registration has to be cancelled first.
     *
     * A registration that stayed armed would deliver a broadcast for an alarm whose
     * record is gone: the receiver would find no metadata for the task, and the task
     * would be lost. The overdue alarm must not fire - and it must not fire *broken*.
     */
    @Test
    fun anOverdueRegisteredAlarmMustBeCancelledBeforeItsRecordIsRemoved() {
        val id = "task-overdue-registered"
        val overdue = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)
        val record = metadata(id = id, atEpochMillis = overdue)
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, DefaultAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )
        assertEquals(1, scheduledAlarms().size, "precondition: exactly one registration")

        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(0, restored, "an overdue alarm is dropped, not restored")
        assertTrue(
            scheduledAlarms().isEmpty(),
            "the registration of the overdue alarm must be cancelled - it must not fire without its record"
        )
        assertNull(
            AlarmStore.find(context, id),
            "the record of the dropped alarm must be removed"
        )
    }

    /**
     * An overdue alarm whose registration cannot be cancelled keeps everything.
     *
     * The registration may still be armed, so the record - and the overflow file the
     * input of the alarm was spilled into - have to survive: an armed alarm without its
     * input is a broken alarm. The record is recoverable - the reconciliation restores
     * the alarm at the next start of the app.
     */
    @Test
    @Config(shadows = [FailingCancellationShadow::class])
    fun anOverdueAlarmWhoseRegistrationCannotBeCancelledKeepsItsRecordAndItsInput() {
        val id = "task-overdue-failed-cancel"
        val overdue = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)
        val record = metadata(id = id, atEpochMillis = overdue)
        persist(record)
        assertTrue(
            ExactAlarms.arm(context, record, DefaultAlarmReceiver::class.java),
            "precondition: the alarm is registered in AlarmManager"
        )
        val overflow = File(context.cacheDir, "kmp_input_overdue.json").apply { writeText("{}") }
        OverflowFileRegistry.register(context, id, overflow.absolutePath)

        FailingCancellationShadow.failNextCancellation = true
        val restored = ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)

        assertEquals(0, restored, "an overdue alarm is dropped, not restored")
        assertNotNull(
            AlarmStore.find(context, id),
            "the record must survive a cancellation that failed - the alarm may still be armed"
        )
        assertEquals(
            1,
            scheduledAlarms().size,
            "the registration must survive a cancellation that failed"
        )
        assertTrue(overflow.exists(), "the overflow file must survive a cancellation that failed")
        assertEquals(
            overflow.absolutePath,
            overflowPath(id),
            "the registry entry must survive a cancellation that failed"
        )
    }

    /**
     * A cancellation that failed keeps the overflow file of the task.
     *
     * The alarm may still be armed, and the receiver of an armed alarm reads its input
     * from that file: a file that was deleted anyway would leave the task without its
     * input.
     */
    @Test
    @Config(shadows = [FailingCancellationShadow::class])
    fun aFailedCancellationKeepsTheOverflowInputFile() {
        val id = "task-cancel-overflow"
        val scheduler = newScheduler(context)

        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn()),
                workerClassName = "com.example.MyWorker",
                inputJson = overflowingInput(),
                policy = ExistingPolicy.REPLACE
            )
        }
        assertEquals(ScheduleResult.ACCEPTED, result, "precondition: the alarm is scheduled")
        val overflow = requireNotNull(overflowPath(id)) {
            "precondition: the input of the alarm is spilled into a file"
        }
        assertTrue(File(overflow).exists(), "precondition: the overflow file exists")
        assertEquals(1, scheduledAlarms().size, "precondition: exactly one registration")

        FailingCancellationShadow.failNextCancellation = true
        scheduler.cancel(id)

        assertNotNull(
            AlarmStore.find(context, id),
            "the record must survive a failed cancellation - the alarm may still be armed"
        )
        assertEquals(
            1,
            scheduledAlarms().size,
            "the registration must survive a failed cancellation"
        )
        assertTrue(
            File(overflow).exists(),
            "the overflow file must survive a failed cancellation - an armed alarm needs its input"
        )
        assertEquals(
            overflow,
            overflowPath(id),
            "the registry entry must survive a failed cancellation"
        )
    }

    /**
     * The creation of the PendingIntent fails: the rollback releases the overflow file of
     * the refused alarm together with its record.
     */
    @Test
    @Config(shadows = [FailingPendingIntentShadow::class])
    fun aFailedPendingIntentCreationCleansUpOverflowAfterSuccessfulRollback() {
        val id = "task-failed-creation-overflow"
        val scheduler = newScheduler(context)

        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn()),
                workerClassName = "com.example.MyWorker",
                inputJson = overflowingInput(),
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result, "the failure must be reported")
        assertTrue(scheduledAlarms().isEmpty(), "no registration may survive the failed creation")
        assertNull(AlarmStore.find(context, id), "the record of the refused alarm must be rolled back")
        assertNull(
            overflowPath(id),
            "the registry entry of the refused alarm must be released - the file is orphaned otherwise"
        )
        assertTrue(
            context.cacheDir.listFiles { file -> file.name.startsWith("kmp_input_") }?.isEmpty() ?: true,
            "the overflow file of the refused alarm must be deleted"
        )
    }

    /**
     * The registration of the new alarm is refused: the rollback releases the overflow
     * file of the refused alarm together with its record.
     */
    @Test
    @Config(shadows = [FailingRegistrationShadow::class])
    fun aFailedRegistrationCleansUpOverflowAfterSuccessfulRollback() {
        val id = "task-failed-registration-overflow"
        val scheduler = newScheduler(context)

        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn()),
                workerClassName = "com.example.MyWorker",
                inputJson = overflowingInput(),
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result, "the refusal must be reported")
        assertTrue(scheduledAlarms().isEmpty(), "no registration may survive the refusal")
        assertNull(AlarmStore.find(context, id), "the record of the refused alarm must be rolled back")
        assertNull(
            overflowPath(id),
            "the registry entry of the refused alarm must be released - the file is orphaned otherwise"
        )
        assertTrue(
            context.cacheDir.listFiles { file -> file.name.startsWith("kmp_input_") }?.isEmpty() ?: true,
            "the overflow file of the refused alarm must be deleted"
        )
    }

    /**
     * The rollback could not cancel the registration: the record **and** the overflow file
     * of the refused alarm survive - the alarm may still be armed, and an armed alarm
     * without its input is a broken alarm.
     */
    @Test
    @Config(shadows = [FailingRegistrationAndCancellationShadow::class])
    fun aFailedRollbackPreservesOverflowForPotentiallyArmedAlarm() {
        val id = "task-failed-rollback-overflow"
        val scheduler = newScheduler(context)

        val result = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn()),
                workerClassName = "com.example.MyWorker",
                inputJson = overflowingInput(),
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result, "the refusal must be reported")
        assertNotNull(
            AlarmStore.find(context, id),
            "the record must survive a rollback that could not cancel the registration"
        )
        val overflow = requireNotNull(overflowPath(id)) {
            "the registry entry of the refused alarm must survive - the alarm may still be armed"
        }
        assertTrue(
            File(overflow).exists(),
            "the overflow file must survive a rollback that could not cancel the registration"
        )
    }

    /**
     * A replacement whose new input fits into the intent releases the overflow file of the
     * previous alarm: the previous registration is gone, so nothing can read that file
     * any more, and it must not stay bound to the task id.
     */
    @Test
    fun replacingLargeInputWithSmallInputDeletesPreviousOverflow() {
        val id = "task-replace-overflow"
        val scheduler = newScheduler(context)

        val scheduled = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn()),
                workerClassName = "com.example.MyWorker",
                inputJson = overflowingInput(),
                policy = ExistingPolicy.REPLACE
            )
        }
        assertEquals(ScheduleResult.ACCEPTED, scheduled, "precondition: the alarm is scheduled")
        val overflow = requireNotNull(overflowPath(id)) {
            "precondition: the input of the alarm is spilled into a file"
        }
        assertTrue(File(overflow).exists(), "precondition: the overflow file exists")

        val replaced = runBlocking {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.Exact(atEpochMillis = futureIn(hours = 5)),
                workerClassName = "com.example.MyWorker",
                inputJson = "{\"v\":2}",
                policy = ExistingPolicy.REPLACE
            )
        }

        assertEquals(ScheduleResult.ACCEPTED, replaced, "the replacement must be accepted")
        assertNull(
            overflowPath(id),
            "the registry entry of the previous alarm must be released - the file is orphaned otherwise"
        )
        assertFalse(
            File(overflow).exists(),
            "the overflow file of the previous alarm must be deleted - it is orphaned otherwise"
        )
        val intent = Shadows.shadowOf(scheduledAlarms().single().operation).savedIntent
        assertEquals(
            "{\"v\":2}",
            intent.getStringExtra(AlarmReceiver.EXTRA_INPUT_JSON),
            "the new alarm carries its input in the intent"
        )
    }
}
