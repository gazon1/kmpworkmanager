@file:Suppress("TooGenericExceptionCaught", "SwallowedException", "LoopWithTooManyJumpStatements")

package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.RoomDatabase
import androidx.room3.PooledConnection
import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.backend.validateChainPolicy
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The capability table of the Room-backed durable backend.
 *
 * The guarantees are about the single-process first-release deployment model: one engine owner
 * per Room database. A second live owner is refused; a crashed owner is replaced after its
 * owner lease expires. At-least-once execution is explicit; exactly-once is never advertised.
 */
val roomDurableBackendCapabilities: BackendCapabilities = BackendCapabilities(
    setOf(
        CapabilitySupport(
            BackendCapability.ONE_TIME,
            Guarantee.BEST_EFFORT,
            "The registration is committed in one Room transaction before the receipt is returned"
        ),
        CapabilitySupport(
            BackendCapability.PERIODIC,
            Guarantee.BEST_EFFORT,
            "Fixed delay: the next run is one interval after the completion of the previous one"
        ),
        CapabilitySupport(
            BackendCapability.EXACT_TIME,
            Guarantee.BEST_EFFORT,
            "The due time is persisted; a restart does not move it"
        ),
        CapabilitySupport(
            BackendCapability.WINDOWED,
            Guarantee.BEST_EFFORT,
            "The window start is the due time, the window end acts as the deadline"
        ),
        CapabilitySupport(
            BackendCapability.PERIODIC_FLEX,
            Guarantee.BEST_EFFORT,
            "The run is placed in the second half of the flex window of each period"
        ),
        CapabilitySupport(
            BackendCapability.PERSISTENT_SCHEDULE,
            Guarantee.GUARANTEED,
            "The registration, its payload and its next run time survive a restart of the process"
        ),
        CapabilitySupport(
            BackendCapability.PROCESS_DEATH_RECOVERY,
            Guarantee.BEST_EFFORT,
            "A registration that was interrupted is replayed at most once it is claimed again; " +
                "non-idempotent work is reported as interrupted instead of being replayed"
        ),
        CapabilitySupport(
            BackendCapability.TASK_TAGS,
            Guarantee.GUARANTEED,
            "The tags are indexed in the Room database, so a tag cancellation survives a restart"
        ),
        CapabilitySupport(
            BackendCapability.TASK_DEADLINE,
            Guarantee.BEST_EFFORT,
            "Work that is past its deadline is skipped instead of executed"
        ),
        CapabilitySupport(
            BackendCapability.TASK_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels the registration; a work item that is already running is reported as " +
                "currently executing instead of being reported as stopped"
        ),
        CapabilitySupport(
            BackendCapability.ALL_TASK_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels every registration this backend owns"
        ),
        CapabilitySupport(
            BackendCapability.TAG_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels the registrations carrying the tag, through the durable tag index"
        ),
        CapabilitySupport(
            BackendCapability.WORKER_TYPE_CANCELLATION,
            Guarantee.BEST_EFFORT,
            "Cancels the registrations running the worker key, through the durable metadata"
        ),
        CapabilitySupport(
            BackendCapability.TASK_STATE_OBSERVATION,
            Guarantee.BEST_EFFORT,
            "A snapshot of the persisted state"
        ),
        CapabilitySupport(
            BackendCapability.TASK_QUERY,
            Guarantee.BEST_EFFORT,
            "A query over the persisted metadata"
        ),
        CapabilitySupport(
            BackendCapability.EXECUTION_HISTORY,
            Guarantee.BEST_EFFORT,
            "Persisted execution records, pruned by the retention policy"
        ),
        CapabilitySupport(
            BackendCapability.TASK_CHAINS,
            Guarantee.BEST_EFFORT,
            "Steps run in order and the workers of one step run in parallel; the checkpoint " +
                "and output of a chain survive a restart"
        ),
        CapabilitySupport(
            BackendCapability.IMMEDIATE_EXECUTION,
            Guarantee.BEST_EFFORT,
            "A registered task can be started right now without moving its schedule"
        ),
        CapabilitySupport(
            BackendCapability.EXECUTION_OUTCOME_OBSERVATION,
            Guarantee.BEST_EFFORT,
            "The outcome of each execution is persisted in the execution ledger"
        ),
        CapabilitySupport(
            BackendCapability.FOLLOW_UP_SCHEDULING,
            Guarantee.GUARANTEED,
            "Exactly one follow-up execution per identity, started only after the running " +
                "execution has physically exited"
        )
    )
)

/**
 * The Room-backed durable backend for Android and JVM Desktop.
 *
 * The caller owns the [RoomDatabase]: construction, close and Room-managed migrations stay with
 * the application. The scheduler tables are scheduler-owned, created and migrated through Room's
 * public connection/transaction API after the database opens. No Room connection or transaction
 * is held while a worker executes; a claim is detached data and every later write is fenced by
 * owner + version.
 *
 * ```kotlin
 * val backend = RoomDurableBackend(roomDatabase)
 * val runtime = BackendRuntime.create(backend, workerFactory)
 * ```
 */
