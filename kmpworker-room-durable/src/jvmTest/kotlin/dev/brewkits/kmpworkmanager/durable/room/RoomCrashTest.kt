package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Process-death crash tests (issue #87/#88): the child JVM commits a boundary and is killed with
 * SIGKILL; the parent reopens the same SQLite file and verifies at-least-once recovery, the
 * non-idempotent interruption boundary and chain checkpoint durability.
 */
class RoomCrashTest {

    private fun workDirectory(): File {
        val dir = File(
            System.getProperty("roomDurable.workDir") ?: "build/room-durable-work",
            "crash-${System.nanoTime()}"
        )
        dir.mkdirs()
        return dir
    }

    private fun spawnAndKill(scenario: String): Triple<File, File, File> {
        val dir = workDirectory()
        val dbPath = File(dir, "crash.db").absolutePath
        val marker = File(dir, "marker")
        val sideEffect = File(dir, "side-effect")
        val classpath = System.getProperty("roomDurable.testClasspath")
            ?: error("roomDurable.testClasspath is not set by the test task")
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(
            javaBin,
            "-cp", classpath,
            "dev.brewkits.kmpworkmanager.durable.room.RoomCrashChild",
            scenario, dbPath, marker.absolutePath, sideEffect.absolutePath
        ).redirectErrorStream(true).start()
        try {
            val deadline = System.currentTimeMillis() + 20_000L
            while (!marker.exists() && System.currentTimeMillis() < deadline && process.isAlive) {
                Thread.sleep(25)
            }
            if (!marker.exists()) {
                val output = process.inputStream.bufferedReader().readText()
                error("The crash child '$scenario' did not reach its boundary. Output:\n$output")
            }
            process.destroyForcibly()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "the crash child did not exit")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        return Triple(File(dbPath), marker, sideEffect)
    }

    private fun spawn(scenario: String, dbPath: String, marker: File, sideEffect: File): Process {
        val classpath = System.getProperty("roomDurable.testClasspath")
            ?: error("roomDurable.testClasspath is not set by the test task")
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        return ProcessBuilder(
            javaBin,
            "-cp", classpath,
            "dev.brewkits.kmpworkmanager.durable.room.RoomCrashChild",
            scenario, dbPath, marker.absolutePath, sideEffect.absolutePath
        ).redirectErrorStream(true).start()
    }

    private fun awaitMarker(marker: File, process: Process, timeoutMs: Long = 20_000L): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!marker.exists() && System.currentTimeMillis() < deadline && process.isAlive) {
            Thread.sleep(25)
        }
        if (!marker.exists()) {
            val output = process.inputStream.bufferedReader().readText()
            error("The crash child did not reach its marker. Output:\n$output")
        }
        return marker.readText()
    }

    @Test
    fun `two engine processes on one database refuse the second owner and allow takeover after lease expiry`() {
        val dir = workDirectory()
        val dbPath = File(dir, "owner.db").absolutePath
        val holderMarker = File(dir, "holder")
        val refuseMarker = File(dir, "refuse")
        val acquireMarker = File(dir, "acquire")
        val sideEffect = File(dir, "owner-side-effect")
        val holder = spawn("hold-owner", dbPath, holderMarker, sideEffect)
        try {
            assertEquals("owner", awaitMarker(holderMarker, holder))

            // A second OS process opening the same Room database must be refused while the
            // first owner's lease is live.
            val refused = spawn("try-owner", dbPath, refuseMarker, sideEffect)
            assertTrue(refused.waitFor(20, TimeUnit.SECONDS), "the second owner process did not exit")
            assertEquals("refused", refuseMarker.readText())

            // Kill the owner without a clean close. Its lease expires and a new process can
            // take over; the stale process is gone with it.
            holder.destroyForcibly()
            assertTrue(holder.waitFor(10, TimeUnit.SECONDS))
            Thread.sleep(1_200L)

            val acquired = spawn("try-owner", dbPath, acquireMarker, sideEffect)
            assertTrue(acquired.waitFor(20, TimeUnit.SECONDS), "the takeover process did not exit")
            assertEquals("acquired", acquireMarker.readText())
        } finally {
            if (holder.isAlive) holder.destroyForcibly()
        }
    }

    private fun parentClock(): MutableClock =
        // The child used the wall clock; a parent clock well past its leases simulates the
        // restart after the crash without waiting for real lease timeouts.
        MutableClock(System.currentTimeMillis() + 120_000L)

    @Test
    fun `a committed enqueue survives SIGKILL and runs after restart`() = runBlockingCompat {
        val (dbPath, _, _) = spawnAndKill("enqueue")
        val clock = parentClock()
        val db = reopenTestDatabase(dbPath.absolutePath, BundledSQLiteDriver())
        val host = RecordingHost()
        val backend = RoomDurableBackend(db, fastConfig(clock))
        backend.start(backendContext(host))
        try {
            awaitCondition(description = "the committed work to run after the crash") {
                host.countOf("enqueue-survive") == 1
            }
            assertEquals("committed", host.requests.single().inputJson)
            awaitCondition(description = "the task to finish") {
                db.useReaderConnection { connection ->
                    SchedulerStore.metaRow(connection, "enqueue-survive")?.state
                } == DurableWorkState.SUCCEEDED
            }
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `an in-flight idempotent claim is replayed after SIGKILL`() = runBlockingCompat {
        val (dbPath, _, sideEffect) = spawnAndKill("claim-idempotent")
        assertEquals(1, sideEffect.readLines().size, "the killed worker had its side effect")

        val clock = parentClock()
        val db = reopenTestDatabase(dbPath.absolutePath, BundledSQLiteDriver())
        val host = RecordingHost { request ->
            sideEffect.appendText("${request.workerKey}:${request.taskId}:${request.attempt}\n")
            WorkerResult.Success("replayed")
        }
        val backend = RoomDurableBackend(db, fastConfig(clock))
        backend.start(backendContext(host))
        try {
            awaitCondition(description = "the interrupted idempotent work to be replayed") {
                host.countOf("claimed-idem") == 1
            }
            awaitCondition(description = "the replayed work to succeed") {
                db.useReaderConnection { connection ->
                    SchedulerStore.metaRow(connection, "claimed-idem")?.state
                } == DurableWorkState.SUCCEEDED
            }
            assertEquals(2, sideEffect.readLines().size, "the ambiguous side effect happened twice (at-least-once)")
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `an in-flight non-idempotent claim is not replayed after SIGKILL`() = runBlockingCompat {
        val (dbPath, _, sideEffect) = spawnAndKill("claim-non-idempotent")
        assertEquals(1, sideEffect.readLines().size)

        val clock = parentClock()
        val db = reopenTestDatabase(dbPath.absolutePath, BundledSQLiteDriver())
        val host = RecordingHost { request ->
            sideEffect.appendText("${request.workerKey}:${request.taskId}:${request.attempt}\n")
            WorkerResult.Success("must-not-run")
        }
        val backend = RoomDurableBackend(db, fastConfig(clock))
        backend.start(backendContext(host))
        try {
            assertTrue(!awaitConditionOrFalse(500L) { host.countOf("claimed-nonidem") > 0 },
                "non-idempotent ambiguous work must not be replayed")
            assertEquals(1, sideEffect.readLines().size)
            val unresolved = backend.unresolvedWork()
            assertTrue(unresolved.any { it.workId == "claimed-nonidem" }, "the interrupted work must stay visible")
            awaitCondition(description = "the metadata to be INTERRUPTED") {
                db.useReaderConnection { connection ->
                    SchedulerStore.metaRow(connection, "claimed-nonidem")?.state
                } == DurableWorkState.INTERRUPTED
            }
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `a chain resumes at its checkpoint with the confirmed output after SIGKILL`() = runBlockingCompat {
        val (dbPath, _, sideEffect) = spawnAndKill("chain-checkpoint")
        assertEquals(1, sideEffect.readLines().size, "the second stage had started before the crash")

        val clock = parentClock()
        val db = reopenTestDatabase(dbPath.absolutePath, BundledSQLiteDriver())
        val stageOne = mutableListOf<String>()
        val host = RecordingHost { request ->
            if (request.workerKey == "chain-first") {
                stageOne += request.taskId
                WorkerResult.Success("stage1")
            } else {
                sideEffect.appendText("${request.workerKey}:${request.taskId}:${request.attempt}\n")
                WorkerResult.Success("stage2")
            }
        }
        val backend = RoomDurableBackend(db, fastConfig(clock))
        backend.start(backendContext(host))
        try {
            awaitCondition(description = "the chain to finish after the crash") {
                db.useReaderConnection { connection ->
                    SchedulerStore.metaRow(connection, "chain-crash")?.state
                } == DurableWorkState.SUCCEEDED
            }
            assertTrue(stageOne.isEmpty(), "the confirmed first stage must not run again")
            val secondStage = host.requests.single { it.workerKey == "chain-second" }
            assertTrue(
                secondStage.inputJson.orEmpty().contains("t1"),
                "the resumed stage receives the confirmed output: ${secondStage.inputJson}"
            )
            val meta = db.useReaderConnection { connection -> SchedulerStore.metaRow(connection, "chain-crash") }
            assertEquals(2, meta?.completedStepIndex)
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `an ambiguous side effect recorded by the killed process is counted as one attempt`() =
        runBlockingCompat {
            val (dbPath, _, sideEffect) = spawnAndKill("claim-idempotent")
            val clock = parentClock()
            val db = reopenTestDatabase(dbPath.absolutePath, BundledSQLiteDriver())
            val host = RecordingHost { WorkerResult.Success("done") }
            val backend = RoomDurableBackend(db, fastConfig(clock, defaultMaxRetries = 0))
            backend.start(backendContext(host))
            try {
                // With maxRetries=0 the interrupted attempt reaches the ceiling: it is not
                // replayed and the work ends terminally failed, not silently dropped.
                assertTrue(!awaitConditionOrFalse(400L) { host.countOf("claimed-idem") > 0 })
                awaitCondition(description = "the interrupted work to fail terminally") {
                    db.useReaderConnection { connection ->
                        SchedulerStore.metaRow(connection, "claimed-idem")?.state
                    } == DurableWorkState.FAILED
                }
                assertEquals(1, sideEffect.readLines().size)
                // The scheduler row is gone; the failed metadata remains for diagnostics.
                val task = db.useReaderConnection { connection ->
                    SchedulerStore.taskRow(connection, "claimed-idem")
                }
                assertEquals(null, task)
            } finally {
                backend.close()
                db.close()
            }
        }
}
