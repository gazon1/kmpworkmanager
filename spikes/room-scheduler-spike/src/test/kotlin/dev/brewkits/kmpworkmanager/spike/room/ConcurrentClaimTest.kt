package dev.brewkits.kmpworkmanager.spike.room

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 3: concurrent claim attempts for the same due row yield exactly one winner. */
class ConcurrentClaimTest {
    @Test
    fun `concurrent version-guarded claims for one row result in exactly one successful claim`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("concurrent-claim")
        val clock = MutableClock(100_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        val secondDb = RoomTestSupport.open(file)
        val secondEngine = RoomSchedulerEngine(secondDb, clock)
        try {
            opened.engine.registerNew("concurrent-1", dueAtMs = 100_000L)
            val observedVersion = assertNotNull(opened.engine.row("concurrent-1")).version
            assertEquals(0L, observedVersion)

            val start = CompletableDeferred<Unit>()
            val first = async(Dispatchers.IO) {
                start.await()
                opened.engine.claimTask(
                    workId = "concurrent-1",
                    expectedVersion = observedVersion,
                    owner = "claimant-a",
                    leaseMs = 10_000L,
                    nowMs = 100_000L,
                )
            }
            val second = async(Dispatchers.IO) {
                start.await()
                secondEngine.claimTask(
                    workId = "concurrent-1",
                    expectedVersion = observedVersion,
                    owner = "claimant-b",
                    leaseMs = 10_000L,
                    nowMs = 100_000L,
                )
            }
            start.complete(Unit)
            val results = listOf(first.await(), second.await())
            assertEquals(1, results.count { it }, "exactly one concurrent claim must succeed: $results")

            val row = assertNotNull(opened.engine.row("concurrent-1"))
            assertEquals(TaskStatus.CLAIMED, row.status)
            assertEquals(1L, row.version, "the winning guarded update increments version exactly once")
            assertEquals(1, row.attempt)
            assertTrue(row.claimOwner == "claimant-a" || row.claimOwner == "claimant-b")

            val metadata = assertNotNull(secondEngine.metadata("concurrent-1"))
            assertEquals(MetaState.RUNNING, metadata.state)
            assertEquals(1, metadata.attempt)

            // A stale expected version can no longer claim the row.
            assertFalse(
                opened.engine.claimTask(
                    workId = "concurrent-1",
                    expectedVersion = observedVersion,
                    owner = "claimant-c",
                    nowMs = 100_000L,
                ),
            )
        } finally {
            secondDb.close()
            opened.db.close()
        }
    }

    @Test
    fun `concurrent claimNext calls across two connections never claim the same row twice`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("concurrent-claim-next")
        val clock = MutableClock(120_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        val secondDb = RoomTestSupport.open(file)
        val secondEngine = RoomSchedulerEngine(secondDb, clock)
        try {
            repeat(6) { index ->
                opened.engine.registerNew("task-$index", dueAtMs = 120_000L + index)
            }
            val start = CompletableDeferred<Unit>()
            val claims = (0 until 6).map { index ->
                val engine = if (index % 2 == 0) opened.engine else secondEngine
                async(Dispatchers.IO) {
                    start.await()
                    engine.claimNext(owner = "owner-$index", leaseMs = 10_000L, nowMs = 120_010L)
                }
            }
            start.complete(Unit)
            val claimed = claims.map { it.await() }.filterNotNull()
            assertEquals(6, claimed.size)
            assertEquals(6, claimed.map { it.workId }.toSet().size, "each task is claimed exactly once")
            assertEquals(6, claimed.map { it.owner }.toSet().size)
            assertEquals(
                6,
                rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task WHERE status = 'CLAIMED'"),
            )
            assertNull(opened.engine.claimNext(owner = "late", nowMs = 120_010L))
        } finally {
            secondDb.close()
            opened.db.close()
        }
    }
}
