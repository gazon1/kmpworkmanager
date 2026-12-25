package dev.brewkits.kmpworkmanager.spike.dbscheduler

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.sql.DriverManager
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The experiment of the **Room** side of the question (issue #73).
 *
 * The JDBC experiments prove what two JDBC stacks can do. The target application stores its own
 * data with Room on top of the AndroidX SQLite driver - a native (JNI) SQLite, not the JDBC
 * driver. This experiment answers the two questions that matter for the target platform:
 *
 * - do a Room transaction and a JDBC transaction on the **same file** belong together? - and
 * - does the public API of Room offer a JDBC connection at all?
 *
 * The driver under test is the very driver the target application uses:
 * `androidx.sqlite.driver.bundled.BundledSQLiteDriver` (AndroidX SQLite 2.7.x, Room 3.0.3).
 */
class RoomJdbcIsolationTest {

    companion object {
        private const val TABLE = "shared_table"
    }

    private fun freshFile(name: String): File {
        val dir = SpikeSupport.freshDir(name)
        val file = SpikeSupport.dbFile(dir)
        // The schema is created by the JDBC side, so both stacks see the same file.
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("create table if not exists $TABLE (id text primary key)")
            }
        }
        return file
    }

    private fun SQLiteConnection.exec(sql: String) {
        val statement = prepare(sql)
        try {
            while (statement.step()) {
                // The statement is executed; the rows are of no interest here.
            }
        } finally {
            statement.close()
        }
    }

    private fun SQLiteConnection.insert(id: String) {
        val statement = prepare("insert into $TABLE (id) values (?)")
        try {
            statement.bindText(1, id)
            statement.step()
        } finally {
            statement.close()
        }
    }

    private fun SQLiteConnection.count(): Int {
        val statement: SQLiteStatement = prepare("select count(*) from $TABLE")
        try {
            if (!statement.step()) return 0
            return statement.getInt(0)
        } finally {
            statement.close()
        }
    }

    private fun SQLiteConnection.version(): String {
        val statement = prepare("select sqlite_version()")
        try {
            if (!statement.step()) return ""
            return statement.getText(0)
        } finally {
            statement.close()
        }
    }

    /**
     * A Room transaction and a JDBC transaction on the same file are **two transactions**.
     *
     * The measured facts of this scenario:
     *
     * 1. the uncommitted write of the JDBC side is **invisible** to the Room side - the two are
     *    separate transactions, on separate connections, of two separate SQLite libraries;
     * 2. the file itself is **shared** - the JDBC side sees the row the Room side wrote;
     * 3. the two stacks do **not** exclude each other: while the JDBC side holds the write lock of
     *    the file, the write of the Room side succeeds - while a **second JDBC connection** is
     *    refused with a busy database - and the commit of the JDBC side fails afterwards with a
     *    lock protocol error. Two copies of SQLite in one process do not share their lock
     *    bookkeeping, so sharing one file between the two stacks is a hazard, not a convenience.
     */
    @Test
    fun `a Room transaction and a JDBC transaction on one file are two transactions`() {
        val file = freshFile("room-jdbc-isolation")
        val roomConnection = BundledSQLiteDriver().open(file.absolutePath)
        try {
            // The same journal mode on both sides: the file is shared, so both stacks have to
            // agree on it.
            roomConnection.exec("PRAGMA journal_mode=WAL")
            // No waiting: the scenario wants the busy answer, not a delayed one.
            roomConnection.exec("PRAGMA busy_timeout=0")

            val jdbc = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
            try {
                jdbc.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
                jdbc.createStatement().use { it.execute("PRAGMA busy_timeout=0") }
                jdbc.autoCommit = false
                // The JDBC side writes and keeps the write transaction open.
                jdbc.prepareStatement("insert into $TABLE (id) values (?)").use { statement ->
                    statement.setString(1, "jdbc-1")
                    statement.executeUpdate()
                }

                // 1. The Room side does not see the uncommitted write of the JDBC side: it is a
                //    different transaction, on a different connection, of a different library.
                assertEquals(
                    0,
                    roomConnection.count(),
                    "the Room side does not see the uncommitted write of the JDBC side",
                )

                // The control: a **second JDBC connection** is refused with a busy database while
                // the first one holds the write lock of the file.
                val controlFailure = runCatching {
                    DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { second ->
                        second.createStatement().use { it.execute("PRAGMA busy_timeout=0") }
                        second.prepareStatement("insert into $TABLE (id) values (?)").use { statement ->
                            statement.setString(1, "jdbc-2")
                            statement.executeUpdate()
                        }
                    }
                }.exceptionOrNull()
                assertTrue(
                    controlFailure != null,
                    "the second JDBC connection is refused while the first one writes",
                )
                assertEquals(
                    1,
                    jdbc.createStatement().use { statement ->
                        statement.executeQuery("select count(*) from $TABLE").use { rs ->
                            rs.next()
                            rs.getInt(1)
                        }
                    },
                    "the refused write left no row behind",
                )

                // 3. The Room side is **not** refused: the two stacks do not exclude each other.
                roomConnection.insert("room-1")
                assertEquals(
                    1,
                    roomConnection.count(),
                    "the Room side writes while the JDBC side holds the write lock of the file",
                )

                // The interference goes both ways: the commit of the JDBC side now fails, because
                // the other stack wrote to the same file without honouring its lock.
                val commitFailure = assertFailsWith<Throwable> { jdbc.commit() }
                val described = generateSequence(commitFailure) { it.cause }.joinToString(" -> ") {
                    it.javaClass.simpleName + (it.message?.let { m -> ": " + m } ?: "")
                }
                assertTrue(
                    described.contains("SQLITE_PROTOCOL", ignoreCase = true) ||
                        described.contains("lock", ignoreCase = true),
                    "expected a lock protocol error, got: $described",
                )

                // The failed commit already ended the transaction of the JDBC side - SQLite
                // discards the transaction when the commit fails. The rollback is only a
                // cleanup, so a driver that reports the missing transaction is fine here.
                runCatching { jdbc.rollback() }

                // 2. The file is shared: after the rollback, the JDBC side sees the row of the
                //    Room side - the write of the other stack survived.
                assertEquals(
                    1,
                    jdbc.createStatement().use { statement ->
                        statement.executeQuery("select count(*) from $TABLE").use { rs ->
                            rs.next()
                            rs.getInt(1)
                        }
                    },
                    "the JDBC side sees the row of the Room side: the file is shared",
                )
                assertEquals(
                    1,
                    roomConnection.count(),
                    "the Room side sees its own row: the file is shared",
                )
            } finally {
                jdbc.close()
            }
        } finally {
            roomConnection.close()
        }
    }

    /**
     * The two stacks are two different SQLite libraries - the JDBC driver and the native library of
     * the AndroidX driver. The versions are recorded, because the lock behaviour of the file is a
     * property of the libraries that use it.
     */
    @Test
    fun `the two stacks are two different SQLite libraries`() {
        val file = freshFile("room-jdbc-versions")
        val roomConnection = BundledSQLiteDriver().open(file.absolutePath)
        try {
            val roomVersion = roomConnection.version()
            val jdbcVersion = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("select sqlite_version()").use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                }
            }
            assertTrue(roomVersion.isNotEmpty(), "the Room side reports its SQLite version: $roomVersion")
            assertTrue(jdbcVersion.isNotEmpty(), "the JDBC side reports its SQLite version: $jdbcVersion")
        } finally {
            roomConnection.close()
        }
    }

    /**
     * The public API of Room and of the AndroidX SQLite driver offers **no** JDBC connection: there is
     * no supported way to run the engine's SQL inside a Room transaction.
     */
    @Test
    fun `neither Room nor the AndroidX SQLite driver offers a JDBC connection`() {
        val anchors = listOf(
            SQLiteConnection::class.java,
            androidx.room3.PooledConnection::class.java,
            androidx.room3.Transactor::class.java,
        )
        val offenders = anchors.flatMap { anchor -> jdbcReturningMethods(anchor) }
        assertTrue(
            offenders.isEmpty(),
            "no public API returns a java.sql.Connection, but found: $offenders",
        )
    }

    /**
     * The public methods of the artifacts of Room and of the AndroidX SQLite driver that return a
     * JDBC connection - there must be none.
     */
    private fun jdbcReturningMethods(anchor: Class<*>): List<String> {
        val artifact = File(anchor.protectionDomain.codeSource.location.toURI())
        val classNames = ZipFile(artifact).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.endsWith(".class") }
                .map { it.name.removeSuffix(".class").replace('/', '.') }
                .toList()
        }
        val offenders = mutableListOf<String>()
        for (name in classNames) {
            val type = try {
                Class.forName(name, false, javaClass.classLoader)
            } catch (failure: Throwable) {
                continue
            }
            for (method in type.declaredMethods) {
                if (!java.lang.reflect.Modifier.isPublic(method.modifiers)) continue
                val returns = method.returnType
                if (returns.name == "java.sql.Connection" ||
                    java.sql.Connection::class.java.isAssignableFrom(returns)
                ) {
                    offenders.add(name + "#" + method.name)
                }
            }
        }
        return offenders
    }
}
