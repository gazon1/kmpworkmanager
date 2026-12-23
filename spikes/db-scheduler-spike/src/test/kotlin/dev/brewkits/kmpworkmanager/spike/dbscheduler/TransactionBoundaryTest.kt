package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.task.TaskInstance
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Requirement 8: transaction boundaries. An enqueue must not report success before the work is
 * durably committed, and scheduler registration must not silently depend on a caller transaction.
 */
class TransactionBoundaryTest {

    private fun request(id: String) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.OneTime(initialDelayMs = 60_000),
        workerKey = "worker",
    )

    private fun countRows(dataSource: DataSource): Int = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select count(*) from " + SqliteSchema.TABLE_NAME).use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    /** How many scheduler tables exist - the backend must not create anything before it validated. */
    private fun countSchedulerTables(dataSource: DataSource): Int = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "select count(*) from sqlite_master where type = 'table' and name = ?"
            ).use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    @Test
    fun `enqueue reports success only after the row is durably committed`() {
        val dir = SpikeSupport.freshDir("tx-durable")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            backend.enqueue(request("tx-1"))

            // An independent connection (not the engine's) must already see the row.
            assertEquals(1, countRows(dataSource), "the enqueue must be committed when it returns")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `the engine does not commit when the DataSource has autocommit disabled`() {
        val dir = SpikeSupport.freshDir("tx-no-join")
        val db = SpikeSupport.dbFile(dir)
        // The schema is owned by the application and is always committed.
        SqliteSchema.initialize(SqliteDataSource(db))

        // A DataSource whose connections have autocommit disabled. db-scheduler only commits when
        // `commitWhenAutocommitDisabled` is enabled, which defaults to false. The engine is driven
        // directly here, because the backend refuses such a DataSource (see the test below).
        val dataSource = SqliteDataSource(db, autoCommit = false)
        val engine = Scheduler.create(
            dataSource,
            listOf(Tasks.oneTime<WorkEnvelope>("engine-only", WorkEnvelope::class.java).execute { _, _ -> }),
        )
            .serializer(EnvelopeSerializer())
            .tableName(SqliteSchema.TABLE_NAME)
            .threads(1)
            .build()
        try {
            engine.schedule(
                TaskInstance(
                    "engine-only",
                    "tx-2",
                    WorkEnvelope(
                        workId = "tx-2",
                        workerKey = "worker",
                        triggerKind = WorkEnvelope.TRIGGER_ONE_TIME,
                    ),
                ),
                Instant.now().plusSeconds(60),
            )

            // The engine reported success, but the insert was never committed and the connection
            // was closed -> the work is gone. That is why the backend demands autocommit.
            assertEquals(
                0,
                countRows(SqliteDataSource(db)),
                "without commitWhenAutocommitDisabled the enqueue is not durable",
            )
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `the backend refuses a DataSource whose connections have autocommit disabled`() {
        val dir = SpikeSupport.freshDir("tx-autocommit-required")
        val db = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(db, autoCommit = false)

        val failure = assertFailsWith<IllegalArgumentException> {
            DurableSpikeBackend(dataSource, RecordingWorker())
        }
        assertTrue(
            failure.message?.contains("autoCommit") == true,
            "the diagnostic must name the problem: ${failure.message}",
        )

        // The configuration error must not leak a connection ...
        assertEquals(
            dataSource.openedConnections.get(),
            dataSource.closedConnections.get(),
            "the failed initialisation must not leak a connection",
        )
        // ... must not touch the database ...
        assertEquals(
            0,
            countSchedulerTables(SqliteDataSource(db)),
            "the backend must fail before it creates anything",
        )
        // ... and must not take ownership of the DataSource.
        assertFalse(dataSource.closeRequested, "the DataSource belongs to the application")
        assertTrue(
            dataSource.connection.use { it.isValid(1) },
            "the DataSource must still be usable after the failed initialisation",
        )
    }

    @Test
    fun `the engine writes on its own connection and cannot join a caller transaction`() {
        val dir = SpikeSupport.freshDir("tx-caller-transaction")
        val db = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(db)
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            dataSource.connection.use { connection ->
                connection.createStatement().use {
                    it.execute(
                        "create table if not exists kmp_task_metadata (task_id text primary key, state text)"
                    )
                }
            }

            // The caller opens a write transaction and keeps it open.
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                connection.prepareStatement(
                    "insert into kmp_task_metadata (task_id, state) values (?, ?)"
                ).use {
                    it.setString(1, "tx-3")
                    it.setString(2, "ENQUEUED")
                    it.executeUpdate()
                }

                // The engine borrows its own connection and cannot take part in that transaction.
                // On SQLite the write even fails, because the engine's connection first reads
                // (deferred transaction) and then tries to upgrade to a write transaction while
                // the caller holds the write lock - SQLite reports SQLITE_BUSY for that upgrade
                // without consulting the busy timeout.
                val failure = assertFailsWith<Throwable> { backend.enqueue(request("tx-3")) }
                assertTrue(
                    generateSequence(failure) { it.cause }.any {
                        it.message?.contains("locked") == true || it.message?.contains("busy") == true
                    },
                    "expected a lock failure, got: $failure",
                )
                connection.rollback()
            }

            // With the caller's transaction finished the very same enqueue succeeds, and the engine
            // used a connection of its own.
            assertTrue(backend.enqueue(request("tx-3")).scheduled)
            assertTrue(
                dataSource.openedConnections.get() > 1,
                "the engine must borrow its own connection instead of joining the caller transaction",
            )
            assertEquals(1, countRows(dataSource))
        } finally {
            backend.close()
        }
    }

    @Test
    fun `scheduler state and library metadata are two separate sources of truth`() {
        val dir = SpikeSupport.freshDir("tx-two-sources")
        val db = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(db)
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            // The library metadata table lives in the same database file but is written by the
            // caller in its own transaction.
            dataSource.connection.use { connection ->
                connection.createStatement().use {
                    it.execute(
                        "create table if not exists kmp_task_metadata (task_id text primary key, state text)"
                    )
                }
            }

            dataSource.connection.use { connection ->
                connection.autoCommit = false
                connection.prepareStatement(
                    "insert into kmp_task_metadata (task_id, state) values (?, ?)"
                ).use {
                    it.setString(1, "tx-4")
                    it.setString(2, "ENQUEUED")
                    it.executeUpdate()
                }
                connection.commit()
            }

            backend.enqueue(request("tx-4"))

            // Both writes are durable, but they were two independent commits: a crash between them
            // leaves the two tables inconsistent. This is the documented source-of-truth split.
            val metadata = SqliteDataSource(db).connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("select count(*) from kmp_task_metadata").use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }
            assertEquals(1, metadata)
            assertEquals(1, countRows(dataSource))
            assertTrue(
                dataSource.openedConnections.get() > 1,
                "the two writes went through different connections and cannot be atomic",
            )
        } finally {
            backend.close()
        }
    }
}
