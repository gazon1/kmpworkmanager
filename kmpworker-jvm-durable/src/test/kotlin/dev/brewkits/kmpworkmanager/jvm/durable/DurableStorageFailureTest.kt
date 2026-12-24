
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.io.File
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    // The gate of the write of the **state** of a work item: the second write of a
    // cancellation, and the place where the failures of the cancellation are injected.
    private val stateGate = MetadataStateGate(dataSource)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        failing.enabled = false
        stateGate.enabled = false
        stateGate.blocking = false
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(): DurableJvmBackend =
        DurableJvmBackend(failing, testConfig()).also { backends += it }

    /** A backend whose storage can fail on the write of the state of a work item. */
    private fun backendWithStateGate(config: DurableBackendConfig = testConfig()): DurableJvmBackend =
        DurableJvmBackend(stateGate, config).also { backends += it }

    @Test
    fun `a fresh registration whose metadata commit reports an error is accepted`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig()).also { backends += it }
        backend.start(RecordingHost())
        gate.failAfterCommit = true
        gate.enabled = true
        gate.release()

        val result = backend.enqueue(oneTime("work-1", delayMillis = 60_000, tags = setOf("new")))

        assertEquals(DurableWorkState.ENQUEUED, store.metaOf("work-1")?.state)
        assertEquals(listOf("work-1"), store.workIdsByTag("new"))
        assertNotNull(rowOf("work-1"), "the committed metadata lost its scheduler row")
        assertIs<BackendResult.Success<ScheduleReceipt>>(result)
        Unit
    }

    @Test
    fun `a replacement whose metadata commit reports an error keeps the new scheduler payload`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val config = testConfig().copy(clock = Clock.fixed(Instant.now(), ZoneOffset.UTC))
        val backend = DurableJvmBackend(gate, config).also { backends += it }
        backend.start(RecordingHost())
        backend.enqueue(
            oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}", tags = setOf("old"))
        ).value()
        gate.failAfterCommit = true
        gate.enabled = true
        gate.release()

        val result = backend.enqueue(
            oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":2}", tags = setOf("new"))
        )

        assertEquals(listOf("work-1"), store.workIdsByTag("new"), "the real metadata commit did not execute")
        assertTrue(store.workIdsByTag("old").isEmpty())
        assertEquals("{\"v\":2}", payloadOf(assertNotNull(rowOf("work-1"))).inputJson)
        assertIs<BackendResult.Success<ScheduleReceipt>>(result)
        Unit
    }

    @Test
    fun `a fresh registration rolls back an upsert when the tag write fails`() = runBlocking {
        assertTagWriteRollback(replace = false)
    }

    @Test
    fun `a replacement with a rolled back upsert restores the previous schedule and payload`() = runBlocking {
        assertTagWriteRollback(replace = true)
    }

    private suspend fun assertTagWriteRollback(replace: Boolean) {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig()).also { backends += it }
        backend.start(RecordingHost())
        if (replace) {
            backend.enqueue(
                oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}", tags = setOf("old"))
            ).value()
        }
        val before = rowOf("work-1")
        val beforeMetadata = store.metaOf("work-1")
        gate.failTagWrite = true
        gate.enabled = true
        gate.release()

        val result = backend.enqueue(
            oneTime("work-1", delayMillis = 120_000, inputJson = "{\"v\":2}", tags = setOf("new"))
        )

        val failure = assertIs<BackendResult.Failure>(result)
        assertEquals("injected failure while replacing registration tags", failure.cause.message)
        assertEquals(beforeMetadata, store.metaOf("work-1"))
        assertTrue(store.workIdsByTag("new").isEmpty())
        val restored = rowOf("work-1")
        if (replace) {
            assertNotNull(before)
            assertNotNull(restored)
            assertEquals(payloadOf(before), payloadOf(restored))
            assertEquals(before.executionTimeMillis, restored.executionTimeMillis)
            assertEquals(listOf("work-1"), store.workIdsByTag("old"))
        } else {
            assertNull(restored)
        }
    }

    @Test
    fun `a claimed replacement runs after read-back confirms the ambiguous commit`() = runBlocking {
        val claim = SchedulerClaimGate(dataSource)
        val gate = MetadataWriteGate(claim)
        val backend = DurableJvmBackend(gate, testConfig(heartbeat = Duration.ofMinutes(1))).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}")).value()
        gate.holdAfterCommit = true
        gate.failAfterCommit = true
        gate.enabled = true
        val replacement = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", inputJson = "{\"v\":2}", tags = setOf("new")))
        }

        try {
            assertTrue(gate.awaitReached(), "the real metadata commit did not execute")
            assertTrue(claim.awaitClaim(), "the scheduler did not claim the replacement")
            assertEquals(listOf("work-1"), store.workIdsByTag("new"))
            claim.release()
            awaitCondition(description = "the callback to wait for the commit outcome") {
                backend.waitingExecutions() == 1
            }
            assertEquals(0, host.countOf("work-1"))
        } finally {
            claim.release()
            gate.release()
        }

        assertIs<BackendResult.Success<ScheduleReceipt>>(replacement.await())
        awaitCondition(description = "the confirmed replacement to finish") {
            store.metaOf("work-1")?.state == DurableWorkState.SUCCEEDED && rowOf("work-1") == null
        }
        assertEquals("{\"v\":2}", host.requests.single().inputJson)
    }

    @Test
    fun `a claimed replacement stays closed when the metadata read-back fails`() = runBlocking {
        assertUnconfirmedReplacement("registration-meta-read")
    }

    @Test
    fun `a claimed replacement stays closed when the scheduler read-back fails`() = runBlocking {
        assertUnconfirmedReplacement("scheduler-row-read")
    }

    @Test
    fun `a claimed replacement stays closed when both metadata snapshots are identical`() = runBlocking {
        assertUnconfirmedReplacement(null)
    }

    private suspend fun assertUnconfirmedReplacement(failOn: String?) = coroutineScope {
        val reader = FailingDataSource(dataSource).also { it.enabled = false }
        val claim = SchedulerClaimGate(reader)
        val gate = MetadataWriteGate(claim)
        val config = testConfig(heartbeat = Duration.ofMinutes(1))
            .copy(clock = Clock.fixed(Instant.now(), ZoneOffset.UTC))
        val backend = DurableJvmBackend(gate, config).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        val oldTags = setOf("old")
        val newTags = if (failOn == null) oldTags else setOf("new")
        backend.enqueue(
            oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}", tags = oldTags)
        ).value()
        gate.holdAfterCommit = true
        gate.failAfterCommit = true
        gate.enabled = true
        val replacement = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", inputJson = "{\"v\":2}", tags = newTags))
        }

        try {
            assertTrue(gate.awaitReached(), "the real metadata commit did not execute")
            assertTrue(claim.awaitClaim(), "the scheduler did not claim the replacement")
            assertEquals(listOf("work-1"), store.workIdsByTag(newTags.single()))
            if (failOn != null) {
                reader.failOn = failOn
                reader.enabled = true
            }
            gate.release()
            val failure = assertIs<BackendResult.Failure>(replacement.await())
            assertEquals("injected failure after the commit of the metadata", failure.cause.message)
            if (failOn != null) {
                assertTrue(failure.cause.suppressed.isNotEmpty(), "the read-back did not fail")
            }
            assertEquals("{\"v\":2}", payloadOf(assertNotNull(rowOf("work-1"))).inputJson)
        } finally {
            reader.enabled = false
            gate.release()
            claim.release()
        }

        awaitCondition(description = "the unconfirmed claim to be quarantined") {
            rowOf("work-1") == null && store.quarantined().any { it.workId == "work-1" }
        }
        val diagnostic = store.quarantined().single()
        assertTrue(diagnostic.reason.contains("could not be confirmed"))
        assertEquals("{\"v\":2}", DurablePayloadCodec.decode(diagnostic.payloadBytes.toString(Charsets.UTF_8)).inputJson)
        assertEquals(0, host.countOf("work-1"))
    }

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

    // ── The registration and the cancellation ──────────────────────────────────────

    @Test
    fun `caller cancellation after metadata commit leaves the claim authorized`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig()).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.holdAfterCommit = true
        gate.enabled = true

        val enqueue = async(Dispatchers.IO) { backend.enqueue(oneTime("work-1")) }
        try {
            assertTrue(gate.awaitReached(), "the metadata commit did not reach the gate")
            assertEquals(DurableWorkState.ENQUEUED, store.metaOf("work-1")?.state)
            enqueue.cancel()
        } finally {
            gate.release()
        }

        assertFailsWith<CancellationException> { enqueue.await() }
        awaitCondition(description = "the committed claim to finish") {
            store.metaOf("work-1")?.state == DurableWorkState.SUCCEEDED && rowOf("work-1") == null
        }
        assertEquals(1, host.countOf("work-1"))
    }

    /**
     * A cancellation is not a storage failure.
     *
     * The registration writes the row of the scheduler first and the metadata of the work item
     * in its own transaction afterwards. A cancellation that runs in that window does not stop
     * the write that is already running - it may not be reported as a failure of the
     * registration either: the caller is told that its call was cancelled, and the state of the
     * database is the state that was really reached.
     */
    @Test
    fun `a cancelled registration is not reported as a failure`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.enabled = true

        val observed = AtomicReference<String>()
        val enqueue = async(Dispatchers.IO) {
            try {
                val result = backend.enqueue(oneTime("work-1", delayMillis = 0))
                observed.set("returned")
                result
            } catch (cancelled: CancellationException) {
                observed.set("cancelled")
                throw cancelled
            }
        }
        assertTrue(gate.awaitReached(), "the metadata write did not reach the gate")
        // The caller gives up on the registration while its metadata is written.
        enqueue.cancel()
        // The write continues: the critical sequence is finished before the cancellation is
        // passed on to the caller.
        gate.release()

        assertFailsWith<CancellationException> { enqueue.await() }
        assertEquals(
            "cancelled",
            observed.get(),
            "the cancellation was swallowed and reported as a result: \${observed.get()}"
        )

        // The registration committed: the row and the metadata describe it, and the worker may
        // run - the gate did not mark a registration that committed as one that failed.
        awaitCondition(description = "the worker to run") { host.countOf("work-1") == 1 }
        awaitCondition(description = "the work item to succeed") {
            store.metaOf("work-1")?.state == DurableWorkState.SUCCEEDED
        }

        // The coordination is released: the next registration of another work id runs.
        val next = backend.enqueue(oneTime("work-2", delayMillis = 60_000))
        assertIs<BackendResult.Success<ScheduleReceipt>>(
            next,
            "the registration after the cancelled one failed: \$next"
        )
        Unit
    }

    /**
     * A cancellation that arrives before the first write of a registration does not start the
     * registration: nothing is written at all.
     */
    @Test
    fun `a registration that is cancelled before its first write writes nothing`() = runBlocking {
        val gate = SchedulerReadGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.enabled = true

        val observed = AtomicReference<String>()
        val enqueue = async(Dispatchers.IO) {
            try {
                val result = backend.enqueue(oneTime("work-1", delayMillis = 60_000))
                observed.set("returned")
                result
            } catch (cancelled: CancellationException) {
                observed.set("cancelled")
                throw cancelled
            }
        }
        assertTrue(
            gate.awaitReached(),
            "the registration did not reach the read that precedes its first write"
        )
        // The caller gives up on the registration before it wrote anything.
        enqueue.cancel()
        gate.release()

        assertFailsWith<CancellationException> { enqueue.await() }
        assertEquals(
            "cancelled",
            observed.get(),
            "the cancellation was swallowed and reported as a result: \${observed.get()}"
        )
        assertEquals(
            0,
            store.schedulerRows().count { it.taskInstance == "work-1" },
            "the cancelled registration wrote a row"
        )
        assertNull(store.metaOf("work-1"), "the cancelled registration wrote metadata")
        assertEquals(0, host.countOf("work-1"), "a worker ran although the registration was cancelled")
    }

    /**
     * A cancellation and a registration of the same work item write the same two things: the
     * row of the scheduler and the metadata of the work item. A cancellation between the two
     * writes of a registration leaves a registration without a row and a metadata that claims
     * the work item is queued - a phantom registration that no execution will ever run.
     */
    @Test
    fun `a cancellation during the metadata write does not leave a phantom registration`() =
        runBlocking {
            val gate = MetadataWriteGate(dataSource)
            val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
            val host = RecordingHost()
            backend.start(host)
            gate.enabled = true

            val enqueue = async(Dispatchers.IO) {
                backend.enqueue(oneTime("work-1", delayMillis = 60_000))
            }
            assertTrue(gate.awaitReached(), "the metadata write did not reach the gate")

            // The cancellation runs while the registration is in flight.
            val cancellation = async(Dispatchers.IO) { backend.cancel("work-1") }
            // The cancellation may not overtake the registration: it waits for the registration
            // that is in flight. The wait is bounded - it gives the cancellation its chance and
            // reports what it did.
            val overtook = awaitConditionOrFalse(
                timeoutMillis = 2_000,
                description = "the cancellation to overtake the registration"
            ) {
                cancellation.isCompleted
            }
            gate.release()

            val result = enqueue.await()
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                result,
                "the registration was not a success: \$result"
            )
            val cancelled = cancellation.await()
            assertIs<BackendResult.Success<Unit>>(cancelled, "the cancellation failed: \$cancelled")
            assertFalse(
                overtook,
                "the cancellation overtook the registration that was in flight"
            )

            // The state is the one of a sequential order: the registration committed, the
            // cancellation removed it again. There is no registration without a row.
            assertEquals(
                0,
                store.schedulerRows().count { it.taskInstance == "work-1" },
                "the cancelled registration left a row behind"
            )
            assertEquals(
                DurableWorkState.CANCELLED,
                store.metaOf("work-1")?.state,
                "the cancelled registration left a metadata that claims that it is queued"
            )
            assertEquals(
                0,
                host.countOf("work-1"),
                "a worker ran although the work item was cancelled"
            )
        }

    /**
     * The cancellation of a replacement races with the replacement itself: the row of the
     * scheduler and the metadata of the work item may not disagree about the work item.
     */
    @Test
    fun `a cancellation of a replacement does not leave a phantom registration`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)

        backend.enqueue(
            oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000)
        ).value()
        rowOf("work-1")

        gate.enabled = true
        gate.failTheWrite = true
        val replacement = async(Dispatchers.IO) {
            backend.enqueue(
                oneTime(
                    "work-1",
                    workerKey = "worker-b",
                    delayMillis = 60_000,
                    policy = ExistingPolicy.REPLACE
                )
            )
        }
        assertTrue(
            gate.awaitReached(),
            "the metadata write of the replacement did not reach the gate"
        )

        val cancellation = async(Dispatchers.IO) { backend.cancel("work-1") }
        val overtook = awaitConditionOrFalse(
            timeoutMillis = 2_000,
            description = "the cancellation to overtake the replacement"
        ) {
            cancellation.isCompleted
        }
        gate.release()

        val result = replacement.await()
        assertIs<BackendResult.Failure>(result, "the failed replacement was a success: \$result")
        val cancelled = cancellation.await()
        assertIs<BackendResult.Success<Unit>>(cancelled, "the cancellation failed: \$cancelled")
        assertFalse(overtook, "the cancellation overtook the replacement that was in flight")

        // The replacement did not commit and the cancellation removed the registration: there
        // is no row and no metadata that claims that the work item is queued.
        assertEquals(
            0,
            store.schedulerRows().count { it.taskInstance == "work-1" },
            "the cancelled replacement left a row behind"
        )
        assertEquals(
            DurableWorkState.CANCELLED,
            store.metaOf("work-1")?.state,
            "the cancelled replacement left a metadata that claims that it is queued"
        )
        assertEquals(
            0,
            host.countOf("work-1"),
            "a worker ran although the work item was cancelled"
        )
    }

    /**
     * The cancellation by a tag uses the same path as the cancellation of one work item: it
     * waits for the registration that is in flight.
     */
    @Test
    fun `the cancellation by a tag waits for the registration that is in flight`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)

        backend.enqueue(
            oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000, tags = setOf("tag"))
        ).value()
        backend.enqueue(oneTime("work-2", workerKey = "worker-b", delayMillis = 60_000)).value()

        gate.enabled = true
        val replacement = async(Dispatchers.IO) {
            backend.enqueue(
                oneTime(
                    "work-1",
                    workerKey = "worker-c",
                    delayMillis = 60_000,
                    policy = ExistingPolicy.REPLACE
                )
            )
        }
        assertTrue(
            gate.awaitReached(),
            "the metadata write of the replacement did not reach the gate"
        )

        val cancellation = async(Dispatchers.IO) { backend.cancelByTag("tag") }
        val overtook = awaitConditionOrFalse(
            timeoutMillis = 2_000,
            description = "the cancellation to overtake the replacement"
        ) {
            cancellation.isCompleted
        }
        gate.release()

        val result = replacement.await()
        assertIs<BackendResult.Success<ScheduleReceipt>>(
            result,
            "the replacement was not a success: \$result"
        )
        val cancelled = cancellation.await()
        assertIs<BackendResult.Success<Unit>>(cancelled, "the cancellation failed: \$cancelled")
        assertFalse(overtook, "the cancellation overtook the replacement that was in flight")

        // The cancelled work item is gone, the other one is untouched.
        assertEquals(
            0,
            store.schedulerRows().count { it.taskInstance == "work-1" },
            "the cancelled work item left a row behind"
        )
        assertEquals(
            DurableWorkState.CANCELLED,
            store.metaOf("work-1")?.state,
            "the cancelled work item left a metadata that claims that it is queued"
        )
        assertEquals(
            1,
            store.schedulerRows().count { it.taskInstance == "work-2" },
            "the cancellation of a tag removed another work item"
        )
        assertEquals(
            DurableWorkState.ENQUEUED,
            store.metaOf("work-2")?.state,
            "the cancellation of a tag changed another work item"
        )
    }

    /**
     * The cancellation of all work items uses the same path as the cancellation of one work
     * item: it waits for the registration that is in flight.
     */
    @Test
    fun `the cancellation of all work items waits for the registration that is in flight`() =
        runBlocking {
            val gate = MetadataWriteGate(dataSource)
            val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
            val host = RecordingHost()
            backend.start(host)

            backend.enqueue(oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000)).value()

            gate.enabled = true
            val replacement = async(Dispatchers.IO) {
                backend.enqueue(
                    oneTime(
                        "work-1",
                        workerKey = "worker-b",
                        delayMillis = 60_000,
                        policy = ExistingPolicy.REPLACE
                    )
                )
            }
            assertTrue(
                gate.awaitReached(),
                "the metadata write of the replacement did not reach the gate"
            )

            val cancellation = async(Dispatchers.IO) { backend.cancelAll() }
            val overtook = awaitConditionOrFalse(
                timeoutMillis = 2_000,
                description = "the cancellation to overtake the replacement"
            ) {
                cancellation.isCompleted
            }
            gate.release()

            val result = replacement.await()
            assertIs<BackendResult.Success<ScheduleReceipt>>(
                result,
                "the replacement was not a success: \$result"
            )
            val cancelled = cancellation.await()
            assertIs<BackendResult.Success<Unit>>(cancelled, "the cancellation failed: \$cancelled")
            assertFalse(overtook, "the cancellation overtook the replacement that was in flight")

            assertEquals(
                0,
                store.schedulerRows().count { it.taskInstance == "work-1" },
                "the cancelled work item left a row behind"
            )
            assertEquals(
                DurableWorkState.CANCELLED,
                store.metaOf("work-1")?.state,
                "the cancelled work item left a metadata that claims that it is queued"
            )
        }

    /**
     * The coordination is per work item: the cancellation of one work item does not hold the
     * registration of another one.
     */
    @Test
    fun `a cancellation of one work id does not block another work id`() = runBlocking {
        val gate = MetadataWriteGate(dataSource)
        val backend = DurableJvmBackend(gate, testConfig(threads = 2)).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        gate.enabled = true

        val enqueue = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", delayMillis = 60_000))
        }
        assertTrue(gate.awaitReached(), "the metadata write did not reach the gate")

        // The cancellation of the first work item waits for its registration.
        val cancellation = async(Dispatchers.IO) { backend.cancel("work-1") }

        // The other work item is not blocked by it.
        val other = backend.enqueue(oneTime("work-2", delayMillis = 60_000))
        assertIs<BackendResult.Success<ScheduleReceipt>>(
            other,
            "the other work item was blocked: \$other"
        )
        assertEquals(
            1,
            store.schedulerRows().count { it.taskInstance == "work-2" },
            "the other work item was not registered"
        )

        gate.release()
        enqueue.await()
        cancellation.await()
        assertEquals(
            0,
            store.schedulerRows().count { it.taskInstance == "work-1" },
            "the cancelled work item left a row behind"
        )
        assertEquals(
            DurableWorkState.CANCELLED,
            store.metaOf("work-1")?.state,
            "the cancelled work item left a metadata that claims that it is queued"
        )
    }

    // ── The outcome of an operation and the outcome of another one ──────────────────

    /**
     * The deferred compensation of a failed replacement survives a refused registration.
     *
     * The scenario is the one that used to lose a registration:
     *
     * - the work item is registered as A;
     * - a replacement writes B into the scheduler row, and the scheduler claims that row
     *   before the metadata of B is written;
     * - the metadata write of B fails, so the compensation cannot give A back right away: the
     *   row belongs to the execution that claimed it. The compensation is **deferred** to that
     *   execution - the information that A has to be given back belongs to the registration of B;
     * - a registration that follows is **refused** - the row is still claimed - and it changed
     *   nothing: the scheduler even answers it with the payload of the claimed row;
     * - the completion of the claim gives A back.
     *
     * The refused registration may not take the deferred compensation with it: it may not
     * publish an outcome for a registration it did not write, and the outcome of B - with the
     * information that A has to be given back - has to survive it. When it does not, the
     * completion of the claim removes the row of B and the previous registration A is lost.
     *
     * The order of the events is arranged, not waited for:
     *
     * - the worker of the blocker holds the only thread of the engine, so the scheduler can
     *   not claim the replaced row before the test lets it;
     * - the registration that follows waits for the registration that is in flight **before** the
     *   claim, so it is the first to be woken when that registration fails: it is refused while
     *   the row is still claimed, and the execution of the claim finds it waiting;
     * - the metadata write is released last, so the claim and the registration that follows
     *   are both in flight when the registration fails.
     */
    @Test
    fun `the deferred compensation of a failed replacement survives a refused registration`() =
        runBlocking {
            val writeGate = MetadataWriteGate(dataSource)
            val backend = DurableJvmBackend(writeGate, testConfig(threads = 1)).also { backends += it }
            val blockerStarted = CountDownLatch(1)
            val blockerRelease = CountDownLatch(1)
            val host = RecordingHost(
                onExecute = { request ->
                    if (request.taskId == "blocker") {
                        blockerStarted.countDown()
                        // The worker of the blocker holds the thread of the engine: the
                        // scheduler can not claim the replaced row before it is released.
                        blockerRelease.await()
                    }
                    WorkerResult.Success("done")
                }
            )
            backend.start(host)

            // ── Step A: the registration A ──────────────────────────────────────────
            backend.enqueue(oneTime("blocker", workerKey = "blocker", delayMillis = 0)).value()
            assertTrue(
                blockerStarted.await(30, TimeUnit.SECONDS),
                "the blocker did not take the thread of the engine"
            )
            backend.enqueue(
                oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000)
            ).value()
            // The truth about A: the payload of the row and the next run of the row. The
            // compensation has to give exactly this back.
            val before = rowOf("work-1")!!
            val payloadA = payloadOf(before)
            assertEquals("worker-a", payloadA.workerKey, "the row does not hold the registration A")
            assertEquals(
                "worker-a",
                store.metaOf("work-1")?.workerKey,
                "the metadata does not describe the registration A"
            )
            assertEquals(
                DurableWorkState.ENQUEUED,
                store.metaOf("work-1")?.state,
                "the metadata does not describe a queued registration"
            )

            // ── Step B: the replacement B ──────────────────────────────────────────
            writeGate.enabled = true
            writeGate.failTheWrite = true
            // The replacement is due at once: the scheduler claims it while its metadata is
            // still being written.
            val replacement = async(Dispatchers.IO) {
                backend.enqueue(
                    oneTime(
                        "work-1",
                        workerKey = "worker-b",
                        delayMillis = 0,
                        policy = ExistingPolicy.REPLACE
                    )
                )
            }
            assertTrue(
                writeGate.awaitReached(),
                "the metadata write of the replacement did not reach the gate"
            )
            // The row of the scheduler holds the replacement: the row is written before the
            // metadata, and the metadata write is held at its boundary.
            assertEquals(
                "worker-b",
                payloadOf(rowOf("work-1")!!).workerKey,
                "the replacement did not write its row"
            )

            // ── Step C: the claim and the failed metadata write ─────────────────────
            // The registration that follows waits for the registration that is in flight, and it
            // waits for it **before** the scheduler claims the row: it is then the first to be
            // woken when the registration that fails settles, so it is refused while the row is
            // still claimed - and the execution of the claim finds it waiting.
            val refused = async(Dispatchers.Unconfined) {
                backend.enqueue(
                    oneTime(
                        "work-1",
                        workerKey = "worker-c",
                        delayMillis = 0,
                        policy = ExistingPolicy.REPLACE
                    )
                )
            }
            // The scheduler claims the replaced row: the execution of the claim waits for the
            // registration that is in flight.
            blockerRelease.countDown()
            awaitCondition(description = "the scheduler to claim the replaced registration") {
                rowOf("work-1")?.picked == true
            }
            writeGate.release()
            val result = replacement.await()
            assertIs<BackendResult.Failure>(result, "the failed replacement was a success: \$result")

            // The immediate compensation was **deferred**: the row is still the claimed row of
            // the replacement, and the backend says that the execution which claimed it gives
            // the previous registration back.
            val claimed = rowOf("work-1")!!
            assertTrue(claimed.picked, "the row of the failed replacement was not claimed any more")
            assertEquals(
                "worker-b",
                payloadOf(claimed).workerKey,
                "the previous registration was given back before the claim was over"
            )
            assertTrue(
                host.logs.any {
                    it.contains("work-1") && it.contains("restored by the execution that claimed the row")
                },
                "the compensation of the failed replacement was not deferred: ${host.logs}"
            )

            // ── Step D: the refused registration C ──────────────────────────────────
            // The row is still claimed: the registration that follows is refused, and it did
            // not change the registration that is in the database.
            val refusal = refused.await()
            assertIs<BackendResult.Rejected>(refusal, "the registration was not refused: \$refusal")
            assertEquals(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                (refusal as BackendResult.Rejected).reason,
                "the registration was refused for another reason"
            )
            // The refused registration published no outcome of its own: it did not write a row
            // and it did not remove the row of the failed replacement either - that row is the
            // one the deferred compensation belongs to.
            val afterRefusal = rowOf("work-1")
            assertNotNull(
                afterRefusal,
                "the refused registration removed the row of the failed replacement"
            )
            assertNotEquals(
                "worker-c",
                payloadOf(afterRefusal).workerKey,
                "the refused registration wrote its own row"
            )

            // ── Step E: the completion gives A back ─────────────────────────────────
            awaitCondition(description = "the previous registration to be given back") {
                val row = rowOf("work-1")
                row != null &&
                    payloadOf(row).workerKey == "worker-a" &&
                    row.executionTimeMillis == before.executionTimeMillis
            }
            val restored = rowOf("work-1")!!
            // 1. The scheduler holds the restored registration A again.
            assertEquals("worker-a", payloadOf(restored).workerKey, "A was not given back")
            // 2. The payload of A is the payload of A - not a recomputed one.
            assertEquals(payloadA, payloadOf(restored), "the restored registration is not A")
            // 3. The next run of A is the next run of A - not the one of B or of C, and not a
            //    recomputed one.
            assertEquals(
                before.executionTimeMillis,
                restored.executionTimeMillis,
                "the next run of A was not given back"
            )
            // 4. The metadata describes A and agrees with the scheduler.
            val meta = store.metaOf("work-1")
            assertEquals("worker-a", meta?.workerKey, "the metadata describes another registration")
            assertEquals(payloadA.schemaVersion, meta?.payloadVersion, "the metadata is of another payload")
            assertEquals(
                DurableWorkState.ENQUEUED,
                meta?.state,
                "the completion of the failed replacement left a false state behind"
            )
            // 5. There is one registration for the work id, and it is A.
            assertEquals(
                1,
                store.schedulerRows().count { it.taskInstance == "work-1" },
                "the scheduler holds more than one registration for the work id"
            )
            // 6. and 7. No worker of the replacement and no worker of the refused
            // registration ran.
            assertEquals(
                0,
                host.requests.count { it.workerKey == "worker-b" },
                "the worker of the failed replacement ran"
            )
            assertEquals(
                0,
                host.requests.count { it.workerKey == "worker-c" },
                "the worker of the refused registration ran"
            )

            // ── The work id is not left blocked ─────────────────────────────────────
            // The engine released the row of the restored registration, so the next
            // registration of the same work id is a normal one and does not wait for a
            // coordination that was never released.
            awaitCondition(description = "the engine to release the restored registration") {
                rowOf("work-1")?.picked == false
            }
            val next = withTimeout(30_000) {
                backend.enqueue(
                    oneTime("work-1", workerKey = "worker-d", delayMillis = 60_000)
                )
            }
            val accepted = assertIs<BackendResult.Success<ScheduleReceipt>>(
                next,
                "the registration after the deferred compensation failed: \$next"
            )
            assertEquals(
                "work-1",
                accepted.value.taskId,
                "the registration after the deferred compensation belongs to another work item"
            )
        }
    @Test
    fun `unrelated registrations cannot evict compensation for a claimed failed replacement`() = runBlocking {
        val claim = SchedulerClaimGate(dataSource)
        val write = MetadataWriteGate(claim)
        val backend = DurableJvmBackend(write, testConfig(heartbeat = Duration.ofMinutes(1))).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}")).value()
        val original = assertNotNull(rowOf("work-1"))
        val originalMeta = assertNotNull(store.metaOf("work-1"))
        val replacementInput = "{\"v\":2}"
        write.enabled = true
        write.failTheWrite = true

        val replacement = async(Dispatchers.IO) {
            backend.enqueue(oneTime("work-1", inputJson = replacementInput))
        }
        try {
            assertTrue(write.awaitReached(), "replacement did not reach its metadata write")
            assertTrue(claim.awaitClaim(), "replacement was not claimed")
            assertTrue(assertNotNull(rowOf("work-1")).picked)
            write.release()
            assertIs<BackendResult.Failure>(replacement.await())
            assertTrue(host.logs.any { it.contains("restored by the execution that claimed the row") })
            assertEquals(replacementInput, payloadOf(assertNotNull(rowOf("work-1"))).inputJson)

            repeat(65) { index ->
                backend.enqueue(oneTime("other-$index", delayMillis = 60_000)).value()
            }
        } finally {
            write.release()
            claim.release()
        }

        awaitCondition(description = "the replacement callback to complete") {
            rowOf("work-1")?.picked != true
        }
        assertEquals(0, host.countOf("work-1"), "the failed replacement ran a worker")
        val restored = assertNotNull(rowOf("work-1"), "the replacement did not restore the original row")
        assertEquals(payloadOf(original), payloadOf(restored))
        assertEquals(original.executionTimeMillis, restored.executionTimeMillis)
        assertEquals(originalMeta, store.metaOf("work-1"))
    }

    @Test
    fun `a completed callback does not authorize an untracked row with the same payload and version`() = runBlocking {
        val claim = SchedulerClaimGate(dataSource)
        val backend = DurableJvmBackend(claim, testConfig(heartbeat = Duration.ofMinutes(1))).also { backends += it }
        val host = RecordingHost()
        backend.start(host)
        backend.enqueue(oneTime("work-1")).value()
        val original = try {
            assertTrue(claim.awaitClaim())
            assertNotNull(rowOf("work-1"))
        } finally {
            claim.release()
        }
        awaitCondition(description = "the original callback to remove its row") { rowOf("work-1") == null }
        assertEquals(1, host.countOf("work-1"))

        // A row with the same payload, version and compatible metadata still needs its own owner.
        store.transaction { connection ->
            store.updateMeta(connection, "work-1", DurableWorkState.ENQUEUED, now = System.currentTimeMillis())
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, execution_time, " +
                    "picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, original.taskName)
                statement.setString(2, original.taskInstance)
                statement.setBytes(3, original.taskData)
                statement.setTimestamp(4, Timestamp(original.executionTimeMillis))
                statement.setBoolean(5, false)
                statement.setLong(6, original.version - 1)
                statement.executeUpdate()
            }
        }

        awaitCondition(description = "the untracked claim to be diagnosed and removed") {
            rowOf("work-1") == null && backend.unresolvedWork().any {
                it.workId == "work-1" && it.reason.contains("scheduler claim") && it.reason.contains("unknown")
            }
        }
        assertEquals(1, host.countOf("work-1"), "the untracked claim ran a worker")
    }

    @Test
    fun `recreating a row with identical payload does not reuse its claim version`(): Unit = runBlocking {
        val clock = Clock.fixed(Instant.now(), ZoneOffset.UTC)
        val backend = DurableJvmBackend(dataSource, testConfig().copy(clock = clock)).also { backends += it }
        backend.start(RecordingHost())
        val request = oneTime("work-1", delayMillis = 60_000)
        backend.enqueue(request).value()
        val original = assertNotNull(rowOf("work-1"))

        backend.cancel("work-1").value()
        backend.enqueue(request).value()

        val recreated = assertNotNull(rowOf("work-1"))
        assertEquals(payloadOf(original), payloadOf(recreated))
        assertEquals(original.executionTimeMillis, recreated.executionTimeMillis)
        assertTrue(recreated.version >= original.claimVersion)
    }

    // ── The cancellation of a work item ─────────────────────────────────────────────────────
    //
    // A cancellation is **two writes**: the row of the scheduler first, the state of the work
    // item in the metadata table afterwards. The two stores can not commit at once, so the
    // tests below inject the failure of the second write - and the failure of the bulk
    // operations, which have to report what really happened.

    @Test
    fun `cancelling a work item with no scheduler row or metadata succeeds`() {
        val backend = backendWithStateGate()
        backend.start(RecordingHost())

        assertIs<BackendResult.Success<Unit>>(backend.cancel("missing"))
        assertNull(store.metaOf("missing"))
    }

    @Test
    fun `a metadata read failure with no scheduler row fails the cancellation`() = runBlocking {
        val host = RecordingHost()
        val backend = backend()
        failing.enabled = false
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()
        store.deleteSchedulerRowImmediately("work-1")
        assertNull(rowOf("work-1"))
        assertEquals(DurableWorkState.ENQUEUED, store.metaOf("work-1")?.state)

        failing.failOn = "meta-read"
        failing.enabled = true

        val result = backend.cancel("work-1")

        val failure = assertIs<BackendResult.Failure>(result)
        assertIs<SQLException>(failure.cause)

        failing.enabled = false
        assertIs<BackendResult.Success<Unit>>(backend.cancel("work-1"))
        assertEquals(DurableWorkState.CANCELLED, store.metaOf("work-1")?.state)
        assertNull(rowOf("work-1"))
        assertEquals(0, host.countOf("work-1"))
    }

    @Test
    fun `a metadata write failure with no scheduler row fails the cancellation`() = runBlocking {
        val backend = backendWithStateGate()
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()
        store.deleteSchedulerRowImmediately("work-1")
        stateGate.enabled = true
        stateGate.workId = "work-1"
        stateGate.failure = MetadataStateGate.Failure.STATEMENT

        val result = backend.cancel("work-1")

        val failure = assertIs<BackendResult.Failure>(result)
        assertIs<SQLException>(failure.cause)
        assertNull(rowOf("work-1"))
        assertEquals(DurableWorkState.CANCELLED, store.metaOf("work-1")?.state)
    }

    /**
     * A failure of the state write after the removal of the row is a failure of the operation.
     *
     * The row of the scheduler is gone: the work item can not run any more. The metadata may
     * not claim that it is queued - the state is settled - and the error of the storage is
     * reported to the caller instead of being thrown at it.
     */
    @Test
    fun `a failure of the state write after the removal of the row is reported as a failure`() =
        runBlocking {
            val host = RecordingHost()
            val backend = backendWithStateGate()
            backend.start(host)
            backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

            // The second write of the cancellation fails.
            stateGate.enabled = true
            stateGate.workId = "work-1"
            stateGate.failure = MetadataStateGate.Failure.STATEMENT

            val result = backend.cancel("work-1")

            assertIs<BackendResult.Failure>(
                result,
                "the failed cancellation was reported as a success: $result"
            )
            // The registration is gone: the work item can not run any more.
            assertNull(rowOf("work-1"), "the cancelled registration is still registered")
            // The work item does not look queued any more.
            assertEquals(
                DurableWorkState.CANCELLED,
                store.metaOf("work-1")?.state,
                "the work item still claims that it is queued"
            )
            // And no worker ran for it.
            assertEquals(0, host.countOf("work-1"), "a worker ran for the cancelled work item")
        }

    @Test
    fun `startup marks work unresolved when every cancellation metadata write fails`() = runBlocking {
        val host = RecordingHost()
        val backend = backendWithStateGate()
        backend.start(host)
        backend.enqueue(
            oneTime("work-1", delayMillis = 60_000, inputJson = "{\"v\":1}", tags = setOf("queued"))
        ).value()
        assertEquals("{\"v\":1}", payloadOf(assertNotNull(rowOf("work-1"))).inputJson)
        val original = assertNotNull(store.metaOf("work-1"))
        store.transaction { connection ->
            store.updateMeta(
                connection,
                original.workId,
                original.state,
                error = "previous attempt failed",
                now = original.updatedAt
            )
        }
        val queued = assertNotNull(store.metaOf("work-1"))

        stateGate.workId = "work-1"
        stateGate.failure = MetadataStateGate.Failure.STATEMENT
        stateGate.interceptEveryWrite = true
        stateGate.enabled = true

        val failure = assertIs<BackendResult.Failure>(backend.cancel("work-1"))
        val cause = assertIs<SQLException>(failure.cause)
        assertEquals("injected failure at the state of the work item", cause.message)
        assertNull(rowOf("work-1"))
        assertEquals(DurableWorkState.ENQUEUED, queued.state)
        assertEquals(queued, store.metaOf("work-1"))
        assertEquals(0, host.countOf("work-1"))
        backend.close()

        stateGate.enabled = false
        val restarted = backendWithStateGate()
        restarted.start(host)

        val recovered = assertNotNull(store.metaOf("work-1"))
        assertEquals(DurableWorkState.UNRESOLVED, recovered.state)
        val diagnostic = restarted.unresolvedWork().single { it.workId == "work-1" }
        assertTrue(diagnostic.reason.contains("registration of the work item is gone"))
        assertEquals(diagnostic.reason, recovered.unresolvedReason)
        assertEquals(queued.workerKey, recovered.workerKey)
        assertEquals(queued.payloadVersion, recovered.payloadVersion)
        assertEquals("previous attempt failed", recovered.lastError)
        assertEquals(listOf("work-1"), store.workIdsByTag("queued"))
        assertNull(rowOf("work-1"))

        restarted.enqueue(oneTime("work-2")).value()
        awaitCondition(description = "the restarted scheduler to execute new work") {
            host.countOf("work-2") == 1
        }
        assertEquals(0, host.countOf("work-1"))
    }

    /**
     * The result of the commit of a write is ambiguous: an exception does not prove that the
     * commit did not happen.
     *
     * The commit happened and the storage reported an error all the same: the state of the
     * database is read back, and the cancellation is complete - and the registration of the
     * cancelled work item is **not** restored.
     */
    @Test
    fun `an ambiguous commit of the cancellation is read back from the database`() = runBlocking {
        val host = RecordingHost()
        val backend = backendWithStateGate()
        backend.start(host)
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

        stateGate.enabled = true
        stateGate.workId = "work-1"
        stateGate.failure = MetadataStateGate.Failure.AFTER_COMMIT

        val result = backend.cancel("work-1")

        assertIs<BackendResult.Success<Unit>>(
            result,
            "the committed cancellation was reported as a failure: $result"
        )
        assertNull(rowOf("work-1"), "the cancelled registration is still registered")
        assertEquals(
            DurableWorkState.CANCELLED,
            store.metaOf("work-1")?.state,
            "the work item does not say that it is cancelled"
        )
        assertEquals(0, host.countOf("work-1"), "a worker ran for the cancelled work item")
    }

    /** A repeated cancellation is idempotent: the state stays cancelled. */
    @Test
    fun `a repeated cancellation is idempotent`() = runBlocking {
        val backend = backendWithStateGate()
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()

        backend.cancel("work-1").value()
        val second = backend.cancel("work-1")

        assertIs<BackendResult.Success<Unit>>(
            second,
            "the repeated cancellation failed: $second"
        )
        assertNull(rowOf("work-1"), "the cancelled registration is still registered")
        assertEquals(
            DurableWorkState.CANCELLED,
            store.metaOf("work-1")?.state,
            "the repeated cancellation made the work item look queued again"
        )
    }

    /**
     * The cancellation of a work item that is running is refused: the registration and the
     * state of the work item are left alone.
     */
    @Test
    fun `the cancellation of a running work item leaves the registration alone`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingHost = RecordingHost { request ->
            started.countDown()
            release.await(30, TimeUnit.SECONDS)
            WorkerResult.Success("done")
        }
        val backend = backendWithStateGate()
        backend.start(blockingHost)
        try {
            backend.enqueue(oneTime("work-1")).value()
            assertTrue(started.await(30, TimeUnit.SECONDS), "the work item did not start")

            val result = backend.cancel("work-1")

            val refused = assertIs<BackendResult.Rejected>(
                result,
                "the running work item was cancelled: $result"
            )
            assertEquals(RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING, refused.reason)
            // The registration of the running work item is untouched.
            assertNotNull(rowOf("work-1"), "the running registration was removed")
            assertNotEquals(
                DurableWorkState.CANCELLED,
                store.metaOf("work-1")?.state,
                "the running work item was marked as cancelled"
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `cancelAll reports a failure while reading its initial scheduler rows`() = runBlocking {
        assertBulkLookupFailure("scheduler-rows-read") { it.cancelAll() }
    }

    @Test
    fun `cancelByTag reports a failure while reading its initial tag index`() = runBlocking {
        assertBulkLookupFailure("tag-index-read") { it.cancelByTag("tag") }
    }

    @Test
    fun `cancelByWorkerKey reports a failure while reading its initial worker index`() = runBlocking {
        assertBulkLookupFailure("worker-index-read") { it.cancelByWorkerKey("worker") }
    }

    private suspend fun assertBulkLookupFailure(
        failOn: String,
        cancel: (PlatformBackend) -> BackendResult<Unit>
    ) {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        val ids = listOf("work-1", "work-2")
        ids.forEach { backend.enqueue(oneTime(it, delayMillis = 60_000, tags = setOf("tag"))).value() }

        failing.failOn = failOn
        failing.enabled = true
        val failure = assertIs<BackendResult.Failure>(cancel(backend))

        assertIs<SQLException>(failure.cause)
        assertEquals(ids, store.schedulerRows().map { it.taskInstance })
        assertEquals(ids.map { DurableWorkState.ENQUEUED }, ids.map { store.metaOf(it)?.state })
    }

    @Test
    fun `bulk cancellation propagates cancellation during lookup and during an individual cancellation`() = runBlocking {
        val backend = backend()
        failing.enabled = false
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, tags = setOf("tag"))).value()

        failing.cancelOnStatementFailure = true
        failing.failOn = "tag-index-read"
        failing.enabled = true
        assertFailsWith<CancellationException> { backend.cancelByTag("tag") }

        failing.failOn = "scheduler-rows-read"
        assertFailsWith<CancellationException> { backend.cancelByTag("tag") }
        assertNotNull(rowOf("work-1"))
        assertEquals(DurableWorkState.ENQUEUED, store.metaOf("work-1")?.state)
    }

    @Test
    fun `bulk cancellation propagates cancellation during state read-back`() = runBlocking {
        val reader = FailingDataSource(stateGate).also { it.enabled = false }
        val backend = DurableJvmBackend(reader, testConfig()).also { backends += it }
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()
        stateGate.enabled = true
        stateGate.failure = MetadataStateGate.Failure.AFTER_COMMIT
        reader.failOn = "meta-read"
        reader.cancelOnStatementFailure = true
        reader.enabled = true

        assertFailsWith<CancellationException> { backend.cancelAll() }
        assertNull(rowOf("work-1"))
        assertEquals(DurableWorkState.CANCELLED, store.metaOf("work-1")?.state)
    }

    /**
     * A bulk cancellation continues after a failure and reports the partial outcome.
     *
     * The work item whose state write fails is the **first** one of the list: the work item
     * behind it proves that the cancellation did not stop at the first error. The running work
     * item is refused, and it is not cancelled.
     */
    @Test
    fun `a bulk cancellation continues after a failure and reports the partial outcome`() =
        runBlocking {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockingHost = RecordingHost { request ->
                started.countDown()
                release.await(30, TimeUnit.SECONDS)
                WorkerResult.Success("done")
            }
            val backend = backendWithStateGate()
            backend.start(blockingHost)
            try {
                // The work item that runs: the cancellation of it is refused.
                backend.enqueue(oneTime("work-running")).value()
                assertTrue(started.await(30, TimeUnit.SECONDS), "the work item did not start")
                // The work items that are only queued. The first one of them fails.
                backend.enqueue(oneTime("work-1-failing", delayMillis = 60_000)).value()
                backend.enqueue(oneTime("work-2-cancelled", delayMillis = 60_000)).value()

                stateGate.enabled = true
                stateGate.workId = "work-1-failing"
                stateGate.failure = MetadataStateGate.Failure.STATEMENT

                val result = backend.cancelAll()

                assertIs<BackendResult.Failure>(
                    result,
                    "the partial cancellation was reported as a success: $result"
                )
                // The cancellation did not stop at the failure.
                assertNull(
                    rowOf("work-2-cancelled"),
                    "the bulk cancellation stopped at the first failure"
                )
                assertEquals(
                    DurableWorkState.CANCELLED,
                    store.metaOf("work-2-cancelled")?.state,
                    "the work item behind the failure still claims that it is queued"
                )
                // The work item whose state write failed does not look queued either.
                assertNull(rowOf("work-1-failing"), "the failed cancellation left the row behind")
                assertNotEquals(
                    DurableWorkState.ENQUEUED,
                    store.metaOf("work-1-failing")?.state,
                    "the work item whose state write failed still claims that it is queued"
                )
                // The running work item was not cancelled.
                assertNotNull(rowOf("work-running"), "the running registration was removed")
                assertNotEquals(
                    DurableWorkState.CANCELLED,
                    store.metaOf("work-running")?.state,
                    "the running work item was marked as cancelled"
                )
            } finally {
                release.countDown()
            }
        }

    /** The cancellation by a tag uses the same path, and it does not stop at a failure. */
    @Test
    fun `the cancellation by a tag continues after a failure`() = runBlocking {
        val backend = backendWithStateGate()
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", delayMillis = 60_000, tags = setOf("tag"))).value()
        backend.enqueue(oneTime("work-2", delayMillis = 60_000, tags = setOf("tag"))).value()

        stateGate.enabled = true
        stateGate.workId = "work-1"
        stateGate.failure = MetadataStateGate.Failure.STATEMENT

        val result = backend.cancelByTag("tag")

        assertIs<BackendResult.Failure>(
            result,
            "the partial cancellation was reported as a success: $result"
        )
        assertNull(rowOf("work-2"), "the cancellation by the tag stopped at the first failure")
        assertEquals(
            DurableWorkState.CANCELLED,
            store.metaOf("work-2")?.state,
            "the work item behind the failure still claims that it is queued"
        )
    }

    /** The cancellation by a worker key uses the same path, and it does not stop at a failure. */
    @Test
    fun `the cancellation by a worker key continues after a failure`() = runBlocking {
        val backend = backendWithStateGate()
        backend.start(RecordingHost())
        backend.enqueue(oneTime("work-1", workerKey = "worker-a", delayMillis = 60_000)).value()
        backend.enqueue(oneTime("work-2", workerKey = "worker-a", delayMillis = 60_000)).value()

        stateGate.enabled = true
        stateGate.workId = "work-1"
        stateGate.failure = MetadataStateGate.Failure.STATEMENT

        val result = backend.cancelByWorkerKey("worker-a")

        assertIs<BackendResult.Failure>(
            result,
            "the partial cancellation was reported as a success: $result"
        )
        assertNull(rowOf("work-2"), "the cancellation by the worker key stopped at the first failure")
        assertEquals(
            DurableWorkState.CANCELLED,
            store.metaOf("work-2")?.state,
            "the work item behind the failure still claims that it is queued"
        )
    }

    /**
     * The cancellation of one work item does not block the cancellation of another one.
     *
     * The write of the state of the first work item waits, and the second work item is
     * cancelled meanwhile: the coordination is local to the work id.
     */
    @Test
    fun `a blocked cancellation does not block the cancellation of another work item`() =
        runBlocking {
            val backend = backendWithStateGate()
            backend.start(RecordingHost())
            backend.enqueue(oneTime("work-1", delayMillis = 60_000)).value()
            backend.enqueue(oneTime("work-2", delayMillis = 60_000)).value()

            stateGate.enabled = true
            stateGate.workId = "work-1"
            stateGate.blocking = true

            val blocked = async(Dispatchers.IO) { backend.cancel("work-1") }
            assertTrue(
                stateGate.awaitReached(),
                "the cancellation did not reach the write of the state"
            )

            val other = withTimeout(30_000) { backend.cancel("work-2") }
            assertIs<BackendResult.Success<Unit>>(
                other,
                "the cancellation of the other work item was blocked: $other"
            )
            assertNull(rowOf("work-2"), "the other work item was not cancelled")

            stateGate.release()
            val settled = blocked.await()
            assertIs<BackendResult.Success<Unit>>(
                settled,
                "the released cancellation failed: $settled"
            )
            assertEquals(
                DurableWorkState.CANCELLED,
                store.metaOf("work-1")?.state,
                "the released cancellation did not settle the state"
            )
        }
}
