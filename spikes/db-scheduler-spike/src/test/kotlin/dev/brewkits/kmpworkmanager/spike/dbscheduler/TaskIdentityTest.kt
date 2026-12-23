package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Requirements 1 and 3: the stable identity of a work item.
 *
 * The engine identifies a row by `(task_name, task_instance)`, while the SPI addresses a work item
 * by a single user id: `BackendTaskRequest.id` is the identity and `PlatformBackend.cancel(id)`
 * takes no trigger. These tests characterize what the engine allows and what the adapter guarantees
 * on top of it.
 */
class TaskIdentityTest {

    private fun oneTime(id: String, policy: ExistingPolicy, delayMs: Long = 600_000) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.OneTime(initialDelayMs = delayMs),
        workerKey = "worker",
        policy = policy,
    )

    private fun periodic(id: String, policy: ExistingPolicy, delayMs: Long = 600_000) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L, initialDelayMs = delayMs),
        workerKey = "worker",
        policy = policy,
    )

    private fun backendFor(name: String): DurableSpikeBackend {
        val dir = SpikeSupport.freshDir(name)
        return DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
    }

    @Test
    fun `the engine identifies a task by task name and instance id`() {
        // Characterization of the engine, not of the adapter: the same instance id under two task
        // names is two independent rows. This is why the adapter has to resolve the user id.
        val backend = backendFor("identity-engine")
        try {
            val now = Instant.now()
            backend.enqueueEnvelope(
                WorkEnvelope(
                    workId = "same-id",
                    workerKey = "worker",
                    triggerKind = WorkEnvelope.TRIGGER_ONE_TIME,
                ),
                now,
            )
            backend.enqueueEnvelope(
                WorkEnvelope(
                    workId = "same-id",
                    workerKey = "worker",
                    triggerKind = WorkEnvelope.TRIGGER_PERIODIC,
                ),
                now,
            )

            val rows = backend.rawRows()
            assertEquals(2, rows.size, "the engine keys on (task_name, task_instance)")
            assertTrue(rows.all { it.taskInstance == "same-id" })
            assertEquals(
                setOf(DurableSpikeBackend.ONE_TIME_TASK, DurableSpikeBackend.PERIODIC_TASK),
                rows.map { it.taskName }.toSet(),
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `REPLACE across trigger kinds leaves a single registration for the id`() {
        val backend = backendFor("identity-replace")
        try {
            backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE))
            assertEquals(1, backend.rawRows().size)

            val outcome = backend.enqueue(periodic("id-1", ExistingPolicy.REPLACE))

            assertTrue(outcome.scheduled)
            assertTrue(outcome.replaced, "the previous registration was replaced")
            val rows = backend.rawRows()
            assertEquals(1, rows.size, "one user id must not be two independent registrations")
            assertEquals(DurableSpikeBackend.PERIODIC_TASK, rows.single().taskName)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `KEEP across trigger kinds keeps the existing registration`() {
        val backend = backendFor("identity-keep")
        try {
            backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE))

            val outcome = backend.enqueue(periodic("id-1", ExistingPolicy.KEEP))

            assertFalse(outcome.scheduled)
            assertTrue(outcome.keptExisting, "KEEP means: there is already one of these, do nothing")
            val rows = backend.rawRows()
            assertEquals(1, rows.size)
            assertEquals(
                DurableSpikeBackend.ONE_TIME_TASK,
                rows.single().taskName,
                "the existing registration must not be replaced by a KEEP request",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `UPDATE across trigger kinds replaces the registration instead of leaving two`() {
        val backend = backendFor("identity-update")
        try {
            backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE))

            val outcome = backend.enqueue(periodic("id-1", ExistingPolicy.UPDATE))

            assertTrue(outcome.scheduled)
            assertTrue(outcome.replaced, "the trigger kind changed, so the schedule cannot be preserved")
            assertFalse(outcome.updated, "the schedule kind changed: this is a replacement, not an update")
            val rows = backend.rawRows()
            assertEquals(1, rows.size)
            assertEquals(DurableSpikeBackend.PERIODIC_TASK, rows.single().taskName)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `every enqueue of the same id leaves exactly one registration`() {
        val backend = backendFor("identity-single-row")
        try {
            backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE))
            backend.enqueue(periodic("id-1", ExistingPolicy.REPLACE))
            backend.enqueue(oneTime("id-1", ExistingPolicy.UPDATE))
            backend.enqueue(periodic("id-1", ExistingPolicy.KEEP))

            assertEquals(
                1,
                backend.rawRows().count { it.taskInstance == "id-1" },
                "one user id must never be represented by several registrations",
            )
        } finally {
            backend.close()
        }
    }
}
