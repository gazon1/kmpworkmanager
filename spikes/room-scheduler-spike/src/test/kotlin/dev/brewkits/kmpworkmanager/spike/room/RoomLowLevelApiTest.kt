package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.PooledConnection
import androidx.room3.Room
import androidx.room3.useReaderConnection
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The API/runtime verification behind the compatibility report for Room 3.0.3 / SQLite 2.7.1. */
class RoomLowLevelApiTest {
    @Test
    fun `resolved Room and bundled SQLite runtime coordinates and SQLite version are recorded`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("runtime-compat")
        val db = RoomTestSupport.open(file)
        try {
            val sqliteVersion = db.useReaderConnection { connection ->
                connection.usePrepared("SELECT sqlite_version()") { statement ->
                    assertTrue(statement.step())
                    statement.getText(0)
                }
            }
            val journalMode = db.useReaderConnection { connection ->
                connection.usePrepared("PRAGMA journal_mode") { statement ->
                    assertTrue(statement.step())
                    statement.getText(0)
                }
            }
            val busyTimeout = db.useReaderConnection { connection ->
                connection.usePrepared("PRAGMA busy_timeout") { statement ->
                    assertTrue(statement.step())
                    statement.getLong(0)
                }
            }
            assertTrue(
                sqliteVersion.matches(Regex("3\\.\\d+\\.\\d+")),
                "unexpected SQLite version: $sqliteVersion",
            )
            assertEquals("wal", journalMode.lowercase(), "Room defaults to WAL journal mode")
            assertEquals(3_000L, busyTimeout, "Room configures a 3000 ms busy timeout")

            val roomLocation = Room::class.java.protectionDomain.codeSource.location.toString()
            val sqliteLocation = BundledSQLiteDriver::class.java.protectionDomain.codeSource.location.toString()
            val coroutinesLocation = CoroutineScope::class.java.protectionDomain.codeSource.location.toString()
            val javaVersion = System.getProperty("java.version")
            val javaSpec = System.getProperty("java.specification.version")
            assertTrue(
                roomLocation.contains("room3-runtime-jvm-3.0.3"),
                "Room runtime must resolve to room3-runtime-jvm 3.0.3, was $roomLocation",
            )
            assertTrue(
                sqliteLocation.contains("sqlite-bundled-jvm-2.7.1"),
                "bundled SQLite must resolve to sqlite-bundled-jvm 2.7.1, was $sqliteLocation",
            )
            assertTrue(
                coroutinesLocation.contains("kotlinx-coroutines-core-jvm-1.9.0"),
                "coroutines must resolve to 1.9.0, was $coroutinesLocation",
            )
            assertNull(
                Thread.currentThread().contextClassLoader?.getResource("org/sqlite/JDBC.class"),
                "the Room spike classpath must not contain the Xerial JDBC driver",
            )

            val workDir = File(System.getProperty("room.workDir") ?: "build/room-spike-work")
            workDir.mkdirs()
            File(workDir, "runtime-evidence.txt").writeText(
                listOf(
                    "room3-runtime-jvm=3.0.3",
                    "room3-runtime=$roomLocation",
                    "sqlite-bundled-jvm=2.7.1",
                    "sqlite-bundled=$sqliteLocation",
                    "kotlinx-coroutines-core-jvm=1.9.0",
                    "coroutines=$coroutinesLocation",
                    "sqlite_version=$sqliteVersion",
                    "journal_mode=$journalMode",
                    "busy_timeout_ms=$busyTimeout",
                    "java_version=$javaVersion",
                    "java_spec=$javaSpec",
                    "jdbc_driver_present=false",
                ).joinToString("\n"),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `useWriterConnection acquires the Room-managed writer connection`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("writer-connection")
        val db = RoomTestSupport.open(file)
        try {
            SchedulerSchema.ensureSchema(db)
            db.useWriterConnection { transactor ->
                assertFalse(transactor.inTransaction(), "no transaction is open when entering the block")
                transactor.immediateTransaction {
                    assertTrue(transactor.inTransaction(), "immediateTransaction must open a transaction")
                    updateCount(
                        "INSERT INTO app_note (id, body) VALUES (?, ?)",
                        "writer-1",
                        "written",
                    )
                }
                assertFalse(transactor.inTransaction(), "the transaction ended before the block returns")
            }
            assertEquals("written", db.noteDao().find("writer-1")?.body)
        } finally {
            db.close()
        }
    }

    @Test
    fun `withWriteTransaction and immediateTransaction group raw SQL into one commit or rollback`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("transaction-grouping")
        val db = RoomTestSupport.open(file)
        try {
            SchedulerSchema.ensureSchema(db)

            // withWriteTransaction: rollback on exception.
            val failedWithWrite = runCatching {
                db.withWriteTransaction {
                    updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "w-rollback-1", "a")
                    updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "w-rollback-2", "b")
                    throw IllegalStateException("rollback two statements")
                }
            }
            assertTrue(failedWithWrite.isFailure)
            assertEquals(0, rawInt(db, "SELECT COUNT(*) FROM app_note WHERE id LIKE 'w-rollback-%'"))

