
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.io.File
import java.sql.Timestamp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The data-at-rest policy of issue #46.
 *
 * The durable backend stores what the caller gave it: the input of a worker, its tags, its
 * worker key and the message of a failure. This test proves three things about that data:
 *
 * - it never ends up in a **log**;
 * - the **retention** policy only ever prunes terminal work;
 * - a **backup** restores the schedule, the retry state and the chain checkpoint, and a
 *   **corrupt** database fails loudly instead of looking like an empty store.
 */
class DurableSecurityRetentionTest {

    private val file = newDatabaseFile("security")
    private val dataSource = TestSqliteDataSource(file)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(): DurableJvmBackend =
        DurableJvmBackend(dataSource, testConfig()).also { backends += it }

    @Test
    fun `the raw input of a worker never appears in the log`() = runBlocking {
        val secret = "super-secret-token-4711"
        val host = RecordingHost { WorkerResult.Failure("the worker refused to run") }
        val backend = backend()
        backend.start(host)
        backend.enqueue(
            oneTime(
                "work-1",
                inputJson = """{"token":"${secret}"}""",
                constraints = dev.brewkits.kmpworkmanager.background.domain.Constraints(
                    maxRetries = 0
                )
            )
        ).value()

        awaitCondition(description = "the work to run") { host.countOf("work-1") == 1 }
        awaitCondition(description = "the work to fail") {
            store.metaOf("work-1")?.state == DurableWorkState.FAILED
        }

        assertTrue(
            host.logs.none { it.contains(secret) },
            "the raw input appeared in the log: ${host.logs}"
        )
        assertFalse(
            backend.exportMetadata().contains(secret),
            "the raw input appeared in the exported metadata"
        )
    }

    @Test
    fun `the output of a chain stage never appears in the log or in the export`() = runBlocking {
        val secret = "super-secret-chain-output-9931"
        val host = RecordingHost { request ->
            if (request.workerKey == "step-1") {
                WorkerResult.Success("done", buildJsonObject { put("token", JsonPrimitive(secret)) })
            } else {
                WorkerResult.Success("done")
            }
        }
        val backend = backend()
        backend.start(host)
        backend.enqueueChain(
            BackendChainRequest(
                id = "chain-1",
                steps = listOf(
                    listOf(TaskRequest(workerClassName = "step-1")),
                    listOf(
                        TaskRequest(
                            workerClassName = "step-2",
                            inputJson = """{"base":"x"}""",
                            mergeOutputFromPreviousStep = true
                        )
                    )
                )
            )
        ).value()

        awaitCondition(description = "the chain to finish") {
            store.metaOf("chain-1")?.state == DurableWorkState.SUCCEEDED
        }

        // The output of a stage is persisted - it is the input of the next stage after a
        // restart - but it is the worker's own data: it is neither logged nor exported.
        assertTrue(
            host.logs.none { it.contains(secret) },
            "the output of the chain stage appeared in the log: ${host.logs}"
        )
        assertFalse(
            backend.exportMetadata().contains(secret),
            "the output of the chain stage appeared in the exported metadata"
        )
    }

