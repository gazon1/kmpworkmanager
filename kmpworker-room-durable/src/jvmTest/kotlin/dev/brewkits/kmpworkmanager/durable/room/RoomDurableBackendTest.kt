package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendConfiguration
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.durable.room.testing.TestDatabase
import dev.brewkits.kmpworkmanager.durable.room.testing.newTestDatabasePath
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabase
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.io.File

class RoomDurableBackendTest {

    private suspend fun taskOf(db: TestDatabase, id: String): SchedulerTaskRow? =
        db.useReaderConnection { SchedulerStore.taskRow(it, id) }

    private suspend fun metaOf(db: TestDatabase, id: String): MetaRow? =
        db.useReaderConnection { SchedulerStore.metaRow(it, id) }

    private suspend fun ownerLeaseOf(db: TestDatabase): Long? =
        db.useReaderConnection { connection ->
            connection.queryRows(
                "SELECT lease_expires_at_ms FROM ${SchedulerSchema.OWNER_TABLE} WHERE id = 1"
            ) { it.getLong(0) }.firstOrNull()
        }

    private suspend fun start(
        db: TestDatabase,
        clock: DurableClock,
        host: RecordingHost,
        config: RoomDurableConfig? = null,
        hooks: EngineHooks = EngineHooks()
    ): RoomDurableBackend {
        val backend = RoomDurableBackend(db, config ?: fastConfig(clock), hooks)
        backend.start(backendContext(host))
        return backend
    }

    @Test
    fun `an enqueue is committed before the receipt and the work runs`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("enqueue", BundledSQLiteDriver())
        val host = RecordingHost()
        val backend = start(db, clock, host)
        try {
            val receipt = backend.enqueue(
                oneTime("work-1", delayMillis = 30_000, inputJson = """{"v":1}""")
            ).receipt()
            assertEquals("work-1", receipt.taskId)
            assertNotNull(taskOf(db, "work-1"), "the row is committed when the receipt arrives")
            assertEquals(DurableWorkState.ENQUEUED, assertNotNull(metaOf(db, "work-1")).state)

            clock.advance(30_000L)
            awaitCondition(description = "the worker to run") { host.countOf("work-1") == 1 }
            awaitCondition(description = "the state to succeed") {
                metaOf(db, "work-1")?.state == DurableWorkState.SUCCEEDED
            }
            assertNull(taskOf(db, "work-1"), "a finished one-time work item leaves no scheduler row")
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `KEEP REPLACE and UPDATE follow the existing-work policy`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("policies", BundledSQLiteDriver())
        val host = RecordingHost()
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("w", delayMillis = 10_000, inputJson = """{"v":1}""")).receipt()
            val original = assertNotNull(taskOf(db, "w"))

            backend.enqueue(oneTime("w", delayMillis = 20_000, inputJson = """{"v":2}""", policy = ExistingPolicy.KEEP)).receipt()
            assertEquals(original.dueAtMs, assertNotNull(taskOf(db, "w")).dueAtMs)
            assertEquals("""{"v":1}""", DurablePayloadCodec.decode(assertNotNull(taskOf(db, "w")).payloadJson).inputJson)

            backend.enqueue(oneTime("w", delayMillis = 30_000, inputJson = """{"v":3}""", policy = ExistingPolicy.UPDATE)).receipt()
            assertEquals(original.dueAtMs, assertNotNull(taskOf(db, "w")).dueAtMs, "UPDATE moved the schedule")
            assertEquals("""{"v":3}""", DurablePayloadCodec.decode(assertNotNull(taskOf(db, "w")).payloadJson).inputJson)

            backend.enqueue(oneTime("w", delayMillis = 5_000, inputJson = """{"v":4}""", policy = ExistingPolicy.REPLACE)).receipt()
            assertEquals(clock.now + 5_000, assertNotNull(taskOf(db, "w")).dueAtMs)
            assertEquals("""{"v":4}""", DurablePayloadCodec.decode(assertNotNull(taskOf(db, "w")).payloadJson).inputJson)

