
package dev.brewkits.kmpworkmanager.jvm.durable

import java.io.File
import java.sql.Timestamp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The process level crash tests of issue #45.
 *
 * Every test here runs a **real child JVM** against a **real SQLite file** and kills it. The
 * child is never asked to shut down: the difference between an intentional [DurableJvmBackend.close]
 * and an abrupt process death is the thing under test.
 *
 * The synchronisation between the parent and the child is a marker file, not a sleep: the parent
 * waits for the marker that names the control point it wants to reach and only then kills the
 * process.
 */
class DurableCrashTest {

    private val database = newDatabaseFile("crash")
    private val dataSource = TestSqliteDataSource(database)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()
    private val children = mutableListOf<Process>()

    @AfterTest
    fun tearDown() {
        children.forEach { runCatching { it.destroyForcibly() } }
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(): DurableJvmBackend =
        DurableJvmBackend(dataSource, testConfig()).also { backends += it }

    /** A directory of marker files for one child process. */
    private fun markers(name: String): File =
        File(workDirectory(), "markers-$name-" + System.nanoTime()).also { it.mkdirs() }

    /**
     * Starts the child process.
     *
     * The child gets the very same runtime classpath as the test JVM, so that it runs the code
     * of this build and not a stale copy.
     */
    private fun launch(
        mode: String,
        markerDirectory: File,
        workId: String = "work-1",
        idempotent: Boolean = true
    ): Process {
        val classpath = System.getProperty("durable.testClasspath")
            ?: error("The system property 'durable.testClasspath' is missing: the build script has to pass it")
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(
            java,
            "-cp",
            classpath,
            DurableCrashChild.MAIN_CLASS,
            database.absolutePath,
            mode,
            markerDirectory.absolutePath,
            workId,
            idempotent.toString()
        ).redirectErrorStream(true)
            .redirectOutput(File(markerDirectory, "child.log"))
            .start()
        children += process
        return process
    }

    /** Waits until the child reached a control point. */
    private fun awaitMarker(markerDirectory: File, name: String) {
        awaitCondition(timeoutMillis = 30_000, description = "the child to reach '$name'") {
            File(markerDirectory, name).exists()
        }
    }

    /** Kills the child: this is an abrupt death, not a close. */
    private fun kill(process: Process) {
        process.destroyForcibly()
        process.waitFor(30, TimeUnit.SECONDS)
    }

    @Test
    fun `a registration that survived a process death is recoverable`() = runBlocking {
        val markerDirectory = markers("enqueue")
        val child = launch("enqueue", markerDirectory)
        awaitMarker(markerDirectory, "enqueued")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not exit")

        // A new backend against the same database finds the registration.
        val backend = backend()
        val host = RecordingHost()
        backend.start(host)
        assertEquals(
            DurableWorkState.ENQUEUED,
            store.metaOf("work-1")?.state,
            "the registration did not survive the process death"
        )

        // It is not only visible: it still runs. The due time is moved into the past, so that
        // the test does not have to wait a minute.
        makeDue("work-1")
        awaitCondition(description = "the recovered work to run") { host.countOf("work-1") == 1 }
    }

    @Test
    fun `an interrupted idempotent work runs again after the process was killed`() = runBlocking {
        val markerDirectory = markers("claim-idempotent")
        val child = launch("claim", markerDirectory, idempotent = true)
        awaitMarker(markerDirectory, "claimed-worker")
        kill(child)

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // At-least-once: the interrupted work item runs again.
        awaitCondition(description = "the interrupted work to run again") {
            host.countOf("work-1") == 1
        }
    }

    @Test
    fun `an interrupted non idempotent work is not replayed`() = runBlocking {
        val markerDirectory = markers("claim-ambiguous")
        val child = launch("claim", markerDirectory, idempotent = false)
        awaitMarker(markerDirectory, "claimed-worker")
        kill(child)

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        awaitCondition(description = "the lease to expire") {
            store.metaOf("work-1")?.state == DurableWorkState.INTERRUPTED
        }
        assertEquals(0, host.countOf("work-1"), "the interrupted work was replayed")
        assertEquals(
            1,
            backend.unresolvedWork().size,
            "the interrupted work was not reported as unresolved work"
        )
    }

    @Test
    fun `an ambiguous side effect is not replayed for non idempotent work`() = runBlocking {
        val markerDirectory = markers("effect-ambiguous")
        val child = launch("effect", markerDirectory, idempotent = false)
        awaitMarker(markerDirectory, "effect-worker")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        awaitCondition(description = "the lease to expire") {
            store.metaOf("work-1")?.state == DurableWorkState.INTERRUPTED
        }
        assertEquals(
            0,
            host.countOf("work-1"),
            "the work whose side effect was ambiguous was replayed"
        )
    }

    @Test
    fun `an ambiguous side effect may happen twice for idempotent work`() = runBlocking {
        val markerDirectory = markers("effect-idempotent")
        val child = launch("effect", markerDirectory, idempotent = true)
        awaitMarker(markerDirectory, "effect-worker")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // At-least-once: the side effect of the dead process may have happened, and the work
        // runs again anyway. This is the window the idempotency assertion has to cover.
        awaitCondition(description = "the interrupted work to run again") {
            host.countOf("work-1") == 1
        }
    }

    @Test
    fun `a chain resumes at its checkpoint after the process died`() = runBlocking {
        val markerDirectory = markers("chain")
        val child = launch("chain", markerDirectory)
        awaitMarker(markerDirectory, "effect-step-2")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // The first step completed and its checkpoint was committed: the chain continues with
        // the second step instead of running the first one again.
        awaitCondition(description = "the chain to continue") {
            host.requests.any { it.workerKey == "step-2" }
        }
        assertEquals(
            0,
            host.requests.count { it.workerKey == "step-1" },
            "the chain ran an already checkpointed step again"
        )
    }

    @Test
    fun `the replay of the missed occurrences continues after the process died`() = runBlocking {
        val markerDirectory = markers("replay")
        val child = launch("replay", markerDirectory, idempotent = true)
        awaitMarker(markerDirectory, "run-1")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // The replay continues where the dead process left it: the occurrence that was owed
        // runs again, and the second replayed occurrence runs after it. The count of the
        // completed occurrences is the one of the metadata - it is written when a run ends.
        awaitCondition(description = "the replay to continue") {
            store.metaOf("work-1")?.replayOccurrence == 2
        }
        assertEquals(
            2,
            host.countOf("work-1"),
            "the replay exceeded the bound of the missed-run policy"
        )
        assertEquals(
            0,
            store.metaOf("work-1")?.replayRemaining,
            "the replay is not finished"
        )
    }

    @Test
    fun `a work item survives a process death between the two writes of a transition`() = runBlocking {
        val markerDirectory = markers("transition")
        val child = launch("transition", markerDirectory)
        awaitMarker(markerDirectory, "committed")
        awaitMarker(markerDirectory, "blocked")
        kill(child)

        // The scheduler row of the replacement was committed before the process died.
        val row = store.schedulerRows().firstOrNull { it.taskInstance == "work-1" }
        assertNotNull(row, "the registration was lost by the process death")
        val payload = DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8))
        assertEquals("worker-b", payload.workerKey, "the replacement was not written")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // The recovery restores one consistent state: the metadata describes the registration
        // that was really written, and the state of the work item is kept.
        assertEquals(
            "worker-b",
            store.metaOf("work-1")?.workerKey,
            "the metadata does not describe the registration that was written"
        )
        assertEquals(
            DurableWorkState.ENQUEUED,
            store.metaOf("work-1")?.state,
            "the recovery did not restore a consistent state"
        )

        // And the work item itself is not lost: it still runs.
        makeDue("work-1")
        awaitCondition(description = "the recovered work to run") { host.countOf("work-1") == 1 }
    }

    @Test
    fun `a graceful close keeps the persisted work`() = runBlocking {
        val markerDirectory = markers("close")
        val child = launch("close", markerDirectory)
        awaitMarker(markerDirectory, "enqueued")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not exit")

        val backend = backend()
        backend.start(RecordingHost())

        assertEquals(
            DurableWorkState.ENQUEUED,
            store.metaOf("work-1")?.state,
            "the close of the backend deleted the persisted work"
        )
        assertEquals(1, store.schedulerRows().count { it.taskInstance == "work-1" })
    }

    /** Moves the due time of a registration into the past. */
    private fun makeDue(workId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update scheduled_tasks set execution_time = ? where task_instance = ?"
            ).use { statement ->
                statement.setTimestamp(1, Timestamp(System.currentTimeMillis() - 1_000))
                statement.setString(2, workId)
                statement.executeUpdate()
            }
        }
    }
}
