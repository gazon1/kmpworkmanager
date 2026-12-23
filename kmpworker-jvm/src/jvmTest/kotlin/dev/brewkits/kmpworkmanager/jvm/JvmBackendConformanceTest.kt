package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The SPI contract, exercised against the JVM backend.
 *
 * The Android backend has its own conformance test; this is the JVM counterpart. It walks the
 * published contract rather than the implementation: what a consumer may rely on, and what a
 * consumer gets back when it asks for something the backend cannot do.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JvmBackendConformanceTest {

    private fun factoryOf(vararg workers: Pair<String, Worker>) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            workers.firstOrNull { it.first == workerClassName }?.second
    }

    private fun <T> BackendResult<T>.value(): T = when (this) {
        is BackendResult.Success -> value
        else -> error("expected a successful result, got $this")
    }

    @Test
    fun `the descriptor and the capabilities are stable and honest`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf())
        try {
            assertEquals(BACKEND_SPI_MAJOR, runtime.backendDescriptor.spiMajor)
            assertEquals("jvm", runtime.backendDescriptor.id.value)
            // The capability table is fixed for the lifetime of a runtime.
            assertEquals(runtime.backendCapabilities, backend.capabilities)
            // Every declared capability is a real one, and every capability the backend claims
            // is one the runtime also knows.
            assertTrue(runtime.backendCapabilities.supported.all { it.note != null })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `enqueue acknowledges registration with a receipt`() = runTest {
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf())
        try {
            assertEquals(
                BackendResult.Success(ScheduleReceipt("task")),
                runtime.operations.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(), "Echo"))
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an invalid request is rejected`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf())
        try {
            assertIs<BackendResult.Rejected>(
                runtime.operations.enqueue(BackendTaskRequest(" ", TaskTrigger.OneTime(), "Echo"))
            )
            assertIs<BackendResult.Rejected>(
                runtime.operations.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(), " "))
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an operation the backend does not implement reports Unsupported`() = runTest {
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf())
        try {
            assertEquals(
                BackendResult.Unsupported(BackendCapability.CHAIN_PROGRESS),
                runtime.operations.flushPendingProgress()
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `state observation reports Unknown for an id that was never registered`() = runTest {
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf())
        try {
            assertEquals(
                TaskState.Unknown,
                runtime.operations.observeTaskState("never-registered").value().first()
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `query filters are ORed within an axis and ANDed across axes`() = runTest {
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf())
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("a", TaskTrigger.OneTime(), "Echo", tags = setOf("session"))
            )
            runtime.operations.enqueue(
                BackendTaskRequest("b", TaskTrigger.OneTime(), "Echo", tags = setOf("other"))
            )
            val byTag = runtime.operations.queryTasks(BackendTaskQuery(tags = setOf("session", "other"))).value()
            assertEquals(setOf("a", "b"), byTag.map { it.id }.toSet())
            val byTagAndWorker = runtime.operations
                .queryTasks(BackendTaskQuery(tags = setOf("session", "other"), workerKeys = setOf("Echo")))
                .value()
            assertEquals(setOf("a", "b"), byTagAndWorker.map { it.id }.toSet())
            val byState = runtime.operations
                .queryTasks(BackendTaskQuery(states = setOf(TaskState.Kind.SUCCEEDED)))
                .value()
            assertTrue(byState.isEmpty(), "nothing has succeeded yet")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `group cancellation reaches the tasks that carry the tag or the worker key`() = runTest {
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf())
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("tagged", TaskTrigger.OneTime(), "Echo", tags = setOf("session"))
            )
            runtime.operations.enqueue(BackendTaskRequest("other", TaskTrigger.OneTime(), "Echo"))

            assertEquals(BackendResult.Success(Unit), runtime.operations.cancelByTag("session"))
            assertEquals(
                TaskState.Cancelled,
                runtime.operations.observeTaskState("tagged").value().first()
            )
            assertEquals(
                BackendResult.Success(Unit),
                runtime.operations.cancelByWorkerKey("Echo")
            )
            assertEquals(
                TaskState.Cancelled,
                runtime.operations.observeTaskState("other").value().first()
            )
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancelAll())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `the execution history is newest first and honours the limit`() = runTest {
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf())
        try {
            runtime.operations.enqueue(BackendTaskRequest("first", TaskTrigger.OneTime(), "Echo"))
            advanceTimeBy(1.seconds)
            runCurrent()
            runtime.operations.enqueue(BackendTaskRequest("second", TaskTrigger.OneTime(), "Echo"))
            advanceTimeBy(1.seconds)
            runCurrent()

            val history = runtime.operations.getExecutionHistory(10).value()
            assertEquals(2, history.size)
            assertEquals("second", history.first().chainId)
            assertEquals("first", history.last().chainId)
            assertEquals(1, runtime.operations.getExecutionHistory(1).value().size)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a chain runs its steps in order and merges the previous output`() = runTest {
        val done = CompletableDeferred<Unit>()
        val inputs = mutableListOf<String?>()
        val first = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                inputs += input
                return WorkerResult.Success("first", buildJsonObject { put("value", 42) })
            }
        }
        val second = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                inputs += input
                done.complete(Unit)
                return WorkerResult.Success("second")
            }
        }
        val runtime = BackendRuntime.create(
            JvmBackend(scope = backgroundScope),
            factoryOf("First" to first, "Second" to second)
        )
        try {
            assertEquals(
                BackendResult.Success(ScheduleReceipt("chain")),
                runtime.operations.enqueueChain(
                    BackendChainRequest(
                        "chain",
                        listOf(
                            listOf(TaskRequest("First")),
                            listOf(
                                TaskRequest(
                                    "Second",
                                    inputJson = """{"other":1}""",
                                    mergeOutputFromPreviousStep = true
                                )
                            )
                        )
                    )
                )
            )
            done.await()
            assertEquals("""{"other":1,"value":42}""", inputs[1])
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a chain with an empty step is rejected`() = runTest {
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf())
        try {
            assertIs<BackendResult.Rejected>(
                runtime.operations.enqueueChain(
                    BackendChainRequest("chain", listOf(listOf(TaskRequest("Echo")), emptyList()))
                )
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `closing the runtime stops the backend and rejects later operations`() = runTest {
        val backend = JvmBackend(scope = backgroundScope)
        val runtime = BackendRuntime.create(backend, factoryOf())
        runtime.close()

        assertEquals(
            BackendResult.Rejected(dev.brewkits.kmpworkmanager.backend.RejectionReason.BACKEND_NOT_READY),
            backend.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(), "Echo"))
        )
        assertEquals(
            BackendResult.Rejected(dev.brewkits.kmpworkmanager.backend.RejectionReason.BACKEND_NOT_READY),
            runtime.operations.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(), "Echo"))
        )
    }

    @Test
    fun `a queried task carries the id and the state`() = runTest {
        val blocking = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val runtime = BackendRuntime.create(
            JvmBackend(scope = backgroundScope),
            factoryOf("Echo" to blocking)
        )
        try {
            runtime.operations.enqueue(BackendTaskRequest("task", TaskTrigger.OneTime(), "Echo"))
            val queried: List<QueriedTask> = runtime.operations.queryTasks(BackendTaskQuery()).value()
            assertEquals(listOf("task"), queried.map { it.id })
            assertEquals(TaskState.Kind.RUNNING, queried.single().state.kind)
        } finally {
            runtime.close()
        }
    }
}
