package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.backend.BackendCapability.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BackendFacadeTest {
    private open class TestBackend(
        var result: BackendResult<ScheduleReceipt> = BackendResult.Success(ScheduleReceipt("task")),
        supported: Set<BackendCapability> = setOf(ONE_TIME)
    ) : PlatformBackend {
        override val descriptor = BackendDescriptor(BackendId("test"), "Test", BACKEND_SPI_MAJOR)
        override val capabilities = BackendCapabilities(supported.map { CapabilitySupport(it, Guarantee.BEST_EFFORT) }.toSet())
        var enqueues = 0
        var lastRequest: BackendTaskRequest? = null

        override fun start(context: BackendContext) = Unit
        override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
            enqueues++
            lastRequest = request
            return result
        }
        override suspend fun close() = Unit
    }

    private val emptyFactory = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = null
    }
    private val request = BackendTaskRequest("task", TaskTrigger.OneTime(), "worker")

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

}
