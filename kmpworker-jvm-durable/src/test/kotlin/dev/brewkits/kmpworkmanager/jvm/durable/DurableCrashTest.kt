
package dev.brewkits.kmpworkmanager.jvm.durable

import java.io.File
import java.sql.Timestamp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test
    fun `a confirmed chain stage is not run again after two process deaths`() = runBlocking {
        // The first death: the first stage completed and its checkpoint was committed, and the
        // process died when the second stage started.
        val firstMarkers = markers("chain-restart-1")
        val first = launch("chain-restart", firstMarkers)
        awaitMarker(firstMarkers, "died")
        assertTrue(first.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        // The second death: the chain continued at the second stage, and the process died when
        // the third stage started - the checkpoint of the second stage was committed.
        val secondMarkers = markers("chain-restart-2")
        val second = launch("chain-restart", secondMarkers)
        awaitMarker(secondMarkers, "died")
        assertTrue(second.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        // The recovery: the chain continues at the third stage. The second stage is confirmed by
        // the checkpoint of the second process, so it must not run again.
        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        awaitCondition(description = "the chain to continue at its last stage") {
            host.requests.any { it.workerKey == "step-3" }
        }
        assertEquals(
            0,
            host.requests.count { it.workerKey == "step-2" },
            "the chain ran an already confirmed stage again"
        )
        assertEquals(
            1,
            host.requests.count { it.workerKey == "step-3" },
            "the last stage of the chain did not run exactly once"
        )
    }

    @Test
    fun `the output of a completed stage survives the process death`() = runBlocking {
        val markerDirectory = markers("chain-output")
        val child = launch("chain-output", markerDirectory)
        awaitMarker(markerDirectory, "died")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // The second stage merges the output of the first one: after the process death it gets
        // the same input it would have gotten without the interruption.
        awaitCondition(description = "the chain to continue") {
            host.requests.any { it.workerKey == "step-2" }
        }
        val input = host.requests.first { it.workerKey == "step-2" }.inputJson
        val merged = Json.parseToJsonElement(input ?: "{}").jsonObject
        assertEquals(
            "abc123",
            merged["token"]?.jsonPrimitive?.content,
            "the output of the first stage was lost by the process death"
        )
        assertEquals(
            "x",
            merged["base"]?.jsonPrimitive?.content,
            "the input of the stage was lost by the process death"
        )
    }

    @Test
    fun `a chain continues at its checkpoint after the process died between two stages`() = runBlocking {
        val markerDirectory = markers("chain-between")
        val child = launch("chain-between", markerDirectory)

        // The child stops in the window between two stages: the checkpoint of the first stage
        // is committed, no stage is running, and the second stage did not start. The parent
        // waits for the marker of that window - it is a signal, not a sleep.
        awaitMarker(markerDirectory, "blocked-stage")
        kill(child)

        // The state the process died in: the first stage is confirmed by its checkpoint and no
        // stage is running.
        assertEquals(
            1,
            store.metaOf("work-1")?.completedStepIndex,
            "the checkpoint of the first stage was not committed"
        )
        assertNull(
            store.runningStageOf("work-1"),
            "the running marker was not cleared before the second stage started"
        )

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // The chain continues at the second stage: the confirmed stage does not run again,
        // and the stage that follows it runs exactly once.
        awaitCondition(description = "the chain to continue") {
            host.requests.any { it.workerKey == "step-2" }
        }
        assertEquals(
            0,
            host.requests.count { it.workerKey == "step-1" },
            "the chain ran an already confirmed stage again"
        )
        assertEquals(
            1,
            host.requests.count { it.workerKey == "step-2" },
            "the stage after the checkpoint did not run exactly once"
        )
        awaitCondition(description = "the chain to finish") {
            store.metaOf("work-1")?.state == DurableWorkState.SUCCEEDED
        }
    }

    @Test
    fun `a non idempotent chain stage is not replayed after the process death`() = runBlocking {
        val markerDirectory = markers("chain-nonidempotent")
        val child = launch("chain-interrupted", markerDirectory, idempotent = false)
        awaitMarker(markerDirectory, "died")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // The stage that was interrupted may not be repeated: its outcome is unknown, so the
        // chain is not replayed and the work item stays visible as interrupted work.
        awaitCondition(description = "the lease to expire") {
            store.metaOf("work-1")?.state == DurableWorkState.INTERRUPTED
        }
        assertEquals(
            0,
            host.requests.count { it.workerKey == "step-2" },
            "the interrupted stage of the chain was replayed"
        )
        assertEquals(
            1,
            backend.unresolvedWork().size,
            "the interrupted chain was not reported as unresolved work"
        )
    }

    @Test
    fun `an idempotent chain stage is replayed after the process death`() = runBlocking {
        val markerDirectory = markers("chain-idempotent")
        val child = launch("chain-interrupted", markerDirectory, idempotent = true)
        awaitMarker(markerDirectory, "died")
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child did not die")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        // At-least-once: the interrupted stage may be repeated, and the confirmed stage before
        // it does not run again - the checkpoint of the chain survives the death.
        awaitCondition(description = "the chain to continue") {
            host.requests.any { it.workerKey == "step-2" }
        }
        assertEquals(
            0,
            host.requests.count { it.workerKey == "step-1" },
            "the chain ran an already confirmed stage again"
        )
        awaitCondition(description = "the chain to finish") {
            store.metaOf("work-1")?.state == DurableWorkState.SUCCEEDED
        }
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
    /**
     * A cancellation that died between the two writes does not leave a work item that looks
     * queued.
     *
     * The child removes the row of the scheduler and dies before the state of the work item is
     * written. The metadata of the work item still claims that it is waiting in the queue, and
     * there is no registration of it any more: the recovery has to settle the work item, and it
     * has to do it idempotently.
     */
    @Test
    fun `a cancellation that died between the two writes does not leave a queued work item`() =
        runBlocking {
            val markerDirectory = markers("cancel")
            val child = launch("cancel", markerDirectory)
            awaitMarker(markerDirectory, "committed")
            awaitMarker(markerDirectory, "blocked-state")
            kill(child)

            // The state of the death: the registration is gone, the metadata still claims that
            // the work item is queued.
            assertNull(
                store.schedulerRows().firstOrNull { it.taskInstance == "work-1" },
                "the registration of the cancelled work item is still there"
            )
            assertEquals(
                DurableWorkState.ENQUEUED,
                store.metaOf("work-1")?.state,
                "the state of the work item was written before the death"
            )

            val backend = backend()
            val host = RecordingHost()
            backend.start(host)

            // The recovery settles the work item: it does not look queued any more.
            assertNotEquals(
                DurableWorkState.ENQUEUED,
                store.metaOf("work-1")?.state,
                "the work item still claims that it is queued after the recovery"
            )
            // And no worker runs for it: there is no registration of it.
            assertEquals(0, host.countOf("work-1"), "a worker ran for the cancelled work item")

            // The reconciliation is idempotent.
            backend.close()
            val second = backend()
            second.start(host)
            assertEquals(
                1,
                store.allMeta().count { it.workId == "work-1" },
                "the second recovery created a second work item"
            )
            assertEquals(0, host.countOf("work-1"), "a worker ran for the cancelled work item")
        }
}
