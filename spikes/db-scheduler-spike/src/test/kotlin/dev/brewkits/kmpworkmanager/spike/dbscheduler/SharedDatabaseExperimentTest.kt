package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.task.TaskInstance
import com.github.kagkarlsson.scheduler.task.helper.Tasks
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
import kotlin.test.assertTrue

/**
 * The experiment of the **shared database** (issue #73, research of db-scheduler 17.3.0).
 *
 * ADR-004 keeps two stores: the scheduler's row and the library's own metadata. The question of
 * this experiment is what happens when both stores live in **one** SQLite file - and how much of
 * the atomicity of a single transaction is really reachable.
 *
 * The scenarios separate the four things that are easy to confuse:
 *
 * - one **physical file**;
 * - one **DataSource**;
 * - one JDBC **Connection**;
 * - one SQLite **transaction**.
 *
 * The engine under evaluation is db-scheduler 17.3.0 with the sqlite-jdbc 3.55.0.0 driver. Every
 * assertion reads the **real rows** of the database through an independent connection - never a
 * mock of `commit()` or `rollback()`.
 */
class SharedDatabaseExperimentTest {

    companion object {
        private const val TASK_NAME = "db-experiment"
        private const val META_TABLE = "kmp_work_meta"

        /** How long a scenario waits for an observed event before it gives up. */
        private const val AWAIT_SECONDS = 30L

        /**
         * The busy timeout of the scenarios that measure the lock contention. It is short on
         * purpose: the timeout belongs to the **consumer's** `DataSource`, not to the engine.
         */
        private const val SHORT_BUSY_TIMEOUT_MILLIS = 300
    }

    // ── The fixtures ────────────────────────────────────────────────────────────────────────

