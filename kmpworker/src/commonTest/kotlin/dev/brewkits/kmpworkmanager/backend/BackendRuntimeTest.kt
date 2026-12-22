package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.persistence.StoredEvent
import dev.brewkits.kmpworkmanager.backend.BackendCapability.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BackendRuntimeTest {
    private open class TestBackend(
        var result: BackendResult<ScheduleReceipt> = BackendResult.Success(ScheduleReceipt("task")),
        major: Int = BACKEND_SPI_MAJOR,
        supported: Set<BackendCapability> = setOf(ONE_TIME)
    ) : PlatformBackend {
        override val descriptor = BackendDescriptor(BackendId("test"), "Test", major)
        override val capabilities = BackendCapabilities(supported.map { CapabilitySupport(it, Guarantee.BEST_EFFORT) }.toSet())
        lateinit var context: BackendContext
        var starts = 0
        var closes = 0
        var enqueues = 0
        var lastRequest: BackendTaskRequest? = null

        override fun start(context: BackendContext) {
            starts++
            this.context = context
        }
        override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
            enqueues++
            lastRequest = request
            return result
        }
        override suspend fun close() { closes++ }
    }

    private val emptyFactory = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = null
    }
    private val request = BackendTaskRequest("task", TaskTrigger.OneTime(), "worker")

    @Test
    fun incompatibleMajorIsRejectedBeforeStart() = runTest {
        val backend = TestBackend(major = BACKEND_SPI_MAJOR + 1)
        assertFailsWith<IllegalArgumentException> { KmpWorkManagerRuntime.create(backend, emptyFactory) }
        assertEquals(0, backend.starts)
        assertEquals(0, backend.closes)
    }

    @Test
    fun duplicateCapabilityDeclarationsAreRejected() {
        assertFailsWith<IllegalArgumentException> {
            BackendCapabilities(setOf(CapabilitySupport(ONE_TIME, Guarantee.BEST_EFFORT), CapabilitySupport(ONE_TIME, Guarantee.GUARANTEED)))
        }
    }

    @Test
    fun backendCanResumeDurableWorkDuringStart() = runTest {
        val workerFactory = object : WorkerFactory {
            override fun createWorker(workerClassName: String) = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) = WorkerResult.Success(input)
            }
        }
        val backend = object : TestBackend() {
            override fun start(context: BackendContext) {
                super.start(context)
                runBlocking {
                    assertEquals(WorkerResult.Success("recovered"), context.executionHost.execute(
                        BackendExecutionRequest("old-task", "worker", "recovered")))
                }
            }
        }
        val runtime = KmpWorkManagerRuntime.create(backend, workerFactory)
        try {
            assertEquals("recovered", runtime.completionEvents.replayCache.single().message)
        } finally { runtime.close() }
    }

    @Test
    fun failedStartClosesPartialResourcesAndPreservesFailure() = runTest {
        val failure = IllegalStateException("start failed")
        val backend = object : TestBackend() {
            override fun start(context: BackendContext) {
                super.start(context)
                throw failure
            }
            override suspend fun close() {
                super.close()
                throw IllegalStateException("close failed")
            }
        }
        assertSame(failure, assertFailsWith<IllegalStateException> { KmpWorkManagerRuntime.create(backend, emptyFactory) })
        assertEquals(1, backend.closes)
        assertEquals("close failed", failure.suppressedExceptions.single().message)
    }

    @Test
    fun missingCapabilityPreventsBackendInvocationAndFacadeThrows() = runTest {
        val backend = TestBackend()
        val runtime = KmpWorkManagerRuntime.create(backend, emptyFactory)
        try {
            assertEquals(BackendResult.Unsupported(PERIODIC), runtime.operations.enqueue(request.copy(trigger = TaskTrigger.Periodic(900_000))))
            assertEquals(BackendResult.Unsupported(NETWORK_CONSTRAINTS), runtime.operations.enqueue(request.copy(constraints = Constraints(requiresNetwork = true))))
            assertEquals(BackendResult.Unsupported(TASK_TAGS), runtime.operations.enqueue(request.copy(tags = setOf("tag"))))
            assertEquals(0, backend.enqueues)
            assertEquals(BackendResult.Unsupported(TAG_CANCELLATION), runtime.operations.cancelByTag("tag"))
            assertEquals(BackendResult.Unsupported(TASK_QUERY), runtime.operations.queryTasks(BackendTaskQuery()))
            assertEquals(BackendResult.Unsupported(TASK_STATE_OBSERVATION), runtime.operations.observeTaskState("task"))
            assertEquals(BackendResult.Unsupported(TASK_CHAINS), runtime.operations.enqueueChain(BackendChainRequest("chain", listOf(listOf(TaskRequest("worker"))))))
            assertFailsWith<UnsupportedBackendCapabilityException> { runtime.scheduler.cancelByTag("tag") }
            assertFailsWith<UnsupportedBackendCapabilityException> { runtime.scheduler.queryTasks() }
            assertFailsWith<UnsupportedBackendCapabilityException> { runtime.scheduler.observeTaskState("task") }
            assertFailsWith<UnsupportedBackendCapabilityException> { runtime.scheduler.beginWith(TaskRequest("worker")) }
            assertFailsWith<UnsupportedBackendCapabilityException> { runtime.scheduler.flushPendingProgress() }
        } finally { runtime.close() }
    }

    @Test
    fun declaredButUnimplementedOperationStillReturnsUnsupported() = runTest {
        val runtime = KmpWorkManagerRuntime.create(TestBackend(supported = setOf(TASK_QUERY)), emptyFactory)
        try {
            assertEquals(BackendResult.Unsupported(TASK_QUERY), runtime.operations.queryTasks(BackendTaskQuery()))
        } finally { runtime.close() }
    }

    @Test
    fun receiptRejectionFailureAndUnsupportedAreDistinct() = runTest {
        val backend = TestBackend()
        val runtime = KmpWorkManagerRuntime.create(backend, emptyFactory)
        try {
            assertEquals(ScheduleResult.ACCEPTED, runtime.scheduler.enqueue("task", request.trigger, "worker", inputJson = "input"))
            assertEquals(request.copy(inputJson = "input"), backend.lastRequest)
            backend.result = BackendResult.Rejected(RejectionReason.QUOTA)
            assertEquals(ScheduleResult.THROTTLED, runtime.scheduler.enqueue("task", request.trigger, "worker"))
            backend.result = BackendResult.Unsupported(ONE_TIME)
            assertFailsWith<UnsupportedBackendCapabilityException> { runtime.scheduler.enqueue("task", request.trigger, "worker") }
            val failure = IllegalStateException("I/O")
            backend.result = BackendResult.Failure(failure, retryable = true)
            assertEquals(backend.result, runtime.operations.enqueue(request))
            assertSame(failure, assertFailsWith<IllegalStateException> { runtime.scheduler.enqueue("task", request.trigger, "worker") })
        } finally { runtime.close() }
    }

    @Test
    fun closeIsIdempotentAndRejectsNewOperationsAndCallbacks() = runTest {
        val backend = TestBackend()
        val runtime = KmpWorkManagerRuntime.create(backend, emptyFactory)
        coroutineScope {
            repeat(5) { launch { runtime.close() } }
        }
        assertEquals(1, backend.starts)
        assertEquals(1, backend.closes)
        assertEquals(BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY), runtime.operations.enqueue(request))
        assertIs<WorkerResult.Failure>(backend.context.executionHost.execute(BackendExecutionRequest("task", "worker")))
        assertEquals(0, backend.enqueues)
    }

    @Test
    fun workerAndEventsBelongToTheRuntimeAndCloseStopsOnlyItsWork() = runTest {
        var firstClosed = 0
        var secondClosed = 0
        val entered = CompletableDeferred<Unit>()
        val firstBackend = TestBackend()
        val secondBackend = TestBackend()
        val firstFactory = object : WorkerFactory {
            override fun createWorker(workerClassName: String) = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                override fun close() { firstClosed++ }
            }
        }
        val secondFactory = object : WorkerFactory {
            override fun createWorker(workerClassName: String) = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    env.progressListener?.onProgressUpdate(WorkerProgress(50, "half"))
                    return WorkerResult.Success(input)
                }
                override fun close() { secondClosed++ }
            }
        }
        val first = KmpWorkManagerRuntime.create(firstBackend, firstFactory)
        val second = KmpWorkManagerRuntime.create(secondBackend, secondFactory)
        try {
            val work = async { firstBackend.context.executionHost.execute(BackendExecutionRequest("task", "worker")) }
            entered.await()
            first.close()
            assertFailsWith<CancellationException> { work.await() }
            assertEquals(1, firstClosed)
            assertEquals(0, secondBackend.closes)
            assertEquals(WorkerResult.Success("hello"), secondBackend.context.executionHost.execute(BackendExecutionRequest("task", "worker", "hello")))
            assertEquals(1, secondClosed)
            assertEquals("hello", second.completionEvents.replayCache.single().message)
            assertEquals("task", second.progressEvents.replayCache.single().taskId)
            assertTrue(first.completionEvents.replayCache.isEmpty())
            assertTrue(first.progressEvents.replayCache.isEmpty())
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun legacySuspendEventHelpersRouteToTheWorkerRuntimeAndReplayIsScoped() = runTest {
        val backend = TestBackend()
        val otherBackend = TestBackend()
        val savedEvents = mutableListOf<StoredEvent>()
        val store = object : EventStore {
            override suspend fun saveEvent(event: TaskCompletionEvent): String {
                val id = savedEvents.size.toString()
                savedEvents += StoredEvent(id, event, 0L)
                return id
            }
            override suspend fun getUnconsumedEvents() = savedEvents.toList()
            override suspend fun markEventConsumed(eventId: String) = Unit
            override suspend fun clearOldEvents(olderThanMs: Long) = 0
            override suspend fun clearAll() { savedEvents.clear() }
            override suspend fun getEventCount() = savedEvents.size
        }
        val workerFactory = object : WorkerFactory {
            override fun createWorker(workerClassName: String) = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    TaskEventManager.emit(TaskCompletionEvent("manual", true, "manual event"))
                    TaskProgressBus.emit(TaskProgressEvent("scoped", "manual", WorkerProgress(25, "working")))
                    return WorkerResult.Success("done")
                }
            }
        }
        val runtime = KmpWorkManagerRuntime.create(backend, workerFactory, eventStore = store)
        val other = KmpWorkManagerRuntime.create(otherBackend, emptyFactory)
        try {
            backend.context.executionHost.execute(BackendExecutionRequest("scoped", "worker"))
            assertEquals(listOf("manual event", "done"), savedEvents.map { it.event.message })
            assertEquals("scoped", runtime.progressEvents.replayCache.single().taskId)
            assertTrue(other.completionEvents.replayCache.isEmpty())
            assertTrue(other.progressEvents.replayCache.isEmpty())
            assertEquals(2, runtime.syncEvents(store))
            assertEquals("done", runtime.completionEvents.replayCache.single().message)
            assertTrue(other.completionEvents.replayCache.isEmpty())
        } finally {
            runtime.close()
            other.close()
        }
    }

    @Test
    fun observationIsCancelledWithRuntime() = runTest {
        val entered = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val backend = object : TestBackend(supported = setOf(TASK_STATE_OBSERVATION)) {
            override fun observeTaskState(id: String): BackendResult<Flow<TaskState>> = BackendResult.Success(flow {
                try {
                    emit(TaskState.Enqueued)
                    entered.complete(Unit)
                    awaitCancellation()
                } finally { ended.complete(Unit) }
            })
        }
        val runtime = KmpWorkManagerRuntime.create(backend, emptyFactory)
        val listener = launch { runtime.scheduler.observeTaskState("task").collect() }
        entered.await()
        runtime.close()
        ended.await()
        listener.join()
        assertTrue(listener.isCompleted)
    }
}
