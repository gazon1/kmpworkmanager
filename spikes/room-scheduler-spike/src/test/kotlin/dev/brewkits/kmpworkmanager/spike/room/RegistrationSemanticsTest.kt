package dev.brewkits.kmpworkmanager.spike.room

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegistrationSemanticsTest {
    @Test
    fun `stable identity is idempotent and KEEP REPLACE UPDATE follow the shipped policy`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("registration-semantics")
        val clock = MutableClock(10_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val engine = opened.engine
            val created = engine.registerNew("work-1", dueAtMs = 10_000L, policy = ExistingPolicy.KEEP)
            assertEquals(RegistrationOutcome.CREATED, created.outcome)
            assertEquals(1, rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task"))

            val kept = engine.registerNew(
                "work-1",
                dueAtMs = 99_000L,
                policy = ExistingPolicy.KEEP,
                payloadJson = """{"ignored":true}""",
            )
            assertEquals(RegistrationOutcome.KEPT, kept.outcome)
            assertEquals(10_000L, engine.row("work-1")?.dueAtMs)
            assertEquals("""{"id":"work-1"}""", engine.row("work-1")?.payloadJson)

            val replaced = engine.registerNew(
                "work-1",
                dueAtMs = 20_000L,
                policy = ExistingPolicy.REPLACE,
                workerKey = "Replacement",
                payloadJson = """{"replaced":true}""",
            )
            assertEquals(RegistrationOutcome.REPLACED, replaced.outcome)
            assertEquals(20_000L, engine.row("work-1")?.dueAtMs)
            assertEquals("Replacement", engine.row("work-1")?.workerKey)
            assertEquals("""{"replaced":true}""", engine.row("work-1")?.payloadJson)

            val updated = engine.registerNew(
                "work-1",
                dueAtMs = 1_000L,
                policy = ExistingPolicy.UPDATE,
                payloadJson = """{"updated":true}""",
            )
            assertEquals(RegistrationOutcome.UPDATED, updated.outcome)
            // UPDATE changes the payload and preserves the schedule.
            assertEquals(20_000L, engine.row("work-1")?.dueAtMs)
            assertEquals("""{"updated":true}""", engine.row("work-1")?.payloadJson)
            assertEquals(1, rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task"))

            val unknownUpdate = assertIs<BackendResult.Rejected>(
                engine.register(
                    WorkRegistration(
                        id = "missing",
                        workerKey = "Worker",
                        initialDueAtMs = 20_000L,
                        policy = ExistingPolicy.UPDATE,
                    ),
                ),
            )
            assertEquals(RejectionReason.UNKNOWN_TASK, unknownUpdate.reason)

            val followUp = assertIs<BackendResult.Unsupported>(
                engine.register(
                    WorkRegistration(
                        id = "work-1",
                        workerKey = "Worker",
                        initialDueAtMs = 20_000L,
                        policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP,
                    ),
                ),
            )
            assertEquals(BackendCapability.FOLLOW_UP_SCHEDULING, followUp.capability)
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `due tasks are ordered by due time with a stable tie break`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("due-ordering")
        val clock = MutableClock(50_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val engine = opened.engine
            engine.registerNew("late", dueAtMs = 53_000L)
            engine.registerNew("tie-b", dueAtMs = 52_000L)
            engine.registerNew("tie-a", dueAtMs = 52_000L)
            engine.registerNew("early", dueAtMs = 51_000L)
            engine.registerNew("future", dueAtMs = 60_000L)

            assertEquals(listOf("early", "tie-a", "tie-b", "late"), engine.dueTaskIds(53_000L))
            assertEquals(listOf("early", "tie-a", "tie-b", "late"), engine.dueTaskIds(60_000L, limit = 4))
            assertTrue(engine.dueTaskIds(50_999L).isEmpty())

            val first = engine.claimNext(owner = "o1", nowMs = 53_000L)
            val second = engine.claimNext(owner = "o2", nowMs = 53_000L)
            val third = engine.claimNext(owner = "o3", nowMs = 53_000L)
            val fourth = engine.claimNext(owner = "o4", nowMs = 53_000L)
            assertEquals(listOf("early", "tie-a", "tie-b", "late"), listOf(first, second, third, fourth).map { it?.workId })
            assertNull(engine.claimNext(owner = "o5", nowMs = 53_000L))
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `a scheduler row without ENQUEUED metadata is not claimed by the execution gate`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("registration-gate")
        val clock = MutableClock(5_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val engine = opened.engine
            engine.registerNew("orphan", dueAtMs = 5_000L)

            // Simulate a legacy/half-written scheduler row whose metadata is missing or terminal.
            opened.db.roomWriteTransaction { scope ->
                scope.updateCount("DELETE FROM kmp_work_meta WHERE work_id = ?", "orphan")
            }
            assertNull(engine.claimNext(owner = "gate-owner", nowMs = 5_000L))
            assertNotNull(engine.row("orphan"))
            assertEquals(TaskStatus.PENDING, engine.row("orphan")?.status)

            engine.registerNew("terminal-meta", dueAtMs = 5_000L)
            opened.db.roomWriteTransaction { scope ->
                scope.updateCount("UPDATE kmp_work_meta SET state = 'SUCCEEDED' WHERE work_id = ?", "terminal-meta")
            }
            assertNull(engine.claimNext(owner = "gate-owner", nowMs = 5_000L))
            assertEquals(TaskStatus.PENDING, engine.row("terminal-meta")?.status)
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `registration rejects claimed work for replace and update and supports cancellation`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("registration-running")
        val clock = MutableClock(7_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val engine = opened.engine
            engine.registerNew("running", dueAtMs = 7_000L)
            val claim = engine.claimNext(owner = "owner", nowMs = 7_000L)
            assertNotNull(claim)

            val replace = assertIs<BackendResult.Rejected>(
                engine.register(
                    WorkRegistration(
                        id = "running",
                        workerKey = "Worker",
                        initialDueAtMs = 7_000L,
                        policy = ExistingPolicy.REPLACE,
                    ),
                ),
            )
            assertEquals(RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING, replace.reason)

            val cancelRunning = assertIs<BackendResult.Rejected>(engine.cancel("running", nowMs = 7_001L))
            assertEquals(RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING, cancelRunning.reason)

            // Cancel of a pending task removes the row and records the CANCELLED intent; a second
            // cancel is idempotent Success.
            engine.registerNew("pending", dueAtMs = 7_000L)
            assertIs<BackendResult.Success<*>>(engine.cancel("pending", nowMs = 7_001L) as BackendResult<*>)
            assertNull(engine.row("pending"))
            assertEquals(MetaState.CANCELLED, engine.metadata("pending")?.state)
            assertIs<BackendResult.Success<*>>(engine.cancel("pending", nowMs = 7_002L) as BackendResult<*>)
            assertIs<BackendResult.Success<*>>(engine.cancel("never-registered", nowMs = 7_002L) as BackendResult<*>)
        } finally {
            opened.db.close()
        }
    }
}
