package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Requirements 1 and 3: stable identity, duplicate scheduling, KEEP / REPLACE / UPDATE.
 */
class SchedulingPolicyTest {

    private fun oneTime(id: String, input: String, policy: ExistingPolicy, delayMs: Long = 60_000) =
        BackendTaskRequest(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = delayMs),
            workerKey = "worker",
            inputJson = input,
            policy = policy,
        )

    @Test
    fun `one time work keeps its stable id and versioned payload`() {
        val dir = SpikeSupport.freshDir("policy-stable-id")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            val outcome = backend.enqueue(oneTime("stable-1", "{\"v\":1}", ExistingPolicy.REPLACE))
            assertTrue(outcome.scheduled)

            val row = backend.rawRows().single()
            assertEquals("stable-1", row.taskInstance)
            assertEquals(DurableSpikeBackend.WORK_TASK, row.taskName)
            assertEquals("{\"v\":1}", backend.payloadOf("stable-1")?.inputJson)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `KEEP retains the existing payload and the existing schedule`() {
        val dir = SpikeSupport.freshDir("policy-keep")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(oneTime("keep-1", "{\"v\":1}", ExistingPolicy.REPLACE, delayMs = 60_000))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(oneTime("keep-1", "{\"v\":2}", ExistingPolicy.KEEP, delayMs = 120_000))

            assertFalse(outcome.scheduled)
            assertTrue(outcome.keptExisting)
            val after = backend.rawRows().single()
            assertEquals("{\"v\":1}", backend.payloadOf("keep-1")?.inputJson)
            assertEquals(before.executionTimeMillis, after.executionTimeMillis)
            assertEquals(1, backend.rawRows().size)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `REPLACE swaps payload and resets the schedule of the same stable id`() {
        val dir = SpikeSupport.freshDir("policy-replace")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(oneTime("replace-1", "{\"v\":1}", ExistingPolicy.REPLACE, delayMs = 60_000))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(oneTime("replace-1", "{\"v\":2}", ExistingPolicy.REPLACE, delayMs = 30_000))

            assertTrue(outcome.scheduled)
            assertTrue(outcome.replaced)
            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size, "REPLACE must not create a second row")
            assertEquals("{\"v\":2}", backend.payloadOf("replace-1")?.inputJson)
            assertTrue(
                after.executionTimeMillis < before.executionTimeMillis,
                "REPLACE must move the execution time to the new trigger",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `UPDATE on a one-time item is treated as a replacement`() {
        // The SPI ignores UPDATE for one-time tasks: it is treated as a replacement, so the new
        // schedule applies and the row is updated in place instead of being removed and re-created.
        val dir = SpikeSupport.freshDir("policy-update")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(oneTime("update-1", "{\"v\":1}", ExistingPolicy.REPLACE, delayMs = 60_000))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(oneTime("update-1", "{\"v\":2}", ExistingPolicy.UPDATE, delayMs = 1_000))

            assertTrue(outcome.scheduled)
            assertTrue(outcome.replaced, "UPDATE on a one-time item is a replacement")
            assertFalse(outcome.updated)
            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size, "the row must be updated in place")
            assertEquals("{\"v\":2}", backend.payloadOf("update-1")?.inputJson)
            assertTrue(
                after.executionTimeMillis < before.executionTimeMillis,
                "the new trigger must move the execution time",
            )
            assertTrue(after.version > before.version, "the row must not be deleted and re-created")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `UPDATE on a periodic item preserves the execution time and the interval`() {
        val dir = SpikeSupport.freshDir("policy-update-periodic")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(
                BackendTaskRequest(
                    id = "update-periodic-1",
                    trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L, initialDelayMs = 60_000),
                    workerKey = "worker",
                    inputJson = """{"v":1}""",
                    policy = ExistingPolicy.REPLACE,
                )
            )
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(
                BackendTaskRequest(
                    id = "update-periodic-1",
                    trigger = TaskTrigger.Periodic(intervalMs = 30 * 60 * 1000L, initialDelayMs = 5_000),
                    workerKey = "worker",
                    inputJson = """{"v":2}""",
                    policy = ExistingPolicy.UPDATE,
                )
            )

            assertTrue(outcome.scheduled)
            assertTrue(outcome.updated)
            val after = backend.rawRows().single()
            assertEquals("""{"v":2}""", backend.payloadOf("update-periodic-1")?.inputJson)
            assertEquals(
                before.executionTimeMillis,
                after.executionTimeMillis,
                "UPDATE must preserve the next execution time",
            )
            assertEquals(
                15 * 60 * 1000L,
                backend.payloadOf("update-periodic-1")?.intervalMillis,
                "UPDATE must preserve the repetition of the existing registration",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `duplicate scheduling never produces two rows for the same id`() {
        val dir = SpikeSupport.freshDir("policy-duplicate")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            repeat(5) {
                backend.enqueue(oneTime("dup-1", "{\"v\":$it}", ExistingPolicy.REPLACE))
            }
            assertEquals(1, backend.rawRows().size)
            assertEquals("{\"v\":4}", backend.payloadOf("dup-1")?.inputJson)
            assertNotEquals(0L, backend.rawRows().single().version.toLong())
        } finally {
            backend.close()
        }
    }

    @Test
    fun `REPLACE on a missing registration creates it`() {
        // REPLACE is the operation that creates a registration when the previous one is gone.
        val dir = SpikeSupport.freshDir("policy-replace-missing")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            val outcome = backend.enqueue(
                oneTime("replace-missing-1", "{\"v\":1}", ExistingPolicy.REPLACE, delayMs = 60_000)
            )

            assertTrue(outcome.scheduled)
            assertEquals(1, backend.rawRows().count { it.taskInstance == "replace-missing-1" })
            assertEquals("{\"v\":1}", backend.payloadOf("replace-missing-1")?.inputJson)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `QUEUE_ONE_FOLLOW_UP keeps the registration and never produces a second row`() {
        // At the registration level the policy is KEEP: the existing registration keeps its
        // payload and its schedule. The retained follow-up is an execution-level concern, and
        // this substrate has one row per id - the engine's primary key forbids a second one.
        val dir = SpikeSupport.freshDir("policy-follow-up")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(oneTime("follow-up-1", "{\"v\":1}", ExistingPolicy.REPLACE, delayMs = 60_000))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(
                oneTime("follow-up-1", "{\"v\":2}", ExistingPolicy.QUEUE_ONE_FOLLOW_UP, delayMs = 120_000)
            )

            assertFalse(outcome.scheduled)
            assertTrue(outcome.keptExisting)
            val after = backend.rawRows().single()
            assertEquals("{\"v\":1}", backend.payloadOf("follow-up-1")?.inputJson)
            assertEquals(before.executionTimeMillis, after.executionTimeMillis)
            assertEquals(1, backend.rawRows().size, "the follow-up must not create a second row")
        } finally {
            backend.close()
        }
    }
}
