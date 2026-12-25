package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.task.TaskInstance
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The transaction experiment of issue #73.
 *
 * The durable backend keeps two stores: the scheduler's row and the library's metadata. The
 * question of the issue is whether the two can share **one** JDBC transaction with the pinned
 * db-scheduler 17.3.0 - and if not, what the smallest honest consistency protocol is.
 *
 * This module is the evidence. It is a spike: it is not published, no shipped module depends on
 * it, and nothing here is production code. The scenarios are deliberately narrow - they prove
 * what the engine does with a caller's transaction, not what a backend should do about it:
 *
 * 1. the engine's write is a **second commit**: it does not join the caller's transaction;
 * 2. the engine's write **can** join a caller's transaction - but only through a
 *    transaction-aware `DataSource`, which is a wrapper the library has to write and maintain;
 * 3. the engine **closes the connection it borrows after every statement**, so the wrapper has
 *    to neutralise the `close()` - without it, the engine's own write fails and the caller's
 *    transaction is destroyed;
 * 4. the engine **neither commits nor rolls back** the transaction it borrowed into: the caller
 *    alone decides whether it happens;
 * 5. the engine-driven writes - the claim, the heartbeat, the removal - are **separate
 *    transactions** that never join a caller's transaction and that wait for the write lock of
 *    the database while it is held.
 */
class SharedTransactionExperimentTest {

    companion object {
        private const val TASK_NAME = "tx-experiment"
        private const val META_TABLE = "kmp_work_meta"
    }

    // ── The fixtures ────────────────────────────────────────────────────────────────────────

