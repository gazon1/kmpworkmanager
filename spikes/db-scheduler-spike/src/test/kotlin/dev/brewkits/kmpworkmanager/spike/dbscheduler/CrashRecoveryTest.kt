package dev.brewkits.kmpworkmanager.spike.dbscheduler

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Requirements 4 and 5: a real process death (no clean shutdown) must not lose committed work, and
 * a handler that dies mid-flight must be detected as a stale execution and recovered.
 */
class CrashRecoveryTest {

    private fun harness(vararg args: String): ProcessBuilder {
        val command = listOf(
            SpikeSupport.javaExecutable(),
            "-cp",
            SpikeSupport.testClasspath(),
            "dev.brewkits.kmpworkmanager.spike.dbscheduler.CrashHarness",
        ) + args
        return ProcessBuilder(command).redirectErrorStream(true)
    }

    @Test
    fun `work committed before a crash is still eligible after a restart`() {
        val dir = SpikeSupport.freshDir("crash-after-enqueue")
        val db = SpikeSupport.dbFile(dir)

        val process = harness("enqueue", db.absolutePath, "crash-1", "worker", "2000").start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the harness must exit")
        assertEquals(0, process.exitValue(), "harness output: $output")

        // The enqueue was committed before the crash: an independent connection sees the row.
        val rows = readRows(db)
        assertEquals(1, rows.size, "the committed work must survive the crash")
        assertEquals("crash-1", rows.single().taskInstance)

        val worker = RecordingWorker()
        val backend = DurableSpikeBackend(SqliteDataSource(db), worker)
        try {
            backend.start()
            assertTrue(
                SpikeSupport.awaitUntil(30_000) { worker.invocations.get() == 1 },
                "the recovered work must still be eligible for execution",
            )
            assertEquals("{\"spike\":true}", worker.lastInput)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `a handler killed mid flight is detected as stale and executed again`() {
        val dir = SpikeSupport.freshDir("crash-during-handler")
        val db = SpikeSupport.dbFile(dir)
        val marker = File(dir, "handler-started.txt")

        val process = harness("run", db.absolutePath, "crash-2", marker.absolutePath, "120000").start()
        assertTrue(
            SpikeSupport.awaitUntil(60_000) { marker.exists() },
            "the child process must start executing the work item",
        )

        val killedAt = System.currentTimeMillis()
        process.destroyForcibly()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the killed process must terminate")

        // The row is still marked as picked: the child died while holding the claim.
        val staleRow = readRows(db).single { it.taskInstance == "crash-2" }
        assertTrue(staleRow.picked, "the killed execution must stay marked as picked")

        val worker = RecordingWorker()
        val backend = DurableSpikeBackend(SqliteDataSource(db), worker)
        try {
            backend.start()
            assertTrue(
                SpikeSupport.awaitUntil(60_000) { worker.invocations.get() >= 1 },
                "the stale execution must be detected and revived",
            )
            val recoveryDelay = System.currentTimeMillis() - killedAt
            // The heartbeat interval is 1s and 4 missed heartbeats mark an execution dead, so the
            // recovery cannot happen faster than ~4s.
            assertTrue(recoveryDelay >= 3_000, "recovery was too fast: $recoveryDelay ms")
            assertTrue(recoveryDelay <= 40_000, "recovery was too slow: $recoveryDelay ms")
            println("stale execution recovered after $recoveryDelay ms (at-least-once duplicate window)")
        } finally {
            backend.close()
        }
    }

    private data class Row(
        val taskName: String,
        val taskInstance: String,
        val picked: Boolean,
        val lastHeartbeat: Long?,
    )

    private fun readRows(db: File): List<Row> {
        val rows = mutableListOf<Row>()
        val dataSource = SqliteDataSource(db)
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "select task_name, task_instance, picked, last_heartbeat from " +
                        SqliteSchema.TABLE_NAME
                ).use { rs ->
                    while (rs.next()) {
                        rows += Row(
                            taskName = rs.getString("task_name"),
                            taskInstance = rs.getString("task_instance"),
                            picked = rs.getBoolean("picked"),
                            lastHeartbeat = rs.getTimestamp("last_heartbeat")?.time,
                        )
                    }
                }
            }
        }
        return rows
    }
}
