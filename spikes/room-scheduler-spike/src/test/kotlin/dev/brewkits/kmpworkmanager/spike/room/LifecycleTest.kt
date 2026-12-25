package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.useWriterConnection
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 9: the engine never closes the caller-owned database and pending work survives reopen. */
class LifecycleTest {
    @Test
    fun `closing the scheduler keeps the RoomDatabase open and reopening retains pending work`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("lifecycle-ownership")
        val clock = MutableClock(40_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val engine = opened.engine
            engine.registerNew("pending-after-engine-close", dueAtMs = 40_000L)
            engine.registerNew("pending-after-db-reopen", dueAtMs = 40_500L)

            engine.close()
            assertTrue(engine.closed)
            val afterClose = assertFailsWith<IllegalStateException> {
                engine.claimNext(owner = "closed-engine", nowMs = 40_000L)
            }
            assertTrue(afterClose.message?.contains("closed") == true)

            // The caller-owned RoomDatabase is still usable for DAO and raw operations.
            opened.db.noteDao().insert(AppNote("after-close", "still-writable"))
            assertEquals("still-writable", opened.db.noteDao().find("after-close")?.body)
            assertEquals(2, rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task"))

            val replacement = RoomSchedulerEngine(opened.db, clock)
            val firstClaim = assertNotNull(
                replacement.claimNext(owner = "replacement", leaseMs = 1_000L, nowMs = 40_000L),
            )
            assertEquals("pending-after-engine-close", firstClaim.workId)
            assertNotNull(replacement.row("pending-after-db-reopen"))
        } finally {
            opened.db.close()
        }

        // Reopen the file with a new database instance: pending work is still there.
        val reopened = RoomTestSupport.openInitialized(file, MutableClock(41_000L))
        try {
            val engine = reopened.engine
            assertEquals(2, SchedulerSchema.currentVersion(reopened.db))
            val row = assertNotNull(engine.row("pending-after-db-reopen"))
            assertEquals(TaskStatus.PENDING, row.status)
            assertEquals(40_500L, row.dueAtMs)
            val claimedRow = assertNotNull(engine.row("pending-after-engine-close"))
            assertEquals(TaskStatus.CLAIMED, claimedRow.status)
            assertEquals("replacement", claimedRow.claimOwner)

            val claim = assertNotNull(
                engine.claimNext(owner = "after-reopen", leaseMs = 1_000L, nowMs = 41_000L),
            )
            assertEquals("pending-after-db-reopen", claim.workId)
            assertFalse(reopened.db.noteDao().find("after-close")?.body.isNullOrEmpty())
        } finally {
            reopened.db.close()
        }
    }

    @Test
    fun `claimNext returns detached work without holding a Room connection or transaction`() = runBlocking {
        val file = RoomTestSupport.dbFile("detached-claim")
        val clock = MutableClock(42_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            opened.engine.registerNew("detached-1", dueAtMs = 42_000L)
            val claim = assertNotNull(
                opened.engine.claimNext(owner = "worker-owner", leaseMs = 1_000L, nowMs = 42_000L),
            )

            // The claim returned after its transaction ended; the writer connection is free, so
            // other writes proceed while the (simulated) worker owns the claim.
            opened.db.useWriterConnection { transactor ->
                assertFalse(
                    transactor.inTransaction(),
                    "claimNext must end its Room transaction before returning",
                )
                transactor.updateCount(
                    "INSERT INTO app_note (id, body) VALUES (?, ?)",
                    "while-worker-runs",
                    "ok",
                )
            }
            opened.db.noteDao().insert(AppNote("while-worker-runs-dao", "ok"))
            assertEquals("ok", opened.db.noteDao().find("while-worker-runs-dao")?.body)
            assertEquals("ok", rawRows(opened.db, "SELECT body FROM app_note WHERE id = ?", "while-worker-runs").single())

            // The detached claim is still current and can complete after other writes.
            assertTrue(opened.engine.complete(claim, nowMs = 42_100L))
            assertNull(opened.engine.row("detached-1"))
            assertEquals(MetaState.SUCCEEDED, opened.engine.metadata("detached-1")?.state)
        } finally {
            opened.db.close()
        }
    }
}
