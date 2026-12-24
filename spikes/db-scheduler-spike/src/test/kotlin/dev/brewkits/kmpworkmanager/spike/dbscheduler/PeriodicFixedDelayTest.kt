package dev.brewkits.kmpworkmanager.spike.dbscheduler

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Requirement 2: a periodic item must keep the fixed-delay semantics of the current backend —
 * the next run is relative to the *completion* of the previous run, not to a fixed-rate anchor.
 */
class PeriodicFixedDelayTest {

    @Test
    fun `next periodic run is scheduled relative to completion, not to the previous start`() {
        val dir = SpikeSupport.freshDir("periodic-fixed-delay")
        val worker = RecordingWorker(blockMillis = 600)
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        val intervalMillis = 1_500L
        try {
            backend.enqueueEnvelope(
                WorkEnvelope(
                    workId = "periodic-1",
                    workerKey = worker.key,
                    triggerKind = WorkEnvelope.TRIGGER_PERIODIC,
                    dueAtEpochMillis = System.currentTimeMillis(),
                    intervalMillis = intervalMillis,
                ),
                Instant.now(),
            )
            backend.start()

            assertTrue(
                SpikeSupport.awaitUntil(20_000) { worker.completionTimes.size >= 3 },
                "the periodic item must run repeatedly, ran ${worker.completionTimes.size} time(s)",
            )

            val completions = worker.completionTimes.toList()
            val first = completions[0]
            val second = completions[1]
            val gap = second - first

            // Fixed delay: gap = interval + execution duration (> interval).
            // Fixed rate would give gap == interval (1500 ms).
            assertTrue(
                gap >= intervalMillis + 400,
                "expected a fixed delay (gap >= ${intervalMillis + 400} ms) but measured $gap ms",
            )
            assertTrue(gap < intervalMillis + 600 + 2_000, "unexpected gap $gap ms")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `a periodic item survives a scheduler restart with the same schedule`() {
        val dir = SpikeSupport.freshDir("periodic-restart")
        val worker = RecordingWorker()
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val first = DurableSpikeBackend(dataSource, worker)
        var completedAt = 0L
        try {
            first.enqueueEnvelope(
                WorkEnvelope(
                    workId = "periodic-2",
                    workerKey = worker.key,
                    triggerKind = WorkEnvelope.TRIGGER_PERIODIC,
                    dueAtEpochMillis = System.currentTimeMillis(),
                    intervalMillis = 60_000,
                ),
                Instant.now(),
            )
            first.start()
            assertTrue(SpikeSupport.awaitUntil(10_000) { worker.completionTimes.isNotEmpty() })
            completedAt = worker.completionTimes.first()
        } finally {
            first.close()
        }

        val second = DurableSpikeBackend(dataSource, worker)
        try {
            second.start()
            val row = second.rawRows().single { it.taskInstance == "periodic-2" }
            assertEquals(1, second.rawRows().size)
            assertTrue(
                row.executionTimeMillis >= completedAt + 60_000 - 1_000,
                "the next run must stay anchored to the previous completion, was ${row.executionTimeMillis}",
            )
            assertTrue(row.lastSuccessMillis != null, "the previous success must be recorded")
        } finally {
            second.close()
        }
    }
}
