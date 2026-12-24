package dev.brewkits.kmpworkmanager.spike.dbscheduler

import java.sql.Timestamp
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Requirement 12: recurring misfire behaviour. The engine's default is a single catch-up run; the
 * backend must map that to an explicit per-trigger policy instead of inheriting it silently.
 */
class MisfirePolicyTest {

    @Test
    fun `a periodic item that missed several runs executes once, not once per missed run`() {
        val dir = SpikeSupport.freshDir("misfire")
        val db = SpikeSupport.dbFile(dir)
        val worker = RecordingWorker()
        val intervalMillis = 60_000L

        val first = DurableSpikeBackend(SqliteDataSource(db), worker)
        try {
            first.enqueueEnvelope(
                WorkEnvelope(
                    workId = "misfire-1",
                    workerKey = worker.key,
                    triggerKind = WorkEnvelope.TRIGGER_PERIODIC,
                    dueAtEpochMillis = System.currentTimeMillis(),
                    intervalMillis = intervalMillis,
                ),
                Instant.now(),
            )
            first.start()
            assertTrue(SpikeSupport.awaitUntil(20_000) { worker.invocations.get() == 1 })
        } finally {
            first.close()
        }

        // Simulate a downtime that swallowed five intervals: the persisted execution time is moved
        // five intervals into the past.
        val missed = System.currentTimeMillis() - 5 * intervalMillis
        SqliteDataSource(db).connection.use { connection ->
            connection.prepareStatement(
                "update " + SqliteSchema.TABLE_NAME + " set execution_time = ? where task_instance = ?"
            ).use {
                it.setTimestamp(1, Timestamp.from(Instant.ofEpochMilli(missed)))
                it.setString(2, "misfire-1")
                it.executeUpdate()
            }
        }

        val second = DurableSpikeBackend(SqliteDataSource(db), worker)
        try {
            second.start()
            assertTrue(
                SpikeSupport.awaitUntil(20_000) { worker.invocations.get() >= 2 },
                "the missed item must be executed after the restart",
            )
            // Give the engine time to (incorrectly) replay every missed run.
            Thread.sleep(3_000)
            assertEquals(
                2,
                worker.invocations.get(),
                "the engine replays a single catch-up run, not one run per missed interval",
            )
        } finally {
            second.close()
        }
    }
}
