@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class,
    dev.brewkits.kmpworkmanager.background.domain.AndroidOnly::class)

package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime as LegacyState
import dev.brewkits.kmpworkmanager.background.data.*
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.backend.BackendCapability.*
import dev.brewkits.kmpworkmanager.persistence.ExecutionHistoryStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import platform.Foundation.*
import kotlin.test.*

class IosBackendConformanceTest {
    private val factory = object : IosWorkerFactory {
        override fun createWorker(workerClassName: String): IosWorker? = null
    }

    @Test
    fun builtinInitializerExposesStrictCapabilities() = runTest {
        KmpWorkManager.initialize(factory)
        val runtime = KmpWorkManager.getInstance().runtime
        try {
            assertEquals("ios", runtime.backendDescriptor.id.value)
            assertEquals(Guarantee.BEST_EFFORT, runtime.backendCapabilities.supportFor(ONE_TIME)?.guarantee)
            assertEquals(BackendResult.Unsupported(EXACT_TIME), runtime.operations.enqueue(
                BackendTaskRequest("exact", TaskTrigger.Exact(1), "worker")))
            assertEquals(BackendResult.Unsupported(CONTENT_URI), runtime.operations.enqueue(
                BackendTaskRequest("uri", TaskTrigger.ContentUri("content://test"), "worker")))
            assertEquals(BackendResult.Unsupported(DEVICE_IDLE), runtime.operations.enqueue(
                BackendTaskRequest("idle", TaskTrigger.OneTime(), "worker", constraints = Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE)))))
            assertFailsWith<UnsupportedBackendCapabilityException> { runtime.scheduler.cancelAll() }
        } finally { runtime.close() }
        assertFalse(KmpWorkManager.isInitialized())
    }

    @Test
    fun schedulesPersistAndExposeStateQueryAndCancellation() = runTest {
        withBackend { runtime, storage, directory ->
            val operations = runtime.operations
            val now = (NSDate().timeIntervalSince1970 * 1000).toLong()
            val request = BackendTaskRequest("one-time", TaskTrigger.OneTime(), "worker",
                constraints = Constraints(requiresNetwork = true, requiresUnmeteredNetwork = true,
                    requiresCharging = true, isHeavyTask = true, systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW)),
                tags = setOf("session"), deadlineEpochMillis = now + 60_000)
            assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(request))
            val metadata = assertNotNull(storage.loadTaskMetadata(request.id, periodic = false))
            assertEquals("true", metadata["requiresNetwork"])
            assertEquals("true", metadata["requiresCharging"])
            assertEquals("true", metadata[DynamicTaskDispatcher.META_REQUIRES_UNMETERED_NETWORK])
            assertEquals("true", metadata[DynamicTaskDispatcher.META_REQUIRES_BATTERY_NOT_LOW])
            assertEquals(request.deadlineEpochMillis.toString(), metadata[DynamicTaskDispatcher.META_DEADLINE_MS])
            assertTrue(storage.isTaskInDynamicQueue(request.id))
            assertEquals(TaskState.Enqueued, operations.observeTaskState(request.id).valueOrThrow().first())
            assertEquals(listOf(QueriedTask(request.id, TaskState.Enqueued)), operations.queryTasks(
                BackendTaskQuery(tags = setOf("session"), workerKeys = setOf("worker"))).valueOrThrow())

            assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(BackendTaskRequest(
                "periodic", TaskTrigger.Periodic(900_000), "periodic-worker")))
            assertEquals("900000", storage.loadTaskMetadata("periodic", periodic = true)?.get("intervalMs"))
            assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueue(BackendTaskRequest(
                "window", TaskTrigger.Windowed(now, now + 60_000), "window-worker")))
            // Opening another storage instance simulates recovery of durable metadata/queue.
            val recovered = IosFileStorage(config = IosFileStorageConfig(isTestMode = true), baseDirectory = directory)
            try {
                assertEquals("worker", recovered.loadTaskMetadata(request.id, periodic = false)?.get("workerClassName"))
                assertTrue(recovered.isTaskInDynamicQueue(request.id))
            } finally { recovered.close() }

            assertEquals(BackendResult.Success(Unit), operations.cancelByTag("session"))
            awaitRemoval { storage.loadTaskMetadata(request.id, periodic = false) == null }
            assertEquals(BackendResult.Success(Unit), operations.cancelByWorkerKey("periodic-worker"))
            awaitRemoval { storage.loadTaskMetadata("periodic", periodic = true) == null }
            assertEquals(BackendResult.Success(Unit), operations.cancel("window"))
            assertNull(storage.loadTaskMetadata("window", periodic = false))
            assertIs<BackendResult.Unsupported>(operations.enqueue(request.copy(trigger = TaskTrigger.Periodic(900_000))))
        }
    }

    @Test
    fun chainRegistrationProgressAndHistory() = runTest {
        withBackend { runtime, storage, directory ->
            val operations = runtime.operations
            val step = TaskRequest("worker", tags = setOf("chain-tag"))
            val request = BackendChainRequest("chain", listOf(listOf(step), listOf(step)))
            assertIs<BackendResult.Success<ScheduleReceipt>>(operations.enqueueChain(request))
            assertTrue(storage.chainExists("chain"))
            assertEquals(2, storage.loadChainDefinition("chain")?.size)
            val progress = ChainProgress(chainId = "chain", totalSteps = 2, completedSteps = listOf(0))
            storage.saveChainProgress(progress)
            assertEquals(BackendResult.Success(Unit), operations.flushPendingProgress())
            val reopened = IosFileStorage(config = IosFileStorageConfig(isTestMode = true), baseDirectory = directory)
            try { assertEquals(listOf(0), reopened.loadChainProgress("chain")?.completedSteps) }
            finally { reopened.close() }
            assertIs<BackendResult.Unsupported>(operations.cancel("chain"))
            assertEquals(BackendResult.Success(Unit), operations.cancelByTag("chain-tag"))
            awaitRemoval { !storage.chainExists("chain") }
            val now = (NSDate().timeIntervalSince1970 * 1000).toLong()
            val record = ExecutionRecord("record", "chain", ExecutionStatus.SUCCESS, now, now, 0, 2, 2, platform = "ios")
            LegacyState.executionHistoryStore?.save(record)
            assertEquals(listOf(record), operations.getExecutionHistory(10).valueOrThrow())
            assertEquals(BackendResult.Success(Unit), operations.clearExecutionHistory())
            assertTrue(operations.getExecutionHistory(10).valueOrThrow().isEmpty())
        }
    }

    // Native file I/O runs on real dispatchers; use a real clock for asynchronous cancellation.
    private suspend fun awaitRemoval(removed: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(5_000) { while (!removed()) delay(10) }
    }

    private suspend fun withBackend(block: suspend (KmpWorkManagerRuntime, IosFileStorage, NSURL) -> Unit) =
        withContext(Dispatchers.Default) {
            val directory = NSURL.fileURLWithPath(NSTemporaryDirectory() + "spi-" + NSUUID.UUID().UUIDString())
            NSFileManager.defaultManager.createDirectoryAtURL(directory, true, null, null)
            val storage = IosFileStorage(config = IosFileStorageConfig(isTestMode = true), baseDirectory = directory)
            val native = NativeTaskScheduler(fileStorage = storage)
            val history = mutableListOf<ExecutionRecord>()
            LegacyState.setHistoryStore(object : ExecutionHistoryStore {
                override suspend fun save(record: ExecutionRecord) { history.add(record) }
                override suspend fun getRecords(limit: Int) = history.take(limit)
                override suspend fun clear() { history.clear() }
            })
            val backend = NativeSchedulerBackend(
                BackendDescriptor(BackendId("ios"), "iOS", BACKEND_SPI_MAJOR), iosBackendCapabilities,
                schedulerProvider = { native }, onClose = { native.close(); storage.close() },
                taskLimitation = { iosTaskLimitation(it) }, chainLimitation = ::iosChainLimitation,
                cancelLimitation = { if (storage.chainExists(it)) BackendResult.Unsupported(TASK_CANCELLATION) else null }
            )
            val runtime = KmpWorkManagerRuntime.create(backend, factory)
            try { block(runtime, storage, directory) }
            finally {
                runtime.close()
                LegacyState.clearHistoryStore()
                NSFileManager.defaultManager.removeItemAtURL(directory, error = null)
            }
        }
}
