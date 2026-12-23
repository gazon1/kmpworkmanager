package example.backend

import dev.brewkits.kmpworkmanager.backend.*
import dev.brewkits.kmpworkmanager.background.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InlineBackendTest {
    @Test
    fun executesAndCancelsThroughPublishedCore() = runTest {
        val entered = CompletableDeferred<Unit>()
        var closes = 0
        val factory = object : WorkerFactory {
            override fun createWorker(workerClassName: String): Worker? {
                if (workerClassName != "Echo") return null
                return object : Worker {
                    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                        if (input == "wait") {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                        env.progressListener?.onProgressUpdate(WorkerProgress(100, "done"))
                        return WorkerResult.Success(input)
                    }

                    override fun close() {
                        closes++
                    }
                }
            }
        }
        val backend = InlineBackend()
        val runtime = BackendRuntime.create(backend, factory)
        val request = BackendTaskRequest("echo", TaskTrigger.OneTime(), "Echo", "hello")
        try {
            assertEquals(BackendResult.Success(ScheduleReceipt("echo")), runtime.operations.enqueue(request))
            assertEquals("hello", runtime.completionEvents.replayCache.single().message)
            assertEquals("echo", runtime.progressEvents.replayCache.single().taskId)
            assertEquals(BackendResult.Unsupported(BackendCapability.TASK_QUERY), runtime.operations.queryTasks(BackendTaskQuery()))
            assertEquals(
                BackendResult.Unsupported(BackendCapability.PERIODIC),
                runtime.operations.enqueue(request.copy(trigger = TaskTrigger.Periodic(900_000)))
            )

            val active = async { runtime.operations.enqueue(request.copy(id = "pending", inputJson = "wait")) }
            entered.await()
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("pending"))
            assertFailsWith<CancellationException> { active.await() }
            assertEquals(2, closes)
            assertTrue(runtime.completionEvents.replayCache.single().success)
            assertEquals("hello", runtime.completionEvents.replayCache.single().message)
        } finally {
            runtime.close()
        }
        assertEquals(
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
            runtime.operations.enqueue(request)
        )
        assertEquals(BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY), backend.enqueue(request))
    }
}
