package dev.brewkits.kmpworkmanager.spike.room

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 1: a transaction writes the scheduler row and metadata; an observer sees neither until commit. */
class TransactionVisibilityTest {

    @Test
    fun `scheduler row and metadata are invisible to a second connection until commit`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("tx-visibility")
        val clock = MutableClock(1_000_000L)
        val hooks = EngineHooks()
        val opened = RoomTestSupport.openInitialized(file, clock, hooks)
        val observerDb = RoomTestSupport.open(file)
        val observer = RoomSchedulerEngine(observerDb, clock)
        try {
            val writesDone = CompletableDeferred<Unit>()
            val releaseCommit = CompletableDeferred<Unit>()
            hooks.afterBothWritesInRegistration = {
                writesDone.complete(Unit)
                releaseCommit.await()
            }

            val registration = async {
                opened.engine.registerOk(
                    WorkRegistration(
                        id = "tx-1",
                        workerKey = "TxWorker",
                        payloadJson = """{"n":1}""",
                        initialDueAtMs = clock.nowMs(),
                        policy = ExistingPolicy.KEEP,
                    ),
                )
            }

            writesDone.await()
            // Inside the open Room transaction, a second connection (same SQLite library) sees
            // neither write.
            assertNull(observer.row("tx-1"), "scheduler row must be invisible before commit")
            assertNull(observer.metadata("tx-1"), "metadata must be invisible before commit")
            assertEquals(0, rawInt(observerDb, "SELECT COUNT(*) FROM scheduler_task"))
            assertEquals(0, rawInt(observerDb, "SELECT COUNT(*) FROM kmp_work_meta"))

            releaseCommit.complete(Unit)
            val receipt = registration.await()
            assertEquals(RegistrationOutcome.CREATED, receipt.outcome)

            assertEquals("tx-1", observer.row("tx-1")?.workId)
            assertEquals(MetaState.ENQUEUED, observer.metadata("tx-1")?.state)
        } finally {
            observerDb.close()
            opened.db.close()
        }
    }

    @Test
    fun `an injected failure between the scheduler row and metadata rolls back both`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("tx-rollback")
        val clock = MutableClock(2_000_000L)
        val hooks = EngineHooks()
        val opened = RoomTestSupport.openInitialized(file, clock, hooks)
        val observerDb = RoomTestSupport.open(file)
        val observer = RoomSchedulerEngine(observerDb, clock)
        try {
            hooks.afterSchedulerRowInRegistration = {
                throw IllegalStateException("injected failure between scheduler row and metadata")
            }
            val result = opened.engine.register(
                WorkRegistration(
                    id = "rollback-1",
                    workerKey = "TxWorker",
                    initialDueAtMs = clock.nowMs(),
                    policy = ExistingPolicy.KEEP,
                ),
            )
            val failure = assertIs<BackendResult.Failure>(result)
            assertTrue(
                generateSequence(failure.cause) { it.cause }
                    .any { it.message?.contains("injected failure") == true },
                "failure must surface the injected cause, got $result",
            )
            assertNull(observer.row("rollback-1"))
            assertNull(observer.metadata("rollback-1"))
            assertEquals(0, rawInt(observerDb, "SELECT COUNT(*) FROM scheduler_task"))
            assertEquals(0, rawInt(observerDb, "SELECT COUNT(*) FROM kmp_work_meta"))
            assertTrue(opened.engine.dueTaskIds(clock.nowMs()).isEmpty())

            // The connection was released and the engine is still usable after the rollback.
            hooks.afterSchedulerRowInRegistration = null
            val receipt = opened.engine.registerNew("rollback-1", dueAtMs = clock.nowMs())
            assertEquals(RegistrationOutcome.CREATED, receipt.outcome)
            assertNotNull(observer.row("rollback-1"))
        } finally {
            observerDb.close()
            opened.db.close()
        }
    }

    @Test
    fun `a failure between scheduler removal and metadata update rolls completion back`() = runBlocking {
        val file = RoomTestSupport.dbFile("tx-complete-rollback")
        val clock = MutableClock(3_000_000L)
        val hooks = EngineHooks()
        val opened = RoomTestSupport.openInitialized(file, clock, hooks)
        try {
            opened.engine.registerNew("complete-rollback", dueAtMs = clock.nowMs())
            val claim = assertNotNull(
                opened.engine.claimNext(owner = "owner-A", leaseMs = 1_000L, nowMs = clock.nowMs()),
            )
            hooks.afterSchedulerRemovalInCompletion = {
                throw IllegalStateException("injected failure before metadata completion")
            }
            val failure = runCatching { opened.engine.complete(claim, nowMs = clock.nowMs()) }
            assertTrue(failure.isFailure)
            assertNotNull(opened.engine.row("complete-rollback"), "removing the row must have rolled back")
            assertEquals(TaskStatus.CLAIMED, opened.engine.row("complete-rollback")?.status)
            assertEquals(MetaState.RUNNING, opened.engine.metadata("complete-rollback")?.state)

            hooks.afterSchedulerRemovalInCompletion = null
            assertTrue(opened.engine.complete(claim, nowMs = clock.nowMs()))
            assertNull(opened.engine.row("complete-rollback"))
            assertEquals(MetaState.SUCCEEDED, opened.engine.metadata("complete-rollback")?.state)
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `a failure between scheduler update and metadata update rolls a reschedule back`() = runBlocking {
        val file = RoomTestSupport.dbFile("tx-reschedule-rollback")
        val clock = MutableClock(4_000_000L)
        val hooks = EngineHooks()
        val opened = RoomTestSupport.openInitialized(file, clock, hooks)
        try {
            opened.engine.registerNew("reschedule-rollback", dueAtMs = clock.nowMs(), maxRetries = 2)
            val claim = assertNotNull(
                opened.engine.claimNext(owner = "owner-A", leaseMs = 1_000L, nowMs = clock.nowMs()),
            )
            hooks.afterSchedulerUpdateInReschedule = {
                throw IllegalStateException("injected failure before metadata reschedule")
            }
            val failure = runCatching {
                opened.engine.reschedule(
                    claim,
                    nextAttemptAtMs = 4_005_000L,
                    reason = "must roll back",
                    nowMs = 4_001_000L,
                )
            }
            assertTrue(failure.isFailure)
            val row = assertNotNull(opened.engine.row("reschedule-rollback"))
            assertEquals(TaskStatus.CLAIMED, row.status)
            assertEquals(4_000_000L, row.dueAtMs)
            assertNull(row.lastError)
            val metadata = assertNotNull(opened.engine.metadata("reschedule-rollback"))
            assertEquals(MetaState.RUNNING, metadata.state)
            assertNull(metadata.nextAttemptAtMs)

            hooks.afterSchedulerUpdateInReschedule = null
            assertTrue(
                opened.engine.reschedule(
                    claim,
                    nextAttemptAtMs = 4_005_000L,
                    reason = "retry",
                    nowMs = 4_001_000L,
                ),
            )
            assertEquals(4_005_000L, opened.engine.row("reschedule-rollback")?.dueAtMs)
            assertEquals(4_005_000L, opened.engine.metadata("reschedule-rollback")?.nextAttemptAtMs)
        } finally {
            opened.db.close()
        }
    }
}
