
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.sql.Timestamp
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The startup recovery (issue #43).
 *
 * A new backend against an existing database reconciles the persisted work **before** it
 * accepts an operation: the registrations are restored, the interrupted executions are
 * identified, and the work that this build cannot resolve is preserved and reported.
 */
class DurableRecoveryTest {

    private val file = newDatabaseFile("recovery")
    private val dataSource = TestSqliteDataSource(file)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(config: DurableBackendConfig = testConfig()): DurableJvmBackend =
        DurableJvmBackend(dataSource, config).also { backends += it }

    /** Simulates the state of a process that died while the work was running. */
    private fun simulateInterruptedExecution(workId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update scheduled_tasks set picked = 1, picked_by = 'dead-instance', " +
                    "last_heartbeat = ? where task_instance = ?"
            ).use { statement ->
                statement.setTimestamp(1, Timestamp(System.currentTimeMillis() - 60_000))
                statement.setString(2, workId)
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "update kmp_work_meta set state = 'RUNNING' where work_id = ?"
            ).use { statement ->
                statement.setString(1, workId)
                statement.executeUpdate()
            }
        }
    }

    /** Writes a registration whose payload carries an unsupported version. */
    private fun writeUnsupportedPayload(workId: String) {
        val payload = """{"schemaVersion":99,"workId":"${workId}","workerKey":"worker"}"""
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, execution_time, " +
                    "picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, workId)
                statement.setBytes(3, payload.toByteArray())
                statement.setTimestamp(4, Timestamp(System.currentTimeMillis() + 60_000))
                statement.setBoolean(5, false)
                statement.setLong(6, 1)
                statement.executeUpdate()
            }
        }
    }

    @Test
    fun `a work item whose worker key is unknown becomes unresolved work`() = runBlocking {
        val first = backend()
        val firstHost = RecordingHost()
        first.start(firstHost)
        first.enqueue(oneTime("work-1", workerKey = "renamed-worker", delayMillis = 60_000)).value()
        first.close()

        // The application was upgraded and the worker key does not exist any more.
        val second = backend()
        val secondHost = RecordingHost(supported = setOf("other-worker"))
        second.start(secondHost)

        val unresolved = second.unresolvedWork()
        assertEquals(1, unresolved.size, "the unresolved work was not reported: ${unresolved}")
        assertEquals("work-1", unresolved.first().workId)
        assertTrue(
            unresolved.first().reason.contains("renamed-worker"),
            "the reason does not name the worker key: ${unresolved.first().reason}"
        )
        // The item is preserved: the payload bytes are still there.
        assertEquals(1, store.quarantined().size)
        assertEquals(0, secondHost.countOf("work-1"), "the unresolved work was executed")
    }

    @Test
    fun `a payload of an unsupported version becomes unresolved work`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.close()

        writeUnsupportedPayload("work-1")

        val second = backend()
        second.start(RecordingHost())

        val unresolved = second.unresolvedWork()
        assertEquals(1, unresolved.size)
        assertTrue(
            unresolved.first().reason.contains("99"),
            "the reason does not name the version: ${unresolved.first().reason}"
        )
        assertEquals(1, store.quarantined().size)
    }

    @Test
    fun `a completed one time work never runs again after a restart`() = runBlocking {
        val first = backend()
        val firstHost = RecordingHost()
        first.start(firstHost)
        first.enqueue(oneTime("work-1")).value()
        awaitCondition(description = "the work to run") { firstHost.countOf("work-1") == 1 }
        first.close()

        val second = backend()
        val secondHost = RecordingHost()
        second.start(secondHost)

        // Give the engine the time to poll, then prove that the work did not run again.
        Thread.sleep(500)
        assertEquals(0, secondHost.countOf("work-1"), "the finished work ran again")
    }

    @Test
    fun `an interrupted idempotent work is run again after the lease expires`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.enqueue(oneTime("work-1", delayMillis = 60_000, isIdempotent = true)).value()
        first.close()

        simulateInterruptedExecution("work-1")

        val second = backend()
        val secondHost = RecordingHost()
        second.start(secondHost)

        // The lease of the dead process expires and the work runs again: at-least-once.
        awaitCondition(description = "the interrupted work to run again") {
            secondHost.countOf("work-1") == 1
        }
    }

    @Test
    fun `an interrupted non idempotent work is not replayed`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.enqueue(oneTime("work-1", delayMillis = 60_000, isIdempotent = false)).value()
        first.close()

        simulateInterruptedExecution("work-1")

        val second = backend()
        val secondHost = RecordingHost()
        second.start(secondHost)

        // The lease expires, but the work is not replayed: the outcome is unknown.
        awaitCondition(description = "the lease to expire") {
            store.metaOf("work-1")?.state == DurableWorkState.INTERRUPTED
        }
        Thread.sleep(300)
        assertEquals(0, secondHost.countOf("work-1"), "the interrupted work was replayed")

        val unresolved = second.unresolvedWork()
        assertEquals(1, unresolved.size, "the interrupted work was not reported")
        assertEquals("work-1", unresolved.first().workId)
    }

    @Test
    fun `the attempt counter survives a restart`() = runBlocking {
        val failing = RecordingHost {
            WorkerResult.Retry("not yet", delayMs = 50)
        }
        val first = backend()
        first.start(failing)
        first.enqueue(
            oneTime(
                "work-1",
                constraints = dev.brewkits.kmpworkmanager.background.domain.Constraints(
                    backoffDelayMs = 50,
                    maxRetries = 5
                )
            )
        ).value()

        awaitCondition(description = "the first attempt") { failing.countOf("work-1") >= 1 }
        awaitCondition(description = "the attempt counter to move") {
            (store.metaOf("work-1")?.attempt ?: 0) >= 1
        }
        val attemptBefore = store.metaOf("work-1")?.attempt ?: 0
        first.close()

        val second = backend()
        second.start(RecordingHost { WorkerResult.Retry("not yet", delayMs = 50) })

        // The counter is not reset by the restart: the attempt of the dead process counts.
        assertTrue(
            (store.metaOf("work-1")?.attempt ?: 0) >= attemptBefore,
            "the attempt counter was reset by the restart"
        )
    }

    @Test
    fun `a registration without metadata gets its metadata back`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.enqueue(oneTime("work-1", delayMillis = 60_000, tags = setOf("nightly"))).value()
        first.close()

        // A crash between the two writes leaves a registration without metadata.
        dataSource.connection.use { connection ->
            connection.prepareStatement("delete from kmp_work_meta").use { it.executeUpdate() }
            connection.prepareStatement("delete from kmp_work_tag").use { it.executeUpdate() }
        }

        val second = backend()
        second.start(RecordingHost())

        val meta = store.metaOf("work-1")
        assertTrue(meta != null, "the metadata was not restored")
        assertEquals(DurableWorkState.ENQUEUED, meta!!.state)
        assertEquals(listOf("work-1"), store.workIdsByTag("nightly"))
    }
}
