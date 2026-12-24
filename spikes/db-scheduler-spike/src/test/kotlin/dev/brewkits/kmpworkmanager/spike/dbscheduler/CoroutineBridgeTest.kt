package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Requirement 6: a suspending Core worker must run through db-scheduler's synchronous handler model
 * without leaking or starving threads, without swallowing `CancellationException` and without
 * breaking the close semantics.
 */
class CoroutineBridgeTest {

    private fun request(id: String, delayMs: Long = 0) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.OneTime(initialDelayMs = delayMs),
        workerKey = "worker",
    )

    @Test
    fun `a suspending worker runs to completion without leaking threads`() {
        val dir = SpikeSupport.freshDir("bridge-success")
        val worker = RecordingWorker(blockMillis = 300)
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        try {
            backend.enqueue(request("bridge-1"))
            backend.start()
            assertTrue(SpikeSupport.awaitUntil(20_000) { worker.invocations.get() == 1 })
            assertTrue(SpikeSupport.awaitUntil(20_000) { backend.outcomes.any { it.kind == ExecutionOutcome.Kind.SUCCESS } })
        } finally {
            backend.close()
        }

        // After close no engine thread may survive.
        assertTrue(
            SpikeSupport.awaitUntil(10_000) {
                Thread.getAllStackTraces().keys.none { it.name.startsWith("db-scheduler") && it.isAlive }
            },
            "the engine threads must be released on close",
        )
    }

    @Test
    fun `a cancelled worker is reported as cancelled and never as success`() {
        val dir = SpikeSupport.freshDir("bridge-cancel")
        val worker = RecordingWorker(failWith = CancellationException("cancelled by test"))
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        try {
            backend.enqueue(request("bridge-2"))
            backend.start()

            assertTrue(
                SpikeSupport.awaitUntil(20_000) {
                    backend.outcomes.any { it.workId == "bridge-2" && it.kind == ExecutionOutcome.Kind.CANCELLED }
                },
                "the cancellation must be observable",
            )
            assertTrue(
                backend.outcomes.none { it.workId == "bridge-2" && it.kind == ExecutionOutcome.Kind.SUCCESS },
                "a cancelled execution must never be reported as success",
            )
            assertTrue(worker.cancelled, "the worker must observe the cancellation")

            // The engine records the failure *after* the handler has returned, so the row has to
            // be polled: observing the cancelled outcome is not the same as observing the
            // durable failure.
            assertTrue(
                SpikeSupport.awaitUntil(20_000) {
                    backend.rawRows().firstOrNull { it.taskInstance == "bridge-2" }
                        ?.lastFailureMillis != null
                },
                "the failure must be recorded durably: ${backend.rawRows()}",
            )
            val row = backend.rawRows().single { it.taskInstance == "bridge-2" }
            assertEquals(1, row.consecutiveFailures, "the failure counter must be persisted")
            assertTrue(!row.picked, "a failed execution must be released")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `closing the backend cancels a running worker and returns promptly`() {
        val dir = SpikeSupport.freshDir("bridge-close")
        val worker = RecordingWorker(blockMillis = 120_000)
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        backend.enqueue(request("bridge-3"))
        backend.start()
        assertTrue(worker.started.await(20, java.util.concurrent.TimeUnit.SECONDS), "the worker must start")

        val closedAt = System.currentTimeMillis()
        backend.close()
        val closeDuration = System.currentTimeMillis() - closedAt

        assertTrue(closeDuration < 15_000, "close must not block on the running worker, took $closeDuration ms")
        assertTrue(
            SpikeSupport.awaitUntil(5_000) { worker.cancelled },
            "the running worker must be cancelled by close()",
        )
    }

    @Test
    fun `a worker that blocks does not starve the other work items`() {
        val dir = SpikeSupport.freshDir("bridge-starvation")
        val slow = RecordingWorker(key = "slow", blockMillis = 3_000)
        val fast = RecordingWorker(key = "fast")
        val backend = DurableSpikeBackend(
            SqliteDataSource(SpikeSupport.dbFile(dir)),
            { request ->
                if (request.workerKey == "slow") slow.execute(request) else fast.execute(request)
            },
            SpikeConfig(threads = 4),
        )
        try {
            backend.enqueue(
                BackendTaskRequest(
                    id = "slow-1",
                    trigger = TaskTrigger.OneTime(),
                    workerKey = "slow",
                )
            )
            backend.enqueue(
                BackendTaskRequest(
                    id = "fast-1",
                    trigger = TaskTrigger.OneTime(),
                    workerKey = "fast",
                )
            )
            backend.start()
            assertTrue(
                SpikeSupport.awaitUntil(20_000) { fast.invocations.get() == 1 },
                "a slow worker must not starve the other work items",
            )
            assertEquals(1, slow.invocations.get())
        } finally {
            backend.close()
        }
    }
}
