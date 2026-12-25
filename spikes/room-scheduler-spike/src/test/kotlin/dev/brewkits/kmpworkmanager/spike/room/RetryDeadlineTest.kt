package dev.brewkits.kmpworkmanager.spike.room

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 6: retry deadline survives restart and reconciliation does not bypass it. */
class RetryDeadlineTest {
    @Test
    fun `an absolute retry deadline persists across restart and is not bypassed`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("retry-deadline")
        val clock = MutableClock(10_000L)
        val deadline = 15_000L
        val first = RoomTestSupport.openInitialized(file, clock)
        try {
            first.engine.registerNew("retry-1", dueAtMs = 10_000L, maxRetries = 2)
            val claim = assertNotNull(
                first.engine.claimNext(owner = "owner-A", leaseMs = 1_000L, nowMs = 10_000L),
            )
            assertTrue(
                first.engine.reschedule(
                    claim,
                    nextAttemptAtMs = deadline,
                    reason = "attempt 1 failed",
                    nowMs = 11_000L,
                ),
            )
            val row = assertNotNull(first.engine.row("retry-1"))
            assertEquals(TaskStatus.PENDING, row.status)
            assertEquals(deadline, row.dueAtMs)
            assertEquals("attempt 1 failed", row.lastError)
            assertEquals(1, row.attempt)
            val metadata = assertNotNull(first.engine.metadata("retry-1"))
            assertEquals(MetaState.ENQUEUED, metadata.state)
            assertEquals(deadline, metadata.nextAttemptAtMs)
            assertEquals(1, metadata.attempt)
        } finally {
            first.db.close()
        }

        // Restart before the deadline.
        clock.nowMs = 12_000L
        val second = RoomTestSupport.openInitialized(file, clock)
        try {
            val beforeDeadline = second.engine.recoverExpiredLeases(clock.nowMs())
            assertEquals(RecoveryReport(0, 0, 0, 0), beforeDeadline)
            assertEquals(deadline, second.engine.row("retry-1")?.dueAtMs)
            assertEquals(deadline, second.engine.metadata("retry-1")?.nextAttemptAtMs)
            assertEquals(TaskStatus.PENDING, second.engine.row("retry-1")?.status)
            assertTrue(second.engine.dueTaskIds(14_999L).isEmpty())
            assertNull(second.engine.claimNext(owner = "early", nowMs = 14_999L))

            val due = second.engine.dueTaskIds(15_000L)
            assertEquals(listOf("retry-1"), due)
            val replay = assertNotNull(
                second.engine.claimNext(owner = "on-time", leaseMs = 1_000L, nowMs = 15_000L),
            )
            assertEquals("retry-1", replay.workId)
            assertEquals(2, replay.attempt)
            assertEquals(MetaState.RUNNING, second.engine.metadata("retry-1")?.state)
        } finally {
            second.db.close()
        }
    }
}
