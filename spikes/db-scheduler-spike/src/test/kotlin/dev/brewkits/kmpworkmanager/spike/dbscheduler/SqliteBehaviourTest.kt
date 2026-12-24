package dev.brewkits.kmpworkmanager.spike.dbscheduler

import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Requirement 9: SQLite behaviour with the intended JDBC driver — file locking, WAL, busy
 * timeout, schema initialisation, restart and concurrent read/write behaviour.
 */
class SqliteBehaviourTest {

    @Test
    fun `the database runs in WAL mode and the schema initialisation is idempotent`() {
        val dir = SpikeSupport.freshDir("sqlite-wal")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))

        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA journal_mode").use { rs ->
                    rs.next()
                    assertEquals("wal", rs.getString(1).lowercase())
                }
            }
        }

        // Initialising twice must not fail and must not wipe anything.
        SqliteSchema.initialize(dataSource)
        SqliteSchema.initialize(dataSource)

        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "select name from sqlite_master where type = 'index' and tbl_name = '" +
                        SqliteSchema.TABLE_NAME + "'"
                ).use { rs ->
                    val indexes = mutableListOf<String>()
                    while (rs.next()) indexes += rs.getString(1)
                    // The index names are derived from the table name: SQLite index names live in
                    // the schema namespace, so a fixed name would collide with a second table.
                    assertTrue(
                        indexes.contains("${SqliteSchema.TABLE_NAME}_execution_time_idx"),
                        "indexes: $indexes",
                    )
                    assertTrue(
                        indexes.contains("${SqliteSchema.TABLE_NAME}_last_heartbeat_idx"),
                        "indexes: $indexes",
                    )
                }
            }
        }
    }

    @Test
    fun `a reader is not blocked by an open write transaction`() {
        val dir = SpikeSupport.freshDir("sqlite-reader")
        val writer = SqliteDataSource(SpikeSupport.dbFile(dir))
        val reader = SqliteDataSource(SpikeSupport.dbFile(dir))

        writer.connection.use { connection ->
            connection.createStatement().use { it.execute(SqliteSchema.DDL) }
            connection.autoCommit = false
            connection.prepareStatement(
                "insert into " + SqliteSchema.TABLE_NAME +
                    " (task_name, task_instance, execution_time, picked, version) values (?, ?, ?, 0, 1)"
            ).use {
                it.setString(1, DurableSpikeBackend.WORK_TASK)
                it.setString(2, "uncommitted")
                it.setTimestamp(3, java.sql.Timestamp.from(java.time.Instant.now()))
                it.executeUpdate()
            }

            // The writer has not committed yet, but WAL lets the reader proceed.
            val visible = reader.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("select count(*) from " + SqliteSchema.TABLE_NAME).use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }
            assertEquals(0, visible, "the reader must see the last committed state")
            connection.rollback()
        }
    }

    @Test
    fun `a second writer waits for the busy timeout and then fails`() {
        val dir = SpikeSupport.freshDir("sqlite-busy")
        val holder = SqliteDataSource(SpikeSupport.dbFile(dir))
        val contender = SqliteDataSource(SpikeSupport.dbFile(dir), busyTimeoutMillis = 300)

        holder.connection.use { connection ->
            connection.createStatement().use { it.execute(SqliteSchema.DDL) }
            connection.autoCommit = false
            connection.prepareStatement(
                "insert into " + SqliteSchema.TABLE_NAME +
                    " (task_name, task_instance, execution_time, picked, version) values (?, ?, ?, 0, 1)"
            ).use {
                it.setString(1, DurableSpikeBackend.WORK_TASK)
                it.setString(2, "locking")
                it.setTimestamp(3, java.sql.Timestamp.from(java.time.Instant.now()))
                it.executeUpdate()
            }

            val started = System.currentTimeMillis()
            val failure = assertFailsWith<SQLException> {
                contender.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeUpdate(
                            "update " + SqliteSchema.TABLE_NAME + " set version = version + 1"
                        )
                    }
                }
            }
            val waited = System.currentTimeMillis() - started
            assertTrue(
                failure.message!!.contains("locked") || failure.message!!.contains("busy"),
                "unexpected failure: ${failure.message}",
            )
            assertTrue(waited >= 200, "the busy timeout must be honoured, waited $waited ms")
            connection.rollback()
        }
    }

    @Test
    fun `the same database file can be reopened after a restart`() {
        val dir = SpikeSupport.freshDir("sqlite-restart")
        val db = SpikeSupport.dbFile(dir)

        val first = SqliteDataSource(db)
        val backend = DurableSpikeBackend(first, RecordingWorker())
        try {
            backend.enqueue(
                dev.brewkits.kmpworkmanager.backend.BackendTaskRequest(
                    id = "restart-1",
                    trigger = dev.brewkits.kmpworkmanager.background.domain.TaskTrigger.OneTime(60_000),
                    workerKey = "worker",
                )
            )
        } finally {
            backend.close()
        }

        val second = SqliteDataSource(db)
        val reopened = DurableSpikeBackend(second, RecordingWorker())
        try {
            assertEquals(1, reopened.rawRows().size)
            assertEquals("restart-1", reopened.rawRows().single().taskInstance)
        } finally {
            reopened.close()
        }
    }
}
