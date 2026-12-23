package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The identity of a work item.
 *
 * The SPI addresses a work item by `BackendTaskRequest.id` and cancels it by id, without a trigger.
 * The engine keys a row by `(task_name, task_instance)`. These tests prove that the adapter maps
 * the id onto **one** scheduler task name, so that the engine's primary key enforces the SPI
 * contract, and that a trigger change never removes the registration.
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
    fun `one task descriptor serves both trigger kinds`() {
        val backend = backendFor("identity-single-descriptor")
        try {
            backend.enqueue(oneTime("one-1", ExistingPolicy.REPLACE))
            backend.enqueue(periodic("per-1", ExistingPolicy.REPLACE))

            val rows = backend.rawRows()
            assertEquals(2, rows.size)
            assertEquals(
                1,
                rows.map { it.taskName }.distinct().size,
                "one task name must serve both trigger kinds: ${rows.map { it.taskName }}",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `the engine keys a row by task name and instance id`() {
        // Characterization of the engine, not of the adapter: the same instance id under two task
        // names is two independent rows. This is why the adapter must use a single task name -
        // the primary key then turns the SPI's global id into a database invariant.
        val dir = SpikeSupport.freshDir("identity-engine-key")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-a", taskInstance = "same-id")
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-b", taskInstance = "same-id")

            val rows = backend.rawRows()
            assertEquals(2, rows.size, "the engine keys on (task_name, task_instance)")
            assertTrue(rows.all { it.taskInstance == "same-id" })
            assertEquals(
                setOf("foreign-a", "foreign-b"),
                rows.map { it.taskName }.toSet(),
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `one user id is never represented by two registrations`() {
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

    @Test
    fun `changing the trigger kind updates the row in place`() {
        val backend = backendFor("identity-update-in-place")
        try {
            backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(periodic("id-1", ExistingPolicy.REPLACE))

            assertTrue(outcome.scheduled)
            assertTrue(outcome.replaced, "the previous registration was replaced")
            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size)
            assertTrue(
                after.version > before.version,
                "the row must have been updated in place: ${before.version} -> ${after.version}",
            )
            assertEquals(WorkEnvelope.TRIGGER_PERIODIC, backend.payloadOf("id-1")?.triggerKind)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `the registration is never removed while the trigger kind changes`() {
        // The failure mode this replaces: cancel the old registration, then create the new one.
        // A crash between the two statements loses the work item. With one task name the change
        // is a single UPDATE, so the row - and with it the work item - stays registered.
        val backend = backendFor("identity-no-loss-window")
        try {
            backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE, delayMs = 60_000))
            val before = backend.rawRows().single()

            backend.enqueue(periodic("id-1", ExistingPolicy.REPLACE, delayMs = 60_000))

            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size, "the id must stay registered")
            // An in-place update bumps the version; a delete followed by an insert resets it.
            assertTrue(
                after.version > before.version,
                "the row must never be deleted and re-created: " +
                    "${before.version} -> ${after.version}",
            )
            assertNotNull(backend.payloadOf("id-1"), "the work item must still be registered")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `KEEP across trigger kinds keeps the existing registration`() {
        val backend = backendFor("identity-keep")
        try {
            backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(periodic("id-1", ExistingPolicy.KEEP))

            assertFalse(outcome.scheduled)
            assertTrue(outcome.keptExisting, "KEEP means: there is already one of these, do nothing")
            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size)
            assertEquals(before.version, after.version, "KEEP must not touch the existing row")
            assertEquals(before.executionTimeMillis, after.executionTimeMillis)
            assertEquals(WorkEnvelope.TRIGGER_ONE_TIME, backend.payloadOf("id-1")?.triggerKind)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `UPDATE across trigger kinds preserves the schedule`() {
        val backend = backendFor("identity-update")
        try {
            backend.enqueue(periodic("id-1", ExistingPolicy.REPLACE))
            val before = backend.rawRows().single()

            val outcome = backend.enqueue(oneTime("id-1", ExistingPolicy.UPDATE))

            assertTrue(outcome.scheduled)
            assertTrue(outcome.updated)
            val after = backend.rawRows().single()
            assertEquals(1, backend.rawRows().size)
            assertEquals(
                before.executionTimeMillis,
                after.executionTimeMillis,
                "UPDATE must preserve the next execution time",
            )
            assertEquals(
                WorkEnvelope.TRIGGER_PERIODIC,
                backend.payloadOf("id-1")?.triggerKind,
                "UPDATE replaces the payload, not the schedule",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `parallel enqueues of one id with different triggers leave one registration`() {
        val backend = backendFor("identity-concurrent")
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        try {
            val threads = 4
            val perThread = 3
            val pool = Executors.newFixedThreadPool(threads)
            val start = CountDownLatch(1)
            try {
                repeat(threads) { index ->
                    pool.submit {
                        start.await()
                        repeat(perThread) { round ->
                            try {
                                // Half the requests are periodic, half one-time, and the
                                // policies differ as well: the id must stay a single row.
                                if ((index + round) % 2 == 0) {
                                    backend.enqueue(oneTime("id-1", ExistingPolicy.REPLACE))
                                } else {
                                    backend.enqueue(periodic("id-1", ExistingPolicy.REPLACE))
                                }
                            } catch (error: Throwable) {
                                failures += error
                            }
                        }
                    }
                }
                start.countDown()
                pool.shutdown()
                assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "the enqueues must finish")
            } finally {
                pool.shutdownNow()
            }

            assertTrue(failures.isEmpty(), "no enqueue may fail: ${failures.toList()}")
            val rows = backend.rawRows().filter { it.taskInstance == "id-1" }
            assertEquals(1, rows.size, "concurrent enqueues must not create two registrations")
            assertEquals(
                DurableSpikeBackend.WORK_TASK,
                rows.single().taskName,
                "every registration of an id must live under the same task name",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `KEEP refuses an id that is registered under two task names`() {
        // The adapter cannot produce this state any more - it registers every id under one task
        // name. It can still *find* it (another writer, an older revision of the spike), and then
        // it must not silently pick one of the two rows.
        val dir = SpikeSupport.freshDir("identity-ambiguous-keep")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-a", taskInstance = "id-1")
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-b", taskInstance = "id-1")
            val before = backend.rawRows()
            assertEquals(2, before.size)

            val outcome = backend.enqueue(oneTime("id-1", ExistingPolicy.KEEP))

            assertFalse(outcome.scheduled)
            assertEquals(DurableSpikeBackend.REJECTION_AMBIGUOUS_IDENTITY, outcome.rejection)
            assertFalse(outcome.keptExisting, "an ambiguous id is not a successful KEEP")
            assertEquals(
                before.map { it.version }.sorted(),
                backend.rawRows().map { it.version }.sorted(),
                "the adapter must not touch the conflicting registrations",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `payloadOf refuses an id that is registered under two task names`() {
        val dir = SpikeSupport.freshDir("identity-ambiguous-payload")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-a", taskInstance = "id-1")
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-b", taskInstance = "id-1")

            assertFailsWith<AmbiguousRegistrationException> {
                backend.payloadOf("id-1")
            }
        } finally {
            backend.close()
        }
    }
}
