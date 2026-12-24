package example.backend

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The behaviour of the sample backend, written by the consumer of the library.
 *
 * These tests belong to the consumer: they use nothing but the published Core API, and they
 * are the proof that a third-party backend can be built and driven from a separate project.
 */
class InlineBackendTest {

    private fun factoryOf(vararg workers: Pair<String, Worker>) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            workers.firstOrNull { it.first == workerClassName }?.second
    }

    @Test
    fun `an enqueued task runs its worker and the result is visible`() = runTest {
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf("Echo" to EchoWorker))
        try {
            val result = runtime.operations.enqueue(
                BackendTaskRequest("echo", TaskTrigger.OneTime(), "Echo", "hello")
            )
            assertEquals(BackendResult.Success(ScheduleReceipt("echo")), result)
            val event = runtime.completionEvents.first { it.taskName == "Echo" }
            assertTrue(event.success)
            assertEquals("hello", event.message)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a task that is cancelled before it runs never runs`() = runTest {
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf("Echo" to EchoWorker))
        try {
            runtime.operations.enqueue(
                BackendTaskRequest("late", TaskTrigger.OneTime(60_000), "Echo", "hello")
            )
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("late"))
            assertTrue(runtime.completionEvents.replayCache.isEmpty(), "the cancelled task never ran")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a task that is cancelled while it runs stops the worker`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val blocking = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf("Blocking" to blocking))
        try {
            runtime.operations.enqueue(BackendTaskRequest("running", TaskTrigger.OneTime(), "Blocking", null))
            entered.await()
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("running"))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an operation the backend does not implement reports it explicitly`() = runTest {
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf("Echo" to EchoWorker))
        try {
            val query = runtime.operations.queryTasks(BackendTaskQuery())
            assertIs<BackendResult.Unsupported>(query)
            assertEquals(BackendCapability.TASK_QUERY, query.capability)
            val periodic = runtime.operations.enqueue(
                BackendTaskRequest("periodic", TaskTrigger.Periodic(900_000), "Echo", null)
            )
            assertIs<BackendResult.Unsupported>(periodic)
            assertEquals(BackendCapability.PERIODIC, periodic.capability)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `closing the runtime is safe, repeatable and leaves the caller's scope alone`() = runTest {
        val callerScope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = BackendRuntime.create(InlineBackend(callerScope), factoryOf("Echo" to EchoWorker))
        runtime.close()
        runtime.close()
        assertTrue(callerScope.coroutineContext[Job]!!.isActive, "the caller's scope is still alive")
        assertEquals(
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
            runtime.operations.enqueue(BackendTaskRequest("late", TaskTrigger.OneTime(), "Echo", null))
        )
        callerScope.cancel()
    }

    @Test
    fun `a backend that fails to start does not leave the runtime behind`() = runTest {
        val failing = object : PlatformBackend {
            override val descriptor = InlineBackend().descriptor
            override val capabilities = InlineBackend().capabilities
            override fun start(context: BackendContext) {
                error("the sample backend fails to start")
            }
            override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> =
                BackendResult.Unsupported(BackendCapability.ONE_TIME)
            override suspend fun close() = Unit
        }
        assertFailsWith<IllegalStateException> {
            BackendRuntime.create(failing, factoryOf("Echo" to EchoWorker))
        }
    }

    @Test
    fun `a worker reports its progress`() = runTest {
        val progress = object : Worker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                env.progressListener?.onProgressUpdate(WorkerProgress(100, "done"))
                return WorkerResult.Success(input)
            }
        }
        val runtime = BackendRuntime.create(InlineBackend(backgroundScope), factoryOf("Progress" to progress))
        try {
            runtime.operations.enqueue(BackendTaskRequest("progress", TaskTrigger.OneTime(), "Progress", null))
            val event = runtime.progressEvents.first { it.taskId == "progress" }
            assertEquals(100, event.progress.progress)
        } finally {
            runtime.close()
        }
    }
}
