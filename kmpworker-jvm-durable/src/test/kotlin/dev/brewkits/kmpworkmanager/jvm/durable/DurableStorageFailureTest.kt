
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import java.io.File
import java.sql.SQLException
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The storage failure conformance layer of issue #45.
 *
 * The failures are injected **at the transaction boundary**: before the statement, at the commit
 * and at the close. The invariant under test is the same in every case:
 *
 * - an operation that did not commit is never reported as a success;
 * - an operation that did not commit never appears as accepted work;
 * - a failure never destroys the registration that was committed before it.
 */
class DurableStorageFailureTest {

    private val file = newDatabaseFile("storage-failure")
    private val dataSource = TestSqliteDataSource(file)
    private val failing = FailingDataSource(dataSource)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        failing.enabled = false
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(): DurableJvmBackend =
        DurableJvmBackend(failing, testConfig()).also { backends += it }

    @Test
    fun `a storage failure during the enqueue is not reported as a success`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        failing.enabled = true

        val result = backend.enqueue(oneTime("work-1", delayMillis = 60_000))

        assertIs<BackendResult.Failure>(result, "the failure was reported as a success: ${result}")
        // The enqueue did not commit, so the work item does not exist.
        assertEquals(0, store.schedulerRows().count { it.taskInstance == "work-1" })
        assertEquals(null, store.metaOf("work-1"))
    }

    @Test
    fun `a failure at the commit boundary leaves no accepted work behind`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        // The commit of the metadata write fails: the registration was already written, so this
        // is the interesting boundary.
        failing.enabled = true
        failing.failOn = "commit"

        val result = backend.enqueue(oneTime("work-1", delayMillis = 60_000))

        assertIs<BackendResult.Failure>(result, "the failure was reported as a success: ${result}")
        assertEquals(
            0,
            store.schedulerRows().count { it.taskInstance == "work-1" },
            "the failed enqueue left an accepted registration behind"
        )
    }

    @Test
    fun `a failed replacement keeps the previous registration`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}")).value()
        val before = store.schedulerRows().single { it.taskInstance == "work-1" }

        failing.enabled = true
        val result = backend.enqueue(
            oneTime(
                "work-1",
                delayMillis = 60_000,
                inputJson = "{\"v\":2}",
                policy = ExistingPolicy.REPLACE
            )
        )

        assertIs<BackendResult.Failure>(result)
        val after = store.schedulerRows().singleOrNull { it.taskInstance == "work-1" }
        assertTrue(after != null, "the failed replacement lost the previous registration")
        assertEquals(
            String(before.taskData, Charsets.UTF_8),
            String(after!!.taskData, Charsets.UTF_8),
            "the failed replacement overwrote the previous registration"
        )
    }

    @Test
    fun `a data source with autocommit disabled is refused before any work is accepted`() {
        val noAutoCommit = TestSqliteDataSource(file, autoCommit = false)
        val backend = DurableJvmBackend(noAutoCommit, testConfig()).also { backends += it }

        val failure = assertFailsWith<IllegalArgumentException> {
            backend.start(RecordingHost())
        }
        assertTrue(
            failure.message?.contains("autoCommit") == true,
            "the configuration error does not mention the requirement: ${failure.message}"
        )
    }

    @Test
    fun `the backend does not close the data source of the caller`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        backend.close()

        assertFalse(dataSource.closeRequested, "the backend closed the data source of the caller")
        // The data source is still usable: it belongs to the application.
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("select 1")
            }
        }
        Unit
    }

    @Test
    fun `an unavailable database path fails the startup loudly`() {
        val missing = File(workDirectory(), "does-not-exist-${System.nanoTime()}/work.db")
        val broken = object : javax.sql.DataSource {
            override fun getConnection(): java.sql.Connection = throw SQLException("no such database")
            override fun getConnection(username: String?, password: String?): java.sql.Connection =
                getConnection()
            override fun getLogWriter(): java.io.PrintWriter? = null
            override fun setLogWriter(out: java.io.PrintWriter?) = Unit
            override fun setLoginTimeout(seconds: Int) = Unit
            override fun getLoginTimeout(): Int = 0
            override fun getParentLogger(): java.util.logging.Logger =
                java.util.logging.Logger.getLogger("broken")
            override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")
            override fun isWrapperFor(iface: Class<*>?): Boolean = false
        }
        val backend = DurableJvmBackend(broken, testConfig()).also { backends += it }

        assertFailsWith<SQLException> { backend.start(RecordingHost()) }
        assertFalse(missing.exists())
    }
}