    @Test
    fun `the reason of an undecodable payload does not leak the payload`() = runBlocking {
        val secret = "super-secret-token-0815"
        val host = RecordingHost()
        val backend = backend()
        backend.start(host)
        backend.close()

        // A corrupt payload that carries a secret: the diagnostic must not repeat it.
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, execution_time, " +
                    "picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, "work-1")
                statement.setBytes(3, """{"token":"${secret}",""".toByteArray())
                statement.setTimestamp(4, Timestamp(System.currentTimeMillis() + 60_000))
                statement.setBoolean(5, false)
                statement.setLong(6, 1)
                statement.executeUpdate()
            }
        }

        val second = backend()
        val secondHost = RecordingHost()
        second.start(secondHost)

        assertTrue(
            secondHost.logs.none { it.contains(secret) },
            "the payload appeared in the log: ${secondHost.logs}"
        )
        assertEquals(1, second.unresolvedWork().size, "the corrupt work item was not reported")
    }

    @Test
    fun `the retention only removes terminal work`() = runBlocking {
        val host = RecordingHost()
        val backend = backend()
        backend.start(host)
        // A work item that runs and finishes.
        backend.enqueue(oneTime("done-1", delayMillis = 0)).value()
        awaitCondition(description = "the work to finish") {
            store.metaOf("done-1")?.state == DurableWorkState.SUCCEEDED
        }
        // A work item that waits for its due time.
        backend.enqueue(oneTime("pending-1", delayMillis = 600_000)).value()

        val purged = backend.purgeTerminalHistory(beforeEpochMillis = System.currentTimeMillis() + 1_000)

        assertEquals(1, purged, "the purge did not remove the terminal work item")
        assertEquals(null, store.metaOf("done-1"), "the terminal work item was not pruned")
        assertTrue(store.metaOf("pending-1") != null, "the pending work item was pruned")
    }

    @Test
    fun `the retention keeps unresolved work`() = runBlocking {
        val host = RecordingHost(supported = setOf("other-worker"))
        val backend = backend()
        backend.start(host)
        backend.enqueue(oneTime("work-1", workerKey = "renamed", delayMillis = 600_000)).value()
        backend.close()

        val second = backend()
        val secondHost = RecordingHost(supported = setOf("other-worker"))
        second.start(secondHost)
        assertEquals(1, second.unresolvedWork().size)

        second.purgeTerminalHistory(beforeEpochMillis = System.currentTimeMillis() + 1_000)

        assertEquals(
            1,
            second.unresolvedWork().size,
            "the unresolved work item was pruned: unresolved work is never discarded"
        )
        assertEquals(1, store.quarantined().size, "the evidence of the unresolved work was dropped")
    }

    @Test
    fun `a backup restores the pending schedule and the chain checkpoint`() = runBlocking {
        val host = RecordingHost()
        val backend = backend()
        backend.start(host)
        backend.enqueue(oneTime("pending-1", delayMillis = 600_000)).value()

        // The chain checkpoint is part of the metadata: it is written when a chain step
        // completed, and it has to survive a backup as well.
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update kmp_work_meta set completed_step_index = 1 where work_id = ?"
            ).use { statement ->
                statement.setString(1, "pending-1")
                statement.executeUpdate()
            }
        }
        backend.close()

        // The supported backup method for a SQLite database in WAL mode: VACUUM INTO writes a
        // consistent copy, while copying the main file alone would lose the WAL.
        val backup = File(file.parentFile, file.name + ".backup")
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("vacuum into '${backup.absolutePath}'")
            }
        }

        val restored = TestSqliteDataSource(backup)
        val restoredBackend = DurableJvmBackend(restored, testConfig()).also { backends += it }
        val restoredHost = RecordingHost()
        restoredBackend.start(restoredHost)

        val restoredStore = DurableStore(restored)
        assertEquals(
            DurableWorkState.ENQUEUED,
            restoredStore.metaOf("pending-1")?.state,
            "the pending registration did not survive the backup"
        )
        assertEquals(
            1,
            restoredStore.metaOf("pending-1")?.completedStepIndex,
            "the chain checkpoint did not survive the backup"
        )
        assertEquals(
            1,
            restoredStore.schedulerRows().count { it.taskInstance == "pending-1" },
            "the registration did not survive the backup"
        )
    }

    @Test
    fun `a corrupt database fails the startup loudly`() {
        val corrupt = File(file.parentFile, file.name + ".corrupt")
        corrupt.writeBytes("this is not a database".toByteArray())

        val brokenSource = TestSqliteDataSource(corrupt)
        val backend = DurableJvmBackend(brokenSource, testConfig()).also { backends += it }

        assertFailsWith<Exception> { backend.start(RecordingHost()) }
        // The damaged file is not silently replaced by an empty database.
        assertEquals("this is not a database", corrupt.readText())
        assertFalse(corrupt.length() == 0L)
    }
}