            // An update of an unknown registration is rejected and creates nothing.
            val missing = backend.enqueue(oneTime("unknown", policy = ExistingPolicy.UPDATE))
            assertIs<BackendResult.Rejected>(missing)
            assertEquals(RejectionReason.UNKNOWN_TASK, missing.reason)
            assertNull(taskOf(db, "unknown"))
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `the missed run policy of the backend is the policy of the registration`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("missed-policy", BundledSQLiteDriver())
        val host = RecordingHost()
        val policy = DurableMissedRunPolicy(kind = MissedRunPolicy.Kind.REPLAY_ALL.name, maxOccurrences = 3)
        val backend = start(
            db, clock, host,
            fastConfig(clock, defaultMissedRunPolicy = policy, pollingIntervalMs = 20_000L)
        )
        try {
            backend.enqueue(periodic("p", initialDelayMillis = 60_000)).receipt()
            val payload = DurablePayloadCodec.decode(assertNotNull(taskOf(db, "p")).payloadJson)
            assertEquals(MissedRunPolicy.Kind.REPLAY_ALL.name, payload.missedRunPolicy.kind)
            assertEquals(3, payload.missedRunPolicy.maxOccurrences)
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `QUEUE_ONE_FOLLOW_UP coalesces while pending and keeps one follow-up while running`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("follow-up", BundledSQLiteDriver())
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val inputs = mutableListOf<String?>()
        val host = RecordingHost { request ->
            inputs += request.inputJson
            if (inputs.size == 1) {
                started.complete(Unit)
                gate.await()
            }
            WorkerResult.Success("done")
        }
        val backend = start(db, clock, host)
        try {
            // While pending: the first registration wins and the second is coalesced.
            backend.enqueue(
                oneTime("pending", delayMillis = 100_000, inputJson = "first", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            ).receipt()
            backend.enqueue(
                oneTime("pending", delayMillis = 100_000, inputJson = "second", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            ).receipt()
            assertEquals("first", DurablePayloadCodec.decode(assertNotNull(taskOf(db, "pending")).payloadJson).inputJson)

            // While running: exactly one follow-up is retained; further requests coalesce into it.
            backend.enqueue(
                oneTime("running", inputJson = "first", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            ).receipt()
            started.await()
            backend.enqueue(
                oneTime("running", inputJson = "second-candidate", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            ).receipt()
            val runningMeta = assertNotNull(metaOf(db, "running"))
            assertTrue(runningMeta.followUpPending)
            val followUpPayload = assertNotNull(runningMeta.followUpPayloadJson)
            backend.enqueue(
                oneTime("running", inputJson = "third", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            ).receipt()
            assertEquals(
                followUpPayload,
                assertNotNull(metaOf(db, "running")).followUpPayloadJson,
                "a coalesced request must not change the follow-up payload"
            )
            assertEquals(SchedulerTaskStatus.CLAIMED, assertNotNull(taskOf(db, "running")).status)

            gate.complete(Unit)
            awaitCondition(description = "the original and its follow-up to run") {
                host.countOf("running") == 2
            }
            assertEquals(1, host.maxActive, "the follow-up must never run next to the running execution")
            assertEquals("second-candidate", inputs.first { it != "first" })

            assertTrue(!awaitConditionOrFalse(400L) { host.countOf("running") > 2 })
            awaitCondition(description = "the follow-up to succeed") {
                metaOf(db, "running")?.state == DurableWorkState.SUCCEEDED
            }
        } finally {
            gate.complete(Unit)
            backend.close()
            db.close()
        }
    }

    @Test
    fun `runNow starts a pending task and preserves its original schedule`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("run-now", BundledSQLiteDriver())
        val host = RecordingHost { request ->
            WorkerResult.Success("ok-${request.attempt}", buildJsonObject { put("n", request.attempt) })
        }
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("rn", delayMillis = 100_000, inputJson = "x")).receipt()
            val originalDue = assertNotNull(taskOf(db, "rn")).dueAtMs
            val receipt = assertIs<BackendResult.Success<RunNowReceipt>>(
                backend.runNow(BackendRunNowRequest("rn"))
            ).value
            assertEquals(RunNowDisposition.STARTED, receipt.disposition)
            val executionId = assertNotNull(receipt.executionId)
            val outcome = backend.awaitExecution(executionId).valueOrError()
            assertEquals(ExecutionOutcome.Succeeded("ok-0", buildJsonObject { put("n", 0) }), outcome)
            assertEquals(1, host.countOf("rn"))

            // The original future occurrence is preserved, not shifted or dropped.
            val preserved = assertNotNull(taskOf(db, "rn"))
            assertEquals(SchedulerTaskStatus.PENDING, preserved.status)
            assertEquals(originalDue, preserved.dueAtMs)
            assertEquals(DurableWorkState.ENQUEUED, assertNotNull(metaOf(db, "rn")).state)

            clock.now = originalDue
            awaitCondition(description = "the original occurrence to run") { host.countOf("rn") == 2 }
            awaitCondition(description = "the task to finish") {
                metaOf(db, "rn")?.state == DurableWorkState.SUCCEEDED
            }

            // An unknown execution id answers Unknown instead of waiting.
            assertEquals(
                ExecutionOutcome.Unknown,
                backend.awaitExecution(ExecutionId("never-issued")).valueOrError()
            )
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `runNow coalesces an immediate execution that is still pending`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("run-now-coalesce", BundledSQLiteDriver())
        val host = RecordingHost()
        // The engine claims a task as soon as it is due, and runNow makes the task due right
        // away. A claim that lands between the two requests would start the work, and the second
        // request would then start a new execution instead of coalescing into the pending one.
        // The claim seam keeps the task pending for the whole window, so the test does not depend
        // on when the poll loop runs.
        val hooks = EngineHooks()
        hooks.beforeClaimUpdate = { throw ClaimBlockedByTest() }
        val backend = start(db, clock, host, fastConfig(clock, pollingIntervalMs = 60_000L), hooks)
        try {
            backend.enqueue(oneTime("c", delayMillis = 100_000)).receipt()
            val first = assertIs<BackendResult.Success<RunNowReceipt>>(
                backend.runNow(BackendRunNowRequest("c"))
            ).value
            val second = assertIs<BackendResult.Success<RunNowReceipt>>(
                backend.runNow(BackendRunNowRequest("c"))
            ).value
            assertEquals(RunNowDisposition.STARTED, first.disposition)
            assertEquals(RunNowDisposition.COALESCED, second.disposition)
            assertEquals(first.executionId, second.executionId)
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `runNow while running queues exactly one follow-up and both outcomes resolve`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("run-now-queue", BundledSQLiteDriver())
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var calls = 0
        val host = RecordingHost {
            val call = ++calls
            if (call == 1) {
                started.complete(Unit)
                gate.await()
            }
            WorkerResult.Success("call-$call")
        }
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("q")).receipt()
            started.await()
            val first = assertIs<BackendResult.Success<RunNowReceipt>>(
                backend.runNow(BackendRunNowRequest("q"))
            ).value
            val second = assertIs<BackendResult.Success<RunNowReceipt>>(
                backend.runNow(BackendRunNowRequest("q"))
            ).value
            assertEquals(RunNowDisposition.QUEUED, first.disposition)
            assertEquals(RunNowDisposition.QUEUED, second.disposition)
            assertEquals(first.executionId, second.executionId, "further requests coalesce into the one follow-up")

            gate.complete(Unit)
            awaitCondition(description = "both executions to finish") {
                metaOf(db, "q")?.state == DurableWorkState.SUCCEEDED
            }
            assertEquals(2, host.countOf("q"))
            assertEquals(1, host.maxActive)
            val followUpOutcome = backend.awaitExecution(assertNotNull(first.executionId)).valueOrError()
            assertEquals(ExecutionOutcome.Succeeded("call-2"), followUpOutcome)
        } finally {
            gate.complete(Unit)
            backend.close()
            db.close()
        }
    }

    @Test
    fun `runNow during a running immediate execution is coalesced into it`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("run-now-coalesce", BundledSQLiteDriver())
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val host = RecordingHost {
            started.complete(Unit)
            gate.await()
            WorkerResult.Success("done")
        }
        val backend = start(db, clock, host)
        try {
            // The task waits for its period: the run-now is the only thing that starts it, so
            // the execution that runs is the *immediate* one.
            backend.enqueue(oneTime("immediate", delayMillis = 100_000)).receipt()
            val first = assertIs<BackendResult.Success<RunNowReceipt>>(
                backend.runNow(BackendRunNowRequest("immediate"))
            ).value
            assertEquals(RunNowDisposition.STARTED, first.disposition)
            started.await()

            // The immediate execution runs: the request is coalesced into it, no follow-up is
            // reserved and no second worker starts next to it.
            val second = assertIs<BackendResult.Success<RunNowReceipt>>(
                backend.runNow(BackendRunNowRequest("immediate"))
            ).value
            assertEquals(RunNowDisposition.COALESCED, second.disposition)
            assertEquals(
                first.executionId,
                second.executionId,
                "the request names the execution that satisfies it"
            )
            gate.complete(Unit)
            val outcome = backend.awaitExecution(assertNotNull(first.executionId)).valueOrError()
            assertEquals(ExecutionOutcome.Succeeded("done"), outcome)
            assertEquals(1, host.countOf("immediate"), "no second worker ran next to the running one")
            assertEquals(1, host.maxActive)
            assertFalse(
                assertNotNull(metaOf(db, "immediate")).followUpPending,
                "the coalesced request reserved no follow-up"
            )
        } finally {
            gate.complete(Unit)
            backend.close()
            db.close()
        }
    }

    @Test
    fun `cancellation before claim wins, while a running work item is rejected explicitly`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("cancel", BundledSQLiteDriver())
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val host = RecordingHost {
            started.complete(Unit)
            gate.await()
            WorkerResult.Success("done")
        }
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("pending", delayMillis = 100_000)).receipt()
            assertEquals(BackendResult.Success(Unit), backend.cancel("pending"))
            assertNull(taskOf(db, "pending"))
            assertEquals(DurableWorkState.CANCELLED, assertNotNull(metaOf(db, "pending")).state)
            assertEquals(BackendResult.Success(Unit), backend.cancel("pending"), "repeat cancel is idempotent")

