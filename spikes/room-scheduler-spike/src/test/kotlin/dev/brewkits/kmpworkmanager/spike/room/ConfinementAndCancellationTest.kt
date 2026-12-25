package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.PooledConnection
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.sqlite.SQLiteStatement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 10: connection/statement confinement and coroutine cancellation rollback. */
class ConfinementAndCancellationTest {
    @Test
    fun `a connection cannot be used from another coroutine or after its block completes`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("confinement-connection")
        val opened = RoomTestSupport.openInitialized(file, MutableClock(70_000L))
        try {
            var retained: PooledConnection? = null
            val unrelatedScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            try {
                opened.db.useWriterConnection { transactor ->
                    retained = transactor
                    // A structured child coroutine inherits Room's ConnectionElement context, so
                    // it shares the confinement. An unrelated coroutine has no such element.
                    val otherCoroutine = unrelatedScope.async {
                        runCatching {
                            transactor.usePrepared("SELECT 1") { statement -> statement.step() }
                        }.exceptionOrNull()
                    }.await()
                    assertNotNull(otherCoroutine, "using the connection from another coroutine must fail")
                    assertTrue(
                        otherCoroutine.message?.contains("different coroutine") == true,
                        "unexpected confinement failure: $otherCoroutine",
                    )
                }
            } finally {
                unrelatedScope.cancel()
            }
            val afterBlock = runCatching {
                retained!!.usePrepared("SELECT 1") { statement -> statement.step() }
            }.exceptionOrNull()
            assertNotNull(afterBlock, "using the connection after its block must fail")
            assertTrue(
                generateSequence(afterBlock) { it.cause }.any {
                    it.message?.contains("recycled") == true || it.message?.contains("closed") == true
                },
                "unexpected recycled-connection failure: $afterBlock",
            )
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `a SQLiteStatement cannot be used after usePrepared returns`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("confinement-statement")
        val opened = RoomTestSupport.openInitialized(file, MutableClock(71_000L))
        try {
            var retained: SQLiteStatement? = null
            opened.db.useWriterConnection { transactor ->
                transactor.usePrepared("SELECT 1") { statement ->
                    retained = statement
                    assertTrue(statement.step())
                    assertEquals(1, statement.getInt(0))
                }
            }
            val afterBlock = runCatching { retained!!.step() }.exceptionOrNull()
            assertNotNull(afterBlock, "using a statement after usePrepared returns must fail")
            val bindFailure = runCatching { retained!!.bindText(1, "x") }.exceptionOrNull()
            assertNotNull(bindFailure)
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `coroutine cancellation inside withWriteTransaction rolls back and releases the writer connection`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("cancellation-rollback")
        val opened = RoomTestSupport.openInitialized(file, MutableClock(72_000L))
        try {
            val entered = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.IO) {
                opened.db.withWriteTransaction {
                    updateCount(
                        "INSERT INTO app_note (id, body) VALUES (?, ?)",
                        "cancelled-note",
                        "must-rollback",
                    )
                    updateCount(
                        """
                        INSERT INTO scheduler_task (
                            work_id, worker_key, payload_json, payload_version, trigger_kind,
                            trigger_ms, is_idempotent, max_retries, attempt, due_at_ms, status,
                            claim_owner, lease_expires_at_ms, version, created_at_ms, updated_at_ms
                        ) VALUES ('cancelled-row', 'Worker', '{}', 1, 'ONE_TIME', 0, 1, 0, 0, 1,
                                  'PENDING', NULL, NULL, 0, 1, 1)
                        """.trimIndent(),
                    )
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            withTimeout(5_000L) { entered.await() }
            job.cancelAndJoin()
            assertTrue(job.isCancelled)

            assertNull(opened.db.noteDao().find("cancelled-note"))
            assertNull(opened.engine.row("cancelled-row"))
            assertEquals(0, rawInt(opened.db, "SELECT COUNT(*) FROM app_note WHERE id = ?", "cancelled-note"))

            // The writer connection is released and the next transaction works.
            opened.db.withWriteTransaction {
                updateCount("INSERT INTO app_note (id, body) VALUES (?, ?)", "after-cancel", "ok")
            }
            assertEquals("ok", opened.db.noteDao().find("after-cancel")?.body)
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `cancellation during registration rolls back the scheduler row and never returns a receipt`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("cancellation-registration")
        val hooks = EngineHooks()
        val opened = RoomTestSupport.openInitialized(file, MutableClock(73_000L), hooks)
        try {
            val entered = CompletableDeferred<Unit>()
            hooks.afterSchedulerRowInRegistration = {
                entered.complete(Unit)
                awaitCancellation()
            }
            val pendingReceipt = CompletableDeferred<Any>()
            val job = launch(Dispatchers.IO) {
                val result = opened.engine.register(
                    WorkRegistration(
                        id = "cancelled-registration",
                        workerKey = "Worker",
                        initialDueAtMs = 73_000L,
                    ),
                )
                pendingReceipt.complete(result)
            }
            withTimeout(5_000L) { entered.await() }
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertTrue(pendingReceipt.isCancelled || !pendingReceipt.isCompleted)

            assertNull(opened.engine.row("cancelled-registration"))
            assertNull(opened.engine.metadata("cancelled-registration"))
            assertEquals(0, rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task"))

            hooks.afterSchedulerRowInRegistration = null
            val receipt = opened.engine.registerNew("cancelled-registration", dueAtMs = 73_000L)
            assertEquals(RegistrationOutcome.CREATED, receipt.outcome)
        } finally {
            opened.db.close()
        }
    }
}
