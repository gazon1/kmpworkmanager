package dev.brewkits.kmpworkmanager.spike.room

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 4: a stale owner/version cannot heartbeat, complete or reschedule a reclaimed row. */
class StaleClaimTest {
    @Test
    fun `stale owner and stale version cannot heartbeat complete or reschedule`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("stale-claim")
        val clock = MutableClock(200_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val engine = opened.engine
            engine.registerNew("stale-1", dueAtMs = 200_000L, maxRetries = 2)

            val claimA = assertNotNull(
                engine.claimNext(owner = "owner-A", leaseMs = 1_000L, nowMs = 200_000L),
            )
            assertEquals(1L, claimA.version)

            // The lease expires; the other owner reclaims the row.
            val recovery = engine.recoverExpiredLeases(nowMs = 201_000L)
            assertEquals(1, recovery.replayed)
            val claimB = assertNotNull(
                engine.claimNext(owner = "owner-B", leaseMs = 5_000L, nowMs = 201_000L),
            )
            assertTrue(claimB.version > claimA.version)
            assertEquals("owner-B", engine.row("stale-1")?.claimOwner)

            // Stale owner A: none of the guarded mutations may touch row or metadata.
            assertNull(engine.heartbeat(claimA, leaseMs = 99_999L, nowMs = 202_000L))
            assertFalse(engine.complete(claimA, nowMs = 202_000L))
            assertFalse(
                engine.reschedule(
                    claimA,
                    nextAttemptAtMs = 210_000L,
                    reason = "stale reschedule",
                    nowMs = 202_000L,
                ),
            )

            val afterStale = assertNotNull(engine.row("stale-1"))
            assertEquals(TaskStatus.CLAIMED, afterStale.status)
            assertEquals("owner-B", afterStale.claimOwner)
            assertEquals(claimB.version, afterStale.version)
            assertEquals(claimB.leaseExpiresAtMs, afterStale.leaseExpiresAtMs)
            assertEquals(MetaState.RUNNING, engine.metadata("stale-1")?.state)
            assertNull(engine.metadata("stale-1")?.nextAttemptAtMs)

            // Wrong version with the right owner is equally stale.
            val staleVersionB = claimB.copy(version = claimB.version - 1)
            assertNull(engine.heartbeat(staleVersionB, leaseMs = 99_999L, nowMs = 202_000L))
            assertFalse(engine.complete(staleVersionB, nowMs = 202_000L))
            assertFalse(engine.reschedule(staleVersionB, nextAttemptAtMs = 210_000L, nowMs = 202_000L))

            // The current owner can heartbeat and complete.
            val heartbeated = assertNotNull(engine.heartbeat(claimB, leaseMs = 4_000L, nowMs = 202_000L))
            assertEquals(claimB.version + 1, heartbeated.version)
            assertEquals(206_000L, heartbeated.leaseExpiresAtMs)
            assertTrue(engine.complete(heartbeated, nowMs = 202_500L))
            assertNull(engine.row("stale-1"))
            assertEquals(MetaState.SUCCEEDED, engine.metadata("stale-1")?.state)

            // A stale completion after the removal cannot resurrect or rewrite metadata.
            assertFalse(engine.complete(claimA, terminalState = MetaState.FAILED, nowMs = 203_000L))
            assertEquals(MetaState.SUCCEEDED, engine.metadata("stale-1")?.state)
        } finally {
            opened.db.close()
        }
    }
}
