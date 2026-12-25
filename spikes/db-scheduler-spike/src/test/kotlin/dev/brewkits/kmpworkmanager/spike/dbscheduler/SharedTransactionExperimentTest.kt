package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.task.TaskInstance
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import java.lang.reflect.InvocationTargetException
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The transaction experiment of issue #73.
 *
 * The durable backend keeps two stores: the scheduler's row and the library's metadata. The
 * question of the issue is whether the two can share **one** JDBC transaction with the pinned
 * db-scheduler 17.3.0 - and if not, what is the smallest honest consistency protocol is.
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
 *    transactions** that never join a caller's transaction. While another connection holds the
 *    write lock, the claim does not commit and the work item does not run;
 * 6. the claim of a due row **waits for the busy timeout** of the database and then fails with
 *    `SQLITE_BUSY` if the lock is held longer - and the engine retries it on a later poll, so
 *    the work item is delayed, never lost.
 *
 * The claim scenarios do not sleep: a [StatementObserver] watches the statements the engine
 * executes, so the moment of the claim attempt is **observed** instead of guessed.
 */
class SharedTransactionExperimentTest {

    companion object {
        private const val TASK_NAME = "tx-experiment"
        private const val META_TABLE = "kmp_work_meta"

        /** How long a scenario waits for an observed event before it gives up. */
        private const val AWAIT_SECONDS = 30L

        /**
         * The busy timeout of the scenario that proves the `SQLITE_BUSY` behaviour. It is short on
         * purpose: the timeout is a setting of the **consumer's** `DataSource`, not of the engine,
         * and a short one keeps the scenario quick. The default of the spike's `DataSource` is
         * 5 seconds.
         */
        private const val SHORT_BUSY_TIMEOUT_MILLIS = 300
    }

    // ── The fixtures ────────────────────────────────────────────────────────────────────────

