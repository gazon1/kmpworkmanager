@file:OptIn(dev.brewkits.kmpworkmanager.background.domain.AndroidOnly::class)

package dev.brewkits.kmpworkmanager.backend

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.NetworkType
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.KmpWorkManagerAndroid
import dev.brewkits.kmpworkmanager.background.data.AlarmBootReceiver
import dev.brewkits.kmpworkmanager.background.data.AlarmStore
import dev.brewkits.kmpworkmanager.background.data.DefaultAlarmReceiver
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.backend.BackendCapability.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidBackendConformanceTest {
    private lateinit var context: Context
    private lateinit var runtime: KmpWorkManagerRuntime
    private val operations get() = runtime.operations
    private val nativeManager get() = WorkManager.getInstance(context)
    private val pending = Constraints(requiresCharging = true)

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        KmpWorkManager.initialize(context, object : AndroidWorkerFactory {
            override fun createWorker(workerClassName: String): AndroidWorker? = null
        })
        runtime = KmpWorkManager.getInstance().runtime
    }

    @AfterTest
    fun teardown() { KmpWorkManager.shutdown() }

    @Test
    fun nativeSchedulesConstraintsStateTagsQueryAndCancellation() = runTest {
        assertEquals("android", runtime.backendDescriptor.id.value)
        val request = BackendTaskRequest("conformance", TaskTrigger.OneTime(60_000), "worker",
            constraints = Constraints(requiresNetwork = true, requiresUnmeteredNetwork = true,
                requiresCharging = true, systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW, SystemConstraint.ALLOW_LOW_STORAGE)),
            tags = setOf("session"), deadlineEpochMillis = System.currentTimeMillis() + 120_000)
        assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(request))
        val info = nativeManager.getWorkInfosForUniqueWork(request.id).await().single()
        assertTrue("user-session" in info.tags)
        assertTrue("worker-worker" in info.tags)
        assertEquals(NetworkType.UNMETERED, info.constraints.requiredNetworkType)
        assertTrue(info.constraints.requiresCharging())
        assertFalse(info.constraints.requiresDeviceIdle())
        assertEquals(BackendResult.Unsupported(DEVICE_IDLE), operations.enqueue(request.copy(
            constraints = request.constraints.copy(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE)))))
        assertTrue(info.constraints.requiresBatteryNotLow())
        assertFalse(info.constraints.requiresStorageNotLow())
        assertEquals(TaskState.Enqueued, operations.observeTaskState(request.id).valueOrThrow().first())
        assertEquals(listOf(QueriedTask(request.id, TaskState.Enqueued)),
            operations.queryTasks(BackendTaskQuery(tags = setOf("session"), workerKeys = setOf("worker"))).valueOrThrow())
        assertEquals(BackendResult.Success(Unit), operations.cancelByTag("session"))
        assertEquals(TaskState.Cancelled, operations.observeTaskState(request.id).valueOrThrow().first())
        assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(request.copy(id = "by-worker", tags = emptySet())))
        assertEquals(BackendResult.Success(Unit), operations.cancelByWorkerKey("worker"))
        assertEquals(TaskState.Cancelled, operations.observeTaskState("by-worker").valueOrThrow().first())
        assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(request.copy(id = "by-id")))
        assertEquals(BackendResult.Success(Unit), operations.cancel("by-id"))
        assertEquals(TaskState.Cancelled, operations.observeTaskState("by-id").valueOrThrow().first())
    }

    @Test
    fun periodicWindowContentUriChainAndRecoveryRegistration() = runTest {
        val now = System.currentTimeMillis()
        val requests = listOf(
            BackendTaskRequest("periodic", TaskTrigger.Periodic(900_000, flexMs = 300_000), "worker", constraints = pending),
            BackendTaskRequest("window", TaskTrigger.Windowed(now + 60_000, now + 120_000), "worker", constraints = pending),
            BackendTaskRequest("uri", TaskTrigger.ContentUri("content://test/changes"), "worker", constraints = pending)
        )
        for (request in requests) assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(request))
        assertEquals(300_000L, nativeManager.getWorkInfosForUniqueWork("periodic").await().single().periodicityInfo?.flexIntervalMillis)
        assertTrue(nativeManager.getWorkInfosForUniqueWork("uri").await().single().constraints.hasContentUriTriggers())
        assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(
            BackendTaskRequest("network", TaskTrigger.OneTime(), "worker", constraints = Constraints(requiresNetwork = true))))
        assertEquals(NetworkType.CONNECTED, nativeManager.getWorkInfosForUniqueWork("network").await().single().constraints.requiredNetworkType)
        val step = TaskRequest("worker", constraints = pending)
        assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueueChain(BackendChainRequest("chain", listOf(listOf(step), listOf(step)))))
        assertEquals(2, nativeManager.getWorkInfosForUniqueWork("chain").await().size)
        assertEquals(BackendResult.Rejected(RejectionReason.DEADLINE_ALREADY_PASSED), operations.enqueue(
            BackendTaskRequest("expired", TaskTrigger.Windowed(now - 1000, now - 1), "worker")))
        val ids = operations.queryTasks(BackendTaskQuery()).valueOrThrow().map { it.id }.toSet()
        assertTrue(ids.containsAll(setOf("periodic", "window", "uri", "chain")))
        runtime.close()
        assertFalse(KmpWorkManager.isInitialized())
        // Closing registration leaves native persisted work available on the next init.
        assertTrue(nativeManager.getWorkInfosForUniqueWork("periodic").await().isNotEmpty())
    }

    @Test
    fun exactAlarmRegistrationBootRestoreAndExplicitLimitations() = runTest {
        val request = BackendTaskRequest("alarm", TaskTrigger.Exact(System.currentTimeMillis() + 120_000), "worker",
            constraints = Constraints(allowWhileIdle = true), inputJson = "payload")
        assertEquals(BackendResult.Unsupported(TASK_TAGS, "Exact alarms bypass WorkManager constraints, tags and deadlines"),
            operations.enqueue(request.copy(tags = setOf("tag"))))
        assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(request))
        assertEquals("payload", AlarmStore.getFutureAlarms(context).single { it.id == "alarm" }.inputJson)
        assertIs<BackendResult.Unsupported>(operations.observeTaskState("alarm"))
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val alarm = assertNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())
        alarmManager.cancel(alarm.operation)
        assertNull(shadowOf(alarmManager).peekNextScheduledAlarm())
        object : AlarmBootReceiver() {
            override fun getAlarmReceiverClass() = DefaultAlarmReceiver::class.java
        }.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())
        assertEquals(BackendResult.Success(Unit), operations.cancel("alarm"))
        assertTrue(AlarmStore.getFutureAlarms(context).none { it.id == "alarm" })
        assertEquals(BackendResult.Unsupported(CHAIN_PROGRESS), operations.flushPendingProgress())
        assertEquals(BackendResult.Unsupported(ALL_TASK_CANCELLATION), operations.cancelAll())
    }

    @Test
    fun historyUsesTheRegistryStore() = runTest {
        val store = KmpWorkManagerAndroid.requireRegistry().executionHistoryStore
        val now = System.currentTimeMillis()
        val record = ExecutionRecord("record", "history", ExecutionStatus.SUCCESS, now - 1, now, 1, 1, 1, platform = "android")
        store.save(record)
        assertTrue(record in operations.getExecutionHistory(10).valueOrThrow())
        assertEquals(BackendResult.Success(Unit), operations.clearExecutionHistory())
        assertTrue(operations.getExecutionHistory(10).valueOrThrow().isEmpty())
    }
}
