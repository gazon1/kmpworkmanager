package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.io.File
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Requirement: the configured scheduler table name is used everywhere.
 *
 * The application owns the schema, the engine owns the rows. Both have to agree on the table
 * name, otherwise the engine writes into a table the application never created. The name also
 * ends up in DDL, so it must be validated before it is substituted into SQL.
 */
class SchemaOwnershipTest {

    private fun namesOfType(dataSource: DataSource, type: String): List<String> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select name from sqlite_master where type = '$type'").use { rs ->
                    val names = mutableListOf<String>()
                    while (rs.next()) names += rs.getString(1)
                    names
                }
            }
        }

    private fun rowCount(dataSource: DataSource, tableName: String): Int =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select count(*) from $tableName").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    @Test
    fun `the configured table name is used for the schema and for the engine`() {
        val dir = SpikeSupport.freshDir("schema-custom-table")
        val db = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(db)
        val backend = DurableSpikeBackend(
            dataSource,
            RecordingWorker(),
            SpikeConfig(tableName = "custom_tasks"),
        )
        try {
            backend.enqueue(
                BackendTaskRequest(
                    id = "custom-1",
                    trigger = TaskTrigger.OneTime(initialDelayMs = 600_000),
                    workerKey = "worker",
                    policy = ExistingPolicy.REPLACE,
                )
            )

            assertEquals(1, rowCount(dataSource, "custom_tasks"), "the row must live in the configured table")
            assertTrue(
                namesOfType(dataSource, "table").contains("custom_tasks"),
                "tables: ${namesOfType(dataSource, "table")}",
            )
            assertFalse(
                namesOfType(dataSource, "table").contains(SqliteSchema.TABLE_NAME),
                "the default table must not be created when another table name is configured",
            )

            val indexes = namesOfType(dataSource, "index").filter { it.startsWith("custom_tasks") }
            assertTrue(indexes.contains("custom_tasks_execution_time_idx"), "indexes: $indexes")
            assertTrue(indexes.contains("custom_tasks_last_heartbeat_idx"), "indexes: $indexes")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `schema initialisation is idempotent for a custom table name`() {
        val dir = SpikeSupport.freshDir("schema-custom-idempotent")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))

        SqliteSchema.initialize(dataSource, "custom_tasks")
        SqliteSchema.initialize(dataSource, "custom_tasks")

        assertEquals(1, namesOfType(dataSource, "table").count { it == "custom_tasks" })
        assertEquals(0, rowCount(dataSource, "custom_tasks"), "initialising must not wipe or insert rows")
    }

    @Test
    fun `an invalid table name is rejected before it can reach the schema`() {
        val dir = SpikeSupport.freshDir("schema-invalid-name")
        val db = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(db)

        assertFailsWith<IllegalArgumentException> {
            SqliteSchema.initialize(dataSource, "tasks; drop table other")
        }
        assertFailsWith<IllegalArgumentException> {
            DurableSpikeBackend(dataSource, RecordingWorker(), SpikeConfig(tableName = "tasks; drop table other"))
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteSchema.validateTableName("1_tasks")
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteSchema.validateTableName("")
        }

        // Nothing may have been created by the rejected statements.
        assertEquals(emptyList(), namesOfType(dataSource, "table"))
    }

    @Test
    fun `the schema is committed even when the DataSource disables autocommit`() {
        val dir = SpikeSupport.freshDir("schema-autocommit-off")
        val db: File = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(db, autoCommit = false)

        SqliteSchema.initialize(dataSource, "custom_tasks")

        // An independent connection must see the table: the schema belongs to the application and
        // is always committed, even when the DataSource hands out connections with autocommit off.
        val independent = SqliteDataSource(db)
        assertTrue(namesOfType(independent, "table").contains("custom_tasks"))
    }
}
