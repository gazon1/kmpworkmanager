
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.sql.Timestamp
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The startup recovery (issue #43).
 *
 * A new backend against an existing database reconciles the persisted work **before** it
 * accepts an operation: the registrations are restored, the interrupted executions are
 * identified, and the work that this build cannot resolve is preserved and reported.
 */
class DurableRecoveryTest {

    private val file = newDatabaseFile("recovery")
    private val dataSource = TestSqliteDataSource(file)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(config: DurableBackendConfig = testConfig()): DurableJvmBackend =
        DurableJvmBackend(dataSource, config).also { backends += it }

    /** Simulates the state of a process that died while the work was running. */
    private fun simulateInterruptedExecution(workId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update scheduled_tasks set picked = 1, picked_by = 'dead-instance', " +
                    "last_heartbeat = ? where task_instance = ?"
            ).use { statement ->
                statement.setTimestamp(1, Timestamp(System.currentTimeMillis() - 60_000))
                statement.setString(2, workId)
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "update kmp_work_meta set state = 'RUNNING' where work_id = ?"
            ).use { statement ->
                statement.setString(1, workId)
                statement.executeUpdate()
            }
        }
    }

    /** Writes a registration whose payload carries an unsupported version. */
    private fun writeUnsupportedPayload(workId: String) {
        val payload = """{"schemaVersion":99,"workId":"${workId}","workerKey":"worker"}"""
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, execution_time, " +
                    "picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, workId)
                statement.setBytes(3, payload.toByteArray())
                statement.setTimestamp(4, Timestamp(System.currentTimeMillis() + 60_000))
                statement.setBoolean(5, false)
                statement.setLong(6, 1)
                statement.executeUpdate()
            }
        }
    }

    @Test
    fun `a work item whose worker key is unknown becomes unresolved work`() = runBlocking {
        val first = backend()
        val firstHost = RecordingHost()
        first.start(firstHost)
        first.enqueue(oneTime("work-1", workerKey = "renamed-worker", delayMillis = 60_000)).value()
        first.close()

        // The application was upgraded and the worker key does not exist any more.
        val second = backend()
        val secondHost = RecordingHost(supported = setOf("other-worker"))
        second.start(secondHost)

        val unresolved = second.unresolvedWork()
        assertEquals(1, unresolved.size, "the unresolved work was not reported: ${unresolved}")
        assertEquals("work-1", unresolved.first().workId)
        assertTrue(
            unresolved.first().reason.contains("renamed-worker"),
            "the reason does not name the worker key: ${unresolved.first().reason}"
        )
        // The item is preserved: the payload bytes are still there.
        assertEquals(1, store.quarantined().size)
        assertEquals(0, secondHost.countOf("work-1"), "the unresolved work was executed")
    }

    @Test
    fun `a payload of an unsupported version becomes unresolved work`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.close()

        writeUnsupportedPayload("work-1")

        val second = backend()
        second.start(RecordingHost())

        val unresolved = second.unresolvedWork()
        assertEquals(1, unresolved.size)
        assertTrue(
            unresolved.first().reason.contains("99"),
            "the reason does not name the version: ${unresolved.first().reason}"
        )
        assertEquals(1, store.quarantined().size)
    }

    @Test
    fun `a completed one time work never runs again after a restart`() = runBlocking {
        val first = backend()
        val firstHost = RecordingHost()
        first.start(firstHost)
        first.enqueue(oneTime("work-1")).value()
        awaitCondition(description = "the work to run") { firstHost.countOf("work-1") == 1 }
        first.close()

        val second = backend()
        val secondHost = RecordingHost()
        second.start(secondHost)

        // Give the engine the time to poll, then prove that the work did not run again.
        Thread.sleep(500)
        assertEquals(0, secondHost.countOf("work-1"), "the finished work ran again")
    }

    @Test
    fun `an interrupted idempotent work is run again after the lease expires`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.enqueue(oneTime("work-1", delayMillis = 60_000, isIdempotent = true)).value()
        first.close()

        simulateInterruptedExecution("work-1")

        val second = backend()
        val secondHost = RecordingHost()
        second.start(secondHost)

        // The lease of the dead process expires and the work runs again: at-least-once.
        awaitCondition(description = "the interrupted work to run again") {
            secondHost.countOf("work-1") == 1
        }
    }

    @Test
    fun `an interrupted non idempotent work is not replayed`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.enqueue(oneTime("work-1", delayMillis = 60_000, isIdempotent = false)).value()
        first.close()

        simulateInterruptedExecution("work-1")

        val second = backend()
        val secondHost = RecordingHost()
        second.start(secondHost)

        // The lease expires, but the work is not replayed: the outcome is unknown.
        awaitCondition(description = "the lease to expire") {
            store.metaOf("work-1")?.state == DurableWorkState.INTERRUPTED
        }
        Thread.sleep(300)
        assertEquals(0, secondHost.countOf("work-1"), "the interrupted work was replayed")

        val unresolved = second.unresolvedWork()
        assertEquals(1, unresolved.size, "the interrupted work was not reported")
        assertEquals("work-1", unresolved.first().workId)
    }

    @Test
    fun `the attempt counter survives a restart`() = runBlocking {
        val failing = RecordingHost {
            WorkerResult.Retry("not yet", delayMs = 50)
        }
        val first = backend()
        first.start(failing)
        first.enqueue(
            oneTime(
                "work-1",
                constraints = dev.brewkits.kmpworkmanager.background.domain.Constraints(
                    backoffDelayMs = 50,
                    maxRetries = 5
                )
            )
        ).value()

        awaitCondition(description = "the first attempt") { failing.countOf("work-1") >= 1 }
        awaitCondition(description = "the attempt counter to move") {
            (store.metaOf("work-1")?.attempt ?: 0) >= 1
        }
        val attemptBefore = store.metaOf("work-1")?.attempt ?: 0
        first.close()

        val second = backend()
        second.start(RecordingHost { WorkerResult.Retry("not yet", delayMs = 50) })

        // The counter is not reset by the restart: the attempt of the dead process counts.
        assertTrue(
            (store.metaOf("work-1")?.attempt ?: 0) >= attemptBefore,
            "the attempt counter was reset by the restart"
        )
    }

    @Test
    fun `a registration without metadata gets its metadata back`() = runBlocking {
        val first = backend()
        first.start(RecordingHost())
        first.enqueue(oneTime("work-1", delayMillis = 60_000, tags = setOf("nightly"))).value()
        first.close()

        // A crash between the two writes leaves a registration without metadata.
        dataSource.connection.use { connection ->
            connection.prepareStatement("delete from kmp_work_meta").use { it.executeUpdate() }
            connection.prepareStatement("delete from kmp_work_tag").use { it.executeUpdate() }
        }

        val second = backend()
        second.start(RecordingHost())

        val meta = store.metaOf("work-1")
        assertTrue(meta != null, "the metadata was not restored")
        assertEquals(DurableWorkState.ENQUEUED, meta!!.state)
        assertEquals(listOf("work-1"), store.workIdsByTag("nightly"))
    }

    // ── The damaged state of a chain ──────────────────────────────────────────────────────

    /**
     * A step of a chain, as it is persisted.
     */
    private fun step(
        workerKey: String,
        inputJson: String? = null,
        mergeOutput: Boolean = false,
        idempotent: Boolean = true
    ): DurableChainStep = DurableChainStep(
        workerKey = workerKey,
        inputJson = inputJson,
        mergeOutputFromPreviousStep = mergeOutput,
        isIdempotent = idempotent
    )

    /**
     * Registers a chain in the database, without running it.
     *
     * The rows are the ones the backend writes - the payload of the chain and its metadata -
     * so that a test can put a chain into a state the backend would never produce and let the
     * recovery read it. The registration is due in [dueInMillis], so that the engine does not
     * claim it while the test prepares its state.
     */
    private fun registerChain(
        workId: String,
        steps: List<List<DurableChainStep>>,
        dueInMillis: Long = 60_000
    ) {
        val now = System.currentTimeMillis()
        val payload = DurableWorkPayload(
            workId = workId,
            workerKey = steps.first().first().workerKey,
            trigger = DurableTrigger.OneTime(0),
            chainSteps = steps,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now
        )
        val bytes = DurablePayloadCodec.encode(payload).toByteArray(Charsets.UTF_8)
        // The schema of the library: the rows below are written before the backend starts.
        store.initialize()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, " +
                    "execution_time, picked, version) values (?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, workId)
                statement.setBytes(3, bytes)
                statement.setTimestamp(4, Timestamp(System.currentTimeMillis() + dueInMillis))
                statement.setBoolean(5, false)
                statement.setLong(6, 1)
                statement.executeUpdate()
            }
            store.upsertMetadata(connection, payload, DurableWorkState.ENQUEUED)
        }
    }

    /** Writes the checkpoint of a chain into its metadata. */
    private fun setCompletedStepIndex(workId: String, value: Int) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update kmp_work_meta set completed_step_index = ? where work_id = ?"
            ).use { statement ->
                statement.setInt(1, value)
                statement.setString(2, workId)
                statement.executeUpdate()
            }
        }
    }

    /** Writes the stage that was running into the metadata of a chain. */
    private fun setRunningStepIndex(workId: String, value: Int) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update kmp_work_meta set running_step_index = ? where work_id = ?"
            ).use { statement ->
                statement.setInt(1, value)
                statement.setString(2, workId)
                statement.executeUpdate()
            }
        }
    }

    /** Writes the output of the last completed stage into the metadata of a chain. */
    private fun setChainOutput(workId: String, value: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update kmp_work_meta set chain_output = ? where work_id = ?"
            ).use { statement ->
                statement.setString(1, value)
                statement.setString(2, workId)
                statement.executeUpdate()
            }
        }
    }

    /** The number of executions of a chain step. */
    private fun RecordingHost.countOfStep(workerKey: String): Int =
        requests.count { it.workerKey == workerKey }

    @Test
    fun `a chain with a negative checkpoint does not run`() = runBlocking {
        registerChain("chain-1", listOf(listOf(step("step-1")), listOf(step("step-2"))))
        setCompletedStepIndex("chain-1", -1)

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the damaged chain to become unresolved") {
            store.metaOf("chain-1")?.state == DurableWorkState.UNRESOLVED
        }
        assertEquals(0, host.countOfStep("step-1"), "a stage of the damaged chain ran")
        assertEquals(0, host.countOfStep("step-2"), "a stage of the damaged chain ran")

        val unresolved = backend.unresolvedWork()
        assertEquals(1, unresolved.size, "the damaged chain was not reported: $unresolved")
        assertEquals("chain-1", unresolved.first().workId)
    }

    @Test
    fun `a chain with a checkpoint beyond its stages does not run`() = runBlocking {
        registerChain("chain-1", listOf(listOf(step("step-1")), listOf(step("step-2"))))
        setCompletedStepIndex("chain-1", 3)

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the damaged chain to become unresolved") {
            store.metaOf("chain-1")?.state == DurableWorkState.UNRESOLVED
        }
        assertEquals(0, host.countOfStep("step-1"), "a stage of the damaged chain ran")
        assertEquals(0, host.countOfStep("step-2"), "a stage of the damaged chain ran")
        assertTrue(
            store.metaOf("chain-1")?.state != DurableWorkState.SUCCEEDED,
            "the damaged chain was reported as a success"
        )
    }

    @Test
    fun `a chain with an unknown running stage is not run again`() = runBlocking {
        registerChain(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2", idempotent = false)))
        )
        setRunningStepIndex("chain-1", 7)
        // The process died while the chain was running.
        simulateInterruptedExecution("chain-1")

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the damaged chain to become unresolved") {
            store.metaOf("chain-1")?.state == DurableWorkState.UNRESOLVED
        }
        assertEquals(0, host.countOfStep("step-1"), "a stage of the damaged chain ran")
        assertEquals(0, host.countOfStep("step-2"), "the stage of the damaged chain ran again")

        val unresolved = backend.unresolvedWork()
        assertEquals(1, unresolved.size, "the damaged chain was not reported: $unresolved")
        assertTrue(
            unresolved.first().reason.contains("stage"),
            "the reason does not name the stage: ${unresolved.first().reason}"
        )
    }

    @Test
    fun `a chain whose running stage contradicts its checkpoint does not run`() = runBlocking {
        registerChain("chain-1", listOf(listOf(step("step-1")), listOf(step("step-2"))))
        setCompletedStepIndex("chain-1", 1)
        // The stage that was running is the one the checkpoint already confirms.
        setRunningStepIndex("chain-1", 0)

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the damaged chain to become unresolved") {
            store.metaOf("chain-1")?.state == DurableWorkState.UNRESOLVED
        }
        assertEquals(0, host.countOfStep("step-1"), "a confirmed stage of the damaged chain ran")
        assertEquals(0, host.countOfStep("step-2"), "a stage of the damaged chain ran")
    }

    @Test
    fun `a chain whose output is not valid JSON does not run the stage that merges it`() = runBlocking {
        registerChain(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2", mergeOutput = true)))
        )
        setCompletedStepIndex("chain-1", 1)
        setChainOutput("chain-1", "this is not json")

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the damaged chain to become unresolved") {
            store.metaOf("chain-1")?.state == DurableWorkState.UNRESOLVED
        }
        assertEquals(0, host.countOfStep("step-2"), "the stage that merges the output ran")

        val unresolved = backend.unresolvedWork()
        assertEquals(1, unresolved.size, "the damaged chain was not reported: $unresolved")
        assertTrue(
            unresolved.first().reason.contains("output"),
            "the reason does not name the output: ${unresolved.first().reason}"
        )
    }

    @Test
    fun `a chain whose output is not an object does not run the stage that merges it`() = runBlocking {
        registerChain(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2", mergeOutput = true)))
        )
        setCompletedStepIndex("chain-1", 1)
        setChainOutput("chain-1", "[1,2,3]")

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the damaged chain to become unresolved") {
            store.metaOf("chain-1")?.state == DurableWorkState.UNRESOLVED
        }
        assertEquals(0, host.countOfStep("step-2"), "the stage that merges the output ran")
    }

    @Test
    fun `a chain that is claimed after its state was damaged does not run`() = runBlocking {
        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        // The registration appears after the startup: the recovery does not see it, the
        // engine claims it - and the claim must not run a worker of the damaged chain.
        registerChain(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2"))),
            dueInMillis = 0
        )
        setCompletedStepIndex("chain-1", 5)

        awaitCondition(description = "the damaged chain to become unresolved") {
            store.metaOf("chain-1")?.state == DurableWorkState.UNRESOLVED
        }
        assertEquals(0, host.countOfStep("step-1"), "a stage of the damaged chain ran")
        assertEquals(0, host.countOfStep("step-2"), "a stage of the damaged chain ran")
    }

    @Test
    fun `a chain continues with the output of its checkpoint`() = runBlocking {
        registerChain(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2", mergeOutput = true))),
            dueInMillis = 0
        )
        setCompletedStepIndex("chain-1", 1)
        setChainOutput("chain-1", """{"token":"abc123"}""")

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the chain to finish") {
            store.metaOf("chain-1")?.state == DurableWorkState.SUCCEEDED
        }
        val request = host.requests.first { it.workerKey == "step-2" }
        assertTrue(
            request.inputJson?.contains("abc123") == true,
            "the restored output did not reach the next stage: ${request.inputJson}"
        )
    }

    @Test
    fun `a chain without an output continues with the input of its stage`() = runBlocking {
        registerChain(
            "chain-1",
            listOf(
                listOf(step("step-1")),
                listOf(step("step-2", inputJson = """{"base":"x"}""", mergeOutput = true))
            ),
            dueInMillis = 0
        )
        setCompletedStepIndex("chain-1", 1)

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the chain to finish") {
            store.metaOf("chain-1")?.state == DurableWorkState.SUCCEEDED
        }
        val request = host.requests.first { it.workerKey == "step-2" }
        assertEquals("""{"base":"x"}""", request.inputJson, "the input of the stage changed")
    }

    @Test
    fun `a fully confirmed chain finishes without running a stage again`() = runBlocking {
        registerChain(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2"))),
            dueInMillis = 0
        )
        setCompletedStepIndex("chain-1", 2)

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the chain to finish") {
            store.metaOf("chain-1")?.state == DurableWorkState.SUCCEEDED
        }
        assertEquals(0, host.countOfStep("step-1"), "a confirmed stage ran again")
        assertEquals(0, host.countOfStep("step-2"), "a confirmed stage ran again")
    }

    // ── The window between the two writes of a registration ────────────────────────────────

    /**
     * Writes a chain registration that a process claimed and whose metadata was lost.
     *
     * The row carries the claim of the dead process - the engine's evidence that the work item
     * was handed to a worker - and the metadata table has no row for it: the process died
     * between the two writes of the registration, and the checkpoint of the chain went with it.
     */
    private fun registerClaimedChainWithoutMetadata(
        workId: String,
        steps: List<List<DurableChainStep>>
    ) {
        val now = System.currentTimeMillis()
        val payload = DurableWorkPayload(
            workId = workId,
            workerKey = steps.first().first().workerKey,
            trigger = DurableTrigger.OneTime(0),
            chainSteps = steps,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now
        )
        val bytes = DurablePayloadCodec.encode(payload).toByteArray(Charsets.UTF_8)
        store.initialize()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into scheduled_tasks (task_name, task_instance, task_data, " +
                    "execution_time, picked, picked_by, last_heartbeat, version) " +
                    "values (?, ?, ?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, workId)
                statement.setBytes(3, bytes)
                statement.setTimestamp(4, Timestamp(System.currentTimeMillis()))
                statement.setBoolean(5, true)
                statement.setString(6, "dead-instance")
                statement.setTimestamp(7, Timestamp(System.currentTimeMillis() - 60_000))
                statement.setLong(8, 1)
                statement.executeUpdate()
            }
        }
    }

    @Test
    fun `a chain whose metadata was lost is not run from its first stage again`() = runBlocking {
        // The chain was claimed by a process that died before its metadata was written: the
        // checkpoint of the chain is gone, and the second stage of the chain may not be
        // repeated.
        registerClaimedChainWithoutMetadata(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2", idempotent = false)))
        )

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        // The chain runs no worker at all: the progress of the chain is unknown, and one of
        // its stages may have had a side effect that was never confirmed.
        awaitCondition(description = "the work item to be reported") {
            store.metaOf("chain-1")?.state == DurableWorkState.INTERRUPTED
        }
        assertEquals(0, host.countOfStep("step-1"), "the chain was run from its first stage")
        assertEquals(0, host.countOfStep("step-2"), "the chain was run from its first stage")
        assertEquals(
            1,
            backend.unresolvedWork().count { it.workId == "chain-1" },
            "the interrupted chain was not reported as unresolved work"
        )
        // The registration is gone: a registration whose bookkeeping is lost must not be
        // claimed again.
        assertEquals(0, store.schedulerRows().count { it.taskInstance == "chain-1" })
    }

    @Test
    fun `a chain whose metadata was lost runs again when every stage may be repeated`() = runBlocking {
        // The same window, but every stage of the chain may be repeated: the chain runs from
        // its first stage again. The checkpoint was lost with the metadata, and the caller's
        // assertion covers the repeat.
        registerClaimedChainWithoutMetadata(
            "chain-1",
            listOf(listOf(step("step-1")), listOf(step("step-2")))
        )

        val host = RecordingHost()
        val backend = backend()
        backend.start(host)

        awaitCondition(description = "the chain to finish") {
            store.metaOf("chain-1")?.state == DurableWorkState.SUCCEEDED
        }
        assertEquals(1, host.countOfStep("step-1"), "the first stage did not run exactly once")
        assertEquals(1, host.countOfStep("step-2"), "the second stage did not run exactly once")
    }
    /**
     * Writes a metadata row that claims that the work item is queued, without a registration
     * of it.
     *
     * This is the state a process that died between the two writes of a cancellation leaves
     * behind: the row of the scheduler is gone, and the metadata still says that the work item
     * is waiting in the queue.
     */
    private fun writeQueuedMetaWithoutRegistration(workId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into kmp_work_meta (work_id, worker_key, payload_version, state, attempt, " +
                    "is_idempotent, created_at, updated_at) values (?, ?, ?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, workId)
                statement.setString(2, "worker")
                statement.setInt(3, 1)
                statement.setString(4, "ENQUEUED")
                statement.setInt(5, 0)
                statement.setInt(6, 1)
                statement.setLong(7, System.currentTimeMillis())
                statement.setLong(8, System.currentTimeMillis())
                statement.executeUpdate()
            }
        }
    }

    /**
     * A work item whose registration is gone does not look queued any more.
     *
     * The process died between the removal of the row of the scheduler and the write of the
     * terminal state. The work item can not be registered again - the payload is not part of the
     * metadata - so it stays visible as unresolved work with its diagnostic, and no worker runs
     * for it. The reconciliation is idempotent.
     */
    @Test
    fun `a work item whose registration is gone becomes unresolved work`() = runBlocking {
        // The schema has to exist before the metadata row is written.
        val first = backend()
        first.start(RecordingHost())
        first.close()
        writeQueuedMetaWithoutRegistration("work-1")

        val backend = backend()
        val host = RecordingHost()
        backend.start(host)

        val meta = store.metaOf("work-1")
        assertEquals(
            DurableWorkState.UNRESOLVED,
            meta?.state,
            "the work item still claims that it is queued"
        )
        assertNotNull(meta?.unresolvedReason, "the unresolved work item has no diagnostic")
        // There is no registration of it, so no worker runs for it.
        assertEquals(0, host.countOf("work-1"), "a worker ran for the unresolved work item")

        // The reconciliation is idempotent: the second start does not change the state and does
        // not create a second work item.
        backend.close()
        val second = backend()
        second.start(host)
        val again = store.metaOf("work-1")
        assertEquals(
            DurableWorkState.UNRESOLVED,
            again?.state,
            "the second recovery changed the state of the work item"
        )
        assertEquals(
            meta?.unresolvedReason,
            again?.unresolvedReason,
            "the second recovery changed the diagnostic of the work item"
        )
        assertEquals(
            1,
            store.allMeta().count { it.workId == "work-1" },
            "the second recovery created a second work item"
        )
        assertEquals(0, host.countOf("work-1"), "a worker ran for the unresolved work item")
    }
}