    /**
     * A fresh SQLite file that holds **both** tables: the scheduler's table and the library's own
     * metadata table. This is the layout of the variant "one database".
     */
    private fun freshDatabase(name: String, busyTimeoutMillis: Int = 5_000): Triple<DataSource, DataSource, java.io.File> {
        val dir = SpikeSupport.freshDir(name)
        val file = SpikeSupport.dbFile(dir)
        val first = SqliteDataSource(file, busyTimeoutMillis = busyTimeoutMillis)
        val second = SqliteDataSource(file, busyTimeoutMillis = busyTimeoutMillis)
        SqliteSchema.initialize(first)
        first.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "create table if not exists $META_TABLE (work_id text primary key, state text)"
                )
            }
        }
        return Triple(first, second, file)
    }

    private fun scheduler(dataSource: DataSource, onExecute: () -> Unit = {}): Scheduler =
        Scheduler.create(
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

    private fun countRows(connection: Connection, table: String): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("select count(*) from $table").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    /** The rows of the given table, read through an **independent** connection. */
    private fun countRows(dataSource: DataSource, table: String): Int =
        countRows(dataSource.connection, table)

    /** The rows of the given table that match the condition, read through an **independent** connection. */
    private fun countRows(dataSource: DataSource, table: String, where: String): Int =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select count(*) from $table where $where").use { rs ->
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

    private fun schedule(engine: Scheduler, workId: String) {
        engine.scheduleIfNotExists(
            TaskInstance(TASK_NAME, workId, envelope(workId)),
            Instant.now().plusSeconds(60),
        )
    }

    // ── The scenarios ───────────────────────────────────────────────────────────────────────

    /**
     * One physical file can hold both tables: the names of the tables and of the indexes live in
     * one namespace, and they do not collide.
     */
    @Test
    fun `one file holds the scheduler's table and the library's table`() {
        val (first, _, file) = freshDatabase("db-one-file")
        val objects = first.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "select type, name from sqlite_master where type in ('table', 'index')" +
                        " order by type, name"
                ).use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(rs.getString(1) + ":" + rs.getString(2))
                        }
                    }
                }
            }
        }

        assertTrue(
            objects.contains("table:$META_TABLE"),
            "the library's table is in the file, got: $objects",
        )
        assertTrue(
            objects.contains("table:${SqliteSchema.TABLE_NAME}"),
            "the scheduler's table is in the file, got: $objects",
        )
        // The names are unique: two tables in one file never share an index name.
        val names = objects.map { it.substringAfter(":") }
        assertEquals(names.size, names.distinct().size, "the names in one file are unique: $names")
        assertTrue(file.exists(), "the file exists: ${file.absolutePath}")
    }

    /**
     * A transaction-aware `DataSource` lets the engine's write join the caller's transaction: the
     * commit publishes **both** rows of the one file at once.
     */
    @Test
    fun `the engine's write joins the caller's transaction of the one file`() {
        val (first, _, file) = freshDatabase("db-shared-commit")
        val aware = TransactionAwareDataSource(first)
        val engine = scheduler(aware)
        try {
            first.connection.use { connection ->
                connection.autoCommit = false
                aware.bind(connection)
                try {
                    insertMetadata(connection, "w-1")
                    schedule(engine, "w-1")

                    // Nothing is published yet: the commit of the caller is still pending.
                    assertEquals(0, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
                    assertEquals(0, countRows(SqliteDataSource(file), META_TABLE))

                    connection.commit()
                } finally {
                    aware.unbind()
                }
            }

            // The commit published both rows: they were one transaction.
            assertEquals(1, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
            assertEquals(1, countRows(SqliteDataSource(file), META_TABLE))
        } finally {
            engine.stop()
        }
    }

    /**
     * The rollback of the same transaction discards **both** rows: the engine's write is not
     * published on its own.
     */
    @Test
    fun `the rollback of the shared transaction discards both rows`() {
        val (first, _, file) = freshDatabase("db-shared-rollback")
        val aware = TransactionAwareDataSource(first)
        val engine = scheduler(aware)
        try {
            first.connection.use { connection ->
                connection.autoCommit = false
                aware.bind(connection)
                try {
                    insertMetadata(connection, "w-2")
                    schedule(engine, "w-2")
                    connection.rollback()
                } finally {
                    aware.unbind()
                }
            }

            assertEquals(0, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
            assertEquals(0, countRows(SqliteDataSource(file), META_TABLE))
        } finally {
            engine.stop()
        }
    }

    /**
     * The engine borrows the **ambient connection itself** - not a second one of its own - and it
     * closes the statements it prepared, but not the connection.
     */
    @Test
    fun `the engine borrows the ambient connection and closes only its statements`() {
        val (first, _, file) = freshDatabase("db-borrowed-connection")
        val aware = TransactionAwareDataSource(first)
        val observer = StatementObserver(aware)
        val engine = scheduler(observer)
        try {
            first.connection.use { connection ->
                connection.autoCommit = false
                aware.bind(connection)
                try {
                    val ambientId = System.identityHashCode(connection)
                    schedule(engine, "w-3")

                    assertTrue(
                        aware.borrowedConnections.isNotEmpty() &&
                            aware.borrowedConnections.all { it == ambientId },
                        "the engine borrowed the ambient connection and nothing else: " +
                            aware.borrowedConnections,
                    )
                    assertFalse(connection.isClosed, "the engine did not close the ambient connection")
                    assertTrue(
                        observer.leakedStatements().isEmpty(),
                        "the engine closed every statement it prepared: " +
                            observer.leakedStatements(),
                    )
                    connection.commit()
                } finally {
                    aware.unbind()
                }
            }
            assertEquals(1, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
        } finally {
            engine.stop()
        }
    }

    /**
     * An error between the two writes discards **both** of them: the transaction is the unit of
 * atomicity, not the two writes.
     */
    @Test
    fun `an error between the two writes rolls both of them back`() {
        val (first, _, file) = freshDatabase("db-error-between")
        val aware = TransactionAwareDataSource(first)
        val engine = scheduler(aware)
        try {
            first.connection.use { connection ->
                connection.autoCommit = false
                aware.bind(connection)
                try {
                    insertMetadata(connection, "w-4")
                    schedule(engine, "w-4")
                    // The library's own work fails after the engine's write.
                    throw IllegalStateException("the library's write failed")
                } catch (failure: IllegalStateException) {
                    connection.rollback()
                } finally {
                    aware.unbind()
                }
            }

            assertEquals(0, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
            assertEquals(0, countRows(SqliteDataSource(file), META_TABLE))
        } finally {
            engine.stop()
        }
    }

    /**
     * Two `DataSource`s on **one file** do not share a transaction: the engine's write is
     * committed by its own connection, and the rollback of the caller does not touch it.
     */
    @Test
    fun `two DataSources on one file have a transaction each`() {
        val (first, second, file) = freshDatabase("db-two-datasources")
        val engine = scheduler(second)
        try {
            first.connection.use { connection ->
                connection.autoCommit = false

                // The engine writes through the **second** DataSource, in a transaction of its
                // own: the row is published immediately.
                schedule(engine, "w-5")
                assertEquals(
                    1,
                    countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME),
                    "the engine's write is committed on its own",
                )

                // The caller's transaction sees the committed row - it is a different
                // transaction, not an open one of the caller's.
                assertEquals(1, countRows(connection, SqliteSchema.TABLE_NAME))

                // The caller's own write is pending in the caller's transaction ...
                insertMetadata(connection, "w-5")
                connection.rollback()
            }

            // The rollback discarded the caller's write and left the engine's write alone: the
            // two transactions are independent, although they share one file.
            assertEquals(0, countRows(SqliteDataSource(file), META_TABLE))
            assertEquals(1, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
        } finally {
            engine.stop()
        }
    }

    /**
     * The two `DataSource`s contend for the **same file**: while the caller holds the write lock,
     * the engine's write fails with `SQLITE_BUSY` instead of joining the caller's transaction.
     */
    @Test
    fun `a write transaction of one DataSource blocks the write of the other`() {
        val (first, second, file) = freshDatabase(
            "db-two-datasources-busy",
            busyTimeoutMillis = SHORT_BUSY_TIMEOUT_MILLIS,
        )
        val engine = scheduler(second)
        try {
            first.connection.use { connection ->
                connection.autoCommit = false
                // The write lock of the file is held by the caller.
                insertMetadata(connection, "w-6")

                val failure = assertFailsWith<Throwable> { schedule(engine, "w-6") }
                val described = generateSequence(failure) { it.cause }.joinToString(" -> ") {
                    it.javaClass.simpleName + (it.message?.let { m -> ": " + m } ?: "")
                }
                assertTrue(
                    generateSequence(failure) { it.cause }
                        .filterIsInstance<SQLException>()
                        .any {
                            it.message?.contains("locked") == true ||
                                it.message?.contains("busy") == true
                        },
                    "expected a busy database, got: $described",
                )

                // The failed registration left no row behind.
                assertEquals(0, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))

                // The lock is released: the registration succeeds - it is the same call, retried.
                connection.rollback()
            }

            schedule(engine, "w-6")
            assertEquals(1, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
        } finally {
            engine.stop()
        }
    }

    /**
     * The registration is idempotent: the same instance is registered once, even when the
     * registration happens inside a transaction.
     */
    @Test
    fun `the registration of the same instance is idempotent`() {
        val (first, _, file) = freshDatabase("db-idempotent")
        val aware = TransactionAwareDataSource(first)
        val engine = scheduler(aware)
        try {
            first.connection.use { connection ->
                connection.autoCommit = false
                aware.bind(connection)
                try {
                    schedule(engine, "w-7")
                    schedule(engine, "w-7")
                    connection.commit()
                } finally {
                    aware.unbind()
                }
            }
            assertEquals(1, countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME))
        } finally {
            engine.stop()
        }
    }

    /**
     * A claim and a registration compete for the write lock of the one file. The claim attempt is
     * **observed** (the observer sees the statement the engine starts), so the scenario does not
     * depend on a sleep.
     */
    @Test
    fun `a claim and a registration compete for the write lock of the one file`() {
        val (first, _, file) = freshDatabase(
            "db-claim-vs-registration",
            busyTimeoutMillis = SHORT_BUSY_TIMEOUT_MILLIS,
        )
        val observer = StatementObserver(first)
        val executed = CountDownLatch(1)
        val ran = AtomicInteger()
        val engine = scheduler(observer) {
            ran.incrementAndGet()
            executed.countDown()
        }
        try {
            // A row that is due right now, written directly.
            SpikeSupport.insertRawRow(
                dataSource = first,
                taskName = TASK_NAME,
                taskInstance = "w-8",
                executionTimeMillis = System.currentTimeMillis() - 1_000,
            )

            first.connection.use { connection ->
                connection.autoCommit = false
                // The write lock of the file is held by the caller.
                insertMetadata(connection, "w-8")

                engine.start()

                // The claim attempt is observed, not waited for with a sleep.
                assertTrue(
                    observer.claimStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                    "the engine attempts the claim of the due row",
                )
                assertEquals(
                    0,
                    ran.get(),
                    "the work item does not run while the write lock is held",
                )

                // A registration of another instance competes for the same lock: it fails with a
                // busy database instead of waiting for the caller.
                val failure = assertFailsWith<Throwable> { schedule(engine, "w-9") }
                assertTrue(
                    generateSequence(failure) { it.cause }
                        .any { it is SQLException },
                    "expected a JDBC failure of the busy database, got: $failure",
                )

                // The lock is released: the claim succeeds and the work item runs.
                connection.commit()
            }

            assertTrue(
                executed.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                "the work item runs as soon as the write lock is released",
            )

            // The registration that failed is retried after the lock is released: it succeeds and
            // the row of that instance appears exactly once.
            //
            // The counts are scoped to the instances on purpose: the engine removes the row of the
            // completed work item **after** the task body returns, so the total number of rows in
            // the scheduler's table depends on the moment the row is read.
            schedule(engine, "w-9")
            assertEquals(
                1,
                countRows(SqliteDataSource(file), SqliteSchema.TABLE_NAME, "task_instance = 'w-9'"),
                "the retried registration has exactly one row",
            )
            assertEquals(
                1,
                countRows(SqliteDataSource(file), META_TABLE),
                "the engine writes its own table only - the metadata of the file is the library's",
            )
        } finally {
            engine.stop()
        }
    }
}