    private fun freshDataSource(name: String): Pair<DataSource, java.io.File> {
        val dir = SpikeSupport.freshDir(name)
        val file = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(file)
        SqliteSchema.initialize(dataSource)
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "create table if not exists $META_TABLE (work_id text primary key, state text)"
                )
            }
        }
        return dataSource to file
    }

    private fun scheduler(dataSource: DataSource): Scheduler = Scheduler.create(
        dataSource,
        listOf(
            Tasks.oneTime<WorkEnvelope>(TASK_NAME, WorkEnvelope::class.java).execute { _, _ -> }
        ),
    )
        .serializer(EnvelopeSerializer())
        .tableName(SqliteSchema.TABLE_NAME)
        .threads(1)
        .pollingInterval(Duration.ofMillis(100))
        // SQLite has no `select ... for update`: the claim is an optimistic, versioned update.
        .pollUsingFetch(0.5, 3.0)
        .build()

    private fun envelope(workId: String) = WorkEnvelope(
        workId = workId,
        workerKey = "worker",
        triggerKind = WorkEnvelope.TRIGGER_ONE_TIME,
    )

    private fun countRows(dataSource: DataSource, table: String): Int = countRows(dataSource.connection, table)

    private fun countRows(connection: Connection, table: String): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("select count(*) from $table").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private fun insertMetadata(connection: Connection, workId: String) {
        connection.prepareStatement(
            "insert into $META_TABLE (work_id, state) values (?, ?)"
        ).use { statement ->
            statement.setString(1, workId)
            statement.setString(2, "ENQUEUED")
            statement.executeUpdate()
        }
    }

    // ── The scenarios ───────────────────────────────────────────────────────────────────────

    /**
     * The engine writes with a connection of its own: its write is a **second commit** and does
     * not join the transaction of the caller.
     */
    @Test
    fun `the engine's write is a second commit and does not join the caller's transaction`() {
        val (dataSource, file) = freshDataSource("tx-second-commit")
        val engine = scheduler(dataSource)
        try {
            // The caller holds an open **read** transaction: the engine's write is a write of its
            // own, and a read transaction does not block a writer in WAL mode.
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.executeQuery("select count(*) from $META_TABLE").use { rs ->
                        rs.next()
                    }
                }

                engine.scheduleIfNotExists(
                    TaskInstance(TASK_NAME, "w-1", envelope("w-1")),
                    Instant.now().plusSeconds(60),
                )

                // An independent connection already sees the engine's row: the engine committed
                // it on its own, while the caller's transaction is still open.
                assertEquals(
                    1,
                    countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME),
                    "the engine's write is committed on its own",
                )
                connection.rollback()
            }
        } finally {
            engine.stop()
        }
    }

    /**
     * A transaction-aware `DataSource` makes the engine's write join the caller's transaction:
     * the two rows are committed together, and a rollback discards both.
     *
     * This is the *only* way the two stores can share a transaction with the pinned engine - and
     * it is a wrapper the library has to write, not an API of the engine.
     */
    @Test
    fun `a transaction-aware DataSource makes the engine's write join the caller's transaction`() {
        val (dataSource, file) = freshDataSource("tx-aware")
        val aware = TransactionAwareDataSource(dataSource)
        val engine = scheduler(aware)
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                aware.bind(connection)
                try {
                    // The library's own write happens on the ambient connection ...
                    insertMetadata(connection, "w-2")
                    // ... and the engine's write goes to the same connection, because the wrapper
                    // hands the ambient transaction to the engine.
                    engine.scheduleIfNotExists(
                        TaskInstance(TASK_NAME, "w-2", envelope("w-2")),
                        Instant.now().plusSeconds(60),
                    )

                    // Nothing is committed yet: an independent connection sees neither row.
                    assertEquals(
                        0,
                        countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME),
                        "the engine's write is not committed before the transaction is",
                    )
                    assertEquals(
                        0,
                        countRows(SqliteDataSource(file), META_TABLE),
                        "the library's write is not committed before the transaction is",
                    )
                    // The ambient connection sees both rows: they are in one transaction.
                    assertEquals(1, countRows(connection, SqliteSchema.TABLE_NAME))
                    assertEquals(1, countRows(connection, META_TABLE))

                    connection.rollback()
                } finally {
                    aware.unbind()
                }
            }

            // The rollback discarded both rows: they were one transaction.
            assertEquals(0, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
            assertEquals(0, countRows(SqliteDataSource(file), META_TABLE))
        } finally {
            engine.stop()
        }
    }

    /**
     * The engine **closes the connection it borrows - after every statement**, not only at the
     * end of an operation. A shared transaction therefore needs a wrapper that neutralises the
     * `close()`: without it, the engine's own write fails and the caller's transaction is
     * destroyed.
     */
    @Test
    fun `the engine closes the connection it borrows, so a shared transaction needs a wrapper`() {
        val (dataSource, file) = freshDataSource("tx-close")
        // The naive wrapper: it hands the ambient connection to the engine as it is.
        val naive = TransactionAwareDataSource(dataSource, neutraliseClose = false)
        val engine = scheduler(naive)
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                naive.bind(connection)
                try {
                    // The engine reads the row first and closes the connection afterwards - the
                    // write that follows runs on a connection that is closed already.
                    val failure = assertFailsWith<Throwable> {
                        engine.scheduleIfNotExists(
                            TaskInstance(TASK_NAME, "w-3", envelope("w-3")),
                            Instant.now().plusSeconds(60),
                        )
                    }
                    assertTrue(
                        generateSequence(failure) { it.cause }.any {
                            it.message?.contains("closed") == true
                        },
                        "expected a failure about the closed connection, got: $failure",
                    )

                    // The engine closed the caller's connection.
                    assertTrue(
                        connection.isClosed,
                        "the engine closes the connection it borrows",
                    )
                    // The transaction is broken: it can no longer be committed.
                    val commitFailure = assertFailsWith<Throwable> { connection.commit() }
                    assertTrue(
                        generateSequence(commitFailure) { it.cause }.any { it is SQLException },
                        "expected the commit to fail on the closed connection, got: $commitFailure",
                    )
                } finally {
                    naive.unbind()
                }
            }

            // Nothing was committed: the engine's write never happened, and the caller's
            // transaction died with the connection the engine closed.
            assertEquals(
                0,
                countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME),
                "the engine's write was lost with the connection it closed",
            )
        } finally {
            engine.stop()
        }
    }

    /**
     * The engine **neither commits nor rolls back** the transaction it borrowed into: the caller
     * alone decides whether the engine's write happens.
     */
    @Test
    fun `the engine neither commits nor rolls back the transaction it borrowed into`() {
        val (dataSource, file) = freshDataSource("tx-neutral")
        val aware = TransactionAwareDataSource(dataSource)
        val engine = scheduler(aware)
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                aware.bind(connection)
                try {
                    engine.scheduleIfNotExists(
                        TaskInstance(TASK_NAME, "w-4", envelope("w-4")),
                        Instant.now().plusSeconds(60),
                    )

                    // The library's own write fails after the engine's write.
                    try {
                        throw IllegalStateException("the library's write failed")
                    } catch (cause: IllegalStateException) {
                        // The transaction is still alive: the engine did not roll it back.
                        assertFalse(connection.isClosed, "the engine did not close the transaction")
                        // ... and the engine's write is still pending in it.
                        assertEquals(1, countRows(connection, SqliteSchema.TABLE_NAME))
                        // The caller alone decides: the rollback discards the engine's write.
                        connection.rollback()
                    }
                } finally {
                    aware.unbind()
                }
            }

            // The engine neither committed the write nor rolled it back: the caller did.
            assertEquals(0, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
        } finally {
            engine.stop()
        }
    }

    /**
     * The engine-driven writes - the claim of a due row - are **separate transactions**: they
     * never join a caller's transaction, and while the caller holds the write lock of the
     * database the claim waits and the work item is delayed, not lost.
     */
    @Test
    fun `the engine's claim is a separate transaction that waits for the write lock`() {
        val (dataSource, file) = freshDataSource("tx-claim")
        val ran = java.util.concurrent.atomic.AtomicInteger()
        val engine = Scheduler.create(
            dataSource,
            listOf(
                Tasks.oneTime<WorkEnvelope>(TASK_NAME, WorkEnvelope::class.java).execute { _, _ ->
                    ran.incrementAndGet()
                }
            ),
        )
            .serializer(EnvelopeSerializer())
            .tableName(SqliteSchema.TABLE_NAME)
            .threads(1)
            .pollingInterval(Duration.ofMillis(100))
            .pollUsingFetch(0.5, 3.0)
            .build()
        try {
            // A row that is due right now, written directly - the engine owns the row, the test
            // owns the moment it becomes due.
            SpikeSupport.insertRawRow(
                dataSource = dataSource,
                taskName = TASK_NAME,
                taskInstance = "w-5",
                executionTimeMillis = System.currentTimeMillis() - 1_000,
            )

            // The caller holds the write lock of the database.
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                insertMetadata(connection, "w-5")

                engine.start()
                Thread.sleep(750)
                assertEquals(
                    0,
                    ran.get(),
                    "the claim of the engine is a separate transaction and waits for the lock",
                )

                connection.commit()
            }

            // The lock is released: the claim succeeds and the work item runs. The work item was
            // delayed, not lost.
            assertTrue(
                SpikeSupport.awaitUntil(10_000) { ran.get() > 0 },
                "the work item runs as soon as the write lock is released",
            )
            assertEquals(1, countRows(SqliteDataSource(file), META_TABLE))
        } finally {
            engine.stop()
        }
    }

    /**
     * A `DataSource` that hands the ambient transaction of the calling thread to whoever borrows
     * a connection - and nothing else.
     *
     * This is the wrapper the shared-transaction design would need. It exists here to measure what
     * it costs: the engine closes the connection it borrows after every statement, so the wrapper
     * has to neutralise the `close()` - and the engine's polling threads borrow their own
     * connections, because the ambient transaction is bound to one thread only.
     */
    private class TransactionAwareDataSource(
        private val delegate: DataSource,
        /** Whether the wrapper protects the ambient connection from the borrower's `close()`. */
        private val neutraliseClose: Boolean = true,
    ) : DataSource {

        private val ambient = ThreadLocal<Connection?>()

        fun bind(connection: Connection?) {
            ambient.set(connection)
        }

        fun unbind() {
            ambient.remove()
        }

        override fun getConnection(): Connection {
            val bound = ambient.get() ?: return delegate.connection
            if (!neutraliseClose) return bound
            return java.lang.reflect.Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { proxy, method, args ->
                if (method.name == "close") {
                    // The engine closes what it borrows: the ambient transaction must survive it.
                    null
                } else {
                    method.invoke(bound, *(args ?: emptyArray()))
                }
            } as Connection
        }

        override fun getConnection(username: String?, password: String?): Connection = getConnection()

        override fun getLogWriter(): PrintWriter? = null

        override fun setLogWriter(out: PrintWriter?) = Unit

        override fun setLoginTimeout(seconds: Int) = Unit

        override fun getLoginTimeout(): Int = 0

        override fun getParentLogger(): Logger = Logger.getLogger("tx-aware")

        override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

        override fun isWrapperFor(iface: Class<*>?): Boolean = false
    }
}