            // withWriteTransaction: commit of two statements.
            db.withWriteTransaction {
                updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "w-commit-1", "a")
                updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "w-commit-2", "b")
            }
            assertEquals(2, rawInt(db, "SELECT COUNT(*) FROM app_note WHERE id LIKE 'w-commit-%'"))

            // immediateTransaction through useWriterConnection: rollback on exception.
            val failedImmediate = runCatching {
                db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "i-rollback-1", "a")
                        updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "i-rollback-2", "b")
                        throw IllegalStateException("rollback immediate transaction")
                    }
                }
            }
            assertTrue(failedImmediate.isFailure)
            assertEquals(0, rawInt(db, "SELECT COUNT(*) FROM app_note WHERE id LIKE 'i-rollback-%'"))

            // immediateTransaction: commit of two statements.
            db.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "i-commit-1", "a")
                    updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "i-commit-2", "b")
                }
            }
            assertEquals(2, rawInt(db, "SELECT COUNT(*) FROM app_note WHERE id LIKE 'i-commit-%'"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `usePrepared supports binding stepping reading columns affected counts and guarded updates`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("use-prepared")
        val db = RoomTestSupport.open(file)
        try {
            SchedulerSchema.ensureSchema(db)
            db.withWriteTransaction {
                execSql("CREATE TABLE probe (id TEXT PRIMARY KEY, n INTEGER, txt TEXT, dbl REAL, raw BLOB)")
                usePrepared("INSERT INTO probe (id, n, txt, dbl, raw) VALUES (?, ?, ?, ?, ?)") { statement ->
                    statement.bindText(1, "p1")
                    statement.bindLong(2, 42L)
                    statement.bindText(3, "hello")
                    statement.bindDouble(4, 1.5)
                    statement.bindBlob(5, byteArrayOf(1, 2, 3))
                    assertFalse(statement.step(), "an INSERT step returns no row")
                }
                usePrepared("INSERT INTO probe (id, n, txt, dbl, raw) VALUES (?, ?, ?, ?, ?)") { statement ->
                    statement.bindText(1, "p2")
                    statement.bindLong(2, -1L)
                    statement.bindNull(3)
                    statement.bindDouble(4, 0.0)
                    statement.bindNull(5)
                    statement.step()
                }

                usePrepared("SELECT id, n, txt, dbl, raw FROM probe WHERE id = ?") { statement ->
                    statement.bindText(1, "p1")
                    assertTrue(statement.step())
                    assertEquals(5, statement.getColumnCount())
                    assertEquals("id", statement.getColumnName(0))
                    assertEquals("p1", statement.getText(0))
                    assertEquals(42L, statement.getLong(1))
                    assertEquals(42, statement.getInt(1))
                    assertEquals("hello", statement.getText(2))
                    assertEquals(1.5, statement.getDouble(3))
                    assertContentEquals(byteArrayOf(1, 2, 3), statement.getBlob(4))
                    assertFalse(statement.step(), "one row is returned")
                }
                usePrepared("SELECT txt, raw FROM probe WHERE id = ?") { statement ->
                    statement.bindText(1, "p2")
                    assertTrue(statement.step())
                    assertTrue(statement.isNull(0))
                    assertNull((if (statement.isNull(0)) null else statement.getText(0)))
                    assertTrue(statement.isNull(1))
                }

                // Guarded update: exactly one row changes the first time, zero the second.
                val firstChange = updateCount(
                    "UPDATE probe SET n = ? WHERE id = ? AND n = ?",
                    43L, "p1", 42L,
                )
                assertEquals(1, firstChange)
                val secondChange = updateCount(
                    "UPDATE probe SET n = ? WHERE id = ? AND n = ?",
                    44L, "p1", 42L,
                )
                assertEquals(0, secondChange)
                usePrepared("SELECT n FROM probe WHERE id = ?") { statement ->
                    statement.bindText(1, "p1")
                    assertTrue(statement.step())
                    assertEquals(43L, statement.getLong(0))
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `a throwing statement rolls back and releases the connection`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("statement-exception")
        val db = RoomTestSupport.open(file)
        try {
            SchedulerSchema.ensureSchema(db)
            assertFailsWith<IllegalStateException> {
                db.withWriteTransaction {
                    updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "exception-row", "x")
                    error("injected failure after raw write")
                }
            }
            assertNull(db.noteDao().find("exception-row"))
            db.withWriteTransaction {
                updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "after-exception", "ok")
            }
            assertEquals("ok", db.noteDao().find("after-exception")?.body)
        } finally {
            db.close()
        }
    }
}