            backend.enqueue(oneTime("running")).receipt()
            started.await()
            val rejection = assertIs<BackendResult.Rejected>(backend.cancel("running"))
            assertEquals(RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING, rejection.reason)
            assertEquals(SchedulerTaskStatus.CLAIMED, assertNotNull(taskOf(db, "running")).status)
            gate.complete(Unit)
            awaitCondition(description = "the running item to finish") {
                metaOf(db, "running")?.state == DurableWorkState.SUCCEEDED
            }
        } finally {
            gate.complete(Unit)
            backend.close()
            db.close()
        }
    }

    @Test
    fun `bulk cancellation selectors cancel their targets and continue after failures`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("bulk-cancel", BundledSQLiteDriver())
        val host = RecordingHost()
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("t1", delayMillis = 100_000, tags = setOf("group"))).receipt()
            backend.enqueue(oneTime("t2", delayMillis = 100_000, workerKey = "other")).receipt()
            backend.enqueue(oneTime("t3", delayMillis = 100_000, tags = setOf("group"))).receipt()

            assertEquals(BackendResult.Success(Unit), backend.cancelByTag("group"))
            assertNull(taskOf(db, "t1"))
            assertNull(taskOf(db, "t3"))
            assertNotNull(taskOf(db, "t2"))

            backend.enqueue(oneTime("t4", delayMillis = 100_000, workerKey = "other")).receipt()
            assertEquals(BackendResult.Success(Unit), backend.cancelByWorkerKey("other"))
            assertNull(taskOf(db, "t2"))
            assertNull(taskOf(db, "t4"))

            backend.enqueue(oneTime("t5", delayMillis = 100_000)).receipt()
            assertEquals(BackendResult.Success(Unit), backend.cancelAll())
            assertNull(taskOf(db, "t5"))
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `retry policy is KMP owned and the absolute retry deadline survives a restart`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("retry")
        val first = reopenTestDatabase(path, BundledSQLiteDriver())
        val firstHost = RecordingHost { WorkerResult.Failure("boom") }
        val backend1 = start(first, clock, firstHost)
        var retryDue: Long = 0L
        val constraints = Constraints(
            maxRetries = 1,
            backoffPolicy = BackoffPolicy.EXPONENTIAL,
            backoffDelayMs = 60_000L
        )
        try {
            backend1.enqueue(oneTime("retry-task", constraints = constraints)).receipt()
            awaitCondition(description = "the first attempt to be rescheduled") {
                firstHost.countOf("retry-task") == 1 &&
                    metaOf(first, "retry-task")?.state == DurableWorkState.ENQUEUED
            }
            val paused = assertNotNull(metaOf(first, "retry-task"))
            assertEquals(DurableWorkState.ENQUEUED, paused.state)
            assertEquals(1, paused.attempt)
            retryDue = assertNotNull(paused.nextAttemptAt)
            assertEquals(retryDue, assertNotNull(taskOf(first, "retry-task")).dueAtMs)
            assertEquals("boom", paused.lastError)
        } finally {
            backend1.close()
        }
        first.close()

        // Restart well before the deadline: the work must not be attempted early.
        val second = reopenTestDatabase(path, BundledSQLiteDriver())
        val secondHost = RecordingHost { WorkerResult.Success("recovered") }
        val backend2 = start(second, clock, secondHost)
        try {
            assertTrue(!awaitConditionOrFalse(400L) { secondHost.countOf("retry-task") > 0 },
                "a restart must not bypass the persisted retry deadline")
            assertEquals(1, assertNotNull(metaOf(second, "retry-task")).attempt)
            assertEquals(retryDue, assertNotNull(taskOf(second, "retry-task")).dueAtMs)

            clock.now = retryDue
            awaitCondition(description = "the retry to run at its deadline") {
                secondHost.countOf("retry-task") == 1
            }
            awaitCondition(description = "the retry to succeed") {
                metaOf(second, "retry-task")?.state == DurableWorkState.SUCCEEDED
            }
            val executions = second.useReaderConnection { SchedulerStore.executions(it, 10) }
                .filter { it.workId == "retry-task" }
            assertEquals(2, executions.size)
            assertTrue(executions.all { it.status == ExecutionDbStatus.FAILED || it.status == ExecutionDbStatus.SUCCEEDED })
        } finally {
            backend2.close()
            second.close()
        }
    }

    @Test
    fun `the retry ceiling terminates the work as failed`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("retry-terminal", BundledSQLiteDriver())
        val host = RecordingHost { WorkerResult.Failure("permanent") }
        val backend = start(db, clock, host)
        try {
            backend.enqueue(
                oneTime("fail", constraints = Constraints(maxRetries = 0))
            ).receipt()
            awaitCondition(description = "the failure to be terminal") {
                metaOf(db, "fail")?.state == DurableWorkState.FAILED
            }
            assertEquals(1, host.countOf("fail"))
            assertNull(taskOf(db, "fail"))
            assertEquals("permanent", assertNotNull(metaOf(db, "fail")).lastError)
        } finally {
            backend.close()
            db.close()
        }
    }

    private suspend fun seedPeriodic(
        path: String,
        clock: MutableClock,
        id: String,
        interval: Long,
        policy: DurableMissedRunPolicy,
        tags: List<String> = emptyList()
    ) {
        val db = reopenTestDatabase(path, BundledSQLiteDriver())
        val engine = RoomSchedulerEngine(
            db, clock, ownerId = "seed", leaseDurationMs = 1_000L, ownerLeaseDurationMs = 2_000L
        )
        try {
            engine.initializeSchema(SchedulerSchema.LEGACY_SCHEDULER_TABLE, clock.now)
            engine.acquireOwner(clock.now)
            val payload = DurableWorkPayload(
                workId = id,
                workerKey = "worker",
                trigger = DurableTrigger.Periodic(intervalMs = interval, initialDelayMs = 0),
                tags = tags,
                missedRunPolicy = policy,
                createdAtEpochMillis = clock.now,
                updatedAtEpochMillis = clock.now
            )
            engine.register(
                payload, DurablePayloadCodec.encode(payload), clock.now, ExistingPolicy.REPLACE, clock.now
            )
            engine.releaseOwner()
        } finally {
            engine.close()
            db.close()
        }
    }

    @Test
    fun `missed periodic occurrences are skipped by default and replayed when opted in`() = runBlockingCompat {
        val interval = 900_000L
        val clock = MutableClock(1_000_000L)
        val pathSkip = newTestDatabasePath("periodic-skip")
        seedPeriodic(pathSkip, clock, "skip", interval, DurableMissedRunPolicy())
        val originalDue = clock.now
        clock.now = originalDue + interval * 2

        val reopened = reopenTestDatabase(pathSkip, BundledSQLiteDriver())
        val secondHost = RecordingHost()
        val secondSkip = start(reopened, clock, secondHost)
        try {
            assertTrue(!awaitConditionOrFalse(400L) { secondHost.countOf("skip") > 0 },
                "the default missed-run policy skips the missed occurrences")
            val rescheduled = assertNotNull(taskOf(reopened, "skip"))
            assertEquals(originalDue + interval * 3, rescheduled.dueAtMs)
        } finally {
            secondSkip.close()
            reopened.close()
        }

        // REPLAY_ALL replays the missed occurrences up to the bound.
        val replayClock = MutableClock(1_000_000L)
        val replayPath = newTestDatabasePath("periodic-replay")
        val replayPolicy = DurableMissedRunPolicy(kind = MissedRunPolicy.Kind.REPLAY_ALL.name, maxOccurrences = 2)
        seedPeriodic(replayPath, replayClock, "replay", interval, replayPolicy)
        replayClock.now = replayClock.now + interval * 2

        val replayReopened = reopenTestDatabase(replayPath, BundledSQLiteDriver())
        val replayHost = RecordingHost()
        val replayBackend = start(replayReopened, replayClock, replayHost, fastConfig(replayClock))
        try {
            awaitCondition(description = "the bounded replay to run twice") {
                replayHost.countOf("replay") == 2
            }
            assertTrue(!awaitConditionOrFalse(400L) { replayHost.countOf("replay") > 2 },
                "the replay is bounded by maxOccurrences")
        } finally {
            replayBackend.close()
            replayReopened.close()
        }
    }

    @Test
    fun `UPDATE of a periodic retry preserves retry and replay metadata`() = runBlockingCompat {
        val interval = 900_000L
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("update-retry")
        val replayPolicy = DurableMissedRunPolicy(
            kind = MissedRunPolicy.Kind.REPLAY_ALL.name,
            maxOccurrences = 2
        )
        seedPeriodic(path, clock, "retry-update", interval, replayPolicy, tags = listOf("old"))
        clock.now += interval * 2

        val db = reopenTestDatabase(path, BundledSQLiteDriver())
        var calls = 0
        val host = RecordingHost {
            calls += 1
            when (calls) {
                1 -> WorkerResult.Success("replay")
                2 -> WorkerResult.Failure("boom")
                else -> WorkerResult.Success("retry")
            }
        }
        val backend = start(
            db, clock, host,
            fastConfig(clock, defaultMissedRunPolicy = replayPolicy, pollingIntervalMs = 20L)
        )
        try {
            awaitCondition(description = "the periodic task to fail into a retry") {
                val meta = metaOf(db, "retry-update")
                calls == 2 &&
                    meta?.state == DurableWorkState.ENQUEUED &&
                    meta.attempt == 1 &&
                    meta.nextAttemptAt != null &&
                    meta.lastError == "boom"
            }
            val beforeTask = assertNotNull(taskOf(db, "retry-update"))
            val beforeMeta = assertNotNull(metaOf(db, "retry-update"))
            val retryDue = assertNotNull(beforeMeta.nextAttemptAt)
            assertEquals(1, beforeMeta.replayRemaining)
            assertEquals(1, beforeMeta.replayOccurrence)
            assertEquals(retryDue, beforeTask.dueAtMs)
            assertEquals(setOf("old"), db.useReaderConnection { SchedulerStore.tagsOf(it, "retry-update") })

            // A stale payload version must be repaired by the request-owned metadata update.
            db.schedulerWrite { connection ->
                connection.updateCount(
                    "UPDATE ${SchedulerSchema.META_TABLE} SET payload_version = 0 WHERE work_id = ?",
                    "retry-update"
                )
            }

            backend.enqueue(
                periodic(
                    "retry-update",
                    workerKey = "worker-updated",
                    intervalMillis = interval,
                    initialDelayMillis = 50_000,
                    inputJson = "updated",
                    policy = ExistingPolicy.UPDATE,
                    tags = setOf("new"),
                    isIdempotent = false
                )
            ).receipt()

            val afterTask = assertNotNull(taskOf(db, "retry-update"))
            val afterMeta = assertNotNull(metaOf(db, "retry-update"))
            val updatedPayload = DurablePayloadCodec.decode(afterTask.payloadJson)
            assertEquals(beforeTask.dueAtMs, afterTask.dueAtMs, "UPDATE moved the retry deadline in the scheduler row")
            assertEquals(retryDue, afterMeta.nextAttemptAt, "UPDATE cleared the absolute retry deadline")
            assertEquals(1, afterMeta.attempt, "UPDATE reset the attempt counter")
            assertEquals("boom", afterMeta.lastError, "UPDATE cleared the last error")
            assertEquals(1, afterMeta.replayRemaining, "UPDATE reset replay_remaining")
            assertEquals(1, afterMeta.replayOccurrence, "UPDATE reset replay_occurrence")
            assertEquals(DurableWorkState.ENQUEUED, afterMeta.state)
            assertEquals(DurablePayloadCodec.CURRENT_SCHEMA_VERSION, afterMeta.payloadVersion)
            assertEquals("worker-updated", afterMeta.workerKey)
            assertTrue(!afterMeta.isIdempotent)
            assertEquals("worker-updated", updatedPayload.workerKey)
            assertTrue(!updatedPayload.isIdempotent)
            assertEquals("updated", updatedPayload.inputJson)
            assertEquals(setOf("new"), db.useReaderConnection { SchedulerStore.tagsOf(it, "retry-update") })

            // A repeated UPDATE must not accumulate side effects or damage runtime metadata.
            backend.enqueue(
                periodic(
                    "retry-update",
                    workerKey = "worker-updated-2",
                    intervalMillis = interval,
                    initialDelayMillis = 10_000,
                    inputJson = "updated-2",
                    policy = ExistingPolicy.UPDATE,
                    tags = setOf("new", "extra"),
                    isIdempotent = false
                )
            ).receipt()
            val secondTask = assertNotNull(taskOf(db, "retry-update"))
            val secondMeta = assertNotNull(metaOf(db, "retry-update"))
            assertEquals(beforeTask.dueAtMs, secondTask.dueAtMs)
            assertEquals(retryDue, secondMeta.nextAttemptAt)
            assertEquals(1, secondMeta.attempt)
            assertEquals("boom", secondMeta.lastError)
            assertEquals(1, secondMeta.replayRemaining)
            assertEquals(1, secondMeta.replayOccurrence)
            assertEquals("worker-updated-2", secondMeta.workerKey)
            assertEquals(setOf("new", "extra"), db.useReaderConnection { SchedulerStore.tagsOf(it, "retry-update") })
            assertEquals("updated-2", DurablePayloadCodec.decode(secondTask.payloadJson).inputJson)

            // Advancing past the retry deadline and the period must run the retry once, not
            // reinterpret it as missed periodic occurrences.
            clock.now = retryDue + interval * 2
            awaitCondition(description = "the pending retry to execute once") {
                calls == 3 && metaOf(db, "retry-update")?.lastError == null
            }
            assertEquals(1, host.requests.last().attempt, "the retried run must keep its attempt number")
            assertTrue(
                !awaitConditionOrFalse(300L) { calls > 3 },
                "the pending retry must not be replayed as missed periodic occurrences"
            )
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `UPDATE of a chain preserves checkpoint output for the resumed stage`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("chain-update", BundledSQLiteDriver())
        var stageBCalls = 0
        val host = RecordingHost { request ->
            when (request.workerKey) {
                "chain-a" -> WorkerResult.Success(
                    "stage-a",
                    buildJsonObject { put("from", "stage-a") }
                )
                else -> {
                    stageBCalls += 1
                    if (stageBCalls == 1) WorkerResult.Failure("stage-b-boom")
                    else WorkerResult.Success("stage-b-done")
                }
            }
        }
        val backend = start(db, clock, host)
        try {
            backend.enqueueChain(
                BackendChainRequest(
                    id = "chain-update",
                    steps = listOf(
                        listOf(TaskRequest("chain-a")),
                        listOf(
                            TaskRequest(
                                "chain-b",
                                inputJson = """{"base":"original"}""",
                                mergeOutputFromPreviousStep = true
                            )
                        )
                    )
                )
            ).receipt()

            awaitCondition(description = "the chain to fail after committing its first stage") {
                val meta = metaOf(db, "chain-update")
                stageBCalls == 1 &&
                    meta?.state == DurableWorkState.ENQUEUED &&
                    meta.attempt == 1 &&
                    meta.completedStepIndex == 1 &&
                    meta.chainOutput != null &&
                    meta.nextAttemptAt != null
            }
            val beforeTask = assertNotNull(taskOf(db, "chain-update"))
            val beforeMeta = assertNotNull(metaOf(db, "chain-update"))
            val retryDue = assertNotNull(beforeMeta.nextAttemptAt)
            val confirmedOutput = assertNotNull(beforeMeta.chainOutput)
            assertEquals(retryDue, beforeTask.dueAtMs)
            assertTrue(confirmedOutput.contains("stage-a"), "the first stage output was not checkpointed")

            backend.enqueueChain(
                BackendChainRequest(
                    id = "chain-update",
                    steps = listOf(
                        listOf(TaskRequest("chain-a-updated")),
                        listOf(
                            TaskRequest(
                                "chain-b",
                                inputJson = """{"base":"updated"}""",
                                mergeOutputFromPreviousStep = true
                            )
                        )
                    ),
                    policy = ExistingPolicy.UPDATE
                )
            ).receipt()

            val afterTask = assertNotNull(taskOf(db, "chain-update"))
            val afterMeta = assertNotNull(metaOf(db, "chain-update"))
            assertEquals(beforeTask.dueAtMs, afterTask.dueAtMs, "UPDATE moved the retry deadline")
            assertEquals(retryDue, afterMeta.nextAttemptAt, "UPDATE cleared the retry deadline")
            assertEquals(1, afterMeta.attempt, "UPDATE reset the attempt")
            assertEquals(1, afterMeta.completedStepIndex, "UPDATE changed the confirmed checkpoint")
            assertEquals(confirmedOutput, afterMeta.chainOutput, "UPDATE erased the confirmed chain output")
            assertEquals("chain-a-updated", afterMeta.workerKey, "UPDATE did not refresh worker_key")

            clock.now = retryDue
            awaitCondition(description = "the updated chain to resume and finish") {
                stageBCalls == 2 && metaOf(db, "chain-update")?.state == DurableWorkState.SUCCEEDED
            }
            val resumed = host.requests.last { it.workerKey == "chain-b" }
            val input = assertNotNull(resumed.inputJson)
            assertTrue(
                input.contains("\"from\":\"stage-a\""),
                "the resumed stage lost the confirmed output: $input"
            )
            assertTrue(
                input.contains("\"base\":\"updated\""),
                "the resumed stage did not use the updated payload input: $input"
            )
            assertEquals(2, assertNotNull(metaOf(db, "chain-update")).completedStepIndex)
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `graceful close reports an owner lease release failure and still stops local work`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("close-release-failure", BundledSQLiteDriver())
        val host = RecordingHost()
        val hooks = EngineHooks()
        val backend = start(db, clock, host, fastConfig(clock, pollingIntervalMs = 20L), hooks)
        var releaseAttempts = 0
        val releaseFailure = IllegalStateException("could not release owner lease")
        try {
            backend.enqueue(oneTime("pending", delayMillis = 50_000)).receipt()
            assertNotNull(ownerLeaseOf(db))

            hooks.beforeReleaseOwner = {
                releaseAttempts += 1
                throw releaseFailure
            }
            val thrown = assertFailsWith<IllegalStateException> { backend.close() }
            assertEquals(
                "could not release owner lease",
                thrown.message,
                "close must report the owner release failure"
            )
            assertEquals(1, releaseAttempts)
            assertNotNull(ownerLeaseOf(db), "a failed release must leave the owner row in place")

            val rejected = assertIs<BackendResult.Rejected>(backend.enqueue(oneTime("after-close")))
            assertEquals(RejectionReason.BACKEND_NOT_READY, rejected.reason)
            assertFailsWith<IllegalStateException> { backend.start(backendContext(host)) }

            clock.now += 100_000
            assertTrue(
                !awaitConditionOrFalse(250L) { host.countOf("pending") > 0 },
                "polling must stop even when releasing the owner lease fails"
            )

            backend.close()
            assertEquals(1, releaseAttempts, "close must not retry a failed owner release")
            assertNotNull(ownerLeaseOf(db), "a repeated close must not retry the failed release")

            db.noteDao().put(dev.brewkits.kmpworkmanager.durable.room.testing.TestNote("n1", "alive"))
            assertEquals("alive", db.noteDao().find("n1")?.body)
        } finally {
            hooks.beforeReleaseOwner = null
            runCatching { backend.close() }
            db.close()
        }
    }

    @Test
    fun `startup failure keeps the primary error and suppresses a cleanup failure`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("startup-release-failure")
        seedPeriodic(path, clock, "startup-work", 900_000L, DurableMissedRunPolicy())
        val db = reopenTestDatabase(path, BundledSQLiteDriver())
        val hooks = EngineHooks()
        val startupFailure = IllegalStateException("startup failed")
        val releaseFailure = IllegalStateException("could not release owner lease")
        hooks.beforeReleaseOwner = { throw releaseFailure }
        val failingHost = object : BackendExecutionHost {
            override suspend fun execute(request: BackendExecutionRequest): WorkerResult =
                error("execution is not expected during startup")

            override fun supports(workerKey: String): Boolean = throw startupFailure
        }
        val backend = RoomDurableBackend(db, fastConfig(clock), hooks)
        try {
            val thrown = assertFailsWith<IllegalStateException> {
                backend.start(
                    BackendContext(
                        executionHost = failingHost,
                        logger = BackendLogger { _, _, _, _ -> },
                        configuration = BackendConfiguration()
                    )
                )
            }
            assertTrue(thrown === startupFailure, "the startup failure must stay primary")
            assertEquals(1, thrown.suppressedExceptions.size)
            val suppressed = thrown.suppressedExceptions.single()
            assertTrue(suppressed is IllegalStateException)
            assertEquals("could not release owner lease", suppressed.message)
            assertNotNull(ownerLeaseOf(db), "a failed cleanup must leave the owner row for expiry")
            assertFailsWith<IllegalStateException> { backend.start(backendContext(RecordingHost())) }

            db.noteDao().put(dev.brewkits.kmpworkmanager.durable.room.testing.TestNote("n1", "alive"))
            assertEquals("alive", db.noteDao().find("n1")?.body)
        } finally {
            db.close()
        }
    }

    @Test
    fun `close leaves the database open and committed work intact and a reopen runs it`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("close-reopen")
        val db = reopenTestDatabase(path, BundledSQLiteDriver())
        val host = RecordingHost()
        val backend = start(db, clock, host)
        backend.enqueue(oneTime("persist", delayMillis = 50_000)).receipt()
        backend.close()

        // The database is still usable and no work was deleted.
        db.noteDao().put(dev.brewkits.kmpworkmanager.durable.room.testing.TestNote("n1", "alive"))
        assertEquals("alive", db.noteDao().find("n1")?.body)
        assertNotNull(taskOf(db, "persist"))
        val ownerRows = db.schedulerWrite { connection ->
            connection.scalarLong("SELECT count(*) FROM ${SchedulerSchema.OWNER_TABLE}") ?: 0
        }
        assertEquals(0L, ownerRows, "a clean close releases the owner lease")
        db.close()

        val reopened = reopenTestDatabase(path, BundledSQLiteDriver())
        val secondHost = RecordingHost()
        val secondBackend = start(reopened, clock, secondHost)
        try {
            clock.advance(50_000L)
            awaitCondition(description = "the persisted work to run after reopen") {
                secondHost.countOf("persist") == 1
            }
        } finally {
            secondBackend.close()
            reopened.close()
        }
    }

    @Test
    fun `close with a worker that outlives shutdown keeps the owner lease and fences the late worker`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("close-blocked-worker")
        val db1 = reopenTestDatabase(path, BundledSQLiteDriver())
        val workerStarted = CompletableDeferred<Unit>()
        val releaseWorker = CompletableDeferred<Unit>()
        val workerFinished = CompletableDeferred<Unit>()
        val firstHost = RecordingHost {
            workerStarted.complete(Unit)
            withContext(NonCancellable) { releaseWorker.await() }
            workerFinished.complete(Unit)
            WorkerResult.Success("late-first")
        }
        val config = fastConfig(
            clock,
            pollingIntervalMs = 20L,
            heartbeatIntervalMs = 20L,
            missedHeartbeatsLimit = 4,
            ownerLeaseDurationMs = 60_000L,
            shutdownMaxWaitMs = 100L
        )
        val backend1 = RoomDurableBackend(db1, config)
        val db2 = reopenTestDatabase(path, BundledSQLiteDriver())
        try {
            backend1.start(backendContext(firstHost))
            backend1.enqueue(oneTime("blocked")).receipt()
            workerStarted.await()
            val firstExecutionId = assertNotNull(
                db1.useReaderConnection { SchedulerStore.executions(it, 10) }
                    .singleOrNull { it.workId == "blocked" && it.status == ExecutionDbStatus.RUNNING }
            ).executionId

            backend1.close()
            assertTrue(!workerFinished.isCompleted, "close must not wait forever for a non-cooperative worker")
            val leaseAtClose = assertNotNull(
                ownerLeaseOf(db1),
                "a timed-out close must leave the owner lease in the database"
            )

            // The closed backend must stop renewing the owner lease.
            clock.advance(30_000L)
            val renewed = awaitConditionOrFalse(300L) { ownerLeaseOf(db1) != leaseAtClose }
            assertTrue(!renewed, "the closed backend must not keep heartbeating the owner lease")

            // Before the lease expires another backend is refused.
            val refused = RoomDurableBackend(db2, config)
            assertFailsWith<DurableOwnershipException> { refused.start(backendContext(RecordingHost())) }

            // Natural expiry allows takeover; recovery replays the expired claim.
            clock.advance(30_001L)
            val secondHost = RecordingHost()
            val backend2 = RoomDurableBackend(db2, config)
            backend2.start(backendContext(secondHost))
            try {
                awaitCondition(description = "the new owner to recover and run the blocked work") {
                    secondHost.countOf("blocked") == 1 &&
                        metaOf(db1, "blocked")?.state == DurableWorkState.SUCCEEDED
                }

                releaseWorker.complete(Unit)
                workerFinished.await()
                val changedAfterTakeover = awaitConditionOrFalse(300L) {
                    metaOf(db1, "blocked")?.state != DurableWorkState.SUCCEEDED
                }
                assertTrue(!changedAfterTakeover, "the late worker must not mutate committed state")

                val firstExecution = assertNotNull(
                    db1.useReaderConnection { SchedulerStore.executionRow(it, firstExecutionId) }
                )
                assertTrue(
                    firstExecution.status != ExecutionDbStatus.SUCCEEDED,
                    "the fenced late worker result must not be recorded as success: $firstExecution"
                )
                assertTrue(
                    firstExecution.message != "late-first" && firstExecution.outputJson != "late-first",
                    "the fenced late worker result must not be persisted: $firstExecution"
                )
            } finally {
                backend2.close()
            }
        } finally {
            releaseWorker.complete(Unit)
            backend1.close()
            db2.close()
            db1.close()
        }
    }

    @Test
    fun `a second start on an active backend is rejected without resetting ownership`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("second-start", BundledSQLiteDriver())
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val host = RecordingHost {
            started.complete(Unit)
            gate.await()
            WorkerResult.Success("done")
        }
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("active")).receipt()
            started.await()
            val ownerBefore = assertNotNull(ownerLeaseOf(db))

            val failure = assertFailsWith<IllegalStateException> {
                backend.start(backendContext(RecordingHost()))
            }
            assertTrue(
                failure.message.orEmpty().contains("already started"),
                "unexpected start failure: ${failure.message}"
            )
            assertEquals(ownerBefore, ownerLeaseOf(db), "a rejected start must not reset ownership")

            gate.complete(Unit)
            awaitCondition(description = "the active work to finish once") {
                metaOf(db, "active")?.state == DurableWorkState.SUCCEEDED
            }
            assertEquals(1, host.countOf("active"), "a duplicate poll loop must not run the work twice")
        } finally {
            gate.complete(Unit)
            backend.close()
            db.close()
        }
    }

    @Test
    fun `start after close is rejected and repeated close is idempotent`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("start-after-close", BundledSQLiteDriver())
        val host = RecordingHost()
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("later", delayMillis = 50_000)).receipt()
            backend.close()
            backend.close()

            assertNull(ownerLeaseOf(db), "a clean close releases the owner lease")
            val failure = assertFailsWith<IllegalStateException> {
                backend.start(backendContext(RecordingHost()))
            }
            assertTrue(
                failure.message.orEmpty().contains("closed"),
                "unexpected start failure: ${failure.message}"
            )
            assertNull(ownerLeaseOf(db), "a rejected restart must not acquire ownership")
            assertEquals(0, host.requests.size)

            val rejected = assertIs<BackendResult.Rejected>(backend.enqueue(oneTime("after-close")))
            assertEquals(RejectionReason.BACKEND_NOT_READY, rejected.reason)

            // The caller-owned database remains open and usable.
            db.noteDao().put(dev.brewkits.kmpworkmanager.durable.room.testing.TestNote("n1", "alive"))
            assertEquals("alive", db.noteDao().find("n1")?.body)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a long-running worker keeps the owner lease alive across the clock`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("long-worker-lease", BundledSQLiteDriver())
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val host = RecordingHost {
            started.complete(Unit)
            gate.await()
            WorkerResult.Success("done")
        }
        val backend = start(
            db, clock, host,
            fastConfig(clock, pollingIntervalMs = 100L, heartbeatIntervalMs = 20L, ownerLeaseDurationMs = 150L)
        )
        try {
            backend.enqueue(oneTime("long")).receipt()
            started.await()
            // A worker that runs longer than the owner lease must not let the lease expire:
            // the heartbeat/poll loop renews it while the worker is running.
            clock.advance(1_500L)
            awaitCondition(description = "the owner lease to be renewed while the worker runs") {
                val owner = db.schedulerWrite { connection ->
                    connection.scalarLong(
                        "SELECT lease_expires_at_ms FROM ${SchedulerSchema.OWNER_TABLE} WHERE id = 1"
                    ) ?: 0L
                }
                owner > clock.now
            }
            gate.complete(Unit)
            awaitCondition(description = "the long-running work to succeed") {
                metaOf(db, "long")?.state == DurableWorkState.SUCCEEDED
            }
        } finally {
            gate.complete(Unit)
            backend.close()
            db.close()
        }
    }

    @Test
    fun `a second live owner is refused and does not split work`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("second-owner")
        val db1 = reopenTestDatabase(path, BundledSQLiteDriver())
        val host1 = RecordingHost()
        val backend1 = start(db1, clock, host1)
        val db2 = reopenTestDatabase(path, BundledSQLiteDriver())
        try {
            val backend2 = RoomDurableBackend(db2, fastConfig(clock))
            val refusal = assertFailsWith<DurableOwnershipException> {
                backend2.start(backendContext(RecordingHost()))
            }
            assertEquals("owner", refusal.ownerId.substringBefore("-"))

            backend1.enqueue(oneTime("owned")).receipt()
            awaitCondition(description = "the owner to run the work") { host1.countOf("owned") == 1 }
        } finally {
            backend1.close()
            db2.close()
            db1.close()
        }
    }

    @Test
    fun `an expired owner lease allows takeover and fences the stale engine`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("owner-takeover")
        val db1 = reopenTestDatabase(path, BundledSQLiteDriver())
        val host1 = RecordingHost()
        val quietConfig = fastConfig(clock, pollingIntervalMs = 60_000L, ownerLeaseDurationMs = 2_000L)
        val activeConfig = fastConfig(clock, pollingIntervalMs = 20L, ownerLeaseDurationMs = 2_000L)
        val backend1 = start(db1, clock, host1, quietConfig)
        val db2 = reopenTestDatabase(path, BundledSQLiteDriver())
        val host2 = RecordingHost()
        try {
            backend1.enqueue(oneTime("work", delayMillis = 50_000)).receipt()
            val refused = RoomDurableBackend(db2, activeConfig)
            assertFailsWith<DurableOwnershipException> { refused.start(backendContext(host2)) }

            clock.advance(2_001L)
            val backend2 = RoomDurableBackend(db2, activeConfig)
            backend2.start(backendContext(host2))

            // The stale engine refuses to admit new work once its lease is gone.
            val stale = backend1.enqueue(oneTime("after-takeover"))
            assertIs<BackendResult.Rejected>(stale)
            assertEquals(RejectionReason.BACKEND_NOT_READY, stale.reason)

            // The new owner takes over the pending work.
            clock.advance(50_000L)
            awaitCondition(description = "the new owner to run the pending work") {
                host2.countOf("work") == 1
            }
            assertEquals(0, host1.countOf("work"))
            backend2.close()
        } finally {
            backend1.close()
            db2.close()
            db1.close()
        }
    }

    @Test
    fun `storage failures fail visibly and never report a success`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("storage-failure", BundledSQLiteDriver())
        val host = RecordingHost()
        // The poll loop is quiet so the host's deliberate database close cannot race a
        // concurrent native statement (a host closes the database after the backend stops).
        val backend = start(db, clock, host, fastConfig(clock, pollingIntervalMs = 60_000L))
        try {
            db.close()
            val failure = backend.enqueue(oneTime("after-close"))
            assertIs<BackendResult.Failure>(failure)
            assertIs<BackendResult.Failure>(backend.cancel("after-close"))
            assertIs<BackendResult.Failure>(backend.queryTasks(BackendTaskQuery()))

            val closeFailure = assertFailsWith<IllegalStateException> { backend.close() }
            assertTrue(
                closeFailure.message.orEmpty().contains("closed", ignoreCase = true),
                "close must report the owner release failure: ${closeFailure.message}"
            )
            backend.close()
        } finally {
            runCatching { backend.close() }
        }

        // A corrupt database fails startup loudly.
        val corrupt = File(newTestDatabasePath("corrupt"))
        corrupt.writeBytes(byteArrayOf(0x13, 0x37, 0x00, 0x42, 0x11, 0x22))
        val failing = runCatching {
            val dbCorrupt = reopenTestDatabase(corrupt.absolutePath, BundledSQLiteDriver())
            try {
                RoomDurableBackend(dbCorrupt, fastConfig(clock)).also {
                    it.start(backendContext(RecordingHost()))
                }
            } finally {
                dbCorrupt.close()
            }
        }
        assertTrue(failing.isFailure, "a corrupt database must fail startup loudly")
    }

    @Test
    fun `unresolved work is quarantined and reported, never executed`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("unresolved")
        val db = reopenTestDatabase(path, BundledSQLiteDriver())
        val host = RecordingHost(supported = setOf("worker"))
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("ghost", workerKey = "ghost", delayMillis = 30_000)).receipt()
        } finally {
            backend.close()
            db.close()
        }

        val reopened = reopenTestDatabase(path, BundledSQLiteDriver())
        val secondHost = RecordingHost(supported = setOf("worker"))
        val secondBackend = start(reopened, clock, secondHost)
        try {
            val unresolved = secondBackend.unresolvedWork()
            assertTrue(unresolved.any { it.workId == "ghost" }, "the renamed worker must be reported: $unresolved")
            assertNull(taskOf(reopened, "ghost"))
            assertEquals(DurableWorkState.UNRESOLVED, assertNotNull(metaOf(reopened, "ghost")).state)
            clock.advance(60_000L)
            assertTrue(!awaitConditionOrFalse(300L) { secondHost.countOf("ghost") > 0 })
        } finally {
            secondBackend.close()
            reopened.close()
        }
    }

    @Test
    fun `a deadline that passes while the engine is down is skipped, not executed`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val path = newTestDatabasePath("deadline")
        val db = reopenTestDatabase(path, BundledSQLiteDriver())
        val firstHost = RecordingHost()
        val backend = start(db, clock, firstHost, fastConfig(clock, pollingIntervalMs = 60_000L))
        backend.enqueue(
            oneTime("stale", delayMillis = 1_000, constraints = Constraints()).copy(
                deadlineEpochMillis = clock.now + 500
            )
        ).receipt()
        backend.close()
        db.close()

        clock.advance(2_000L)
        val reopened = reopenTestDatabase(path, BundledSQLiteDriver())
        val secondHost = RecordingHost()
        val secondBackend = start(reopened, clock, secondHost)
        try {
            awaitCondition(description = "the stale work to be skipped") {
                metaOf(reopened, "stale")?.state == DurableWorkState.CANCELLED
            }
            assertEquals(0, secondHost.countOf("stale"))
            assertNull(taskOf(reopened, "stale"))
        } finally {
            secondBackend.close()
            reopened.close()
        }
    }

    @Test
    fun `query observation and history expose the persisted state`() = runBlockingCompat {
        val clock = MutableClock(1_000_000L)
        val db = openTestDatabase("query", BundledSQLiteDriver())
        val host = RecordingHost()
        val backend = start(db, clock, host)
        try {
            backend.enqueue(oneTime("tagged", tags = setOf("group"), delayMillis = 60_000)).receipt()
            backend.enqueue(oneTime("other", delayMillis = 120_000)).receipt()

            val byTag = backend.queryTasks(BackendTaskQuery(tags = setOf("group"))).valueOrError()
            assertEquals(listOf("tagged"), byTag.map { it.id })
            val byWorker = backend.queryTasks(BackendTaskQuery(workerKeys = setOf("missing"))).valueOrError()
            assertTrue(byWorker.isEmpty())

            clock.advance(60_000L)
            awaitCondition(description = "the work to finish") {
                metaOf(db, "tagged")?.state == DurableWorkState.SUCCEEDED
            }
            val history = backend.getExecutionHistory(10).valueOrError()
            assertTrue(history.any { it.chainId == "tagged" && it.status == ExecutionStatus.SUCCESS })
            backend.clearExecutionHistory().valueOrError()
            assertTrue(backend.getExecutionHistory(10).valueOrError().isEmpty())

            val observed = backend.observeTaskState("tagged").valueOrError()
            val first = observed.first()
            assertTrue(first is dev.brewkits.kmpworkmanager.background.domain.TaskState.Succeeded)

            val exported = backend.exportMetadata()
            assertTrue(exported.contains("\"workId\":\"tagged\""))
            val purged = backend.purgeTerminalHistory(Long.MAX_VALUE)
            assertEquals(1, purged)
            assertNull(metaOf(db, "tagged"))
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `a legacy db-scheduler database migrates and runs its persisted work`() = runBlockingCompat {
        val now = 1_000_000L
        val clock = MutableClock(now)
        val db = openTestDatabase("legacy-backend", BundledSQLiteDriver())
        val legacyTime = now - 1_000
        try {
            db.schedulerWrite { connection ->
                connection.execSql(LEGACY_SCHEDULER_DDL)
                connection.execSql(SchedulerSchema.metaDdlV1())
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN next_attempt_at integer")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_remaining integer not null default 0")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_occurrence integer not null default 0")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN chain_output text")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN running_step_index integer")
                connection.execSql(SchedulerSchema.tagDdl())
                connection.execSql(SchedulerSchema.quarantineDdl())
                connection.execSql(SchedulerSchema.schemaDdl())
                connection.execSql("INSERT INTO ${SchedulerSchema.SCHEMA_TABLE} (id, version) VALUES (1, 3)")

                suspend fun task(
                    id: String,
                    payload: DurableWorkPayload,
                    picked: Boolean,
                    version: Long,
                    taskName: String = SchedulerSchema.LEGACY_WORK_TASK
                ) {
                    connection.updateCount(
                        "INSERT INTO ${SchedulerSchema.LEGACY_SCHEDULER_TABLE} " +
                            "(task_name, task_instance, task_data, execution_time, picked, version) VALUES (?, ?, ?, ?, ?, ?)",
                        taskName, id, DurablePayloadCodec.encode(payload).encodeToByteArray(),
                        legacyTime, if (picked) 1 else 0, version
                    )
                }
                suspend fun meta(id: String, state: String, attempt: Int, completed: Int = 0, output: String? = null) {
                    connection.updateCount(
                        "INSERT INTO ${SchedulerSchema.META_TABLE} " +
                            "(work_id, worker_key, payload_version, state, attempt, is_idempotent, " +
                            "created_at, updated_at, completed_step_index, terminal, chain_output, running_step_index) " +
                            "VALUES (?, 'worker', 1, ?, ?, 1, ?, ?, ?, 0, ?, NULL)",
                        id, state, attempt, now, now, completed, output
                    )
                }

                task("legacy-run", legacyPayload("legacy-run", input = "legacy"), picked = false, version = 1)
                meta("legacy-run", "ENQUEUED", 0)

                task("legacy-replay", legacyPayload("legacy-replay", isIdempotent = true), picked = true, version = 5)
                meta("legacy-replay", "RUNNING", 1)

                task("legacy-interrupt", legacyPayload("legacy-interrupt", isIdempotent = false), picked = true, version = 2)
                meta("legacy-interrupt", "RUNNING", 0)

                val chainSteps = listOf(
                    listOf(DurableChainStep(workerKey = "stage-a")),
                    listOf(DurableChainStep(workerKey = "stage-b", inputJson = "{}", mergeOutputFromPreviousStep = true))
                )
                task(
                    "legacy-chain",
                    DurableWorkPayload(
                        workId = "legacy-chain",
                        workerKey = "stage-a",
                        trigger = DurableTrigger.OneTime(0),
                        chainSteps = chainSteps,
                        createdAtEpochMillis = now,
                        updatedAtEpochMillis = now
                    ),
                    picked = false,
                    version = 1
                )
                meta("legacy-chain", "ENQUEUED", 0, completed = 1, output = """{"from":"stage-a"}""")

                task(
                    "foreign-work",
                    legacyPayload("foreign-work"),
                    picked = false,
                    version = 1,
                    taskName = "another-engine-task"
                )
            }
        } finally {
            // The database stays open for the backend.
        }

        val host = RecordingHost(supported = setOf("worker", "stage-a", "stage-b"))
        val backend = start(db, clock, host)
        try {
            awaitCondition(description = "the migrated pending work to run") {
                host.countOf("legacy-run") == 1
            }
            awaitCondition(description = "the expired idempotent claim to replay") {
                host.countOf("legacy-replay") == 1
            }
            awaitCondition(description = "the migrated chain to resume at its checkpoint") {
                host.countOf("legacy-chain") == 1
            }
            assertEquals(0, host.countOf("legacy-interrupt"), "non-idempotent ambiguous work is not replayed")
            assertEquals(
                DurableWorkState.INTERRUPTED,
                assertNotNull(metaOf(db, "legacy-interrupt")).state
            )
            val chainRequest = host.requests.single { it.taskId == "legacy-chain" }
            assertEquals("stage-b", chainRequest.workerKey)
            assertEquals(0, chainRequest.attempt, "a chain stage keeps its own retry counter")
            assertTrue(chainRequest.inputJson.orEmpty().contains("stage-a"),
                "the merged input carries the checkpoint output: ${chainRequest.inputJson}")

            val foreign = db.useReaderConnection { connection ->
                connection.scalarLong(
                    "SELECT count(*) FROM ${SchedulerSchema.LEGACY_SCHEDULER_TABLE} WHERE task_name = ?",
                    "another-engine-task"
                )
            }
            assertEquals(1L, foreign)
        } finally {
            backend.close()
            db.close()
        }
    }

    private fun legacyPayload(
        id: String,
        input: String? = null,
        isIdempotent: Boolean = true
    ): DurableWorkPayload = DurableWorkPayload(
        workId = id,
        workerKey = "worker",
        inputJson = input,
        isIdempotent = isIdempotent,
        trigger = DurableTrigger.OneTime(0),
        createdAtEpochMillis = 1_000_000L,
        updatedAtEpochMillis = 1_000_000L
    )

    companion object {
        private val LEGACY_SCHEDULER_DDL = """
            create table if not exists ${SchedulerSchema.LEGACY_SCHEDULER_TABLE} (
                task_name varchar(100) not null,
                task_instance varchar(100) not null,
                task_data blob,
                execution_time timestamp not null,
                picked boolean not null,
                picked_by varchar(50),
                last_success timestamp,
                last_failure timestamp,
                consecutive_failures int,
                last_heartbeat timestamp,
                version bigint not null,
                priority smallint,
                primary key (task_name, task_instance)
            )
        """.trimIndent()
    }
}

/**
 * Fails a claim attempt so a test can observe a task that stays pending.
 *
 * The engine claims a task as soon as it is due. A test that needs the task to stay pending
 * blocks the claim instead of relying on the timing of the poll loop.
 */
private class ClaimBlockedByTest : RuntimeException("the claim is blocked by the test")
