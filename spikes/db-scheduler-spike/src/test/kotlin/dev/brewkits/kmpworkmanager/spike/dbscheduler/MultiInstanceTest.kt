package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Requirement 10: two backend instances against the same database. The scheduler level claim must
 * be exclusive, but the whole KMP WorkManager contract (cancellation, query, chains, history) is
 * *not* coordinated by the engine - see the ADR.
 */
class MultiInstanceTest {

    private class CountingHost : BackendExecutionHost {
        val perWorkId = ConcurrentHashMap<String, AtomicInteger>()

        override suspend fun execute(request: BackendExecutionRequest): WorkerResult {
            perWorkId.computeIfAbsent(request.taskId) { AtomicInteger() }.incrementAndGet()
            return WorkerResult.Success("ok")
        }
    }

    @Test
    fun `two instances against the same database claim every work item exactly once`() {
        val dir = SpikeSupport.freshDir("multi-instance")
        val db = SpikeSupport.dbFile(dir)
        val host = CountingHost()

        val first = DurableSpikeBackend(SqliteDataSource(db), host, SpikeConfig(threads = 2))
        val second = DurableSpikeBackend(SqliteDataSource(db), host, SpikeConfig(threads = 2))
        try {
            val items = (1..8).map { index ->
                BackendTaskRequest(
                    id = "multi-$index",
                    trigger = TaskTrigger.OneTime(initialDelayMs = 100),
                    workerKey = "worker",
                )
            }
            // Both instances write into the same table.
            items.forEachIndexed { index, request ->
                if (index % 2 == 0) first.enqueue(request) else second.enqueue(request)
            }

            first.start()
            second.start()

            assertTrue(
                SpikeSupport.awaitUntil(60_000) {
                    host.perWorkId.values.sumOf { it.get() } >= items.size
                },
                "every work item must be executed, got ${host.perWorkId.mapValues { it.value.get() }}",
            )

            // Give the other instance a chance to double-execute something.
            Thread.sleep(2_000)

            assertEquals(items.size, host.perWorkId.size, "every work item must be executed")
            host.perWorkId.forEach { (workId, count) ->
                assertEquals(1, count.get(), "work item $workId was executed more than once")
            }
        } finally {
            first.close()
            second.close()
        }
    }
}
