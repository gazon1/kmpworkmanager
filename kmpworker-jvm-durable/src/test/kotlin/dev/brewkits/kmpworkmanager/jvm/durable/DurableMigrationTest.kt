
package dev.brewkits.kmpworkmanager.jvm.durable

import java.sql.Timestamp
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The schema lifecycle of the durable backend (issues #42 and #45).
 *
 * The migrations are ordered, additive and idempotent: an older database is migrated step by
 * step, a newer one is refused, and nothing is ever dropped on the way.
 */
class DurableMigrationTest {

    private val file = newDatabaseFile("migration")
    private val dataSource = TestSqliteDataSource(file)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(): DurableJvmBackend =
        DurableJvmBackend(dataSource, testConfig()).also { backends += it }

    /** Creates a database of the schema version 1, with one row in it. */
    private fun writeVersion1() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(DurableSchema.schedulerDdl())
                statement.execute(DurableSchema.metaDdlV1())
                statement.execute(DurableSchema.tagDdl())
                statement.execute(DurableSchema.quarantineDdl())
                statement.execute(DurableSchema.schemaDdl())
                statement.execute("insert into kmp_work_schema (id, version) values (1, 1)")
                statement.execute(
                    "insert into kmp_work_meta (work_id, worker_key, payload_version, state, attempt, " +
                        "is_idempotent, created_at, updated_at, completed_step_index, terminal) " +
                        "values ('old-1', 'worker', 1, 'ENQUEUED', 2, 1, 1, 2, 0, 0)"
                )
            }
        }
    }

    /** Creates a database of the schema version 2, with one row in it. */
    private fun writeVersion2() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(DurableSchema.schedulerDdl())
                statement.execute(DurableSchema.metaDdlV1())
                statement.execute("alter table kmp_work_meta add column next_attempt_at integer")
                statement.execute(
                    "alter table kmp_work_meta add column replay_remaining integer not null default 0"
                )
                statement.execute(
                    "alter table kmp_work_meta add column replay_occurrence integer not null default 0"
                )
                statement.execute(DurableSchema.tagDdl())
                statement.execute(DurableSchema.quarantineDdl())
                statement.execute(DurableSchema.schemaDdl())
                statement.execute("insert into kmp_work_schema (id, version) values (1, 2)")
                statement.execute(
                    "insert into kmp_work_meta (work_id, worker_key, payload_version, state, attempt, " +
                        "is_idempotent, created_at, updated_at, completed_step_index, terminal) " +
                        "values ('old-2', 'worker', 1, 'ENQUEUED', 1, 1, 1, 2, 1, 0)"
                )
            }
        }
    }

    /** Writes a registration of an older database, with its payload. */
    private fun writeRegistration(workId: String, payload: DurableWorkPayload) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, execution_time, " +
                    "picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, workId)
                statement.setBytes(
                    3,
                    DurablePayloadCodec.encode(payload).toByteArray(Charsets.UTF_8)
                )
                statement.setTimestamp(4, Timestamp(System.currentTimeMillis() - 1_000))
                statement.setBoolean(5, false)
                statement.setLong(6, 1)
                statement.executeUpdate()
            }
        }
    }

    /** The names of the columns of a table. */
    private fun columnsOf(table: String): List<String> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("pragma table_info(${table})").use { rs ->
                val names = mutableListOf<String>()
                while (rs.next()) names += rs.getString("name")
                names
            }
        }
    }

    @Test
    fun `a database of the previous schema version is migrated`() {
        writeVersion1()

        val version = store.initialize()

        assertEquals(DurableSchema.SCHEMA_VERSION, version)
        assertTrue(
            columnsOf(DurableSchema.META_TABLE).contains("next_attempt_at"),
            "the migration did not add the retry deadline"
        )
        assertTrue(
            columnsOf(DurableSchema.META_TABLE).contains("replay_remaining"),
            "the migration did not add the replay bookkeeping"
        )
        assertTrue(
            columnsOf(DurableSchema.META_TABLE).contains("chain_output"),
            "the migration did not add the column of the chain output"
        )
        assertTrue(
            columnsOf(DurableSchema.META_TABLE).contains("running_step_index"),
            "the migration did not add the column of the running stage"
        )
    }

    @Test
    fun `a database of the version before the current one is migrated`() {
        writeVersion2()

        val version = store.initialize()

        assertEquals(DurableSchema.SCHEMA_VERSION, version)
        val columns = columnsOf(DurableSchema.META_TABLE)
        assertTrue(
            columns.contains("chain_output"),
            "the migration did not add the column of the chain output"
        )
        assertTrue(
            columns.contains("running_step_index"),
            "the migration did not add the column of the running stage"
        )
    }

    @Test
    fun `a registration of the previous schema version survives the migration`() = runBlocking {
        writeVersion2()
        val payload = DurableWorkPayload(
            workId = "old-2",
            workerKey = "worker",
            trigger = DurableTrigger.OneTime(0),
            createdAtEpochMillis = 1L,
            updatedAtEpochMillis = 1L
        )
        writeRegistration("old-2", payload)

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // The registration of the older database is not lost by the migration: it is still
        // registered, and it still runs.
        assertEquals(
            1,
            store.schedulerRows().count { it.taskInstance == "old-2" },
            "the migration dropped the registration"
        )
        awaitCondition(description = "the migrated work to run") { host.countOf("old-2") == 1 }
    }

    @Test
    fun `a row the build does not understand survives the migration`() {
        writeVersion1()

        store.initialize()

        val row = store.metaOf("old-1")
        assertTrue(row != null, "the migration dropped a row it did not understand")
        assertEquals(2, row!!.attempt, "the migration reset the attempt counter")
    }

    @Test
    fun `the migration is idempotent`() {
        writeVersion1()
        store.initialize()

        // The second start finds the current version and changes nothing.
        assertEquals(DurableSchema.SCHEMA_VERSION, store.initialize())
        assertEquals(DurableSchema.SCHEMA_VERSION, store.initialize())
    }

    @Test
    fun `a database of an unknown newer version is refused and keeps its data`() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(DurableSchema.schemaDdl())
                statement.execute("insert into kmp_work_schema (id, version) values (1, 99)")
            }
        }

        val failure = assertFailsWith<UnsupportedSchemaVersionException> { store.initialize() }
        assertEquals(99, failure.foundVersion)
        // The database was neither migrated nor emptied.
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select version from kmp_work_schema where id = 1").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(99, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `a newer schema version fails the startup of the backend`() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(DurableSchema.schemaDdl())
                statement.execute("insert into kmp_work_schema (id, version) values (1, 99)")
            }
        }

        val backend = backend()
        assertFailsWith<UnsupportedSchemaVersionException> { backend.start(RecordingHost()) }
    }

    @Test
    fun `reopening the database does not create a second periodic registration`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.enqueue(periodic("periodic-1", initialDelayMillis = 600_000)).value()
        first.close()

        val second = backend()
        second.start(RecordingHost())

        val rows = store.schedulerRows().filter { it.taskInstance == "periodic-1" }
        assertEquals(1, rows.size, "the restart created a second registration: ${rows.size}")
    }

    @Test
    fun `the schema of the scheduler table is created when it is missing`() = runBlocking {
        val backend = backend()
        backend.start(RecordingHost())

        val tables = dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "select count(*) from sqlite_master where type = 'table' and name = '" +
                        DurableSchema.DEFAULT_SCHEDULER_TABLE + "'"
                ).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }
        assertTrue(tables > 0, "the scheduler table was not created")
    }

    @Test
    fun `a work item of the previous version is not executed blindly`() = runBlocking {
        // The schema of the scheduler table belongs to the engine, but the backend creates it
        // when it is missing.
        store.initialize()
        // A registration whose payload belongs to a version this build does not understand.
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, execution_time, " +
                    "picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, "old-1")
                statement.setBytes(3, """{"schemaVersion":42,"workId":"old-1"}""".toByteArray())
                statement.setTimestamp(4, Timestamp(System.currentTimeMillis() + 60_000))
                statement.setBoolean(5, false)
                statement.setLong(6, 1)
                statement.executeUpdate()
            }
        }

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        assertEquals(0, host.countOf("old-1"), "the work item of an unknown version was executed")
        assertEquals(1, backend.unresolvedWork().size, "the work item was not reported")
    }
}
