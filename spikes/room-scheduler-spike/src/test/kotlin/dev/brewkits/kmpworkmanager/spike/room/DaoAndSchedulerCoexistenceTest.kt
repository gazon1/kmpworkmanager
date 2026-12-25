package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.withWriteTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 7: DAO writes and scheduler raw SQL share the database and its transaction rules. */
class DaoAndSchedulerCoexistenceTest {
    @Test
    fun `DAO and scheduler raw SQL see each other's committed data`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("dao-visibility")
        val clock = MutableClock(30_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val db = opened.db
            db.noteDao().insert(AppNote("n1", "written-by-dao"))
            assertEquals(
                "written-by-dao",
                rawRows(db, "SELECT body FROM app_note WHERE id = ?", "n1").singleOrNull(),
            )

            opened.engine.registerNew("w1", dueAtMs = 30_000L)
            opened.db.roomWriteTransaction { scope ->
                scope.updateCount(
                    "INSERT INTO app_note (id, body) VALUES (?, ?)",
                    "n2",
                    "written-by-raw-sql",
                )
            }
            assertEquals("written-by-raw-sql", db.noteDao().find("n2")?.body)

            // Scheduler raw-SQL rows are in the same database and visible to raw reads.
            assertEquals(
                1,
                rawInt(db, "SELECT COUNT(*) FROM scheduler_task WHERE work_id = ?", "w1"),
            )
            assertEquals(
                1,
                rawInt(db, "SELECT COUNT(*) FROM kmp_work_meta WHERE work_id = ?", "w1"),
            )
            assertEquals(2, db.noteDao().count())
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `a DAO write and scheduler raw SQL commit or roll back in one Room transaction`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("dao-shared-transaction")
        val clock = MutableClock(31_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val db = opened.db
            // Rollback: both the raw scheduler row and the DAO write disappear.
            val rollbackResult = runCatching {
                db.withWriteTransaction {
                    updateCount(
                        "INSERT INTO app_note (id, body) VALUES (?, ?)",
                        "tx-note",
                        "same-transaction",
                    )
                    db.noteDao().insert(AppNote("dao-note", "same-transaction"))
                    error("abort shared transaction")
                }
            }
            assertTrue(rollbackResult.isFailure)
            assertNull(db.noteDao().find("dao-note"))
            assertEquals(0, rawInt(db, "SELECT COUNT(*) FROM app_note WHERE id = ?", "tx-note"))
            assertEquals(0, rawInt(db, "SELECT COUNT(*) FROM app_note WHERE id = ?", "dao-note"))

            // Commit: the DAO joins and is visible with the raw write.
            db.withWriteTransaction {
                updateCount(
                    "INSERT INTO app_note (id, body) VALUES (?, ?)",
                    "tx-note",
                    "same-transaction",
                )
                db.noteDao().insert(AppNote("dao-note", "same-transaction"))
            }
            assertEquals("same-transaction", db.noteDao().find("dao-note")?.body)
            assertEquals(
                "same-transaction",
                rawRows(db, "SELECT body FROM app_note WHERE id = ?", "tx-note").singleOrNull(),
            )
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `concurrent DAO and scheduler writes serialize under WAL and readers are not blocked`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("dao-scheduler-concurrency")
        val clock = MutableClock(32_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        val secondDb = RoomTestSupport.open(file)
        val secondEngine = RoomSchedulerEngine(secondDb, clock)
        try {
            val start = CompletableDeferred<Unit>()
            val daoWrites = (0 until 8).map { index ->
                async(Dispatchers.IO) {
                    start.await()
                    opened.db.noteDao().insert(AppNote("dao-$index", "value-$index"))
                }
            }
            val schedulerWrites = (0 until 8).map { index ->
                async(Dispatchers.IO) {
                    start.await()
                    val engine = if (index % 2 == 0) opened.engine else secondEngine
                    engine.registerNew("sched-$index", dueAtMs = 32_000L + index)
                }
            }
            start.complete(Unit)
            daoWrites.forEach { it.await() }
            schedulerWrites.forEach { it.await() }
            assertEquals(8, opened.db.noteDao().count())
            assertEquals(8, rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task"))
            assertEquals(8, rawInt(opened.db, "SELECT COUNT(*) FROM kmp_work_meta"))

            // Hold a write transaction on db1; db2's write must serialize, while a WAL reader can
            // still read the pre-transaction snapshot without waiting for the writer.
            val inserted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = launch(Dispatchers.IO) {
                opened.db.withWriteTransaction {
                    updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "lock-holder", "v")
                    inserted.complete(Unit)
                    release.await()
                }
            }
            inserted.await()

            val serialized = async(Dispatchers.IO) {
                secondDb.withWriteTransaction {
                    updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "lock-waiter", "v")
                }
            }
            // WAITING is expected; the row is not yet committed and a reader must not block.
            assertFalse(serialized.isCompleted, "second writer must serialize behind the first")
            val readerCount = withTimeout(2_000L) {
                rawInt(secondDb, "SELECT COUNT(*) FROM app_note WHERE id = ?", "lock-holder")
            }
            assertEquals(0, readerCount, "a WAL reader sees the committed snapshot, not the open write")

            release.complete(Unit)
            holder.join()
            serialized.await()
            roundTripJoined(opened, secondDb)
            assertEquals(
                10,
                rawInt(opened.db, "SELECT COUNT(*) FROM app_note"),
                "both serialized writes committed",
            )
            assertNotNull(opened.db.noteDao().find("lock-waiter"))
        } finally {
            secondDb.close()
            opened.db.close()
        }
    }

    private suspend fun roundTripJoined(opened: OpenedRoom, secondDb: AppDatabase) {
        assertEquals(
            1,
            rawInt(secondDb, "SELECT COUNT(*) FROM app_note WHERE id = ?", "lock-holder"),
        )
        assertNotNull(secondDb.noteDao().find("lock-holder"))
        assertEquals(
            1,
            rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task WHERE work_id = ?", "sched-0"),
        )
    }
}
