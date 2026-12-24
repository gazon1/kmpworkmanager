
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import java.io.File
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The storage failure conformance layer of issue #45.
 *
 * The failures are injected **at the transaction boundary**: before the statement, at the commit
 * and at the close. The invariant under test is the same in every case:
 *
 * - an operation that did not commit is never reported as a success;
 * - an operation that did not commit never appears as accepted work;
 * - a failure never destroys the registration that was committed before it.
 */
class DurableStorageFailureTest {

    private val file = newDatabaseFile("storage-failure")
    private val dataSource = TestSqliteDataSource(file)
    private val failing = FailingDataSource(dataSource)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        failing.enabled = false
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(): DurableJvmBackend =
        DurableJvmBackend(failing, testConfig()).also { backends += it }

    @Test
    fun `a storage failure during the enqueue is not reported as a success`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        failing.enabled = true

        val result = backend.enqueue(oneTime("work-1", delayMillis = 60_000))

        assertIs<BackendResult.Failure>(result, "the failure was reported as a success: ${result}")
        // The enqueue did not commit, so the work item does not exist.
        assertEquals(0, store.schedulerRows().count { it.taskInstance == "work-1" })
        assertEquals(null, store.metaOf("work-1"))
    }

    @Test
    fun `a failure at the commit boundary leaves no accepted work behind`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        // The commit of the metadata write fails: the registration was already written, so this
        // is the interesting boundary.
        failing.enabled = true
        failing.failOn = "commit"

        val result = backend.enqueue(oneTime("work-1", delayMillis = 60_000))

        assertIs<BackendResult.Failure>(result, "the failure was reported as a success: ${result}")
        assertEquals(
            0,
            store.schedulerRows().count { it.taskInstance == "work-1" },
            "the failed enqueue left an accepted registration behind"
        )
    }

    @Test
    fun `a failed replacement keeps the previous registration`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}")).value()
        val before = store.schedulerRows().single { it.taskInstance == "work-1" }

        failing.enabled = true
        val result = backend.enqueue(
            oneTime(
                "work-1",
                delayMillis = 60_000,
                inputJson = "{\"v\":2}",
                policy = ExistingPolicy.REPLACE
            )
        )

        assertIs<BackendResult.Failure>(result)
        val after = store.schedulerRows().singleOrNull { it.taskInstance == "work-1" }
        assertTrue(after != null, "the failed replacement lost the previous registration")
        assertEquals(
            String(before.taskData, Charsets.UTF_8),
            String(after!!.taskData, Charsets.UTF_8),
            "the failed replacement overwrote the previous registration"
        )
    }

    @Test
    fun `a data source with autocommit disabled is refused before any work is accepted`() {
        val noAutoCommit = TestSqliteDataSource(file, autoCommit = false)
        val backend = DurableJvmBackend(noAutoCommit, testConfig()).also { backends += it }

        val failure = assertFailsWith<IllegalArgumentException> {
            backend.start(RecordingHost())
        }
        assertTrue(
            failure.message?.contains("autoCommit") == true,
            "the configuration error does not mention the requirement: ${failure.message}"
        )
    }

    @Test
    fun `the backend does not close the data source of the caller`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        backend.close()

        assertFalse(dataSource.closeRequested, "the backend closed the data source of the caller")
        // The data source is still usable: it belongs to the application.
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("select 1")
            }
        }
        Unit
    }

    @Test
    fun `an unavailable database path fails the startup loudly`() {
        val missing = File(workDirectory(), "does-not-exist-${System.nanoTime()}/work.db")
        val broken = object : javax.sql.DataSource {
            override fun getConnection(): java.sql.Connection = throw SQLException("no such database")
            override fun getConnection(username: String?, password: String?): java.sql.Connection =
                getConnection()
            override fun getLogWriter(): java.io.PrintWriter? = null
            override fun setLogWriter(out: java.io.PrintWriter?) = Unit
            override fun setLoginTimeout(seconds: Int) = Unit
            override fun getLoginTimeout(): Int = 0
            override fun getParentLogger(): java.util.logging.Logger =
                java.util.logging.Logger.getLogger("broken")
            override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")
            override fun isWrapperFor(iface: Class<*>?): Boolean = false
        }
        val backend = DurableJvmBackend(broken, testConfig()).also { backends += it }

        assertFailsWith<SQLException> { backend.start(RecordingHost()) }
        assertFalse(missing.exists())
    }

    // ── The registration and the execution of the same work item ───────────────────

    /**
     * A registration is two writes: the row of the scheduler first, the metadata in its own
     * transaction. The scheduler polls in between, so it may claim the row and call the
     * execution handler before the metadata is committed. The execution waits for the
     * registration: a worker that runs in that window has its side effect without the
     * bookkeeping that describes it.
     */
    @Test
    fun `a worker does not run before the metadata of its registration is committed`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val metadataAtEntry = AtomicReference<DurableMetaRow?>(null)
        val host = RecordingHost(onExecute = { request ->
            metadataAtEntry.set(store.metaOf(request.taskId))
            dev.brewkits.kmpworkmanager.background.domain.WorkerResult.Success("done")
        })
        backend.start(host)
        gate.enabled = true

        val enqueue = async(Dispatchers.IO) { backend.enqueue(oneTime("work-1")) }
        try {
            assertTrue(gate.awaitReached(), "the metadata write did not reach the gate")

            // The scheduler claimed the registration while its metadata is not written yet.
            awaitCondition(description = "the scheduler to claim the registration") {
                store.schedulerRows().any { it.taskInstance == "work-1" && it.picked } ||
                    host.countOf("work-1") > 0
            }
            // The execution reached the boundary of the registration - or it ran the worker
            // already, which is the defect this test is about.
            awaitCondition(description = "the execution to reach the registration boundary") {
                backend.waitingExecutions() > 0 || host.countOf("work-1") > 0
            }
            assertEquals(
                0,
                host.countOf("work-1"),
                "the worker ran before the metadata of its registration was committed"
            )
        } finally {
            // The write continues in any case: a failed assertion must not leave the
            // registration of the test behind.
            gate.release()
        }
        val result = enqueue.await()
        assertIs<BackendResult.Success<ScheduleReceipt>>(result, "the registration was not a success: $result")
        awaitCondition(description = "the worker to run") { host.countOf("work-1") == 1 }
        assertNotNull(
            metadataAtEntry.get(),
            "the worker ran without the metadata of its registration"
        )
        awaitCondition(description = "the work item to succeed") {
            store.metaOf("work-1")?.state == DurableWorkState.SUCCEEDED
        }
    }

    /**
     * The registration failed: its metadata was not committed. The execution the scheduler
     * started in the meantime must not run a worker - the work item has no bookkeeping, and
     * the registration that was compensated away must not run either.
     */
    @Test
    fun `a registration whose metadata commit fails does not run its worker`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.enabled = true
        gate.failTheWrite = true

        val enqueue = async(Dispatchers.IO) { backend.enqueue(oneTime("work-1")) }
        try {
            assertTrue(gate.awaitReached(), "the metadata write did not reach the gate")
            awaitCondition(description = "the scheduler to claim the registration") {
                store.schedulerRows().any { it.taskInstance == "work-1" && it.picked } ||
                    host.countOf("work-1") > 0
            }
            // The execution reached the boundary of the registration - or it ran the worker
            // already, which is the defect this test is about.
            awaitCondition(description = "the execution to reach the registration boundary") {
                backend.waitingExecutions() > 0 || host.countOf("work-1") > 0
            }
        } finally {
            gate.release()
        }
        val result = enqueue.await()
        assertIs<BackendResult.Failure>(result, "the failed registration was a success: $result")
        awaitCondition(description = "the execution to leave the registration boundary") {
            backend.waitingExecutions() == 0
        }
        assertEquals(
            0,
            host.countOf("work-1"),
            "the worker ran although the registration of its work item did not commit"
        )
        awaitCondition(description = "the registration to be removed") {
            store.schedulerRows().none { it.taskInstance == "work-1" }
        }
        assertEquals(
            DurableWorkState.UNRESOLVED,
            store.metaOf("work-1")?.state,
            "the failed registration did not leave a diagnostic"
        )

        // The coordination is released: the next registration of the same work id runs.
        gate.enabled = false
        gate.failTheWrite = false
        val next = backend.enqueue(oneTime("work-1"))
        assertIs<BackendResult.Success<ScheduleReceipt>>(next, "the registration after the failed one failed: $next")
        awaitCondition(description = "the worker to run") { host.countOf("work-1") == 1 }
    }

    /**
     * The coordination is per work id: the registration of one work item does not hold the
     * registration of another one.
     */
    @Test
    fun `a pending registration does not hold the registration of another work id`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.enabled = true

        val enqueue = async(Dispatchers.IO) { backend.enqueue(oneTime("work-1")) }
        try {
            assertTrue(gate.awaitReached(), "the metadata write did not reach the gate")
            // The execution reached the boundary of the registration - or it ran the worker
            // already, which is the defect this test is about.
            awaitCondition(description = "the execution to reach the registration boundary") {
                backend.waitingExecutions() > 0 || host.countOf("work-1") > 0
            }
            assertEquals(0, host.countOf("work-1"), "the worker of the pending work id ran")

            // Another work id registers and runs while the first registration is pending.
            val other = backend.enqueue(oneTime("work-2"))
            assertIs<BackendResult.Success<ScheduleReceipt>>(other, "the other registration was blocked: $other")
            awaitCondition(description = "the worker of the other work id to run") {
                host.countOf("work-2") == 1
            }
        } finally {
            gate.release()
        }
        val result = enqueue.await()
        assertIs<BackendResult.Success<ScheduleReceipt>>(result)
        awaitCondition(description = "the worker to run") { host.countOf("work-1") == 1 }
    }

    /**
     * Two registrations of one work id race each other: the metadata has to describe the
     * registration that is really in the database, and not one of the two intentions.
     */
    @Test
    fun `two concurrent registrations of one work id leave one consistent registration`() = runBlocking {
        val backend = DurableJvmBackend(dataSource, testConfig()).also { backends += it }
        backend.start(RecordingHost())

        val first = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000))
        }
        val second = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", workerKey = "worker-b", delayMillis = 60_000))
        }
        val results = listOf(first.await(), second.await())
        assertTrue(
            results.any { it is BackendResult.Success },
            "neither registration of the work id succeeded: $results"
        )

        val row = store.schedulerRows().single { it.taskInstance == "work-1" }
        val registered = DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8))
        assertEquals(
            registered.workerKey,
            store.metaOf("work-1")?.workerKey,
            "the metadata describes another registration than the one in the database"
        )
    }

    /**
     * A registration that was cancelled closes the coordination as well: no execution waits
     * for it forever, and the next registration of the same work id is not blocked.
     */
    @Test
    fun `a cancelled registration does not leave the coordination closed`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.enabled = true

        val enqueue = async(Dispatchers.IO) { backend.enqueue(oneTime("work-1")) }
        assertTrue(gate.awaitReached(), "the metadata write did not reach the gate")
        // The caller gives up on the registration while its metadata is written.
        enqueue.cancel()
        try {
            // The execution of the work item waits at the boundary of the registration.
            awaitCondition(description = "the execution to reach the registration boundary") {
                backend.waitingExecutions() > 0
            }
        } finally {
            gate.release()
        }
        // The cancelled registration closes the coordination as well: the execution does not
        // wait for it forever.
        awaitCondition(description = "the coordination to be released") {
            backend.waitingExecutions() == 0
        }
        // The next registration is not blocked by the cancelled one.
        gate.enabled = false
        val next = backend.enqueue(oneTime("work-2"))
        assertIs<BackendResult.Success<ScheduleReceipt>>(next, "the registration after the cancelled one failed: $next")
        awaitCondition(description = "the worker to run") { host.countOf("work-2") == 1 }
    }

    // ── The compensation of a failed replacement ──────────────────────────────────

    /** The scheduler row of a work item, or null when there is none. */
    private fun rowOf(workId: String): DurableSchedulerRow? =
        store.schedulerRows().firstOrNull {
            it.taskName == DurableSchedulerAdapter.WORK_TASK && it.taskInstance == workId
        }

    /** The registration a scheduler row holds. */
    private fun payloadOf(row: DurableSchedulerRow): DurableWorkPayload =
        DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8))

    /**
     * A failed replacement keeps the previous registration - its payload **and** its next run.
     *
     * The failure has to happen **after** the scheduler row was replaced: the row of the new
     * registration is written first, the metadata follows in its own transaction. A failure at
     * the first statement would leave the old row untouched and would prove nothing.
     */
    @Test
    fun `a failed replacement gives the previous registration back`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)

        backend.enqueue(
            oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000, inputJson = "{\"v\":1}")
        ).value()
        val before = rowOf("work-1")!!

        gate.enabled = true
        gate.failTheWrite = true
        val replacement = async(Dispatchers.IO) {
            backend.enqueue(
                oneTime(
                    "work-1",
                    workerKey = "worker-b",
                    delayMillis = 60_000,
                    inputJson = "{\"v\":2}",
                    policy = ExistingPolicy.REPLACE
                )
            )
        }
        try {
            assertTrue(
                gate.awaitReached(),
                "the metadata write of the replacement did not reach the gate"
            )
        } finally {
            gate.release()
        }
        val result = replacement.await()
        assertIs<BackendResult.Failure>(result, "the failed replacement was a success: $result")

        val after = rowOf("work-1")
        assertNotNull(after, "the failed replacement lost the previous registration")
        assertEquals(
            payloadOf(before),
            payloadOf(after!!),
            "the failed replacement left the payload of the new registration in the row"
        )
        assertEquals(
            before.executionTimeMillis,
            after.executionTimeMillis,
            "the failed replacement did not give the previous next run back"
        )
        assertEquals(
            "worker-a",
            store.metaOf("work-1")?.workerKey,
            "the metadata describes another registration than the one in the database"
        )
        assertEquals(0, host.countOf("work-1"), "a worker ran although the replacement did not commit")
    }

    /**
     * The scheduler claimed the replaced row before the metadata of the replacement was
     * committed. The worker of the new registration may not run - and the previous
     * registration has to survive the claim.
     */
    @Test
    fun `a failed replacement after the claim does not run the worker of the new registration`() =
        runBlocking {
            val gate = MetadataWriteGate(dataSource)
            val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
            val host = RecordingHost()
            backend.start(host)

            backend.enqueue(
                oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000, inputJson = "{\"v\":1}")
            ).value()
            val before = rowOf("work-1")!!

            gate.enabled = true
            gate.failTheWrite = true
            // The replacement is due at once: the scheduler claims it while its metadata is
            // still being written.
            val replacement = async(Dispatchers.IO) {
                backend.enqueue(
                    oneTime(
                        "work-1",
                        workerKey = "worker-b",
                        delayMillis = 0,
                        inputJson = "{\"v\":2}",
                        policy = ExistingPolicy.REPLACE
                    )
                )
            }
            try {
                assertTrue(
                    gate.awaitReached(),
                    "the metadata write of the replacement did not reach the gate"
                )
                awaitCondition(description = "the scheduler to claim the replaced registration") {
                    rowOf("work-1")?.picked == true
                }
            } finally {
                gate.release()
            }
            val result = replacement.await()
            assertIs<BackendResult.Failure>(result, "the failed replacement was a success: $result")

            // The previous registration is given back - the row keeps the work id and holds
            // the payload and the next run of the registration that was there before.
            awaitCondition(description = "the previous registration to be given back") {
                val row = rowOf("work-1")
                row != null &&
                    payloadOf(row).workerKey == "worker-a" &&
                    row.executionTimeMillis == before.executionTimeMillis
            }
            assertEquals(
                0,
                host.countOf("work-1"),
                "the worker of the failed replacement ran"
            )
            assertEquals(
                "worker-a",
                store.metaOf("work-1")?.workerKey,
                "the metadata describes another registration than the one in the database"
            )
        }

    /**
     * A registration that failed may not destroy the registration that came after it.
     *
     * The first registration of the work id is held at the boundary of its metadata write, the
     * second one starts while it is pending. One work id has one registration at a time, and the
     * failure of the first one may not take the second one with it.
     */
    @Test
    fun `a failed registration does not destroy the registration that came after it`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.enabled = true
        gate.failTheWrite = true

        val first = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000))
        }
        assertTrue(gate.awaitReached(), "the metadata write of the first registration did not reach the gate")

        val second = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", workerKey = "worker-b", delayMillis = 60_000))
        }

        // One work id has one registration at a time: the second registration may not write
        // the row while the first one is in flight. The wait is bounded - it gives the second
        // registration its chance and reports what it did.
        val concurrent = try {
            awaitConditionOrFalse(
                timeoutMillis = 3_000,
                description = "the second registration to write the row"
            ) {
                rowOf("work-1")?.let { payloadOf(it).workerKey } == "worker-b"
            }
        } finally {
            // The write continues in any case: a failed assertion must not leave the
            // registration of the test behind.
            gate.release()
        }
        assertFalse(
            concurrent,
            "the second registration wrote the row while the first one was in flight"
        )

        val firstResult = first.await()
        assertIs<BackendResult.Failure>(firstResult, "the failed registration was a success: $firstResult")
        val secondResult = second.await()
        assertIs<BackendResult.Success<ScheduleReceipt>>(
            secondResult,
            "the registration that came after the failed one failed: $secondResult"
        )

        val row = rowOf("work-1")
        assertNotNull(row, "the failed registration destroyed the registration that came after it")
        assertEquals(
            "worker-b",
            payloadOf(row!!).workerKey,
            "the row does not hold the registration that came after the failed one"
        )
        assertEquals(
            "worker-b",
            store.metaOf("work-1")?.workerKey,
            "the metadata describes another registration than the one in the database"
        )
        assertEquals(0, host.countOf("work-1"), "a worker ran although the registration did not commit")
    }

    /**
     * A worker may not run when the scheduler claims the row **after** the registration that
     * wrote it settled.
     *
     * The execution of a registration that did not commit has to fail closed, even when it
     * finds no registration in flight: the outcome of the registration belongs to the
     * registration, not to the moment the execution looks for it. The replacement is due in a
     * moment, so the scheduler claims its row long after the registration settled.
     */
    @Test
    fun `a worker does not run when the scheduler claims the row after the registration settled`() =
        runBlocking {
            val gate = MetadataWriteGate(dataSource)
            val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
            val host = RecordingHost()
            backend.start(host)

            backend.enqueue(
                oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000)
            ).value()

            // The replacement is due shortly: the scheduler claims its row after the
            // registration settled, so the execution finds no registration in flight.
            val dueInMillis = 500L
            val dueAt = System.currentTimeMillis() + dueInMillis
            gate.enabled = true
            gate.failTheWrite = true
            val replacement = async(Dispatchers.IO) {
                backend.enqueue(
                    oneTime(
                        "work-1",
                        workerKey = "worker-b",
                        delayMillis = dueInMillis,
                        policy = ExistingPolicy.REPLACE
                    )
                )
            }
            assertTrue(
                gate.awaitReached(),
                "the metadata write of the replacement did not reach the gate"
            )
            gate.release()
            val result = replacement.await()
            assertIs<BackendResult.Failure>(result, "the failed replacement was a success: $result")

            // The scheduler polls every few dozen milliseconds: the row of the failed
            // registration was due at `dueAt`, so the scheduler had its chance to claim it.
            val window = (dueAt + 2_000) - System.currentTimeMillis()
            val ran = awaitConditionOrFalse(
                timeoutMillis = window,
                description = "the worker of the failed replacement to run"
            ) {
                host.countOf("work-1") > 0
            }
            assertFalse(
                ran,
                "the worker of the failed replacement ran although its registration did not commit"
            )
            assertEquals(
                "worker-a",
                store.metaOf("work-1")?.workerKey,
                "the metadata describes another registration than the one in the database"
            )
        }
}
