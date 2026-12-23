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
            assertEquals(DurableSpikeBackend.ONE_TIME_TASK, row.taskName)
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
    fun `UPDATE swaps the payload but preserves the schedule`() {
        val dir = SpikeSupport.freshDir("policy-update")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            backend.enqueue(oneTime("update-1", "{\"v\":1}", ExistingPolicy.REPLACE, delayMs = 60_000))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(oneTime("update-1", "{\"v\":2}", ExistingPolicy.UPDATE, delayMs = 1_000))

            assertTrue(outcome.scheduled)
            assertTrue(outcome.updated)
            val after = backend.rawRows().single()
            assertEquals("{\"v\":2}", backend.payloadOf("update-1")?.inputJson)
            assertEquals(
                before.executionTimeMillis,
                after.executionTimeMillis,
                "UPDATE must preserve the existing execution time",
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
}
