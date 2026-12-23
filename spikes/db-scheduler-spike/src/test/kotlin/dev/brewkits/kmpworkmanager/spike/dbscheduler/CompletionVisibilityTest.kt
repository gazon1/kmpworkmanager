package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Requirement 13: completed one-time work must not be resurrected, and unresolved worker keys must
 * stay visible instead of being dropped or dispatched to a different worker.
 */
class CompletionVisibilityTest {

    /**
     * The execution host is invoked on a db-scheduler executor thread while the test thread
     * observes it, so the shared state has to be thread-safe: a plain `var`/ArrayList would be a
     * data race and the assertions would flake (the write may never become visible to the reader).
     */
    private class Registry : BackendExecutionHost {
        val known = mutableSetOf("worker")

        @Volatile
        var unknownKeySeen: String? = null
        val invocations = java.util.concurrent.CopyOnWriteArrayList<String>()

        override suspend fun execute(request: BackendExecutionRequest): WorkerResult {
            invocations += request.workerKey
            if (request.workerKey !in known) {
                unknownKeySeen = request.workerKey
                throw UnknownWorkerException(request.workerKey)
            }
            return WorkerResult.Success("ok")
        }
    }

    class UnknownWorkerException(key: String) : RuntimeException("no worker registered for key " + key)

    @Test
    fun `a completed one-time item is removed and never resurrected`() {
        val dir = SpikeSupport.freshDir("completion")
        val worker = RecordingWorker()
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        try {
            backend.enqueue(
                BackendTaskRequest(
                    id = "done-1",
                    trigger = TaskTrigger.OneTime(),
                    workerKey = "worker",
                )
            )
            backend.start()
            assertTrue(SpikeSupport.awaitUntil(20_000) { worker.invocations.get() == 1 })
            assertTrue(
                SpikeSupport.awaitUntil(20_000) { backend.rawRows().none { it.taskInstance == "done-1" } },
                "a completed one-time item must be removed from the scheduler table",
            )

            Thread.sleep(2_000)
            assertEquals(1, worker.invocations.get(), "a completed item must not run again")
            assertTrue(backend.rawRows().none { it.taskInstance == "done-1" })
        } finally {
            backend.close()
        }
    }

    @Test
    fun `an unknown worker key fails visibly and is not dispatched to another worker`() {
        val dir = SpikeSupport.freshDir("unknown-worker")
        val registry = Registry()
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), registry)
        try {
            backend.enqueue(
                BackendTaskRequest(
                    id = "unknown-1",
                    trigger = TaskTrigger.OneTime(),
                    workerKey = "missing-worker",
                )
            )
            backend.enqueue(
                BackendTaskRequest(
                    id = "known-1",
                    trigger = TaskTrigger.OneTime(),
                    workerKey = "worker",
                )
            )
            backend.start()

            assertTrue(
                SpikeSupport.awaitUntil(20_000) {
                    backend.outcomes.any { it.workId == "unknown-1" && it.kind == ExecutionOutcome.Kind.FAILED }
                },
                "the unresolved worker key must fail visibly",
            )
            assertEquals("missing-worker", registry.unknownKeySeen)
            assertTrue(
                backend.outcomes.none { it.workId == "unknown-1" && it.kind == ExecutionOutcome.Kind.SUCCESS },
                "an unresolved worker key must never be reported as success",
            )
            assertTrue(
                backend.rawRows().any { it.taskInstance == "unknown-1" },
                "the unresolved item must stay visible instead of being dropped",
            )
            // The two items are dispatched independently: wait for the healthy one to run before
            // counting invocations, otherwise the assertion races the scheduler.
            assertTrue(
                SpikeSupport.awaitUntil(20_000) {
                    registry.invocations.count { it == "worker" } == 1
                },
                "the other item must be dispatched: ${registry.invocations}; rows=${backend.rawRows()}",
            )
            assertEquals(
                1,
                registry.invocations.count { it == "missing-worker" },
                "the item must be dispatched to its own worker key only",
            )
            assertEquals(
                1,
                registry.invocations.count { it == "worker" },
                "the other item must not be affected",
            )
        } finally {
            backend.close()
        }
    }
}
