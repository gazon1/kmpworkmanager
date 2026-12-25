package dev.brewkits.kmpworkmanager.spike.room

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 5: a process restart recovers expired claims under the documented policy. */
class RecoveryPolicyTest {
    @Test
    fun `restart replays an expired claim of idempotent work at least once`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("recovery-idempotent")
        val clock = MutableClock(5_000L)
        val first = RoomTestSupport.openInitialized(file, clock)
        try {
            first.engine.registerNew("idem-1", dueAtMs = 5_000L, isIdempotent = true, maxRetries = 0)
            val claim = assertNotNull(
                first.engine.claimNext(owner = "process-1", leaseMs = 1_000L, nowMs = 5_000L),
            )
            assertEquals(6_000L, claim.leaseExpiresAtMs)
            assertEquals(MetaState.RUNNING, first.engine.metadata("idem-1")?.state)
            assertEquals(1, first.engine.row("idem-1")?.attempt)
        } finally {
            first.db.close()
        }

        // Simulated process restart: new database instance, expired lease.
        clock.nowMs = 6_001L
        val second = RoomTestSupport.openInitialized(file, clock)
        try {
            val report = second.engine.recoverExpiredLeases(clock.nowMs())
            assertEquals(RecoveryReport(expiredFound = 1, replayed = 1, interrupted = 0, skipped = 0), report)

            val row = assertNotNull(second.engine.row("idem-1"))
            assertEquals(TaskStatus.PENDING, row.status)
            assertNull(row.claimOwner)
            assertNull(row.leaseExpiresAtMs)
            assertEquals(2L, row.version)
            assertEquals(1, row.attempt, "the interrupted attempt stays counted")

            val metadata = assertNotNull(second.engine.metadata("idem-1"))
            assertEquals(MetaState.ENQUEUED, metadata.state)
            assertEquals(1, metadata.attempt)

            val replay = assertNotNull(
                second.engine.claimNext(owner = "process-2", leaseMs = 1_000L, nowMs = 6_001L),
            )
            assertEquals("idem-1", replay.workId)
            assertEquals(2, replay.attempt, "the replayed execution is the second attempt")
        } finally {
            second.db.close()
        }
    }

    @Test
    fun `restart marks an expired non-idempotent claim INTERRUPTED and never replays it`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("recovery-non-idempotent")
        val clock = MutableClock(7_000L)
        val first = RoomTestSupport.openInitialized(file, clock)
        try {
            first.engine.registerNew("non-idem-1", dueAtMs = 7_000L, isIdempotent = false)
            assertNotNull(first.engine.claimNext(owner = "process-1", leaseMs = 1_000L, nowMs = 7_000L))
        } finally {
            first.db.close()
        }

        clock.nowMs = 8_001L
        val second = RoomTestSupport.openInitialized(file, clock)
        try {
            val report = second.engine.recoverExpiredLeases(clock.nowMs())
            assertEquals(RecoveryReport(expiredFound = 1, replayed = 0, interrupted = 1, skipped = 0), report)

            assertNull(second.engine.row("non-idem-1"), "ambiguous non-idempotent work is not replayed")
            val metadata = assertNotNull(second.engine.metadata("non-idem-1"))
            assertEquals(MetaState.INTERRUPTED, metadata.state)
            assertTrue(metadata.terminalReason?.contains("non-idempotent") == true)
            assertEquals(1, metadata.attempt)
            assertNull(second.engine.claimNext(owner = "process-2", nowMs = 8_001L))
        } finally {
            second.db.close()
        }
    }

    @Test
    fun `recovery does not touch a claimed row whose lease has not expired or pending work`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("recovery-live-and-pending")
        val clock = MutableClock(10_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            opened.engine.registerNew("live-claim", dueAtMs = 10_000L, isIdempotent = true)
            opened.engine.registerNew("pending-future", dueAtMs = 20_000L, isIdempotent = true)
            assertNotNull(
                opened.engine.claimNext(owner = "live-owner", leaseMs = 5_000L, nowMs = 10_000L),
            )
            val report = opened.engine.recoverExpiredLeases(nowMs = 14_999L)
            assertEquals(RecoveryReport(0, 0, 0, 0), report)
            assertEquals(TaskStatus.CLAIMED, opened.engine.row("live-claim")?.status)
            assertEquals("live-owner", opened.engine.row("live-claim")?.claimOwner)
            assertEquals(TaskStatus.PENDING, opened.engine.row("pending-future")?.status)
            assertEquals(20_000L, opened.engine.row("pending-future")?.dueAtMs)
        } finally {
            opened.db.close()
        }
    }
}
