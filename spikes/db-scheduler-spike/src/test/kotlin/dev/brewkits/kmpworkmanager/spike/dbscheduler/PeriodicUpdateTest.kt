package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `UPDATE` of a periodic registration.
 *
 * The next execution time of a periodic item belongs to the scheduler: it moves forward every time
 * the task runs. An update may change the payload, but it must never write an execution time that
 * was read earlier - that would move the next run into the past, fire the task immediately, or
 * resurrect a registration the scheduler has already completed.
 *
 * The scenarios are deterministic: the scheduler is driven at exactly the point where the update
 * is about to be written, using a latch instead of a sleep.
 */
class PeriodicUpdateTest {

    private val intervalMillis = 15 * 60 * 1000L

    private fun periodic(
        id: String,
        input: String,
        policy: ExistingPolicy,
        initialDelayMs: Long = 0,
    ) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.Periodic(intervalMs = intervalMillis, initialDelayMs = initialDelayMs),
        workerKey = "worker",
        inputJson = input,
        policy = policy,
    )

    private fun oneTime(
        id: String,
        input: String,
        policy: ExistingPolicy,
        initialDelayMs: Long = 0,
    ) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.OneTime(initialDelayMs = initialDelayMs),
        workerKey = "worker",
        inputJson = input,
        policy = policy,
    )

    @Test
    fun `an update keeps the execution time the scheduler moved forward`() {
        val dir = SpikeSupport.freshDir("update-stale-time")
        val gate = CountDownLatch(1)
        val worker = RecordingWorker(gate = gate)
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        try {
            backend.enqueue(periodic("update-race", "{\"v\":1}", ExistingPolicy.REPLACE))
            val before = backend.rawRows().single()

            val movedForward = java.util.concurrent.atomic.AtomicLong(0)
            val fired = AtomicBoolean(false)
            backend.faultInjector = { label ->
                if (label == DurableSpikeBackend.FAULT_BEFORE_WRITE && fired.compareAndSet(false, true)) {
                    // The scheduler claims the due task, runs it and moves the next execution time
                    // forward - all of it between the update's read and its write.
                    backend.start()
                    assertTrue(
                        SpikeSupport.awaitUntil(30_000) { backend.rawRows().single().picked },
                        "the scheduler must claim the due task",
                    )
                    gate.countDown()
                    assertTrue(
                        SpikeSupport.awaitUntil(30_000) {
                            val row = backend.rawRows().single()
                            !row.picked && row.version > before.version
                        },
                        "the completed task must be rescheduled by the scheduler",
                    )
                    movedForward.set(backend.rawRows().single().executionTimeMillis)
                }
            }

            val outcome = backend.enqueue(periodic("update-race", "{\"v\":2}", ExistingPolicy.UPDATE))

            assertTrue(outcome.scheduled, "rejection: ${outcome.rejection}")
            assertTrue(outcome.updated)
            val after = backend.rawRows().single()
            assertTrue(
                movedForward.get() > before.executionTimeMillis,
                "the scheduler must have moved the next execution time forward",
            )
            assertEquals(
                movedForward.get(),
                after.executionTimeMillis,
                "the update must not write the stale execution time back",
            )
            assertEquals("{\"v\":2}", backend.payloadOf("update-race")?.inputJson)
            assertEquals(intervalMillis, backend.payloadOf("update-race")?.intervalMillis)
        } finally {
            gate.countDown()
            backend.close()
        }
    }

    @Test
    fun `an update does not resurrect a registration that disappeared`() {
        val dir = SpikeSupport.freshDir("update-no-resurrection")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            backend.enqueue(periodic("update-gone", "{\"v\":1}", ExistingPolicy.REPLACE, initialDelayMs = 600_000))
            assertEquals(1, backend.rawRows().size)

            val fired = AtomicBoolean(false)
            backend.faultInjector = { label ->
                if (label == DurableSpikeBackend.FAULT_BEFORE_WRITE && fired.compareAndSet(false, true)) {
                    // The registration disappears between the read and the write.
                    dataSource.connection.use { connection ->
                        connection.prepareStatement(
                            "delete from " + SqliteSchema.TABLE_NAME +
                                " where task_name = ? and task_instance = ?"
                        ).use { statement ->
                            statement.setString(1, DurableSpikeBackend.WORK_TASK)
                            statement.setString(2, "update-gone")
                            statement.executeUpdate()
                        }
                    }
                }
            }

            val outcome = backend.enqueue(periodic("update-gone", "{\"v\":2}", ExistingPolicy.UPDATE))

            assertFalse(outcome.scheduled, "the update must not report a registration it did not make")
            assertEquals(DurableSpikeBackend.REJECTION_NOT_FOUND, outcome.rejection)
            assertEquals(
                0,
                backend.rawRows().count { it.taskInstance == "update-gone" },
                "a disappeared registration must not be resurrected",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `an update does not touch a registration the scheduler is running`() {
        val dir = SpikeSupport.freshDir("update-running")
        val gate = CountDownLatch(1)
        val worker = RecordingWorker(gate = gate)
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        try {
            backend.enqueue(periodic("update-running", "{\"v\":1}", ExistingPolicy.REPLACE))
            backend.start()
            assertTrue(
                worker.started.await(30, TimeUnit.SECONDS),
                "the worker must be running before the update is attempted",
            )
            val running = backend.rawRows().single()
            assertTrue(running.picked, "the running registration must be picked")

            val outcome = backend.enqueue(periodic("update-running", "{\"v\":2}", ExistingPolicy.UPDATE))

            assertFalse(outcome.scheduled, "a running execution must not be overwritten")
            assertEquals(DurableSpikeBackend.REJECTION_CURRENTLY_EXECUTING, outcome.rejection)
            val after = backend.rawRows().single()
            assertEquals("{\"v\":1}", backend.payloadOf("update-running")?.inputJson)
            assertEquals(running.executionTimeMillis, after.executionTimeMillis)
        } finally {
            gate.countDown()
            backend.close()
        }
    }

    @Test
    fun `an update changes the payload and preserves the schedule, the interval and the attempt`() {
        val dir = SpikeSupport.freshDir("update-preserves")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            // A registration that already went through a few attempts.
            backend.enqueueEnvelope(
                WorkEnvelope(
                    workId = "update-preserve-1",
                    workerKey = "worker",
                    inputJson = "{\"v\":1}",
                    triggerKind = WorkEnvelope.TRIGGER_PERIODIC,
                    intervalMillis = intervalMillis,
                    attempt = 3,
                ),
                java.time.Instant.now().plusSeconds(600),
            )
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(
                periodic("update-preserve-1", "{\"v\":2}", ExistingPolicy.UPDATE, initialDelayMs = 5_000)
            )

            assertTrue(outcome.scheduled, "rejection: ${outcome.rejection}")
            assertTrue(outcome.updated)
            val after = backend.rawRows().single()
            val payload = backend.payloadOf("update-preserve-1")
            assertNotNull(payload)
            assertEquals("{\"v\":2}", payload?.inputJson)
            assertEquals(WorkEnvelope.TRIGGER_PERIODIC, payload?.triggerKind)
            assertEquals(intervalMillis, payload?.intervalMillis)
            assertEquals(3, payload?.attempt, "an update is not a new attempt")
            assertEquals(
                before.executionTimeMillis,
                after.executionTimeMillis,
                "an update must not move the next execution time",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `an update of an unknown id reports NOT_FOUND and creates nothing`() {
        val dir = SpikeSupport.freshDir("update-unknown")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            val outcome = backend.enqueue(
                periodic("update-unknown-1", "{\"v\":1}", ExistingPolicy.UPDATE, initialDelayMs = 600_000)
            )

            assertFalse(
                outcome.scheduled,
                "UPDATE changes an existing registration, it is not an enqueue",
            )
            assertEquals(DurableSpikeBackend.REJECTION_NOT_FOUND, outcome.rejection)
            assertEquals(
                0,
                backend.rawRows().count { it.taskInstance == "update-unknown-1" },
                "UPDATE must not create a registration",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `an update of an unknown one-time id reports NOT_FOUND and creates nothing`() {
        // UPDATE changes an existing registration; it is not an enqueue. If the id is not
        // registered, there is nothing to update and nothing may be created - for a one-time
        // registration exactly as for a periodic one.
        val dir = SpikeSupport.freshDir("update-unknown-one-time")
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), RecordingWorker())
        try {
            val outcome = backend.enqueue(
                oneTime("update-unknown-one-time-1", "{\"v\":1}", ExistingPolicy.UPDATE, initialDelayMs = 600_000)
            )

            assertFalse(
                outcome.scheduled,
                "UPDATE changes an existing registration, it is not an enqueue",
            )
            assertEquals(DurableSpikeBackend.REJECTION_NOT_FOUND, outcome.rejection)
            assertEquals(
                0,
                backend.rawRows().count { it.taskInstance == "update-unknown-one-time-1" },
                "UPDATE must not create a registration",
            )
        } finally {
            backend.close()
        }
    }
}
