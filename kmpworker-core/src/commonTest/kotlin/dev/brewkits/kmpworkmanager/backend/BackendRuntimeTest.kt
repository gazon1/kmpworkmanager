package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.persistence.StoredEvent
import dev.brewkits.kmpworkmanager.backend.BackendCapability.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
        assertFailsWith<IllegalArgumentException> { BackendRuntime.create(backend, emptyFactory) }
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
        val runtime = BackendRuntime.create(backend, workerFactory)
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
        assertSame(failure, assertFailsWith<IllegalStateException> { BackendRuntime.create(backend, emptyFactory) })
        assertEquals(1, backend.closes)
        assertEquals("close failed", failure.suppressedExceptions.single().message)
    }

    @Test
    fun configurationAndLoggerAreInjectedIntoRuntime() = runTest {
        val backend = TestBackend()
        val configuration = BackendConfiguration(minBatteryLevelPercent = 20)
        val messages = mutableListOf<String>()
        val logger = BackendLogger { _, _, message, _ -> messages += message }
        val store = RecordingEventStore()
        val factory = object : WorkerFactory {
            override fun createWorker(workerClassName: String) = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) = WorkerResult.Success("done")
            }
        }

        val runtime = BackendRuntime.create(backend, factory, configuration, logger, store)
        try {
            assertEquals(configuration, backend.context.configuration)
            assertSame(logger, backend.context.logger)
            assertEquals(
                WorkerResult.Success("done"),
                backend.context.executionHost.execute(BackendExecutionRequest("task", "worker"))
            )
            assertEquals(1, messages.size)
            assertTrue(messages.single().contains("Saved event"))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun missingCapabilityPreventsBackendInvocation() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(BackendResult.Unsupported(PERIODIC), runtime.operations.enqueue(request.copy(trigger = TaskTrigger.Periodic(900_000))))
            assertEquals(BackendResult.Unsupported(NETWORK_CONSTRAINTS), runtime.operations.enqueue(request.copy(constraints = Constraints(requiresNetwork = true))))
            assertEquals(BackendResult.Unsupported(TASK_TAGS), runtime.operations.enqueue(request.copy(tags = setOf("tag"))))
            assertEquals(0, backend.enqueues)
            assertEquals(BackendResult.Unsupported(TAG_CANCELLATION), runtime.operations.cancelByTag("tag"))
            assertEquals(BackendResult.Unsupported(TASK_QUERY), runtime.operations.queryTasks(BackendTaskQuery()))
            assertEquals(BackendResult.Unsupported(TASK_STATE_OBSERVATION), runtime.operations.observeTaskState("task"))
            assertEquals(BackendResult.Unsupported(TASK_CHAINS), runtime.operations.enqueueChain(BackendChainRequest("chain", listOf(listOf(TaskRequest("worker"))))))
        } finally { runtime.close() }
    }

    @Test
    fun declaredButUnimplementedOperationStillReturnsUnsupported() = runTest {
        val runtime = BackendRuntime.create(TestBackend(supported = setOf(TASK_QUERY)), emptyFactory)
        try {
            assertEquals(BackendResult.Unsupported(TASK_QUERY), runtime.operations.queryTasks(BackendTaskQuery()))
        } finally { runtime.close() }
    }

    @Test
    fun receiptRejectionFailureAndUnsupportedAreDistinct() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(BackendResult.Success(ScheduleReceipt("task")), runtime.operations.enqueue(request.copy(inputJson = "input")))
            assertEquals(request.copy(inputJson = "input"), backend.lastRequest)
            backend.result = BackendResult.Rejected(RejectionReason.QUOTA)
            assertEquals(backend.result, runtime.operations.enqueue(request))
            backend.result = BackendResult.Unsupported(ONE_TIME)
            assertEquals(backend.result, runtime.operations.enqueue(request))
            val failure = IllegalStateException("I/O")
            backend.result = BackendResult.Failure(failure, retryable = true)
            assertEquals(backend.result, runtime.operations.enqueue(request))
        } finally { runtime.close() }
    }

    @Test
    fun backendExceptionsBecomeFailureAndCancellationPropagates() = runTest {
        val original = IllegalStateException("backend operation failed")
        var thrown: Exception = original
        val backend = object : TestBackend(supported = setOf(ONE_TIME, TASK_CANCELLATION)) {
            override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> =
                throw thrown

            override fun cancel(id: String): BackendResult<Unit> = throw thrown
        }
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(BackendResult.Failure(original), runtime.operations.enqueue(request))
            assertEquals(BackendResult.Failure(original), runtime.operations.cancel("task"))

            thrown = CancellationException("backend cancelled")
            assertFailsWith<CancellationException> { runtime.operations.enqueue(request) }
            assertFailsWith<CancellationException> { runtime.operations.cancel("task") }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun closeIsIdempotentAndRejectsNewOperationsAndCallbacks() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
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
        val first = BackendRuntime.create(firstBackend, firstFactory)
        val second = BackendRuntime.create(secondBackend, secondFactory)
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
        val runtime = BackendRuntime.create(backend, workerFactory, eventStore = store)
        val other = BackendRuntime.create(otherBackend, emptyFactory)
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
    fun successfulWorkerPublishesAndPersistsOneCompletion() = runTest {
        val data = buildJsonObject { put("value", 42) }
        val result = WorkerResult.Success("done", data)
        assertWorkerCompletion(
            expectedResult = result,
            expectedEvent = TaskCompletionEvent("worker", true, "done", data),
            work = { result }
        )
    }

    @Test
    fun terminalFailurePublishesAndPersistsOneCompletion() = runTest {
        val result = WorkerResult.Failure("failed")
        assertWorkerCompletion(result, TaskCompletionEvent("worker", false, "failed"), work = { result })
    }

    @Test
    fun retryableFailureDoesNotPublishTerminalCompletion() = runTest {
        val result = WorkerResult.Failure("retry", shouldRetry = true)
        assertWorkerCompletion(result, expectedEvent = null, work = { result })
    }

    @Test
    fun explicitRetryDoesNotPublishTerminalCompletion() = runTest {
        val result = WorkerResult.Retry("retry")
        assertWorkerCompletion(result, expectedEvent = null, work = { result })
    }

    @Test
    fun thrownWorkerExceptionPublishesAndPersistsOneFailure() = runTest {
        assertWorkerCompletion(
            WorkerResult.Failure("execution failed"),
            TaskCompletionEvent("worker", false, "execution failed"),
            work = { throw IllegalStateException("execution failed") }
        )
    }

    @Test
    fun missingWorkerPublishesAndPersistsOneFailure() = runTest {
        val message = "Worker not registered: worker"
        assertWorkerCompletion(WorkerResult.Failure(message), TaskCompletionEvent("worker", false, message))
    }

    @Test
    fun factoryExceptionPublishesAndPersistsOneFailure() = runTest {
        assertWorkerCompletion(
            WorkerResult.Failure("factory failed"),
            TaskCompletionEvent("worker", false, "factory failed"),
            factoryFailure = IllegalStateException("factory failed")
        )
    }

    @Test
    fun closeExceptionAfterSuccessPublishesOnlyOneFailure() = runTest {
        assertWorkerCompletion(
            WorkerResult.Failure("close failed"),
            TaskCompletionEvent("worker", false, "close failed"),
            closeFailure = IllegalStateException("close failed"),
            work = { WorkerResult.Success("done") }
        )
    }

    @Test
    fun closeExceptionPreservesThrownExecutionFailure() = runTest {
        assertWorkerCompletion(
            WorkerResult.Failure("execution failed"),
            TaskCompletionEvent("worker", false, "execution failed"),
            closeFailure = IllegalStateException("close failed"),
            work = { throw IllegalStateException("execution failed") }
        )
    }

    @Test
    fun closeExceptionPreservesReturnedTerminalFailure() = runTest {
        val result = WorkerResult.Failure("execution failed")
        assertWorkerCompletion(
            result,
            TaskCompletionEvent("worker", false, "execution failed"),
            closeFailure = IllegalStateException("close failed"),
            work = { result }
        )
    }

    @Test
    fun closeExceptionPreservesRetryableFailureWithoutTerminalEvent() = runTest {
        val result = WorkerResult.Failure("retry", shouldRetry = true)
        assertWorkerCompletion(
            result, expectedEvent = null, closeFailure = IllegalStateException("close failed"), work = { result }
        )
    }

    @Test
    fun cancellationExceptionSurvivesCloseFailureWithoutCompletion() = runTest {
        assertWorkerCompletion(
            expectedResult = null,
            expectedEvent = null,
            closeFailure = IllegalStateException("close failed"),
            work = { throw CancellationException("worker cancelled") }
        )
    }

    @Test
    fun cancelledCoroutineCannotPublishSuccessEvenIfWorkerReturnsIt() = runTest {
        assertWorkerCompletion(expectedResult = null, expectedEvent = null, work = {
            currentCoroutineContext().cancel()
            WorkerResult.Success("done")
        })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun callerCancellationClosesWorkerExactlyOnceWithoutCompletion() = runTest {
        val backend = TestBackend()
        val entered = CompletableDeferred<Unit>()
        val store = RecordingEventStore()
        var closes = 0
        val factory = object : WorkerFactory {
            override fun createWorker(workerClassName: String) = object : Worker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                override fun close() { closes++ }
            }
        }
        val runtime = BackendRuntime.create(backend, factory, eventStore = store)
        val observed = mutableListOf<TaskCompletionEvent>()
        val observer = backgroundScope.launch { runtime.completionEvents.collect { observed.add(it) } }
        try {
            runCurrent()
            val execution = async { backend.context.executionHost.execute(BackendExecutionRequest("task", "worker")) }
            entered.await()
            execution.cancelAndJoin()
            assertFailsWith<CancellationException> { execution.await() }
            runCurrent()
            assertEquals(1, closes)
            assertTrue(observed.isEmpty())
            assertTrue(store.getUnconsumedEvents().isEmpty())
        } finally {
            runtime.close()
            observer.cancelAndJoin()
        }
        assertEquals(1, closes)
    }

    // A live collector and a per-runtime store both count events, unlike replayCache (size one).
    // A null expected result denotes propagated cancellation, and null work an unregistered worker.
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.assertWorkerCompletion(
        expectedResult: WorkerResult?,
        expectedEvent: TaskCompletionEvent?,
        closeFailure: Exception? = null,
        factoryFailure: Exception? = null,
        work: (suspend () -> WorkerResult)? = null
    ) {
        val backend = TestBackend()
        val store = RecordingEventStore()
        var closes = 0
        val factory = object : WorkerFactory {
            override fun createWorker(workerClassName: String): Worker? {
                factoryFailure?.let { throw it }
                val execute = work ?: return null
                return object : Worker {
                    override suspend fun doWork(input: String?, env: WorkerEnvironment) = execute()
                    override fun close() {
                        closes++
                        closeFailure?.let { throw it }
                    }
                }
            }
        }
        val runtime = BackendRuntime.create(backend, factory, eventStore = store)
        val observed = mutableListOf<TaskCompletionEvent>()
        val observer = backgroundScope.launch { runtime.completionEvents.collect { observed.add(it) } }
        try {
            runCurrent()
            val execution = BackendExecutionRequest("task", "worker")
            if (expectedResult == null) {
                assertFailsWith<CancellationException> { backend.context.executionHost.execute(execution) }
            } else {
                assertEquals(expectedResult, backend.context.executionHost.execute(execution))
            }
            runCurrent()
            val expectedEvents = listOfNotNull(expectedEvent)
            assertEquals(expectedEvents, observed, "Live completion events")
            assertEquals(expectedEvents, store.getUnconsumedEvents().map { it.event }, "Persisted completion events")
        } finally {
            runtime.close()
            observer.cancelAndJoin()
        }
        assertEquals(if (work != null && factoryFailure == null) 1 else 0, closes)
    }

    private class RecordingEventStore : EventStore {
        private val saved = mutableListOf<StoredEvent>()
        override suspend fun saveEvent(event: TaskCompletionEvent): String {
            val id = saved.size.toString()
            saved += StoredEvent(id, event, 0L)
            return id
        }
        override suspend fun getUnconsumedEvents() = saved.toList()
        override suspend fun markEventConsumed(eventId: String) = Unit
        override suspend fun clearOldEvents(olderThanMs: Long) = 0
        override suspend fun clearAll() { saved.clear() }
        override suspend fun getEventCount() = saved.size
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
        val runtime = BackendRuntime.create(backend, emptyFactory)
        val listener = launch { assertIs<BackendResult.Success<Flow<TaskState>>>(runtime.operations.observeTaskState("task")).value.collect() }
        entered.await()
        runtime.close()
        ended.await()
        listener.join()
        assertTrue(listener.isCompleted)
    }
}
