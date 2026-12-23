package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The replacement of a registration must not open a window in which the work item is lost.
 *
 * The old design removed the old registration and created the new one as two separate statements;
 * a crash in between lost the work item, and two concurrent enqueues could create two rows. With a
 * single scheduler task name the replacement is one `UPDATE` of the existing row, so the id stays
 * registered before, during and after the change.
 *
 * The scenarios below are deterministic: the failure point is controlled, not raced for.
 */
class ReplacementAtomicityTest {

    private class InjectedFailure(message: String) : RuntimeException(message)

    private fun oneTime(id: String, input: String, delayMs: Long = 600_000) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.OneTime(initialDelayMs = delayMs),
        workerKey = "worker",
        inputJson = input,
        policy = ExistingPolicy.REPLACE,
    )

    private fun periodic(id: String, input: String, delayMs: Long = 600_000) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L, initialDelayMs = delayMs),
        workerKey = "worker",
        inputJson = input,
        policy = ExistingPolicy.REPLACE,
    )

    @Test
    fun `a replacement aborted before the write keeps the registration`() {
        val dir = SpikeSupport.freshDir("atomic-before-write")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(oneTime("id-1", "{\"v\":1}"))
            val before = backend.rawRows().single()

            backend.faultInjector = { label ->
                if (label == DurableSpikeBackend.FAULT_BEFORE_WRITE) {
                    throw InjectedFailure("crash before the write")
                }
            }
            assertFailsWith<InjectedFailure> {
                backend.enqueue(periodic("id-1", "{\"v\":2}"))
            }

            // The real SQLite state, not the outcome of the aborted call: the work item is still
            // registered, with the payload and the schedule it had before the replacement.
            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size, "the id must stay registered")
            assertEquals(before.version, after.version, "the aborted write must not have touched the row")
            assertEquals(before.executionTimeMillis, after.executionTimeMillis)
            assertEquals("{\"v\":1}", backend.payloadOf("id-1")?.inputJson)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `a replacement aborted after the write keeps the registration`() {
        val dir = SpikeSupport.freshDir("atomic-after-write")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(oneTime("id-1", "{\"v\":1}"))

            backend.faultInjector = { label ->
                if (label == DurableSpikeBackend.FAULT_AFTER_WRITE) {
                    throw InjectedFailure("crash after the write")
                }
            }
            assertFailsWith<InjectedFailure> {
                backend.enqueue(periodic("id-1", "{\"v\":2}"))
            }

            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size, "the id must stay registered")
            assertEquals("{\"v\":2}", backend.payloadOf("id-1")?.inputJson)
            assertEquals(WorkEnvelope.TRIGGER_PERIODIC, backend.payloadOf("id-1")?.triggerKind)
            assertTrue(after.version > 1, "the write was committed before the failure")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `a real process death during a cross-trigger replacement does not lose the work item`() {
        val dir = SpikeSupport.freshDir("atomic-crash")
        val db = SpikeSupport.dbFile(dir)

        // The child registers a one-time item and then replaces it with a periodic one. It dies
        // exactly at the point where the replacement write is about to happen.
        val process = ProcessBuilder(
            listOf(
                SpikeSupport.javaExecutable(),
                "-cp",
                SpikeSupport.testClasspath(),
                "dev.brewkits.kmpworkmanager.spike.dbscheduler.CrashHarness",
                "replace",
                db.absolutePath,
                "crash-replace-1",
                "2000",
            )
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the harness must exit")
        assertTrue(output.contains("crash-at="), "the harness must crash at the failure point: $output")

        // The work item was confirmed before the crash and is still registered afterwards.
        val worker = RecordingWorker()
        val backend = DurableSpikeBackend(SqliteDataSource(db), worker)
        try {
            val rows = backend.rawRows().filter { it.taskInstance == "crash-replace-1" }
            assertEquals(1, rows.size, "the registered work item must survive the crash")
            assertEquals(DurableSpikeBackend.WORK_TASK, rows.single().taskName)
            assertEquals(
                WorkEnvelope.TRIGGER_ONE_TIME,
                backend.payloadOf("crash-replace-1")?.triggerKind,
                "the replacement never happened, so the old registration is intact",
            )

            backend.start()
            assertTrue(
                SpikeSupport.awaitUntil(30_000) { worker.invocations.get() == 1 },
                "the work item must still be eligible for execution",
            )
        } finally {
            backend.close()
        }
    }
}