@Suppress("TooManyFunctions", "LargeClass")
class RoomDurableBackend internal constructor(
    private val database: RoomDatabase,
    private val config: RoomDurableConfig,
    private val hooks: EngineHooks
) : PlatformBackend {

    constructor(
        database: RoomDatabase,
        config: RoomDurableConfig = RoomDurableConfig()
    ) : this(database, config, EngineHooks())

    override val descriptor: BackendDescriptor = BackendDescriptor(
        id = BackendId("room-durable"),
        displayName = "KMP Work Manager Room durable backend",
        spiMajor = BACKEND_SPI_MAJOR
    )

    override val capabilities: BackendCapabilities = roomDurableBackendCapabilities

    private val engine = RoomSchedulerEngine(
        db = database,
        clock = config.clock,
        leaseDurationMs = config.leaseDurationMs,
        ownerLeaseDurationMs = config.ownerLeaseDurationMs
            ?: (config.leaseDurationMs * 2).coerceAtLeast(1_000L),
        executionRetention = config.executionRetention,
        hooks = hooks
    )

    private val backendJob = SupervisorJob()
    private val backendScope = CoroutineScope(
        backendJob + Dispatchers.Default + CoroutineName("kmpworker-room-durable")
    )
    private val semaphore = Semaphore(config.maxConcurrentExecutions.coerceAtLeast(1))
    private val closeMutex = Mutex()

    @Volatile
    private var started = false

    @Volatile
    private var pollJob: Job? = null

    @Volatile
    private var executionHost: BackendExecutionHost? = null

    @Volatile
    private var backendLogger: BackendLogger = BackendLogger { _, _, _, _ -> }

    @Volatile
    private var closed = false

    @Volatile
    private var ready = false

    private var executor: DurableWorkExecutor? = null

    // ── Lifecycle ───────────────────────────────────────────────────────────────────────

    override fun start(context: BackendContext) {
        check(!closed) { "The Room durable backend is closed and cannot be restarted" }
        check(!started) { "The Room durable backend is already started" }
        started = true
        executionHost = context.executionHost
        backendLogger = context.logger
        executor = DurableWorkExecutor(
            runner = { taskId, workerKey, inputJson, attempt ->
                val host = executionHost
                if (host == null) {
                    WorkerResult.Failure("The durable backend is not running")
                } else {
                    host.execute(BackendExecutionRequest(taskId, workerKey, inputJson, attempt))
                }
            },
            clock = config.clock,
            logger = context.logger,
            defaultMaxRetries = config.defaultMaxRetries
        )
        try {
            runBlockingCompat {
                val now = config.clock.nowMillis()
                engine.initializeSchema(config.legacySchedulerTable, now)
                engine.acquireOwner(now)
                recover(context.executionHost, now)
                engine.pruneExecutions()
            }
        } catch (failure: Throwable) {
            try {
                val releaseFailure = runCatching { runBlockingCompat { engine.releaseOwner() } }
                    .exceptionOrNull()
                if (releaseFailure != null && releaseFailure !== failure) {
                    failure.addSuppressed(releaseFailure)
                }
            } finally {
                engine.close()
                closed = true
                executionHost = null
            }
            throw failure
        }
        ready = true
        pollJob = backendScope.launch { pollLoop() }
    }

    override suspend fun close() {
        closeMutex.withLock {
            if (closed) return
            closed = true
            ready = false
            var releaseFailure: Throwable? = null
            try {
                val finishingPoll = pollJob
                finishingPoll?.cancel()
                finishingPoll?.join()
                val running = backendJob.children.filter { it !== finishingPoll }.toList()
                val graceful = if (running.isEmpty()) {
                    true
                } else {
                    withTimeoutOrNull(config.shutdownMaxWaitMs) {
                        running.joinAll()
                        true
                    } ?: false
                }
                if (graceful) {
                    backendJob.cancel()
                    releaseFailure = runCatching { engine.releaseOwner() }
                        .onFailure {
                            log(Logger.Level.WARN, "Could not release the scheduler owner lease", it)
                        }
                        .exceptionOrNull()
                } else {
                    engine.close()
                    running.forEach { it.cancel() }
                    backendJob.cancel()
                    log(
                        Logger.Level.WARN,
                        "The scheduler shutdown timed out with running workers; " +
                            "the owner lease is left to expire instead of being released"
                    )
                }
            } finally {
                backendJob.cancel()
                engine.close()
                executionHost = null
            }
            val failure = releaseFailure
            if (failure != null) throw failure
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun pollLoop() {
        while (currentCoroutineContext().isActive && !closed) {
            try {
                val now = config.clock.nowMillis()
                if (!engine.ensureOwnership(now)) {
                    log(Logger.Level.WARN, "The engine lost the database ownership; polling stopped")
                    break
                }
                // Never block the loop on a full concurrency slot: the loop is also the owner
                // lease renewal path, and a long-running worker must not let the lease expire.
                if (!semaphore.tryAcquire()) {
                    delay(config.pollingIntervalMs)
                    continue
                }
                val poll = try {
                    engine.claimNext(now, config.leaseDurationMs, config.maxExecutionsPerPoll)
                } catch (failure: Throwable) {
                    semaphore.release()
                    throw failure
                }
                if (poll.ownershipLost) {
                    semaphore.release()
                    log(Logger.Level.WARN, "The engine no longer owns the database; polling stopped")
                    break
                }
                val claim = poll.claim
                if (claim == null) {
                    semaphore.release()
                } else if (closed) {
                    semaphore.release()
                    log(Logger.Level.WARN, "The scheduler closed after a claim; the claim lease is recovered")
                    break
                } else {
                    backendScope.launch {
                        try {
                            executeClaim(claim)
                        } finally {
                            semaphore.release()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                log(Logger.Level.WARN, "The scheduler poll failed; the next poll retries", failure)
            }
            delay(config.pollingIntervalMs)
        }
    }

    // ── Registration ────────────────────────────────────────────────────────────────────

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        validateId(request.id, request.workerKey)?.let { return it }
        unsupportedConstraint(request.constraints)?.let { return it }
        invalidFlex(request)?.let { return it }
        periodicDeadline(request)?.let { return it }
        if (request.trigger is TaskTrigger.ContentUri) {
            return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        }
        val now = config.clock.nowMillis()
        val payload = payloadFor(request, now)
        val deadline = deadlineOf(request)
        if (deadline != null && now >= deadline) {
            return BackendResult.Rejected(
                RejectionReason.DEADLINE_ALREADY_PASSED,
                "The deadline of task '${request.id}' has already passed"
            )
        }
        return register(payload, executionTimeFor(payload, now), request.policy)
    }

    override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        validateChainPolicy(request.policy)?.let { return it }
        if (request.id.isBlank() || request.steps.isEmpty() || request.steps.any { it.isEmpty() }) {
            return BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST, "A chain needs an id and non-empty steps"
            )
        }
        request.steps.flatten().forEach { task ->
            unsupportedConstraint(task.constraints ?: Constraints())?.let { return it }
        }
        val now = config.clock.nowMillis()
        val payload = chainPayloadFor(request, now)
        return register(payload, executionTimeFor(payload, now), request.policy)
    }

    private suspend fun register(
        payload: DurableWorkPayload,
        dueAtMs: Long,
        policy: ExistingPolicy
    ): BackendResult<ScheduleReceipt> = try {
        val payloadJson = DurablePayloadCodec.encode(payload)
        when (val result = engine.register(payload, payloadJson, dueAtMs, policy)) {
            is RegistrationResult.Success -> BackendResult.Success(ScheduleReceipt(payload.workId))
            is RegistrationResult.Rejected -> BackendResult.Rejected(result.reason, result.message)
            is RegistrationResult.Unsupported -> BackendResult.Unsupported(result.capability, result.message)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (lost: OwnershipLostException) {
        BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, lost.message)
    } catch (failure: Throwable) {
        BackendResult.Failure(failure)
    }

    // ── Cancellation ────────────────────────────────────────────────────────────────────

    override fun cancel(id: String): BackendResult<Unit> = cancellationResult { cancelWorkItem(id) }

    private inline fun cancellationResult(block: () -> BackendResult<Unit>): BackendResult<Unit> {
        notReady()?.let { return it }
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (lost: OwnershipLostException) {
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, lost.message)
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    private fun cancelWorkItem(id: String): BackendResult<Unit> = when (
        runBlockingCompat { engine.cancel(id, config.clock.nowMillis()) }
    ) {
        CancelOutcome.Cancelled -> BackendResult.Success(Unit)
        CancelOutcome.CurrentlyExecuting -> BackendResult.Rejected(
            RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
            "The work item '$id' is running right now; it was not cancelled."
        )
    }

    private class CancellationSummary(
        val total: Int,
        val cancelled: Int,
        val running: Int,
        val refused: Int,
        val failure: Throwable?
    )

    private fun cancelEach(ids: List<String>): CancellationSummary {
        var cancelled = 0
        var running = 0
        var refused = 0
        var failure: Throwable? = null
        ids.forEach { id ->
            when (val result = cancel(id)) {
                is BackendResult.Success -> cancelled++
                is BackendResult.Rejected ->
                    if (result.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING) running++
                    else refused++
                is BackendResult.Failure -> if (failure == null) failure = result.cause
                else -> Unit
            }
        }
        return CancellationSummary(ids.size, cancelled, running, refused, failure)
    }

    private fun failureOf(summary: CancellationSummary, subject: String): BackendResult.Failure {
        val cause = summary.failure
        return BackendResult.Failure(
            IllegalStateException(
                "${summary.cancelled} of ${summary.total} $subject were cancelled, " +
                    "${summary.running} were running, ${summary.refused} were refused, and the " +
                    "cancellation of the rest failed: $cause"
            ).apply { initCause(cause) },
            retryable = true
        )
    }

    override fun cancelAll(): BackendResult<Unit> = cancellationResult {
        val ids = runBlockingCompat { engine.allTasks().map { it.workId } }
        val summary = cancelEach(ids)
        when {
            summary.failure != null -> failureOf(summary, "work items")
            summary.running > 0 -> BackendResult.Rejected(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                "${summary.running} of ${ids.size} work items were running and were not cancelled."
            )
            summary.refused > 0 -> BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "${summary.refused} of ${ids.size} work items were not cancelled."
            )
            else -> BackendResult.Success(Unit)
        }
    }

    override fun cancelByTag(tag: String): BackendResult<Unit> = cancellationResult {
        val ids = runBlockingCompat {
            engine.read { connection -> SchedulerStore.workIdsByTag(connection, tag) }
        }
        val summary = cancelEach(ids)
        when {
            summary.failure != null -> failureOf(summary, "work items with the tag '$tag'")
            summary.running > 0 -> BackendResult.Rejected(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                "${summary.running} of ${ids.size} work items with the tag '$tag' were running."
            )
            summary.refused > 0 -> BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "${summary.refused} of ${ids.size} work items with the tag '$tag' were not cancelled."
            )
            else -> BackendResult.Success(Unit)
        }
    }

    override fun cancelByWorkerKey(workerKey: String): BackendResult<Unit> = cancellationResult {
        val ids = runBlockingCompat {
            engine.read { connection -> SchedulerStore.workIdsByWorkerKey(connection, workerKey) }
        }
        val summary = cancelEach(ids)
        when {
            summary.failure != null -> failureOf(summary, "work items of '$workerKey'")
            summary.running > 0 -> BackendResult.Rejected(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                "${summary.running} of ${ids.size} work items of '$workerKey' were running."
            )
            summary.refused > 0 -> BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "${summary.refused} of ${ids.size} work items of '$workerKey' were not cancelled."
            )
            else -> BackendResult.Success(Unit)
        }
    }

    // ── Observation, query and history ──────────────────────────────────────────────────

    override fun observeTaskState(id: String): BackendResult<Flow<TaskState>> {
        notReady()?.let { return it }
        return BackendResult.Success(observeState(id))
    }

    private fun observeState(id: String): Flow<TaskState> = flow {
        val deadline = platformEpochMillis() + OBSERVATION_TIMEOUT_MILLIS
        var last: TaskState? = null
        while (true) {
            val state = stateOf(id)
            if (state != last) {
                emit(state)
                last = state
            }
            if (state.kind.isTerminalState() || state == TaskState.Unknown) return@flow
            if (platformEpochMillis() >= deadline) return@flow
            delay(OBSERVATION_POLL_MILLIS)
        }
    }

    override suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>> {
        notReady()?.let { return it }
        return try {
            val rows = engine.read { connection ->
                val meta = SchedulerStore.allMeta(connection)
                val tagMatches: Map<String, Set<String>> = query.tags.associateWith { tag ->
                    SchedulerStore.workIdsByTag(connection, tag).toSet()
                }
                meta.filter { row ->
                    (query.tags.isEmpty() || query.tags.any { row.workId in tagMatches[it].orEmpty() }) &&
                        (query.workerKeys.isEmpty() || query.workerKeys.any { it == row.workerKey }) &&
                        (query.states.isEmpty() || stateKind(row.state) in query.states)
                }.map { QueriedTask(it.workId, stateOfRow(it)) }
            }
            BackendResult.Success(rows)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    override suspend fun getExecutionHistory(limit: Int): BackendResult<List<ExecutionRecord>> {
        notReady()?.let { return it }
        return try {
            val records = engine.executions(limit.coerceAtLeast(0)).map { row ->
                val started = row.startedAtMs
                val ended = row.finishedAtMs ?: started
                ExecutionRecord(
                    id = row.executionId,
                    chainId = row.workId,
                    status = when (row.status) {
                        ExecutionDbStatus.SUCCEEDED -> ExecutionStatus.SUCCESS
                        ExecutionDbStatus.FAILED -> ExecutionStatus.FAILURE
                        ExecutionDbStatus.CANCELLED -> ExecutionStatus.SKIPPED
                        ExecutionDbStatus.SKIPPED -> ExecutionStatus.SKIPPED
                        ExecutionDbStatus.ABANDONED -> ExecutionStatus.ABANDONED
                        ExecutionDbStatus.RUNNING -> ExecutionStatus.FAILURE
                    },
                    startedAtMs = started,
                    endedAtMs = ended,
                    durationMs = (ended - started).coerceAtLeast(0),
                    totalSteps = 1,
                    completedSteps = if (row.status == ExecutionDbStatus.SUCCEEDED) 1 else 0,
                    errorMessage = if (row.status == ExecutionDbStatus.SUCCEEDED) null else row.message,
                    retryCount = row.attempt,
                    platform = config.platformName,
                    workerClassNames = listOf(row.workerKey)
                )
            }
            BackendResult.Success(records)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    override suspend fun clearExecutionHistory(): BackendResult<Unit> {
        notReady()?.let { return it }
        return try {
            engine.writeTransaction(config.clock.nowMillis()) { connection ->
                SchedulerStore.deleteTerminalExecutions(connection)
            }
            BackendResult.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (lost: OwnershipLostException) {
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, lost.message)
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    // ── Run-now and awaitExecution ──────────────────────────────────────────────────────

    override suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> {
        notReady()?.let { return it }
        if (request.id.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "The task id must not be blank")
        }
        return try {
            when (val result = engine.runNow(request.id, config.clock.nowMillis())) {
                is RunNowResult.Started -> BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.STARTED, ExecutionId(result.executionId))
                )
                is RunNowResult.Coalesced -> BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.COALESCED, ExecutionId(result.executionId))
                )
                is RunNowResult.Queued -> BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.QUEUED, ExecutionId(result.executionId))
                )
                RunNowResult.Unknown -> BackendResult.Rejected(
                    RejectionReason.UNKNOWN_TASK, "No task registered with id '${request.id}'"
                )
                RunNowResult.Cancelled -> BackendResult.Rejected(
                    RejectionReason.INVALID_REQUEST, "Task '${request.id}' was cancelled"
                )
                RunNowResult.DeadlinePassed -> BackendResult.Rejected(
                    RejectionReason.DEADLINE_ALREADY_PASSED,
                    "The deadline of task '${request.id}' has passed"
                )
                is RunNowResult.Failed -> BackendResult.Failure(IllegalStateException(result.message))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (lost: OwnershipLostException) {
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY, lost.message)
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    override suspend fun awaitExecution(executionId: ExecutionId): BackendResult<ExecutionOutcome> {
        notReady()?.let { return it }
        return try {
            var outcome: BackendResult<ExecutionOutcome>? = null
            while (outcome == null) {
                val row = engine.executionRow(executionId.value)
                outcome = when {
                    row == null -> BackendResult.Success(ExecutionOutcome.Unknown)
                    row.status != ExecutionDbStatus.RUNNING -> BackendResult.Success(row.toOutcome())
                    closed -> BackendResult.Success(ExecutionOutcome.Unknown)
                    else -> null
                }
                if (outcome == null) delay(AWAIT_POLL_MILLIS)
            }
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    // ── Diagnostics and retention ───────────────────────────────────────────────────────

    fun unresolvedWork(): List<DurableUnresolvedWork> = runBlockingCompat {
        engine.read { connection ->
            val quarantined = SchedulerStore.quarantined(connection).map { item ->
                DurableUnresolvedWork(item.workId, item.reason, item.quarantinedAt)
            }
            val ambiguous = SchedulerStore.allMeta(connection)
                .filter {
                    it.state == DurableWorkState.UNRESOLVED || it.state == DurableWorkState.INTERRUPTED
                }
                .map { row ->
                    DurableUnresolvedWork(
                        workId = row.workId,
                        reason = row.unresolvedReason ?: "Unresolved work",
                        quarantinedAtEpochMillis = row.updatedAt
                    )
                }
            (quarantined + ambiguous).distinctBy { it.workId }.sortedBy { it.workId }
        }
    }

    fun purgeTerminalHistory(beforeEpochMillis: Long): Int = runBlockingCompat {
        engine.writeTransaction(config.clock.nowMillis()) { connection ->
            val rows = SchedulerStore.allMeta(connection)
                .filter { it.state.isTerminal() && it.updatedAt < beforeEpochMillis }
            rows.forEach { SchedulerStore.deleteMeta(connection, it.workId) }
            rows.size
        }
    }

    fun exportMetadata(): String = runBlockingCompat {
        engine.read { connection ->
            SchedulerStore.allMeta(connection).joinToString("\n") { row ->
                buildString {
                    append('{')
                    append("\"workId\":\"").append(escape(row.workId)).append("\",")
                    append("\"workerKey\":\"").append(escape(row.workerKey)).append("\",")
                    append("\"state\":\"").append(row.state.name).append("\",")
                    append("\"attempt\":").append(row.attempt).append(',')
                    append("\"isIdempotent\":").append(row.isIdempotent).append(',')
                    append("\"createdAt\":").append(row.createdAt).append(',')
                    append("\"updatedAt\":").append(row.updatedAt)
                    append('}')
                }
            }
        }
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

    // ── Execution ───────────────────────────────────────────────────────────────────────

    private suspend fun executeClaim(claim: ClaimedWork) {
        val heartbeatJob = launchHeartbeat(claim)
        try {
            runClaim(claim)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (stale: StaleClaimException) {
            log(Logger.Level.WARN, "The claim of '${claim.workId}' was lost; the run stops")
        } catch (failure: Throwable) {
            log(Logger.Level.ERROR, "The run of '${claim.workId}' failed unexpectedly", failure)
            runCatching {
                val now = config.clock.nowMillis()
                engine.withClaim(claim, now) {
                    rescheduleTask(SchedulerNext.Schedule(now, lastError = failure.message))
                    updateMeta(
                        state = DurableWorkState.ENQUEUED,
                        error = failure.message,
                        finishedAt = now,
                        currentExecutionId = null,
                        setCurrentExecutionId = true,
                        currentIsFollowUp = false,
                        setRunningStepIndex = true,
                        runningStepIndex = null,
                        now = now
                    )
                    finishExecution(ExecutionDbStatus.FAILED, failure.message, null, now)
                }
            }
        } finally {
            heartbeatJob.cancel()
        }
    }

    private suspend fun launchHeartbeat(claim: ClaimedWork): Job =
        backendScope.launch {
            while (currentCoroutineContext().isActive && !closed) {
                delay(config.heartbeatIntervalMs.coerceAtLeast(1L))
                if (closed) break
                val now = config.clock.nowMillis()
                // A running worker keeps the owner lease alive even when the poll loop has a
                // long polling interval or is busy dispatching other work.
                val ownerOk = runCatching { engine.ensureOwnership(now) }.getOrDefault(false)
                if (!ownerOk) break
                val ok = runCatching {
                    engine.heartbeat(claim, now, config.leaseDurationMs)
                }.getOrDefault(false)
                if (!ok) break
            }
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun runClaim(claim: ClaimedWork) {
        val payload = claim.payload
        val now = config.clock.nowMillis()
        val metaBefore = engine.metaRow(claim.workId) ?: return finishMissingMeta(claim)
        val deadline = payload.deadlineEpochMillis
        if (deadline != null && now >= deadline) {
            engine.withClaim(claim, now) {
                updateMeta(
                    state = DurableWorkState.CANCELLED,
                    error = "Deadline exceeded",
                    finishedAt = now,
                    clearNextAttemptAt = true,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    followUpPending = false,
                    setFollowUpExecutionId = true,
                    followUpExecutionId = null,
                    setFollowUpPayloadJson = true,
                    followUpPayloadJson = null,
                    setDeferredDueMs = true,
                    deferredDueMs = null,
                    setDeferredAttempt = true,
                    deferredAttempt = null,
                    setDeferredNextAttemptAt = true,
                    deferredNextAttemptAt = null,
                    setDeferredLastError = true,
                    deferredLastError = null,
                    setRunningStepIndex = true,
                    runningStepIndex = null,
                    now = now
                )
                deleteTask()
                finishExecution(ExecutionDbStatus.SKIPPED, "Deadline exceeded", null, now)
            }
            return
        }

        val chainState = chainStateOf(payload, metaBefore)
        if (chainState is ChainState.Damaged) {
            unresolvedClaim(claim, payload, chainState.reason, now)
            return
        }
        val readable = chainState as ChainState.Readable

        val isRetry = metaBefore.nextAttemptAt != null
        val replayInProgress = metaBefore.replayRemaining > 0
        var replayOwed = 0
        if (payload.isPeriodic() && !isRetry) {
            if (replayInProgress) {
                replayOwed = metaBefore.replayRemaining
            } else {
                val interval = payload.intervalMillis() ?: 0L
                val decision = MissedRunPolicy.decide(
                    policy = payload.missedRunPolicy,
                    dueAtEpochMillis = claim.dueAtMs,
                    nowEpochMillis = now,
                    intervalMillis = interval,
                    isIdempotent = payload.isIdempotent,
                    deadlineEpochMillis = payload.deadlineEpochMillis
                )
                if (decision.action == MissedRunPolicy.Action.SKIP && decision.missedOccurrences > 0) {
                    engine.withClaim(claim, now) {
                        updateMeta(
                            state = DurableWorkState.ENQUEUED,
                            finishedAt = now,
                            currentExecutionId = null,
                            setCurrentExecutionId = true,
                            currentIsFollowUp = false,
                            setRunningStepIndex = true,
                            runningStepIndex = null,
                            now = now
                        )
                        rescheduleTask(SchedulerNext.Schedule(decision.nextOccurrenceEpochMillis))
                        finishExecution(ExecutionDbStatus.SKIPPED, decision.reason, null, now)
                    }
                    return
                }
                replayOwed = when (decision.action) {
                    MissedRunPolicy.Action.REPLAY -> decision.replayCount
                    MissedRunPolicy.Action.RUN_ONCE -> 1
                    MissedRunPolicy.Action.SKIP -> 0
                }
            }
        }

        val startResult = engine.withClaim(claim, now) {
            updateMeta(
                state = DurableWorkState.RUNNING,
                startedAt = now,
                replayRemaining = if (replayOwed > 0) replayOwed else null,
                replayOccurrence = if (replayOwed > 0) metaBefore.replayOccurrence else null,
                now = now
            )
        }
        if (startResult is FencedResult.Stale) return

        val plan = planFor(payload, readable)
        val workerExecutor = executor ?: return
        val outcome = workerExecutor.execute(plan, metaBefore.attempt) { progress ->
            val progressNow = config.clock.nowMillis()
            val result = engine.withClaim(claim, progressNow) {
                when (progress) {
                    is WorkProgress.StageStarted -> markStageStarted(progress.stageIndex, progressNow)
                    is WorkProgress.StageCompleted -> updateChainCheckpoint(
                        progress.completedStages, progress.output?.toString(), progressNow
                    )
                }
            }
            if (result is FencedResult.Stale) {
                throw StaleClaimException("The claim of '${claim.workId}' was lost while running")
            }
        }
        val finishedAt = config.clock.nowMillis()
        when (val result = outcome.result) {
            is WorkerResult.Success -> {
                engine.withClaim(claim, finishedAt) {
                    applySuccess(claim, result.message, result.data, finishedAt)
                }
            }
            is WorkerResult.Failure -> {
                engine.withClaim(claim, finishedAt) {
                    applyFailure(claim, outcome, result.message, finishedAt)
                }
            }
            is WorkerResult.Retry -> {
                engine.withClaim(claim, finishedAt) {
                    applyFailure(claim, outcome, result.reason, finishedAt)
                }
            }
        }
    }

    private suspend fun finishMissingMeta(claim: ClaimedWork) {
        val now = config.clock.nowMillis()
        engine.withClaim(claim, now) {
            deleteTask()
            finishExecution(ExecutionDbStatus.ABANDONED, "The metadata is missing", null, now)
        }
    }

    private suspend fun unresolvedClaim(
        claim: ClaimedWork,
        payload: DurableWorkPayload,
        reason: String,
        now: Long
    ) {
        val payloadBytes = DurablePayloadCodec.encode(payload).encodeToByteArray()
        engine.withClaim(claim, now) {
            quarantine(reason, payloadBytes, now)
            updateMeta(
                state = DurableWorkState.UNRESOLVED,
                unresolvedReason = reason,
                finishedAt = now,
                currentExecutionId = null,
                setCurrentExecutionId = true,
                currentIsFollowUp = false,
                setRunningStepIndex = true,
                runningStepIndex = null,
                now = now
            )
            deleteTask()
            finishExecution(ExecutionDbStatus.ABANDONED, reason, null, now)
            log(Logger.Level.WARN, "The work item '${claim.workId}' is unresolved: $reason")
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun ClaimTransaction.applySuccess(
        claim: ClaimedWork,
        message: String?,
        data: JsonObject?,
        finishedAt: Long
    ) {
        val freshMeta = meta() ?: return
        val payload = claim.payload
        val outputJson = data?.toString()

        // A follow-up that ran while a retry was deferred restores the retry.
        if (freshMeta.deferredNextAttemptAt != null) {
            restoreDeferredRetry(freshMeta, ExecutionDbStatus.SUCCEEDED, message, outputJson, finishedAt)
            return
        }

        val remainingReplay = if (payload.isPeriodic()) freshMeta.replayRemaining else 0
        val owed = if (remainingReplay > 0) remainingReplay - 1 else 0
        val periodicNext = if (payload.isPeriodic()) finishedAt + nextDelayMillis(payload) else null
        val deferredDue = freshMeta.deferredDueMs

        if (freshMeta.followUpPending && freshMeta.followUpExecutionId != null) {
            val followUpId = freshMeta.followUpExecutionId
            val followUpPayload = freshMeta.followUpPayloadJson ?: claim.payloadJson
            val normalDue: Long? = when {
                deferredDue != null -> deferredDue
                payload.isPeriodic() -> if (owed > 0) finishedAt else periodicNext
                else -> null
            }
            updateMeta(
                state = DurableWorkState.ENQUEUED,
                attempt = 0,
                clearError = true,
                clearNextAttemptAt = true,
                finishedAt = finishedAt,
                replayRemaining = owed,
                replayOccurrence = if (remainingReplay > 0) freshMeta.replayOccurrence + 1 else null,
                currentExecutionId = followUpId,
                setCurrentExecutionId = true,
                currentIsFollowUp = true,
                followUpPending = false,
                setFollowUpExecutionId = true,
                followUpExecutionId = null,
                setFollowUpPayloadJson = true,
                followUpPayloadJson = null,
                setDeferredDueMs = true,
                deferredDueMs = normalDue,
                setDeferredAttempt = true,
                deferredAttempt = null,
                setDeferredNextAttemptAt = true,
                deferredNextAttemptAt = null,
                setDeferredLastError = true,
                deferredLastError = null,
                setRunningStepIndex = true,
                runningStepIndex = null,
                now = finishedAt
            )
            rescheduleTask(SchedulerNext.Schedule(finishedAt, payloadJson = followUpPayload, lastError = null))
            finishExecution(ExecutionDbStatus.SUCCEEDED, message, outputJson, finishedAt)
            return
        }

        if (deferredDue != null) {
            updateMeta(
                state = DurableWorkState.ENQUEUED,
                attempt = 0,
                clearError = true,
                clearNextAttemptAt = true,
                finishedAt = finishedAt,
                replayRemaining = owed,
                replayOccurrence = if (remainingReplay > 0) freshMeta.replayOccurrence + 1 else null,
                currentExecutionId = null,
                setCurrentExecutionId = true,
                currentIsFollowUp = false,
                followUpPending = false,
                setFollowUpExecutionId = true,
                followUpExecutionId = null,
                setFollowUpPayloadJson = true,
                followUpPayloadJson = null,
                setDeferredDueMs = true,
                deferredDueMs = null,
                setDeferredAttempt = true,
                deferredAttempt = null,
                setDeferredNextAttemptAt = true,
                deferredNextAttemptAt = null,
                setDeferredLastError = true,
                deferredLastError = null,
                setRunningStepIndex = true,
                runningStepIndex = null,
                now = finishedAt
            )
            rescheduleTask(SchedulerNext.Schedule(deferredDue, lastError = null))
            finishExecution(ExecutionDbStatus.SUCCEEDED, message, outputJson, finishedAt)
            return
        }

        if (payload.isPeriodic()) {
            val nextDue = if (owed > 0) finishedAt else periodicNext ?: finishedAt
            updateMeta(
                state = DurableWorkState.ENQUEUED,
                attempt = 0,
                clearError = true,
                clearNextAttemptAt = true,
                finishedAt = finishedAt,
                replayRemaining = owed,
                replayOccurrence = if (remainingReplay > 0) freshMeta.replayOccurrence + 1 else null,
                currentExecutionId = null,
                setCurrentExecutionId = true,
                currentIsFollowUp = false,
                followUpPending = false,
                setFollowUpExecutionId = true,
                followUpExecutionId = null,
                setFollowUpPayloadJson = true,
                followUpPayloadJson = null,
                setDeferredDueMs = true,
                deferredDueMs = null,
                setDeferredAttempt = true,
                deferredAttempt = null,
                setDeferredNextAttemptAt = true,
                deferredNextAttemptAt = null,
                setDeferredLastError = true,
                deferredLastError = null,
                setRunningStepIndex = true,
                runningStepIndex = null,
                now = finishedAt
            )
            rescheduleTask(SchedulerNext.Schedule(nextDue, lastError = null))
            finishExecution(ExecutionDbStatus.SUCCEEDED, message, outputJson, finishedAt)
            return
        }

        updateMeta(
            state = DurableWorkState.SUCCEEDED,
            clearError = true,
            clearNextAttemptAt = true,
            finishedAt = finishedAt,
            terminal = true,
            currentExecutionId = null,
            setCurrentExecutionId = true,
            currentIsFollowUp = false,
            followUpPending = false,
            setFollowUpExecutionId = true,
            followUpExecutionId = null,
            setFollowUpPayloadJson = true,
            followUpPayloadJson = null,
            setDeferredDueMs = true,
            deferredDueMs = null,
            setDeferredAttempt = true,
            deferredAttempt = null,
            setDeferredNextAttemptAt = true,
            deferredNextAttemptAt = null,
            setDeferredLastError = true,
            deferredLastError = null,
            setRunningStepIndex = true,
            runningStepIndex = null,
            now = finishedAt
        )
        deleteTask()
        finishExecution(ExecutionDbStatus.SUCCEEDED, message, outputJson, finishedAt)
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun ClaimTransaction.applyFailure(
        claim: ClaimedWork,
        outcome: DurableExecutionOutcome,
        message: String,
        finishedAt: Long
    ) {
        val freshMeta = meta() ?: return
        val payload = claim.payload
        val skipped = outcome.status == ExecutionStatus.SKIPPED
        if (skipped) {
            updateMeta(
                state = DurableWorkState.CANCELLED,
                error = outcome.errorMessage ?: message,
                clearNextAttemptAt = true,
                finishedAt = finishedAt,
                currentExecutionId = null,
                setCurrentExecutionId = true,
                currentIsFollowUp = false,
                followUpPending = false,
                setFollowUpExecutionId = true,
                followUpExecutionId = null,
                setFollowUpPayloadJson = true,
                followUpPayloadJson = null,
                setDeferredDueMs = true,
                deferredDueMs = null,
                setDeferredAttempt = true,
                deferredAttempt = null,
                setDeferredNextAttemptAt = true,
                deferredNextAttemptAt = null,
                setDeferredLastError = true,
                deferredLastError = null,
                setRunningStepIndex = true,
                runningStepIndex = null,
                now = finishedAt
            )
            deleteTask()
            finishExecution(ExecutionDbStatus.SKIPPED, outcome.errorMessage ?: message, null, finishedAt)
            return
        }
        if (freshMeta.deferredNextAttemptAt != null) {
            restoreDeferredRetry(freshMeta, ExecutionDbStatus.FAILED, message, null, finishedAt)
            return
        }
        val attempt = freshMeta.attempt
        val constraints = constraintsOf(payload.retryPolicy)
        val retryResult = outcome.result as? WorkerResult.Retry
        val canRetry = executor?.canRetry(constraints, attempt, retryResult?.attemptCap) ?: false
        if (canRetry) {
            val delayMs = retryResult?.delayMs
                ?: executor?.backoffDelay(constraints, attempt)
                ?: 0L
            val nextAttemptAt = finishedAt + delayMs.coerceAtLeast(0)
            if (freshMeta.followUpPending && freshMeta.followUpExecutionId != null) {
                val followUpId = freshMeta.followUpExecutionId
                val followUpPayload = freshMeta.followUpPayloadJson ?: claim.payloadJson
                updateMeta(
                    state = DurableWorkState.ENQUEUED,
                    attempt = attempt + 1,
                    error = message,
                    nextAttemptAt = nextAttemptAt,
                    finishedAt = finishedAt,
                    currentExecutionId = followUpId,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = true,
                    followUpPending = false,
                    setFollowUpExecutionId = true,
                    followUpExecutionId = null,
                    setFollowUpPayloadJson = true,
                    followUpPayloadJson = null,
                    setDeferredDueMs = true,
                    deferredDueMs = nextAttemptAt,
                    setDeferredAttempt = true,
                    deferredAttempt = attempt + 1,
                    setDeferredNextAttemptAt = true,
                    deferredNextAttemptAt = nextAttemptAt,
                    setDeferredLastError = true,
                    deferredLastError = message,
                    setRunningStepIndex = true,
                    runningStepIndex = null,
                    now = finishedAt
                )
                rescheduleTask(SchedulerNext.Schedule(finishedAt, payloadJson = followUpPayload, lastError = null))
            } else {
                updateMeta(
                    state = DurableWorkState.ENQUEUED,
                    attempt = attempt + 1,
                    error = message,
                    nextAttemptAt = nextAttemptAt,
                    finishedAt = finishedAt,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    followUpPending = false,
                    setFollowUpExecutionId = true,
                    followUpExecutionId = null,
                    setFollowUpPayloadJson = true,
                    followUpPayloadJson = null,
                    setDeferredDueMs = true,
                    deferredDueMs = null,
                    setDeferredAttempt = true,
                    deferredAttempt = null,
                    setDeferredNextAttemptAt = true,
                    deferredNextAttemptAt = null,
                    setDeferredLastError = true,
                    deferredLastError = null,
                    setRunningStepIndex = true,
                    runningStepIndex = null,
                    now = finishedAt
                )
                rescheduleTask(SchedulerNext.Schedule(nextAttemptAt, lastError = message))
            }
            finishExecution(ExecutionDbStatus.FAILED, message, null, finishedAt)
            return
        }
        if (freshMeta.followUpPending && freshMeta.followUpExecutionId != null) {
            val followUpId = freshMeta.followUpExecutionId
            val followUpPayload = freshMeta.followUpPayloadJson ?: claim.payloadJson
            updateMeta(
                state = DurableWorkState.ENQUEUED,
                attempt = 0,
                error = message,
                clearNextAttemptAt = true,
                finishedAt = finishedAt,
                currentExecutionId = followUpId,
                setCurrentExecutionId = true,
                currentIsFollowUp = true,
                followUpPending = false,
                setFollowUpExecutionId = true,
                followUpExecutionId = null,
                setFollowUpPayloadJson = true,
                followUpPayloadJson = null,
                setDeferredDueMs = true,
                deferredDueMs = null,
                setDeferredAttempt = true,
                deferredAttempt = null,
                setDeferredNextAttemptAt = true,
                deferredNextAttemptAt = null,
                setDeferredLastError = true,
                deferredLastError = null,
                setRunningStepIndex = true,
                runningStepIndex = null,
                now = finishedAt
            )
            rescheduleTask(SchedulerNext.Schedule(finishedAt, payloadJson = followUpPayload, lastError = null))
        } else {
            updateMeta(
                state = DurableWorkState.FAILED,
                error = message,
                clearNextAttemptAt = true,
                finishedAt = finishedAt,
                terminal = true,
                currentExecutionId = null,
                setCurrentExecutionId = true,
                currentIsFollowUp = false,
                followUpPending = false,
                setFollowUpExecutionId = true,
                followUpExecutionId = null,
                setFollowUpPayloadJson = true,
                followUpPayloadJson = null,
                setDeferredDueMs = true,
                deferredDueMs = null,
                setDeferredAttempt = true,
                deferredAttempt = null,
                setDeferredNextAttemptAt = true,
                deferredNextAttemptAt = null,
                setDeferredLastError = true,
                deferredLastError = null,
                setRunningStepIndex = true,
                runningStepIndex = null,
                now = finishedAt
            )
            deleteTask()
        }
        finishExecution(ExecutionDbStatus.FAILED, message, null, finishedAt)
    }

    private suspend fun ClaimTransaction.restoreDeferredRetry(
        freshMeta: MetaRow,
        status: ExecutionDbStatus,
        message: String?,
        outputJson: String?,
        finishedAt: Long
    ) {
        val due = freshMeta.deferredDueMs ?: freshMeta.deferredNextAttemptAt ?: finishedAt
        val retryAttempt = freshMeta.deferredAttempt ?: freshMeta.attempt
        val retryDeadline = freshMeta.deferredNextAttemptAt ?: due
        val retryError = freshMeta.deferredLastError
        updateMeta(
            state = DurableWorkState.ENQUEUED,
            attempt = retryAttempt,
            error = retryError,
            nextAttemptAt = retryDeadline,
            finishedAt = finishedAt,
            currentExecutionId = null,
            setCurrentExecutionId = true,
            currentIsFollowUp = false,
            followUpPending = false,
            setFollowUpExecutionId = true,
            followUpExecutionId = null,
            setFollowUpPayloadJson = true,
            followUpPayloadJson = null,
            setDeferredDueMs = true,
            deferredDueMs = null,
            setDeferredAttempt = true,
            deferredAttempt = null,
            setDeferredNextAttemptAt = true,
            deferredNextAttemptAt = null,
            setDeferredLastError = true,
            deferredLastError = null,
            setRunningStepIndex = true,
            runningStepIndex = null,
            now = finishedAt
        )
        rescheduleTask(SchedulerNext.Schedule(due, lastError = retryError))
        finishExecution(status, message, outputJson, finishedAt)
    }

    private fun nextDelayMillis(payload: DurableWorkPayload): Long {
        val trigger = payload.trigger as? DurableTrigger.Periodic ?: return 0L
        val flex = trigger.flexMs ?: 0L
        val periodDelay = trigger.intervalMs - flex / 2L
        return periodDelay.coerceAtLeast(1L)
    }

    // ── Recovery ────────────────────────────────────────────────────────────────────────

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun recover(host: BackendExecutionHost, now: Long) {
        val counts = RecoveryCounts()
        val expired = engine.expiredClaims(now)
        for (claim in expired) {
            when (claim) {
                is ExpiredClaim.Undecodable -> {
                    engine.writeTransaction(now) { connection ->
                        SchedulerStore.quarantinePayload(
                            connection, claim.row.workId, claim.reason,
                            claim.row.payloadJson.encodeToByteArray(), now
                        )
                        SchedulerStore.updateMeta(
                            connection, claim.row.workId, DurableWorkState.UNRESOLVED,
                            unresolvedReason = claim.reason, now = now
                        )
                        SchedulerStore.deleteTaskRow(connection, claim.row.workId)
                    }
                    counts.unresolved++
                }
                is ExpiredClaim.Decoded -> handleExpiredClaim(claim, host, now, counts)
            }
        }

        val tasks = engine.allTasks()
        val taskIds = tasks.map { it.workId }.toSet()
        for (row in tasks) {
            if (row.status == SchedulerTaskStatus.CLAIMED &&
                (row.leaseExpiresAtMs ?: 0L) > now
            ) {
                continue
            }
            val payload = try {
                DurablePayloadCodec.decode(row.payloadJson)
            } catch (cause: Throwable) {
                val reason = when (cause) {
                    is UnsupportedPayloadVersionException -> "Unsupported payload version ${cause.foundVersion}"
                    else -> "The payload could not be read: ${cause.message}"
                }
                quarantineTaskRow(row, reason, now)
                counts.unresolved++
                continue
            }
            if (!host.supports(payload.workerKey)) {
                quarantineTaskRow(row, "The worker key '${payload.workerKey}' is not registered any more", now)
                counts.unresolved++
                continue
            }
            val meta = engine.metaRow(row.workId)
            if (meta == null) {
                if (row.status == SchedulerTaskStatus.CLAIMED && !mayRunFromItsFirstStage(payload)) {
                    markInterruptedRecovery(payload, now)
                    counts.interrupted++
                    continue
                }
                engine.writeTransaction(now) { connection ->
                    SchedulerStore.upsertMetadata(connection, payload, DurableWorkState.ENQUEUED)
                }
                continue
            }
            if (payload.updatedAtEpochMillis > meta.updatedAt) {
                engine.writeTransaction(now) { connection ->
                    SchedulerStore.refreshMetadata(connection, payload)
                }
            }
            val chain = chainStateOf(payload, meta)
            if (chain is ChainState.Damaged) {
                markUnresolvedRecovery(
                    payload, meta, chain.reason,
                    removeRegistration = row.status != SchedulerTaskStatus.CLAIMED, now = now
                )
                counts.unresolved++
                continue
            }
            if (meta.state.isTerminal()) {
                if (row.status == SchedulerTaskStatus.PENDING) {
                    engine.writeTransaction(now) { connection ->
                        SchedulerStore.deleteTaskRow(connection, row.workId)
                    }
                }
                continue
            }
            if (meta.state == DurableWorkState.RUNNING) {
                counts.interrupted++
            }
        }

        engine.read { SchedulerStore.allMeta(it) }
            .filter { it.state == DurableWorkState.RUNNING && it.workId !in taskIds }
            .forEach { meta ->
                engine.writeTransaction(now) { connection ->
                    SchedulerStore.updateMeta(
                        connection, meta.workId, DurableWorkState.INTERRUPTED,
                        unresolvedReason = "The registration of the interrupted work item is " +
                            "gone; the outcome is unknown and the work was not replayed",
                        finishedAt = meta.updatedAt, now = now
                    )
                }
                counts.interrupted++
            }

        engine.read { SchedulerStore.allMeta(it) }
            .filter { it.state == DurableWorkState.ENQUEUED && it.workId !in taskIds }
            .forEach { meta ->
                engine.writeTransaction(now) { connection ->
                    SchedulerStore.updateMeta(
                        connection, meta.workId, DurableWorkState.UNRESOLVED,
                        unresolvedReason = "The registration of the work item is gone; the work " +
                            "item is not registered again and its outcome is unknown",
                        finishedAt = meta.updatedAt, now = now
                    )
                }
                counts.unresolved++
            }

        counts.foreign += foreignLegacyCount()
        if (counts.foreign > 0 || counts.unresolved > 0 || counts.interrupted > 0) {
            log(
                Logger.Level.WARN,
                "The recovery found ${counts.foreign} foreign registration(s), " +
                    "${counts.unresolved} unresolved work item(s) and ${counts.interrupted} " +
                    "interrupted execution(s). The unresolved and the interrupted items are " +
                    "listed by unresolvedWork()."
            )
        }
    }

    private suspend fun foreignLegacyCount(): Int = engine.read { connection ->
        val table = SchedulerSchema.validateTableName(config.legacySchedulerTable)
        if (!connection.tableExists(table)) {
            0
        } else {
            connection.scalarInt(
                "SELECT count(*) FROM $table WHERE task_name != ?",
                SchedulerSchema.LEGACY_WORK_TASK
            ) ?: 0
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun handleExpiredClaim(
        decoded: ExpiredClaim.Decoded,
        host: BackendExecutionHost,
        now: Long,
        counts: RecoveryCounts
    ) {
        val claim = decoded.claim
        val payload = claim.payload
        if (!host.supports(payload.workerKey)) {
            val reason = "The worker key '${payload.workerKey}' is not registered any more"
            engine.withClaim(claim, now) {
                quarantine(reason, decoded.rawPayloadJson.encodeToByteArray(), now)
                updateMeta(
                    state = DurableWorkState.UNRESOLVED,
                    unresolvedReason = reason,
                    finishedAt = now,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    setRunningStepIndex = true,
                    runningStepIndex = null,
                    now = now
                )
                deleteTask()
                finishExecution(ExecutionDbStatus.ABANDONED, reason, null, now)
            }
            counts.unresolved++
            return
        }
        val meta = decoded.meta
        val state = meta?.state
        if (state == DurableWorkState.SUCCEEDED ||
            state == DurableWorkState.FAILED ||
            state == DurableWorkState.CANCELLED
        ) {
            engine.withClaim(claim, now) {
                deleteTask()
                finishExecution(ExecutionDbStatus.CANCELLED, "Terminal work was not replayed", null, now)
            }
            return
        }
        val chain = chainStateOf(payload, meta)
        if (chain is ChainState.Damaged) {
            unresolvedClaim(claim, payload, chain.reason, now)
            counts.unresolved++
            return
        }
        val attempt = meta?.attempt ?: payload.attempt
        val constraints = constraintsOf(payload.retryPolicy)
        val canRetry = executor?.canRetry(constraints, attempt, null) ?: false
        val replayable = mayRunAgain(payload, meta?.runningStepIndex)
        if (replayable && canRetry) {
            val result = engine.withClaim(claim, now) {
                if (meta() == null) upsertMeta(payload, DurableWorkState.ENQUEUED)
                updateMeta(
                    state = DurableWorkState.ENQUEUED,
                    attempt = attempt + 1,
                    error = "The execution was interrupted; the work is run again",
                    clearNextAttemptAt = true,
                    finishedAt = now,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    setRunningStepIndex = true,
                    runningStepIndex = null,
                    now = now
                )
                rescheduleTask(
                    SchedulerNext.Schedule(
                        now, lastError = "The execution was interrupted; the work is run again"
                    )
                )
                finishExecution(
                    ExecutionDbStatus.FAILED,
                    "The execution was interrupted; the work is run again",
                    null,
                    now
                )
            }
            if (result is FencedResult.Applied) counts.interrupted++
        } else if (replayable) {
            val result = engine.withClaim(claim, now) {
                if (meta() == null) upsertMeta(payload, DurableWorkState.FAILED)
                updateMeta(
                    state = DurableWorkState.FAILED,
                    error = "The execution was interrupted and the retry ceiling is reached",
                    clearNextAttemptAt = true,
                    finishedAt = now,
                    terminal = true,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    setRunningStepIndex = true,
                    runningStepIndex = null,
                    now = now
                )
                deleteTask()
                finishExecution(
                    ExecutionDbStatus.FAILED,
                    "The execution was interrupted and the retry ceiling is reached",
                    null,
                    now
                )
            }
            if (result is FencedResult.Applied) counts.interrupted++
        } else {
            val reason = interruptionReason(payload)
            val result = engine.withClaim(claim, now) {
                if (meta() == null) upsertMeta(payload, DurableWorkState.INTERRUPTED)
                updateMeta(
                    state = DurableWorkState.INTERRUPTED,
                    unresolvedReason = reason,
                    finishedAt = now,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    setRunningStepIndex = true,
                    runningStepIndex = null,
                    now = now
                )
                deleteTask()
                finishExecution(ExecutionDbStatus.ABANDONED, reason, null, now)
            }
            if (result is FencedResult.Applied) counts.interrupted++
        }
    }

    private suspend fun quarantineTaskRow(row: SchedulerTaskRow, reason: String, now: Long) {
        engine.writeTransaction(now) { connection ->
            SchedulerStore.quarantinePayload(
                connection, row.workId, reason, row.payloadJson.encodeToByteArray(), now
            )
            SchedulerStore.upsertMetadata(
                connection,
                DurableWorkPayload(
                    workId = row.workId,
                    workerKey = "",
                    trigger = DurableTrigger.OneTime(0),
                    updatedAtEpochMillis = now,
                    createdAtEpochMillis = now
                ),
                DurableWorkState.UNRESOLVED
            )
            SchedulerStore.updateMeta(
                connection, row.workId, DurableWorkState.UNRESOLVED,
                unresolvedReason = reason, now = now
            )
            SchedulerStore.deleteTaskRow(connection, row.workId)
        }
        log(Logger.Level.WARN, "The work item '${row.workId}' is unresolved: $reason")
    }

    private suspend fun markInterruptedRecovery(payload: DurableWorkPayload, now: Long) {
        val reason = "The registration was claimed by a process whose metadata was lost; " +
            "the progress of the work is unknown and the work was not run again"
        engine.writeTransaction(now) { connection ->
            SchedulerStore.upsertMetadata(connection, payload, DurableWorkState.INTERRUPTED)
            SchedulerStore.updateMeta(
                connection, payload.workId, DurableWorkState.INTERRUPTED,
                unresolvedReason = reason, finishedAt = now, now = now
            )
            SchedulerStore.deleteTaskRow(connection, payload.workId)
        }
        log(Logger.Level.WARN, "The work item '${payload.workId}' is interrupted: $reason")
    }

    private suspend fun markUnresolvedRecovery(
        payload: DurableWorkPayload,
        meta: MetaRow?,
        reason: String,
        removeRegistration: Boolean,
        now: Long
    ) {
        engine.writeTransaction(now) { connection ->
            SchedulerStore.quarantinePayload(
                connection, payload.workId, reason,
                DurablePayloadCodec.encode(payload).encodeToByteArray(), now
            )
            if (removeRegistration) SchedulerStore.deleteTaskRow(connection, payload.workId)
            if (meta == null) SchedulerStore.upsertMetadata(connection, payload, DurableWorkState.UNRESOLVED)
            SchedulerStore.updateMeta(
                connection, payload.workId, DurableWorkState.UNRESOLVED,
                unresolvedReason = reason, finishedAt = now, now = now
            )
        }
        log(Logger.Level.WARN, "The work item '${payload.workId}' is unresolved: $reason")
    }

    private fun mayRunAgain(payload: DurableWorkPayload, runningStage: Int?): Boolean {
        val stages = payload.chainSteps
        if (stages.isEmpty()) return payload.isIdempotent
        if (runningStage == null) return true
        val stage = stages.getOrNull(runningStage) ?: return false
        return stage.all { it.isIdempotent }
    }

    private fun mayRunFromItsFirstStage(payload: DurableWorkPayload): Boolean =
        if (payload.chainSteps.isEmpty()) {
            payload.isIdempotent
        } else {
            payload.chainSteps.all { stage -> stage.all { step -> step.isIdempotent } }
        }

    private fun interruptionReason(payload: DurableWorkPayload): String =
        if (payload.chainSteps.isEmpty()) {
            "The execution was interrupted; the outcome is unknown and the work was not replayed"
        } else {
            "The execution was interrupted in a chain stage that may not be repeated; the " +
                "outcome of that stage is unknown and the chain was not replayed"
        }

    // ── Chain state ─────────────────────────────────────────────────────────────────────

    private sealed interface ChainState {
        data class Readable(val completedStepIndex: Int, val previousOutput: JsonObject?) : ChainState
        data class Damaged(val reason: String) : ChainState
    }

    private sealed interface PersistedOutput {
        data object Absent : PersistedOutput
        data class Restored(val output: JsonObject) : PersistedOutput
        data class Damaged(val reason: String) : PersistedOutput
    }

    private suspend fun chainStateOf(payload: DurableWorkPayload, meta: MetaRow?): ChainState {
        val stages = payload.chainSteps
        if (stages.isEmpty()) return ChainState.Readable(0, null)
        val completed = meta?.completedStepIndex ?: 0
        if (completed < 0 || completed > stages.size) {
            return ChainState.Damaged(
                "The chain checkpoint names $completed confirmed stages, but the chain has " +
                    "${stages.size} stages"
            )
        }
        val running = meta?.runningStepIndex
        if (running != null) {
            if (running < 0 || running >= stages.size) {
                return ChainState.Damaged(
                    "The chain names stage $running as the stage that was running, but the " +
                        "chain has ${stages.size} stages"
                )
            }
            if (running != completed) {
                return ChainState.Damaged(
                    "The chain names stage $running as the stage that was running, but its " +
                        "checkpoint confirms $completed stages"
                )
            }
        }
        return when (val output = restoredChainOutput(meta?.chainOutput)) {
            is PersistedOutput.Damaged ->
                if (mergesPreviousOutput(stages, completed)) ChainState.Damaged(output.reason)
                else ChainState.Readable(completed, null)
            is PersistedOutput.Restored -> ChainState.Readable(completed, output.output)
            PersistedOutput.Absent -> ChainState.Readable(completed, null)
        }
    }

    private fun mergesPreviousOutput(stages: List<List<DurableChainStep>>, completed: Int): Boolean =
        stages.getOrNull(completed)?.any { it.mergeOutputFromPreviousStep } ?: false

    @Suppress("SwallowedException", "TooGenericExceptionCaught")
    private fun restoredChainOutput(stored: String?): PersistedOutput {
        if (stored == null) return PersistedOutput.Absent
        val element = try {
            Json.parseToJsonElement(stored)
        } catch (cause: Throwable) {
            return PersistedOutput.Damaged(
                "The output of the last confirmed stage of the chain is not valid JSON"
            )
        }
        val output = element as? JsonObject ?: return PersistedOutput.Damaged(
            "The output of the last confirmed stage of the chain is not a JSON object"
        )
        return PersistedOutput.Restored(output)
    }

    // ── Payload building and plan mapping ───────────────────────────────────────────────

    private fun payloadFor(request: BackendTaskRequest, now: Long): DurableWorkPayload {
        val trigger = when (val spiTrigger = request.trigger) {
            is TaskTrigger.OneTime -> DurableTrigger.OneTime(spiTrigger.initialDelayMs.coerceAtLeast(0))
            is TaskTrigger.Exact -> DurableTrigger.Exact(spiTrigger.atEpochMillis)
            is TaskTrigger.Windowed -> DurableTrigger.Exact(spiTrigger.earliest)
            is TaskTrigger.Periodic -> DurableTrigger.Periodic(
                intervalMs = spiTrigger.intervalMs,
                flexMs = spiTrigger.flexMs,
                initialDelayMs = spiTrigger.initialDelayMs.coerceAtLeast(0),
                runImmediately = spiTrigger.runImmediately
            )
            is TaskTrigger.ContentUri -> DurableTrigger.OneTime(0)
        }
        return DurableWorkPayload(
            workId = request.id,
            workerKey = request.workerKey,
            inputJson = request.inputJson,
            isIdempotent = request.isIdempotent,
            trigger = trigger,
            retryPolicy = retryPolicyOf(request.constraints),
            tags = request.tags.toList(),
            deadlineEpochMillis = deadlineOf(request),
            policy = request.policy.name,
            missedRunPolicy = config.defaultMissedRunPolicy,
            anchorEpochMillis = if (request.trigger is TaskTrigger.Periodic) now else null,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now
        )
    }

    private fun chainPayloadFor(request: BackendChainRequest, now: Long): DurableWorkPayload {
        val steps = request.steps.map { stage ->
            stage.map { task ->
                DurableChainStep(
                    workerKey = task.workerClassName,
                    inputJson = task.inputJson,
                    deadlineEpochMillis = task.deadlineMs,
                    mergeOutputFromPreviousStep = task.mergeOutputFromPreviousStep,
                    isIdempotent = task.isIdempotent,
                    retryPolicy = retryPolicyOf(task.constraints ?: Constraints())
                )
            }
        }
        return DurableWorkPayload(
            workId = request.id,
            workerKey = request.steps.first().first().workerClassName,
            trigger = DurableTrigger.OneTime(0),
            retryPolicy = retryPolicyOf(Constraints()),
            tags = request.steps.flatten().flatMap { it.tags }.distinct(),
            policy = request.policy.name,
            chainSteps = steps,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now
        )
    }

    private fun planFor(payload: DurableWorkPayload, state: ChainState.Readable): WorkPlan {
        if (payload.chainSteps.isEmpty()) {
            return WorkPlan(
                id = payload.workId,
                singleWorkerKey = payload.workerKey,
                singleInputJson = payload.inputJson,
                deadlineEpochMillis = payload.deadlineEpochMillis,
                stages = emptyList(),
                firstStepIndex = 0,
                previousOutput = null
            )
        }
        val completed = state.completedStepIndex
        val remaining = payload.chainSteps.drop(completed)
        return WorkPlan(
            id = payload.workId,
            singleWorkerKey = null,
            singleInputJson = null,
            deadlineEpochMillis = payload.deadlineEpochMillis,
            stages = remaining.map { stage ->
                stage.map { step ->
                    WorkStep(
                        workerKey = step.workerKey,
                        inputJson = step.inputJson,
                        constraints = constraintsOf(step.retryPolicy),
                        deadlineMs = step.deadlineEpochMillis,
                        mergeOutputFromPreviousStep = step.mergeOutputFromPreviousStep,
                        isIdempotent = step.isIdempotent
                    )
                }
            },
            firstStepIndex = completed,
            previousOutput = state.previousOutput
        )
    }

    private fun retryPolicyOf(constraints: Constraints): DurableRetryPolicy = DurableRetryPolicy(
        maxRetries = constraints.maxRetries,
        backoffPolicy = constraints.backoffPolicy.name,
        backoffDelayMs = constraints.backoffDelayMs
    )

    private fun constraintsOf(policy: DurableRetryPolicy): Constraints = Constraints(
        backoffPolicy = runCatching { BackoffPolicy.valueOf(policy.backoffPolicy) }
            .getOrDefault(BackoffPolicy.EXPONENTIAL),
        backoffDelayMs = policy.backoffDelayMs,
        maxRetries = policy.maxRetries
    )

    private fun deadlineOf(request: BackendTaskRequest): Long? = when {
        request.trigger is TaskTrigger.Windowed -> minOf(
            request.deadlineEpochMillis ?: Long.MAX_VALUE,
            (request.trigger as TaskTrigger.Windowed).latest
        )
        else -> request.deadlineEpochMillis
    }

    private fun executionTimeFor(payload: DurableWorkPayload, now: Long): Long =
        when (val trigger = payload.trigger) {
            is DurableTrigger.OneTime -> now + trigger.delayMs
            is DurableTrigger.Exact -> trigger.atEpochMillis
            is DurableTrigger.Periodic -> if (trigger.runImmediately) {
                now + trigger.initialDelayMs
            } else {
                val flex = trigger.flexMs ?: 0L
                now + trigger.initialDelayMs + (trigger.intervalMs - flex / 2L).coerceAtLeast(1L)
            }
        }

    // ── Mapping and validation ──────────────────────────────────────────────────────────

    private fun ExecutionRow.toOutcome(): ExecutionOutcome = when (status) {
        ExecutionDbStatus.SUCCEEDED -> ExecutionOutcome.Succeeded(
            message = message,
            outputData = outputJson?.let { raw ->
                runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }
        )
        ExecutionDbStatus.FAILED -> ExecutionOutcome.Failed(message)
        ExecutionDbStatus.CANCELLED -> ExecutionOutcome.Cancelled
        ExecutionDbStatus.SKIPPED -> ExecutionOutcome.Skipped(message)
        ExecutionDbStatus.ABANDONED -> ExecutionOutcome.Abandoned
        ExecutionDbStatus.RUNNING -> ExecutionOutcome.Unknown
    }

    private fun validateId(id: String, workerKey: String): BackendResult.Rejected? =
        if (id.isBlank() || workerKey.isBlank()) {
            BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task id and worker key must not be blank")
        } else {
            null
        }

    private fun notReady(): BackendResult.Rejected? =
        if (closed || !ready) BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY) else null

    private fun unsupportedConstraint(constraints: Constraints): BackendResult.Unsupported? = when {
        constraints.requiresNetwork -> unsupported(BackendCapability.NETWORK_CONSTRAINTS)
        constraints.requiresUnmeteredNetwork -> unsupported(BackendCapability.UNMETERED_NETWORK_CONSTRAINT)
        constraints.requiresCharging -> unsupported(BackendCapability.CHARGING_CONSTRAINT)
        constraints.allowWhileIdle -> unsupported(BackendCapability.ALLOW_WHILE_IDLE)
        SystemConstraint.DEVICE_IDLE in constraints.systemConstraints -> unsupported(BackendCapability.DEVICE_IDLE)
        SystemConstraint.ALLOW_LOW_BATTERY in constraints.systemConstraints ||
            SystemConstraint.REQUIRE_BATTERY_NOT_LOW in constraints.systemConstraints ->
            unsupported(BackendCapability.BATTERY_CONSTRAINTS)
        SystemConstraint.ALLOW_LOW_STORAGE in constraints.systemConstraints ->
            unsupported(BackendCapability.STORAGE_CONSTRAINTS)
        else -> null
    }

    private fun unsupported(capability: BackendCapability): BackendResult.Unsupported =
        BackendResult.Unsupported(
            capability,
            "The durable Room backend cannot honour this constraint; no operating system is involved"
        )

    private fun invalidFlex(request: BackendTaskRequest): BackendResult.Rejected? {
        val trigger = request.trigger as? TaskTrigger.Periodic ?: return null
        val flexMs = trigger.flexMs ?: return null
        if (flexMs in 1..trigger.intervalMs) return null
        return BackendResult.Rejected(
            RejectionReason.INVALID_REQUEST,
            "flexMs must be between 1 and the interval (${trigger.intervalMs}ms), got ${flexMs}ms"
        )
    }

    private fun periodicDeadline(request: BackendTaskRequest): BackendResult.Unsupported? =
        if (request.trigger is TaskTrigger.Periodic && request.deadlineEpochMillis != null) {
            BackendResult.Unsupported(BackendCapability.TASK_DEADLINE, "Periodic work does not support a deadline")
        } else {
            null
        }

    private suspend fun stateOf(id: String): TaskState {
        val meta = runCatching { engine.metaRow(id) }.getOrNull() ?: return TaskState.Unknown
        return stateOfRow(meta)
    }

    private fun stateOfRow(row: MetaRow): TaskState = when (row.state) {
        DurableWorkState.ENQUEUED -> TaskState.Enqueued
        DurableWorkState.RUNNING -> TaskState.Running
        DurableWorkState.SUCCEEDED -> TaskState.Succeeded(row.lastError)
        DurableWorkState.FAILED -> TaskState.Failed(row.lastError)
        DurableWorkState.CANCELLED -> TaskState.Cancelled
        DurableWorkState.UNRESOLVED -> TaskState.Failed(row.unresolvedReason ?: "Unresolved work")
        DurableWorkState.INTERRUPTED -> TaskState.Failed(
            row.unresolvedReason ?: "The execution was interrupted; the outcome is unknown"
        )
    }

    private fun stateKind(state: DurableWorkState): TaskState.Kind = when (state) {
        DurableWorkState.ENQUEUED -> TaskState.Kind.ENQUEUED
        DurableWorkState.RUNNING -> TaskState.Kind.RUNNING
        DurableWorkState.SUCCEEDED -> TaskState.Kind.SUCCEEDED
        DurableWorkState.FAILED -> TaskState.Kind.FAILED
        DurableWorkState.CANCELLED -> TaskState.Kind.CANCELLED
        DurableWorkState.UNRESOLVED -> TaskState.Kind.FAILED
        DurableWorkState.INTERRUPTED -> TaskState.Kind.FAILED
    }

    private fun log(level: Logger.Level, message: String, cause: Throwable? = null) {
        backendLogger.log(level, TAG, message, cause)
    }

    companion object {
        private const val OBSERVATION_POLL_MILLIS: Long = 50L
        private const val OBSERVATION_TIMEOUT_MILLIS: Long = 10_000L
        private const val AWAIT_POLL_MILLIS: Long = 25L
        private const val TAG = "KmpWorkManagerRoomDurable"
    }
}

private fun TaskState.Kind.isTerminalState(): Boolean =
    this == TaskState.Kind.SUCCEEDED || this == TaskState.Kind.FAILED || this == TaskState.Kind.CANCELLED
