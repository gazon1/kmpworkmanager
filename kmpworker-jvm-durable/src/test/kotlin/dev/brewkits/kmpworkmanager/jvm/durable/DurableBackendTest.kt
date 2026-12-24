
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import java.sql.Connection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The durable backend driven through the published SPI (issue #42).
 *
 * The tests use a real SQLite **file**, not an in-memory database: the point of the durable
 * backend is what survives a restart, and an in-memory database survives nothing.
 */
class DurableBackendTest {

    private val file = newDatabaseFile("backend")
    private val dataSource = TestSqliteDataSource(file)
    private val host = RecordingHost()
    private val backend = DurableJvmBackend(dataSource, testConfig())

    @AfterTest
    fun tearDown() {
        runBlocking { backend.close() }
    }

    /** The rows of the scheduler table, read straight from the database. */
    private fun schedulerRows(): List<DurableSchedulerRow> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "select task_name, task_instance, task_data, execution_time, picked, version " +
                "from scheduled_tasks order by task_instance"
        ).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<DurableSchedulerRow>()
                while (rs.next()) {
                    rows += DurableSchedulerRow(
                        taskName = rs.getString("task_name"),
                        taskInstance = rs.getString("task_instance"),
                        taskData = rs.getBytes("task_data") ?: ByteArray(0),
                        executionTimeMillis = rs.getTimestamp("execution_time").time,
                        picked = rs.getBoolean("picked"),
                        version = rs.getLong("version")
                    )
                }
                rows
            }
        }
    }

    /** Removes the scheduler row of a work item - the way an executed work item disappears. */
    private fun deleteSchedulerRow(workId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "delete from scheduled_tasks where task_instance = ?"
            ).use { statement ->
                statement.setString(1, workId)
                statement.executeUpdate()
            }
        }
    }

    /** The payload of a registration, read straight from the database. */
    private fun payloadOf(workId: String): DurableWorkPayload? = schedulerRows()
        .firstOrNull { it.taskInstance == workId }
        ?.let { DurablePayloadCodec.decode(String(it.taskData, Charsets.UTF_8)) }

    @Test
    fun `an enqueue is committed before the receipt is returned`() = runBlocking {
        backend.start(host)

        val receipt = backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

        assertEquals("work-1", receipt.taskId)
        // The row is in the database when the receipt arrives: the receipt is not a promise
        // about work that is only queued in memory.
        val row = schedulerRows().single()
        assertEquals("work-1", row.taskInstance)
        assertEquals(DurableSchedulerAdapter.WORK_TASK, row.taskName)
        assertEquals("worker", payloadOf("work-1")?.workerKey)
    }

    @Test
    fun `the work runs and the state follows`() = runBlocking {
        backend.start(host)

        backend.enqueue(oneTime("work-1")).value()

        awaitCondition(description = "the work to run") { host.countOf("work-1") == 1 }
        awaitCondition(description = "the work to succeed") {
            val state = runBlocking { backend.observeTaskState("work-1").value().first() }
            state.toString().contains("Succeeded")
        }
    }

    @Test
    fun `KEEP preserves the registration and its next run time`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, inputJson = """{"v":1}""")).value()
        val before = schedulerRows().single()

        backend.enqueue(
            oneTime("work-1", delayMillis = 120_000, inputJson = """{"v":2}""", policy = ExistingPolicy.KEEP)
        ).value()

        val after = schedulerRows().single()
        assertEquals(before.executionTimeMillis, after.executionTimeMillis, "KEEP moved the next run time")
        assertEquals("""{"v":1}""", payloadOf("work-1")?.inputJson, "KEEP replaced the payload")
    }

    @Test
    fun `REPLACE replaces the payload and the schedule`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, inputJson = """{"v":1}""")).value()
        val before = schedulerRows().single()

        backend.enqueue(
            oneTime("work-1", delayMillis = 120_000, inputJson = """{"v":2}""", policy = ExistingPolicy.REPLACE)
        ).value()

        val after = schedulerRows().single()
        assertEquals(1, schedulerRows().size, "the replacement registered the work item twice")
        assertTrue(after.executionTimeMillis > before.executionTimeMillis, "the schedule did not move")
        assertEquals("""{"v":2}""", payloadOf("work-1")?.inputJson)
    }

    @Test
    fun `UPDATE changes the payload and keeps the schedule`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, inputJson = """{"v":1}""")).value()
        val before = schedulerRows().single()

        backend.enqueue(
            oneTime("work-1", delayMillis = 120_000, inputJson = """{"v":2}""", policy = ExistingPolicy.UPDATE)
        ).value()

        val after = schedulerRows().single()
        assertEquals(before.executionTimeMillis, after.executionTimeMillis, "the update reset the timer")
        assertEquals("""{"v":2}""", payloadOf("work-1")?.inputJson)
    }

    @Test
    fun `the periodic update of the pinned engine keeps the schedule`() = runBlocking {
        // db-scheduler 17.3.0 has no payload-only update API: the adapter writes the payload
        // into the table of the engine and leaves the schedule alone. This test is tied to the
        // pinned version of the engine (see the engine version test of the durable backend):
        // it has to be re-evaluated with every upgrade of the engine.
        backend.start(host)
        backend.enqueue(
            periodic("work-1", intervalMillis = 900_000, initialDelayMillis = 60_000, inputJson = """{"v":1}""")
        ).value()
        val before = schedulerRows().single()

        backend.enqueue(
            periodic(
                "work-1",
                intervalMillis = 900_000,
                initialDelayMillis = 60_000,
                inputJson = """{"v":2}""",
                policy = ExistingPolicy.UPDATE
            )
        ).value()

        val after = schedulerRows().single()
        assertEquals(before.executionTimeMillis, after.executionTimeMillis, "the update reset the timer")
        assertEquals("""{"v":2}""", payloadOf("work-1")?.inputJson, "the payload was not written")
        assertEquals(
            900_000L,
            (payloadOf("work-1")?.trigger as? DurableTrigger.Periodic)?.intervalMs,
            "the update changed the schedule of the registration"
        )
    }

    @Test
    fun `the missed run policy of the backend is the policy of the registration`() = runBlocking {
        val policy = DurableMissedRunPolicy(
            kind = MissedRunPolicy.Kind.REPLAY_ALL.name,
            maxOccurrences = 3
        )
        val configured = DurableJvmBackend(dataSource, testConfig().copy(missedRunPolicy = policy))
        try {
            configured.start(host)
            configured.enqueue(periodic("work-1", initialDelayMillis = 60_000)).value()

            assertEquals(
                MissedRunPolicy.Kind.REPLAY_ALL.name,
                payloadOf("work-1")?.missedRunPolicy?.kind,
                "the policy of the backend was not applied to the registration"
            )
            assertEquals(3, payloadOf("work-1")?.missedRunPolicy?.maxOccurrences)
        } finally {
            runBlocking { configured.close() }
        }
    }

    @Test
    fun `UPDATE of a missing registration is rejected and creates nothing`() = runBlocking {
        backend.start(host)

        val result = backend.enqueue(oneTime("missing", policy = ExistingPolicy.UPDATE))

        assertIs<BackendResult.Rejected>(result)
        assertEquals(RejectionReason.INVALID_REQUEST, result.reason)
        assertTrue(schedulerRows().isEmpty(), "the update created a registration")
    }

    @Test
    fun `an update may not change the trigger kind`() = runBlocking {
        backend.start(host)
        backend.enqueue(periodic("work-1")).value()

        val result = backend.enqueue(
            oneTime("work-1", policy = ExistingPolicy.UPDATE)
        )

        assertIs<BackendResult.Rejected>(result)
        assertEquals(RejectionReason.INVALID_REQUEST, result.reason)
    }

    @Test
    fun `a cancel removes the registration`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

        backend.cancel("work-1").value()

        assertTrue(schedulerRows().isEmpty(), "the cancel left the registration behind")
    }

    @Test
    fun `a cancel of a running work item reports the explicit outcome`() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blockingHost = RecordingHost { request ->
            started.countDown()
            release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            dev.brewkits.kmpworkmanager.background.domain.WorkerResult.Success("done")
        }
        val blockingBackend = DurableJvmBackend(dataSource, testConfig())
        blockingBackend.start(blockingHost)
        try {
            blockingBackend.enqueue(oneTime("work-1")).value()
            assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS), "the work did not start")

            val result = blockingBackend.cancel("work-1")

            assertIs<BackendResult.Rejected>(result)
            assertEquals(RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING, result.reason)
        } finally {
            release.countDown()
            runBlocking { blockingBackend.close() }
        }
    }

    @Test
    fun `the backend never closes the data source of the caller`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

        runBlocking { backend.close() }

        // The data source still works: the backend closed its scheduler, not the caller's pool.
        dataSource.connection.use { connection ->
            connection.prepareStatement("select count(*) from scheduled_tasks").use { statement ->
                statement.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `a data source without autocommit is refused before any work is accepted`() = runBlocking {
        val strict = TestSqliteDataSource(file, autoCommit = false)
        val strictBackend = DurableJvmBackend(strict, testConfig())

        val failure = assertFailsWith<IllegalArgumentException> { strictBackend.start(host) }

        assertTrue(failure.message!!.contains("autoCommit"), failure.message!!)
        // The backend refused to start, so it accepts no work at all.
        val result = strictBackend.enqueue(oneTime("work-1"))
        assertIs<BackendResult.Rejected>(result)
        assertEquals(RejectionReason.BACKEND_NOT_READY, result.reason)
        Unit
    }

    @Test
    fun `a registration of a foreign writer is preserved and reported`() = runBlocking {
        backend.start(host)
        // A foreign writer creates a row under a task name this backend does not own.
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, execution_time, " +
                    "picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, "somebody-else")
                statement.setString(2, "foreign")
                statement.setBytes(3, "{}".toByteArray())
                statement.setTimestamp(4, java.sql.Timestamp(System.currentTimeMillis()))
                statement.setBoolean(5, false)
                statement.setLong(6, 1)
                statement.executeUpdate()
            }
        }

        // The backend does not adopt it, does not execute it and does not delete it.
        backend.enqueue(oneTime("work-1")).value()

        val rows = schedulerRows()
        assertEquals(2, rows.size, "the foreign row was removed or adopted")
        assertTrue(rows.any { it.taskName == "somebody-else" })
        assertEquals(0, host.countOf("foreign"), "the foreign row was executed")

        // The work id of the foreign row has an ambiguous identity: the backend refuses it
        // instead of guessing which row the caller meant.
        val ambiguous = backend.enqueue(oneTime("foreign"))
        assertIs<BackendResult.Rejected>(ambiguous)
        assertEquals(RejectionReason.INVALID_REQUEST, ambiguous.reason)
    }

    @Test
    fun `close leaves the persisted work alone`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

        backend.close()

        assertEquals(1, schedulerRows().size, "the close deleted the persisted work")
    }

    @Test
    fun `the consumer's own scheduler DDL is used when it supplies one`() = runBlocking {
        // A consumer whose database has another dialect owns the DDL of the scheduler table.
        // The built-in SQLite DDL must not be used in that case.
        val customDdl = """
            create table if not exists scheduled_tasks (
                task_name varchar(100) not null,
                task_instance varchar(100) not null,
                task_data blob,
                execution_time timestamp not null,
                picked boolean not null,
                picked_by varchar(50),
                last_success timestamp,
                last_failure timestamp,
                consecutive_failures int,
                last_heartbeat timestamp,
                version bigint not null,
                priority smallint,
                marker varchar(10),
                primary key (task_name, task_instance)
            )
        """.trimIndent()
        val custom = DurableJvmBackend(dataSource, testConfig().copy(schedulerTableDdl = customDdl))
        try {
            custom.start(host)

            val markerColumns = dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "select count(*) from pragma_table_info('scheduled_tasks') where name = 'marker'"
                    ).use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }
            assertEquals(1, markerColumns, "the built-in DDL was used instead of the consumer's one")
        } finally {
            custom.close()
        }
    }

    @Test
    fun `a replacement of a registration that disappeared creates a new one`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()
        // The registration disappeared between the lookup and the operation: the work item was
        // executed and its row was removed.
        deleteSchedulerRow("work-1")

        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

        assertEquals(
            1,
            schedulerRows().size,
            "the replacement did not create a fresh registration"
        )
        assertEquals("work-1", schedulerRows().single().taskInstance)
    }

    @Test
    fun `an update of a registration that disappeared creates nothing`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()
        deleteSchedulerRow("work-1")

        val result = backend.enqueue(
            oneTime("work-1", delayMillis = 60_000, policy = ExistingPolicy.UPDATE)
        )

        assertIs<BackendResult.Rejected>(result)
        assertEquals(RejectionReason.INVALID_REQUEST, result.reason)
        assertTrue(schedulerRows().isEmpty(), "the update created a registration")
    }

    @Test
    fun `the query sees the persisted state`() = runBlocking {
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, tags = setOf("nightly"))).value()

        val queried = backend.queryTasks(dev.brewkits.kmpworkmanager.backend.BackendTaskQuery()).value()

        assertEquals(listOf("work-1"), queried.map { it.id })
        val byTag = backend.queryTasks(
            dev.brewkits.kmpworkmanager.backend.BackendTaskQuery(tags = setOf("nightly"))
        ).value()
        assertEquals(listOf("work-1"), byTag.map { it.id })
    }
}