    private fun freshDataSource(
        name: String,
        busyTimeoutMillis: Int = 5_000,
    ): Pair<DataSource, java.io.File> {
        val dir = SpikeSupport.freshDir(name)
        val file = SpikeSupport.dbFile(dir)
        val dataSource = SqliteDataSource(file, busyTimeoutMillis = busyTimeoutMillis)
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

    private fun scheduler(dataSource: DataSource, onExecute: () -> Unit = {}): Scheduler = Scheduler.create(
        dataSource,
        listOf(
            Tasks.oneTime<WorkEnvelope>(TASK_NAME, WorkEnvelope::class.java).execute { _, _ -> onExecute() }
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

    /** The rows the engine has **claimed** - visible to a reader only after a commit. */
    private fun claimedRows(dataSource: DataSource): Int = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "select count(*) from " + SqliteSchema.TABLE_NAME + " where picked = 1"
            ).use { rs ->
                rs.next()
                rs.getInt(1)
            }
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

                    // The neutralised close() left the ambient connection open: the transaction
                    // the engine borrowed into is still alive.
                    assertFalse(
                        connection.isClosed,
                        "the engine must not close the ambient connection",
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
                    val chain = generateSequence(failure) { it.cause }.toList()
                    val described = chain.joinToString(" -> ") {
                        it.javaClass.simpleName + (it.message?.let { m -> ": " + m } ?: "")
                    }
                    assertTrue(
                        chain.any {
                            it is SQLException && it.message?.contains("closed") == true
                        },
                        "expected the JDBC failure about the closed connection, got: " + described,
                    )
                    // The wrapper must not hide the JDBC failure behind a reflection artefact: the
                    // engine has to see the SQLException it would see without a wrapper.
                    assertTrue(
                        chain.none { it is InvocationTargetException },
                        "the proxy must not mask the JDBC exception, got: " + described,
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
     * never join a caller's transaction.
     *
     * While the caller holds the write lock of the database, the claim does not commit and the
     * work item does not run. The claim attempt is **observed** (the observer sees the statement
     * the engine starts), so the scenario does not depend on a sleep.
     */
    @Test
    fun `the engine's claim is a separate transaction that waits for the write lock`() {
        val (dataSource, file) = freshDataSource("tx-claim")
        val observer = StatementObserver(dataSource)
        val executed = CountDownLatch(1)
        val ran = AtomicInteger()
        val engine = scheduler(observer) {
            ran.incrementAndGet()
            executed.countDown()
        }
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
                val callerConnection = System.identityHashCode(connection)

                engine.start()

                // The claim attempt is observed, not waited for with a sleep: the latch fires
                // when the engine *starts* the claim statement - while the lock is still held.
                assertTrue(
                    observer.claimStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                    "the engine attempts the claim of the due row",
                )
                val attempt = observer.claimAttempts().first()
                assertTrue(
                    attempt.autoCommit,
                    "the claim runs in the engine's own auto-commit transaction",
                )
                assertNotEquals(
                    callerConnection,
                    attempt.connectionId,
                    "the claim runs on the engine's own connection, not on the caller's",
                )
                assertEquals(
                    0,
                    ran.get(),
                    "the work item does not run while the write lock is held",
                )
                assertEquals(
                    0,
                    claimedRows(SqliteDataSource(file)),
                    "the claim is not committed while the write lock is held",
                )

                // The lock is released: the waiting claim succeeds.
                connection.commit()
            }

            // The lock is released: the claim succeeds and the work item runs. The work item was
            // delayed, not lost.
            assertTrue(
                executed.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                "the work item runs as soon as the write lock is released",
            )
            assertEquals(1, countRows(SqliteDataSource(file), META_TABLE))
        } finally {
            engine.stop()
        }
    }

    /**
     * The claim does not wait forever: SQLite's busy handler gives up after the busy timeout of
     * the consumer's `DataSource`, and the claim statement then fails with `SQLITE_BUSY`.
     *
     * The engine retries the claim on a later poll, so the work item is delayed, never lost.
     */
    @Test
    fun `the engine's claim fails with SQLITE_BUSY when the lock outlives the busy timeout`() {
        val (dataSource, file) = freshDataSource(
            "tx-claim-busy",
            busyTimeoutMillis = SHORT_BUSY_TIMEOUT_MILLIS,
        )
        val observer = StatementObserver(dataSource)
        val executed = CountDownLatch(1)
        val ran = AtomicInteger()
        val engine = scheduler(observer) {
            ran.incrementAndGet()
            executed.countDown()
        }
        try {
            SpikeSupport.insertRawRow(
                dataSource = dataSource,
                taskName = TASK_NAME,
                taskInstance = "w-6",
                executionTimeMillis = System.currentTimeMillis() - 1_000,
            )

            dataSource.connection.use { connection ->
                connection.autoCommit = false
                insertMetadata(connection, "w-6")

                engine.start()

                // The failure is observed: the latch fires when the claim statement fails, which
                // happens while the lock is still held.
                assertTrue(
                    observer.claimFailed.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                    "the claim attempt fails while the write lock is held",
                )
                val failure = observer.claimAttempts().first { it.failed }
                assertTrue(
                    failure.error?.contains("locked") == true ||
                        failure.error?.contains("busy") == true ||
                        failure.error?.contains("SQLITE_BUSY") == true,
                    "expected a busy database, got: " + failure.error,
                )
                assertEquals(
                    0,
                    ran.get(),
                    "the work item does not run while the write lock is held",
                )
                assertEquals(
                    0,
                    claimedRows(SqliteDataSource(file)),
                    "no claim is committed while the write lock is held",
                )

                connection.commit()
            }

            // The engine retried the claim after the lock was released: the work item runs.
            assertTrue(
                executed.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                "the retried claim runs the work item after the lock is released",
            )
            assertEquals(1, countRows(SqliteDataSource(file), META_TABLE))
        } finally {
            engine.stop()
        }
    }

}
