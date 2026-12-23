package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cancellation by the user id.
 *
 * The SPI cancels by id (`PlatformBackend.cancel(id)`), which carries no trigger. The adapter
 * therefore looks the id up in the table and cancels only the registrations that belong to it,
 * that is the rows under `DurableSpikeBackend.WORK_TASK`. A registration under a task name the
 * adapter does not own is a foreign registration: it is never cancelled, and its presence makes
 * the operation refuse with `FOREIGN_REGISTRATION` before any row of that id is removed - a
 * mixed owned and foreign registration is therefore not partially cancelled either.
 *
 * A cancel is only reported as successful when the engine really removed a registration during
 * this call; a registration that had already gone is reported as `NOT_FOUND`.
 */
class CancellationTest {

    private fun oneTime(id: String, delayMs: Long = 600_000) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.OneTime(initialDelayMs = delayMs),
        workerKey = "worker",
        policy = ExistingPolicy.REPLACE,
    )

    private fun periodic(id: String, delayMs: Long = 600_000) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L, initialDelayMs = delayMs),
        workerKey = "worker",
        policy = ExistingPolicy.REPLACE,
    )

    private fun backendFor(name: String, worker: RecordingWorker = RecordingWorker()): DurableSpikeBackend {
        val dir = SpikeSupport.freshDir(name)
        return DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
    }

    @Test
    fun `cancelling a scheduled one time task removes it`() {
        val backend = backendFor("cancel-one-time")
        try {
            backend.enqueue(oneTime("cancel-1"))
            assertEquals(1, backend.rawRows().size)

            val outcome = backend.cancel("cancel-1")

            assertTrue(outcome.cancelled, "rejection: ${outcome.rejection}")
            assertNull(outcome.rejection)
            assertFalse(outcome.multipleRegistrations)
            assertTrue(
                backend.rawRows().none { it.taskInstance == "cancel-1" },
                "no registration may be left behind after a successful cancel",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `cancelling a scheduled periodic task removes it`() {
        val backend = backendFor("cancel-periodic")
        try {
            backend.enqueue(periodic("cancel-2"))
            assertEquals(DurableSpikeBackend.WORK_TASK, backend.rawRows().single().taskName)

            val outcome = backend.cancel("cancel-2")

            assertTrue(outcome.cancelled, "rejection: ${outcome.rejection}")
            assertNull(outcome.rejection)
            assertTrue(
                backend.rawRows().none { it.taskInstance == "cancel-2" },
                "no registration may be left behind after a successful cancel",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `cancelling an id that was never scheduled reports NOT_FOUND`() {
        val backend = backendFor("cancel-missing")
        try {
            val outcome = backend.cancel("never-scheduled")

            assertFalse(outcome.cancelled)
            assertEquals(DurableSpikeBackend.REJECTION_NOT_FOUND, outcome.rejection)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `cancelling a running task reports that it is currently executing`() {
        val worker = RecordingWorker(blockMillis = 60_000)
        val backend = backendFor("cancel-running", worker)
        try {
            backend.enqueue(oneTime("cancel-running", delayMs = 0))
            backend.start()
            assertTrue(
                worker.started.await(20, TimeUnit.SECONDS),
                "the worker must start before the cancel is attempted",
            )

            val outcome = backend.cancel("cancel-running")

            assertFalse(outcome.cancelled, "a running execution cannot be cancelled")
            assertEquals(DurableSpikeBackend.REJECTION_CURRENTLY_EXECUTING, outcome.rejection)
            assertTrue(
                backend.rawRows().any { it.taskInstance == "cancel-running" },
                "the running registration must stay visible",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `cancelling twice reports NOT_FOUND the second time`() {
        val backend = backendFor("cancel-twice")
        try {
            backend.enqueue(oneTime("cancel-twice"))

            val first = backend.cancel("cancel-twice")
            val second = backend.cancel("cancel-twice")

            assertTrue(first.cancelled, "the first cancel must succeed")
            assertFalse(second.cancelled, "the second cancel has nothing left to cancel")
            assertEquals(DurableSpikeBackend.REJECTION_NOT_FOUND, second.rejection)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `cancelling an id registered under two task names reports the identity conflict`() {
        // The adapter registers every id under one task name, so it cannot produce this state.
        // Another writer (or an older revision of the spike) can - and then the cancel must not
        // touch any of the rows: the adapter does not own the foreign ones.
        val dir = SpikeSupport.freshDir("cancel-ambiguous")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-a", taskInstance = "ambiguous-1")
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-b", taskInstance = "ambiguous-1")
            assertEquals(2, backend.rawRows().count { it.taskInstance == "ambiguous-1" })

            val outcome = backend.cancel("ambiguous-1")

            assertTrue(outcome.multipleRegistrations, "the identity conflict must be reported")
            assertFalse(outcome.cancelled, "rejection: ${outcome.rejection}")
            assertEquals(DurableSpikeBackend.REJECTION_FOREIGN_REGISTRATION, outcome.rejection)
            assertEquals(
                2,
                backend.rawRows().count { it.taskInstance == "ambiguous-1" },
                "a refused cancel must not remove any registration of the id",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `cancelling refuses to touch an id that is registered under a task name the adapter does not own`() {
        val dir = SpikeSupport.freshDir("cancel-foreign")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-a", taskInstance = "foreign-1")
            val before = backend.rawRows().single()

            val outcome = backend.cancel("foreign-1")

            assertFalse(outcome.cancelled, "rejection: ${outcome.rejection}")
            assertEquals(DurableSpikeBackend.REJECTION_FOREIGN_REGISTRATION, outcome.rejection)
            assertFalse(outcome.multipleRegistrations)
            val after = backend.rawRows().single()
            assertEquals("foreign-a", after.taskName)
            assertEquals(before.version, after.version, "the foreign registration must not be touched")
        } finally {
            backend.close()
        }
    }

    @Test
    fun `cancelling refuses an id that is registered under the adapter's task name and a foreign one`() {
        // The ownership check happens before anything is changed: a foreign registration must not
        // lead to a partial operation that removes the adapter's own row and leaves the id in an
        // ambiguous state.
        val dir = SpikeSupport.freshDir("cancel-mixed-ownership")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            backend.enqueue(oneTime("mixed-1"))
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-a", taskInstance = "mixed-1")
            assertEquals(2, backend.rawRows().count { it.taskInstance == "mixed-1" })

            val outcome = backend.cancel("mixed-1")

            assertFalse(outcome.cancelled, "rejection: ${outcome.rejection}")
            assertEquals(DurableSpikeBackend.REJECTION_FOREIGN_REGISTRATION, outcome.rejection)
            assertTrue(outcome.multipleRegistrations, "the conflict must be reported")
            assertEquals(
                2,
                backend.rawRows().count { it.taskInstance == "mixed-1" },
                "no registration of the id may be removed",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `a repeated cancel does not remove a foreign registration`() {
        val dir = SpikeSupport.freshDir("cancel-foreign-repeated")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            SpikeSupport.insertRawRow(dataSource, taskName = "foreign-a", taskInstance = "foreign-2")

            val first = backend.cancel("foreign-2")
            val second = backend.cancel("foreign-2")

            assertFalse(first.cancelled)
            assertFalse(second.cancelled)
            assertEquals(DurableSpikeBackend.REJECTION_FOREIGN_REGISTRATION, first.rejection)
            assertEquals(DurableSpikeBackend.REJECTION_FOREIGN_REGISTRATION, second.rejection)
            assertEquals(
                1,
                backend.rawRows().count { it.taskInstance == "foreign-2" },
                "the foreign registration must survive every attempt",
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `a cancel that hits a running execution is not a success even when the execution ends`() {
        // The scheduler refuses to cancel a picked row. If the running execution finishes before
        // the adapter verifies the registration, the row is gone - but because the work item ran,
        // not because it was cancelled. Reporting a successful cancel here would hide the fact
        // that the scheduler refused the request.
        val dir = SpikeSupport.freshDir("cancel-running-finishes")
        val gate = CountDownLatch(1)
        val worker = RecordingWorker(gate = gate)
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        try {
            backend.enqueue(oneTime("cancel-running-finishes", delayMs = 0))
            backend.start()
            assertTrue(
                worker.started.await(30, TimeUnit.SECONDS),
                "the worker must be running before the cancel is attempted",
            )

            backend.faultInjector = { label ->
                if (label == DurableSpikeBackend.FAULT_BEFORE_VERIFY) {
                    // Let the execution finish: the scheduler then removes the one-time row.
                    gate.countDown()
                    assertTrue(
                        SpikeSupport.awaitUntil(30_000) {
                            backend.rawRows().none { it.taskInstance == "cancel-running-finishes" }
                        },
                        "the completed one-time item must be removed by the scheduler",
                    )
                }
            }

            val outcome = backend.cancel("cancel-running-finishes")

            assertFalse(
                outcome.cancelled,
                "the scheduler refused to cancel the running item: the work item was not cancelled",
            )
            assertEquals(DurableSpikeBackend.REJECTION_CURRENTLY_EXECUTING, outcome.rejection)
        } finally {
            gate.countDown()
            backend.close()
        }
    }

    @Test
    fun `a cancel does not report success when the one-time execution finishes before the scheduler cancel call`() {
        // The worker can finish before the engine even processes the cancel request: db-scheduler
        // removes a completed one-time item, so `scheduler.cancel` then finds nothing and reports
        // `TaskInstanceNotFoundException`. The work item was executed, not cancelled - the cancel
        // must not claim success just because no registration is left.
        val dir = SpikeSupport.freshDir("cancel-execution-finished-first")
        val gate = CountDownLatch(1)
        val worker = RecordingWorker(gate = gate)
        val backend = DurableSpikeBackend(SqliteDataSource(SpikeSupport.dbFile(dir)), worker)
        try {
            backend.enqueue(oneTime("cancel-finished-first", delayMs = 0))
            backend.start()
            assertTrue(
                worker.started.await(30, TimeUnit.SECONDS),
                "the worker must be running before the cancel is attempted",
            )

            backend.faultInjector = { label ->
                if (label == DurableSpikeBackend.FAULT_BEFORE_CANCEL) {
                    // Let the execution finish: the engine then removes the one-time row, so the
                    // cancel request arrives after the work item is gone.
                    gate.countDown()
                    assertTrue(
                        SpikeSupport.awaitUntil(30_000) {
                            backend.rawRows().none { it.taskInstance == "cancel-finished-first" }
                        },
                        "the completed one-time item must be removed by the scheduler",
                    )
                }
            }

            val outcome = backend.cancel("cancel-finished-first")

            assertFalse(
                outcome.cancelled,
                "the work item was executed, not cancelled: the cancel must not report success",
            )
            assertEquals(DurableSpikeBackend.REJECTION_NOT_FOUND, outcome.rejection)
            assertTrue(
                backend.rawRows().none { it.taskInstance == "cancel-finished-first" },
                "the registration is gone because the work item ran",
            )
            assertEquals(1, worker.invocations.get(), "the work item must have been executed")
        } finally {
            gate.countDown()
            backend.close()
        }
    }
}
