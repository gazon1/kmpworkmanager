package dev.brewkits.kmpworkmanager.jvm.durable

import com.github.kagkarlsson.scheduler.task.CompletionHandler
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
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.backend.validateChainPolicy
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import dev.brewkits.kmpworkmanager.jvm.JvmChainPlan
import dev.brewkits.kmpworkmanager.jvm.JvmChainProgress
import dev.brewkits.kmpworkmanager.jvm.JvmChainStep
import dev.brewkits.kmpworkmanager.jvm.JvmSchedule
import dev.brewkits.kmpworkmanager.jvm.JvmSinglePlan
import dev.brewkits.kmpworkmanager.jvm.JvmTaskPlan
import dev.brewkits.kmpworkmanager.jvm.JvmTaskRunner
import dev.brewkits.kmpworkmanager.jvm.JvmWorkExecutor
import dev.brewkits.kmpworkmanager.utils.Logger
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The capability table of the durable JVM backend.
 *
 * The durable backend persists its registrations, so it can promise more than the in-process
 * backend - but only what it really implements. The capabilities that are **absent** are the
 * honest part of this table:
 *
 * - `BOOT_RECOVERY` is not declared: there is no operating system launcher in a desktop JVM.
 *   Nothing starts this backend after a reboot; the consumer starts it.
 * - `CONTENT_URI`, `DEVICE_IDLE`, `ALLOW_WHILE_IDLE`, `BATTERY_CONSTRAINTS`,
 *   `STORAGE_CONSTRAINTS`, `NETWORK_CONSTRAINTS`, `UNMETERED_NETWORK_CONSTRAINT` and
 *   `CHARGING_CONSTRAINT` are not declared either. There is no operating system in the middle
 *   that could honour them, so a request carrying one is rejected explicitly instead of being
 *   silently ignored.
 * - `CALENDAR_RECURRENCE` is not declared: the durable backend does not implement the wall-clock
 *   recurrence of the in-process backend yet.
 *
 * The guarantees are about *this* deployment model: **one backend owner per database**. Two
 * backend processes against the same database are not supported and are not advertised.
 */
val durableJvmBackendCapabilities: BackendCapabilities = BackendCapabilities(
    setOf(
        CapabilitySupport(
            BackendCapability.ONE_TIME,
            Guarantee.BEST_EFFORT,
            "The registration is committed to the database before the receipt is returned"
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
            "A registration that was interrupted is retried at most once it is claimed again; " +
                "non-idempotent work is reported as interrupted instead of being replayed"
        ),
        CapabilitySupport(
            BackendCapability.TASK_TAGS,
            Guarantee.GUARANTEED,
            "The tags are indexed in the database, so a tag cancellation survives a restart"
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
            "A snapshot of the persisted state; the state of a running work item is persisted " +
                "by the backend, not by the scheduler"
        ),
        CapabilitySupport(
            BackendCapability.TASK_QUERY,
            Guarantee.BEST_EFFORT,
            "A query over the persisted metadata, not over the scheduler's due-time queue"
        ),
        CapabilitySupport(
            BackendCapability.EXECUTION_HISTORY,
            Guarantee.BEST_EFFORT,
            "The persisted metadata of the finished work; it is pruned by the retention policy"
        ),
        CapabilitySupport(
            BackendCapability.TASK_CHAINS,
            Guarantee.BEST_EFFORT,
            "The steps run in order and the workers of one step run in parallel; the checkpoint " +
                "of a chain survives a restart"
        )
    )
)

/**
 * The opt-in durable JVM backend.
 *
 * ## What it is
 *
 * A backend that persists its registrations in a database the **caller** owns, and that lets a
 * scheduler engine own the due times, the claims and the leases. It implements the same SPI
 * v1 as the in-process [dev.brewkits.kmpworkmanager.jvm.JvmBackend] and reuses the same worker
 * execution and chain orchestration - the two backends run a worker the same way.
 *
 * ## What it guarantees - and what it does not
 *
 * - A registration is committed to the database **before** the receipt is returned. A receipt is
 *   never a promise about work that was only queued in memory.
 * - A process that dies does not lose the registrations: they are in the database.
 * - The execution is **at-least-once**, never exactly-once: a worker that was interrupted in the
 *   middle may run again. Non-idempotent work is not replayed blindly - it is reported as
 *   interrupted.
 * - The supported deployment model is **one backend owner per database**.
 *
 * ## Ownership
 *
 * The caller supplies the JDBC `DataSource` and keeps it. The backend closes its scheduler and
 * nothing else: it never closes the caller's `DataSource`, its pool or a connection it did not
 * borrow.
 *
 * ```kotlin
 * val backend = DurableJvmBackend(dataSource)
 * val runtime = BackendRuntime.create(backend = backend, workerFactory = myFactory)
 * ```
 */
@Suppress("TooManyFunctions", "LargeClass") // The SPI exposes one operation per scheduling concern.
class DurableJvmBackend(
    private val dataSource: DataSource,
    private val config: DurableBackendConfig = DurableBackendConfig()
) : PlatformBackend {

    override val descriptor: BackendDescriptor = BackendDescriptor(
        id = BackendId("jvm-durable"),
        displayName = "KMP WorkManager durable JVM backend",
        spiMajor = BACKEND_SPI_MAJOR
    )

    override val capabilities: BackendCapabilities = durableJvmBackendCapabilities

    private val store = DurableStore(dataSource, config.tableName, config.schedulerTableDdl)

    @Volatile
    private var executionHost: BackendExecutionHost? = null

    @Volatile
    private var backendLogger: BackendLogger = BackendLogger { _, _, _, _ -> }

    @Volatile
    private var closed = false

    /** Set once the recovery finished: until then the backend accepts no operation. */
    @Volatile
    private var ready = false

    private var adapter: DurableSchedulerAdapter? = null
    private var executor: JvmWorkExecutor? = null

    /**
     * The coordination between a registration and the execution it may trigger.
     *
     * The registration is two writes - the scheduler row and the metadata - and the scheduler
     * polls in between. The gate makes the execution wait for the registration of its work id,
     * so that no worker runs before the metadata of its registration is committed.
     */
    private val registrationGate = DurableRegistrationGate()

    /** The bridge between the engine's synchronous handler and Core's suspending workers. */
    private val bridgeJob = kotlinx.coroutines.SupervisorJob()

    /**
     * Starts the backend: validates the storage, migrates the schema, recovers the persisted work
     * and only then accepts operations.
     *
     * The order matters. A backend that accepts an enqueue before the recovery finished could
     * hand out a receipt for a work item that the recovery is about to overwrite. The recovery
     * therefore runs **before** the first operation is admitted, and a failure of the recovery is
     * an explicit startup failure - never a silently empty backend.
     */
    override fun start(context: BackendContext) {
        executionHost = context.executionHost
        backendLogger = context.logger
        requireAutoCommitEnabled()
        // The startup runs synchronously on the caller's thread: the SPI contract of
        // PlatformBackend.start is synchronous, and the readiness gate below only opens after
        // the schema was migrated and the recovery finished.
        store.initialize()
        recover(context.executionHost)
        store.schedulerRows().filter { it.taskName == DurableSchedulerAdapter.WORK_TASK }.forEach { row ->
            decodeRowPayload(row)?.let { payload ->
                registrationGate.publish(
                    row.taskInstance,
                    DurableRegistrationState(DurableRegistrationOutcome.CONSISTENT, payload, row.claimVersion)
                )
            }
        }
        val workerExecutor = JvmWorkExecutor(
            runner = JvmTaskRunner { taskId, workerKey, inputJson, attempt ->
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
        executor = workerExecutor
        val schedulerAdapter = DurableSchedulerAdapter(
            dataSource = dataSource,
            store = store,
            config = config,
            handler = { payload, dueAt, claimVersion -> executeWork(payload, dueAt, claimVersion, workerExecutor) },
            deadHandler = ::handleDeadClaim,
            finishClaim = ::finishClaim
        )
        adapter = schedulerAdapter
        schedulerAdapter.start()
        ready = true
    }

    // ── Registration ───────────────────────────────────────────────────────────────

    /**
     * What a registration settled with.
     *
     * The outcome of a registration belongs to the **payload it wrote**: the coordination uses
     * it to decide whether the execution of that payload may run. Two registrations of one work
     * id that race each other are two different registrations, and the failure of one of them
     * may not decide the fate of the other.
     *
     * The effect is what the registration **did**, not what its call returned: an operation
     * that was refused without touching the registration has no effect on it, and it may not
     * publish an outcome for it.
     */
    private class RegistrationSettlement(
        /** The payload the scheduler row holds after the registration. */
        var identity: DurableWorkPayload,
        var claimVersion: Long? = null,
        /** The registration that was replaced and has to be restored when this one failed. */
        var previous: DurablePreviousRegistration? = null,
        /** What the registration did to the registration of the work item. */
        var effect: DurableRegistrationEffect = DurableRegistrationEffect.REJECTED
    )

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        if (request.policy == ExistingPolicy.QUEUE_ONE_FOLLOW_UP) {
            return BackendResult.Unsupported(BackendCapability.FOLLOW_UP_SCHEDULING)
        }
        validateId(request.id, request.workerKey)?.let { return it }
        unsupportedConstraint(request.constraints)?.let { return it }
        invalidFlex(request)?.let { return it }
        periodicDeadline(request)?.let { return it }
        if (request.trigger is TaskTrigger.ContentUri) {
            return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        }
        val payload = payloadFor(request)
        return register(payload, executionTimeFor(payload))
    }

    override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> {
        notReady()?.let { return it }
        validateChainPolicy(request.policy)?.let { return it }
        if (request.id.isBlank() || request.steps.isEmpty() || request.steps.any { it.isEmpty() }) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "A chain needs an id and non-empty steps")
        }
        request.steps.flatten().forEach { task ->
            unsupportedConstraint(task.constraints ?: Constraints())?.let { return it }
        }
        val payload = chainPayloadFor(request)
        return register(payload, executionTimeFor(payload))
    }

    /**
     * Registers the work item in the database.
     *
     * The receipt is returned **after** the commit: a caller that gets a receipt holds a
     * registration that is in the database. A storage failure is reported as a failure - never
     * as a success.
     *
     * The registration announces itself at the [registrationGate] before its row becomes
     * visible to the scheduler: the scheduler may claim that row and call the execution
     * handler before the metadata is committed, and the execution has to wait for the
     * registration instead of running a worker without the bookkeeping that describes it. The
     * announcement is closed in every case - a success, a storage failure, an exception and a
     * cancellation alike - so that no execution waits forever.
     */
    private suspend fun register(
        payload: DurableWorkPayload,
        executionTime: Instant
    ): BackendResult<ScheduleReceipt> {
        val registration = registrationGate.begin(payload.workId)
        val settlement = RegistrationSettlement(payload)
        return try {
            registerNow(payload, executionTime, registration, settlement)
        } finally {
            // The announcement is closed in every case - a success, a storage failure, an
            // exception and a cancellation alike - so that no execution waits forever. What is
            // published is what the registration **did**: an operation that changed nothing
            // publishes nothing.
            registrationGate.complete(registration)
        }
    }

    /** Writes the registration and its metadata. See [register] for the contract. */
    private suspend fun registerNow(
        payload: DurableWorkPayload,
        executionTime: Instant,
        registration: DurableRegistrationGate.Registration,
        settlement: RegistrationSettlement
    ): BackendResult<ScheduleReceipt> {
        val scheduler = adapter ?: return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        return try {
            // A work id that is registered under a foreign task name has an ambiguous identity:
            // the backend refuses it instead of guessing which row the caller meant. The check
            // is a read: it changes nothing, and it publishes no outcome.
            val foreign = store.taskNamesOf(payload.workId)
                .filter { it != DurableSchedulerAdapter.WORK_TASK }
            if (foreign.isNotEmpty()) {
                return BackendResult.Rejected(
                    RejectionReason.INVALID_REQUEST,
                    "The work id is registered under the task name(s) ${foreign.joinToString()}, " +
                        "which this backend does not own. The foreign registration was left untouched."
                )
            }
            // The two writes of a registration - the row of the scheduler and the metadata of the
            // work item - run under the mutation lock of the work id. A cancellation that ran
            // between them would leave a registration without a row and a metadata that claims the
            // work item is queued. The lock is released before any worker runs.
            //
            // The cancellation of the caller is checked before the first write: a caller that
            // gave up before the registration started does not get a registration. A caller
            // that gave up **after** the first write gets the registration that was really
            // written - the compensation of a failed write gives the database back the state
            // it had before, and the cancellation is passed on afterwards.
            val context = currentCoroutineContext()
            withContextSync {
                registrationGate.withMutationLock(payload.workId) {
                    // The caller may have given up while the lock was waited for: the
                    // registration does not start then.
                    context.ensureActive()
                    try {
                        registerLocked(payload, executionTime, settlement, scheduler) { context.ensureActive() }
                    } finally {
                        val outcome = if (settlement.effect == DurableRegistrationEffect.COMMITTED) {
                            DurableRegistrationOutcome.CONSISTENT
                        } else {
                            DurableRegistrationOutcome.INCONSISTENT
                        }
                        val state = settlement.claimVersion?.let { claimVersion ->
                            DurableRegistrationState(outcome, settlement.identity, claimVersion, settlement.previous)
                        }
                        registrationGate.publish(registration, settlement.effect, state)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // A cancellation is not a storage failure: the caller is told that its call was
            // cancelled. The registration keeps the state that was really reached - the gate
            // publishes it in the `finally` of [register].
            throw cancelled
        } catch (cause: @Suppress("TooGenericExceptionCaught") Throwable) {
            // A storage failure is a failure of the operation, never a silent success.
            BackendResult.Failure(cause)
        }
    }

    /**
     * Writes the registration and its metadata under the mutation lock of the work item.
     *
     * The write of the scheduler row and the write of the metadata are two steps. The scheduler
     * row is written first - it is the authoritative queue - and the metadata follows in its own
     * transaction. A crash between the two leaves a registration without metadata, and the
     * recovery recreates the metadata from the payload: the work item is never lost and it is
     * never registered twice.
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // One branch per existing-work policy.
    private fun registerLocked(
        payload: DurableWorkPayload,
        executionTime: Instant,
        settlement: RegistrationSettlement,
        scheduler: DurableSchedulerAdapter,
        ensureActive: () -> Unit
    ): BackendResult<ScheduleReceipt> {
        // The row as it is right now: it is the snapshot the compensation of a failed
        // registration gives back - its payload and its next run.
        val previousRow = store.schedulerRow(payload.workId)
        val existing = previousRow != null
        var before: DurableRegistrationMetadata? = null
        fun writeScheduler(action: () -> DurableSchedulerAdapter.WriteResult): DurableSchedulerAdapter.WriteResult {
            // Take the snapshot before the scheduler row becomes runnable. The mutation lock
            // keeps a claimed row from completing and becoming writable after this snapshot.
            before = store.registrationMetadata(payload.workId)
            ensureActive()
            return action()
        }
        fun scheduleIfAbsent(): DurableSchedulerAdapter.WriteResult = writeScheduler {
            val created = scheduler.scheduleIfAbsent(payload, executionTime)
            DurableSchedulerAdapter.WriteResult.Written(created = created, changed = created)
        }
        val write: DurableSchedulerAdapter.WriteResult = when (payload.policy) {
            ExistingPolicy.KEEP.name -> {
                if (existing) {
                    // The existing registration keeps its payload *and* its next run time: the
                    // operation changes nothing, and it publishes no outcome for it.
                    DurableSchedulerAdapter.WriteResult.Written(created = false, changed = false)
                } else {
                    scheduleIfAbsent()
                }
            }

            ExistingPolicy.REPLACE.name -> {
                if (existing) {
                    writeScheduler { scheduler.reschedule(payload, executionTime) }
                } else {
                    scheduleIfAbsent()
                }
            }

            ExistingPolicy.UPDATE.name -> {
                if (!existing) {
                    // UPDATE changes an existing registration - it is not an enqueue.
                    DurableSchedulerAdapter.WriteResult.NotFound
                } else {
                    val current = currentPayloadOf(payload.workId)
                    when {
                        current == null -> DurableSchedulerAdapter.WriteResult.NotFound
                        current.trigger::class != payload.trigger::class ->
                            DurableSchedulerAdapter.WriteResult.TriggerMismatch
                        else -> {
                            // The attempt counter and the chain checkpoint belong to the library.
                            val meta = store.metaOf(payload.workId)
                            writeScheduler {
                                scheduler.updatePayload(
                                    payload,
                                    current.copy(
                                        attempt = meta?.attempt ?: current.attempt,
                                        completedStepIndex = meta?.completedStepIndex ?: current.completedStepIndex
                                    )
                                )
                            }
                        }
                    }
                }
            }

            else -> scheduleIfAbsent()
        }
        when (write) {
            is DurableSchedulerAdapter.WriteResult.Written -> {
                if (!write.changed) {
                    settlement.effect = DurableRegistrationEffect.UNCHANGED
                    return BackendResult.Success(ScheduleReceipt(payload.workId))
                }
                settlement.effect = DurableRegistrationEffect.FAILED
                val row = checkNotNull(store.schedulerRow(payload.workId)) {
                    "The written scheduler row is missing"
                }
                settlement.claimVersion = row.claimVersion
                settlement.identity = checkNotNull(decodeRowPayload(row)) { "The written payload cannot be read" }
                writeMetadata(row, write.created, previousRow, settlement, checkNotNull(before))
                return BackendResult.Success(ScheduleReceipt(payload.workId))
            }

            DurableSchedulerAdapter.WriteResult.NotFound -> return BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "There is no registration for '${payload.workId}' to update. " +
                    "REPLACE is the operation that creates a missing registration."
            )

            DurableSchedulerAdapter.WriteResult.TriggerMismatch -> return BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "The trigger kind of '${payload.workId}' cannot be changed by an update: " +
                    "an update keeps the schedule of the registration. REPLACE is the " +
                    "operation that changes the trigger."
            )

            DurableSchedulerAdapter.WriteResult.CurrentlyExecuting -> return BackendResult.Rejected(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                "The work item '${payload.workId}' is running right now; it was not replaced."
            )

            DurableSchedulerAdapter.WriteResult.ConcurrentModification -> return BackendResult.Failure(
                IllegalStateException(
                    "The registration of '${payload.workId}' changed while it was updated."
                ),
                retryable = true
            )
        }
    }

    /**
     * Gives the database back the state it had before a registration that did not commit.
     *
     * A *fresh* registration is removed again, so that a failed enqueue leaves nothing behind.
     * A registration that replaced an existing one keeps the previous registration: it is given
     * back - its payload **and** its next run - because removing the row would lose the work
     * item that was already committed.
     */
    private fun compensateFailedRegistration(
        currentRow: DurableSchedulerRow,
        created: Boolean,
        previousRow: DurableSchedulerRow?,
        settlement: RegistrationSettlement
    ) {
        if (created) {
            // The compensation removes the registration of the failed enqueue - unless the
            // scheduler claimed it in the meantime: a claimed row belongs to the execution
            // that is running, and that execution removes it when it is done. The execution
            // does not run a worker: the registration did not commit.
            if (!currentRow.picked &&
                store.deleteSchedulerRowIfNotPicked(currentRow.taskInstance, currentRow.version)
            ) {
                settlement.claimVersion = null
            }
            return
        }
        // The registration replaced an existing one: the previous registration has to survive
        // the failure. It is given back - its payload and its next run - unless the scheduler
        // claimed the row in the meantime: then the execution restores it when it is done, and
        // it runs no worker in the meantime.
        restorePreviousRegistration(currentRow, previousRow, settlement)
    }

    /**
     * Gives the previous registration back after a failed replacement.
     *
     * A failed replacement keeps the previous registration (ADR-003): its payload **and** its
     * next run are the truth about what was registered before - a periodic registration that
     * was restored with a recomputed schedule would move its cadence. The metadata of the work
     * item still describes the previous registration - the failed write was rolled back - so
     * the restored row and the metadata describe the same registration again.
     *
     * The row may not be written while the scheduler runs it: the engine refuses the write of a
     * claimed row, and the row belongs to the execution that is running. That execution gives
     * the previous registration back in its completion, and it runs no worker in the meantime.
     */
    private fun restorePreviousRegistration(
        currentRow: DurableSchedulerRow,
        previousRow: DurableSchedulerRow?,
        settlement: RegistrationSettlement
    ) {
        if (previousRow == null) return
        val previousPayload = decodeRowPayload(previousRow) ?: return
        val workId = currentRow.taskInstance
        val previousOwner = registrationGate.owner(workId, previousRow.claimVersion)
        val canRun = previousOwner?.outcome == DurableRegistrationOutcome.CONSISTENT &&
            previousOwner.identity == previousPayload
        val scheduler = adapter ?: return
        when (scheduler.restoreRegistration(previousPayload, previousRow.executionTimeMillis)) {
            DurableSchedulerAdapter.RestoreOutcome.Restored -> {
                settlement.identity = previousPayload
                settlement.claimVersion = currentRow.claimVersion + 1
                if (canRun) settlement.effect = DurableRegistrationEffect.COMMITTED
                log(
                    Logger.Level.WARN,
                    "The registration of '$workId' failed; the previous registration " +
                        "was given back"
                )
            }
            DurableSchedulerAdapter.RestoreOutcome.CurrentlyExecuting -> {
                // The row belongs to the execution that is running: that execution gives the
                // previous registration back when it is done, and it runs no worker in the
                // meantime. The information about it belongs to the failed registration and
                // has to survive until that execution handled it.
                settlement.previous = DurablePreviousRegistration(
                    payload = previousPayload,
                    executionTimeMillis = previousRow.executionTimeMillis,
                    canRun = canRun
                )
                log(
                    Logger.Level.WARN,
                    "The registration of '$workId' failed; the previous registration is " +
                        "restored by the execution that claimed the row"
                )
            }
            DurableSchedulerAdapter.RestoreOutcome.NotFound -> {
                settlement.claimVersion = null
                log(
                    Logger.Level.WARN,
                    "The registration of '$workId' failed and the previous registration " +
                        "is gone: the work item was not registered again"
                )
            }
        }
    }

    /** Writes the metadata under the mutation lock, keeping the scheduler reads outside the transaction. */
    private fun writeMetadata(
        row: DurableSchedulerRow,
        created: Boolean,
        previousRow: DurableSchedulerRow?,
        settlement: RegistrationSettlement,
        before: DurableRegistrationMetadata
    ) {
        val workId = row.taskInstance
        var written: DurableRegistrationMetadata? = null
        val failure = try {
            store.transaction { connection ->
                store.upsertMetadata(connection, settlement.identity, DurableWorkState.ENQUEUED)
                written = store.registrationMetadata(connection, workId)
            }
            null
        } catch (cause: @Suppress("TooGenericExceptionCaught") Throwable) {
            cause
        }
        if (failure == null) {
            check(store.schedulerRow(workId)?.matchesRegistration(row) == true) {
                "The scheduler registration of '$workId' changed during its metadata write"
            }
            settlement.effect = DurableRegistrationEffect.COMMITTED
            return
        }

        val committed = try {
            reconcileMetadataFailure(row, created, previousRow, settlement, before, written, failure)
        } catch (cancelled: CancellationException) {
            if (failure !is CancellationException) {
                cancelled.addSuppressed(failure)
                throw cancelled
            }
            if (cancelled !== failure) failure.addSuppressed(cancelled)
            false
        } catch (cause: @Suppress("TooGenericExceptionCaught") Throwable) {
            if (cause !== failure) failure.addSuppressed(cause)
            log(Logger.Level.WARN, "Could not verify or compensate the metadata write of '$workId'", failure)
            false
        }
        if (failure is CancellationException || !committed) throw failure
    }

    /**
     * The pre-write and in-transaction snapshots include the tag index and chain state.
     * Identical snapshots cannot distinguish a committed write from a rollback.
     */
    private fun reconcileMetadataFailure(
        row: DurableSchedulerRow,
        created: Boolean,
        previousRow: DurableSchedulerRow?,
        settlement: RegistrationSettlement,
        before: DurableRegistrationMetadata,
        written: DurableRegistrationMetadata?,
        failure: Throwable
    ): Boolean {
        val workId = row.taskInstance
        val current = store.schedulerRow(workId)
        if (current == null || !current.matchesRegistration(row)) {
            log(Logger.Level.WARN, "The scheduler row of '$workId' no longer belongs to the metadata write", failure)
            return false
        }
        val persisted = store.registrationMetadata(workId)
        return when {
            persisted == written && persisted != before -> {
                settlement.effect = DurableRegistrationEffect.COMMITTED
                log(Logger.Level.WARN, "Read-back confirmed the metadata commit of '$workId'", failure)
                true
            }
            persisted == before && persisted != written -> {
                compensateFailedRegistration(current, created, previousRow, settlement)
                false
            }
            else -> {
                log(Logger.Level.WARN, "Read-back could not determine the metadata commit of '$workId'", failure)
                false
            }
        }
    }

    private fun DurableSchedulerRow.matchesRegistration(expected: DurableSchedulerRow): Boolean =
        claimVersion == expected.claimVersion &&
            executionTimeMillis == expected.executionTimeMillis &&
            taskData.contentEquals(expected.taskData)

    // ── Cancellation ───────────────────────────────────────────────────────────────

    /**
     * Cancels a work item.
     *
     * The cancellation is **two writes**: the row of the scheduler first, the state of the work
     * item in the metadata table afterwards. The two stores can not commit at once, so the
     * cancellation is a **logical** operation that is settled after both writes. When one of
     * them fails, the state of the database is read back before anything is written:
     *
     * - the row of the scheduler is gone and the state says that the work item is cancelled:
     *   the cancellation is complete, although the storage reported an error;
     * - the row of the scheduler is gone and the state still claims that the work item is
     *   queued: the state is written again, so that the work item does not look active - and
     *   the failure is reported to the caller;
     * - the row of the scheduler is still there: the cancellation did not happen, and the
     *   registration is left alone.
     *
     * The registration of the work item is never restored: a work item that was cancelled may
     * not run again, and a worker may not run for a work item whose state is unknown.
     *
     * A storage failure is a failure of the operation - it never escapes this method.
     */
    override fun cancel(id: String): BackendResult<Unit> = cancellationResult { cancelWorkItem(id) }

    private inline fun cancellationResult(block: () -> BackendResult<Unit>): BackendResult<Unit> {
        notReady()?.let { return it }
        return try {
            block()
        } catch (cancelled: CancellationException) {
            // A cancellation is not a storage failure: the caller is told that its call was
            // cancelled.
            throw cancelled
        } catch (cause: @Suppress("TooGenericExceptionCaught") Throwable) {
            // A storage failure of the cancellation is a failure of the operation: the SPI
            // method reports it, it does not throw it at the caller.
            BackendResult.Failure(cause)
        }
    }

    /** Cancels one work item. See [cancel] for the contract. */
    private fun cancelWorkItem(id: String): BackendResult<Unit> {
        val scheduler = adapter ?: return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
        val names = store.taskNamesOf(id)
        if (names.any { it != DurableSchedulerAdapter.WORK_TASK }) {
            return BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "The work id is registered under a task name this backend does not own; " +
                    "the foreign registration was left untouched."
            )
        }
        // The cancellation writes the same two things as a registration: the row of the
        // scheduler and the metadata of the work item. The mutation lock of the work id keeps
        // them together against a registration that runs at the same time: a cancellation
        // between the two writes of a registration would leave a registration without a row
        // and a metadata that claims the work item is queued. The lock is per work id: the
        // cancellations of other work items never wait for it.
        return registrationGate.withMutationLock(id) {
            when (val result = scheduler.cancel(id)) {
                is DurableSchedulerAdapter.WriteResult.Written -> {
                    registrationGate.publish(id, null)
                    // The row of the scheduler is gone. The state of the work item has to say
                    // so too.
                    settleCancellation(id)
                }

                DurableSchedulerAdapter.WriteResult.NotFound -> {
                    registrationGate.publish(id, null)
                    // The metadata may still claim that the work item is queued if an earlier
                    // cancellation stopped between the two writes.
                    settleAbsentRegistration(id)
                }

                DurableSchedulerAdapter.WriteResult.CurrentlyExecuting -> BackendResult.Rejected(
                    RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                    "The work item '$id' is running right now; it was not cancelled."
                )

                DurableSchedulerAdapter.WriteResult.ConcurrentModification -> BackendResult.Failure(
                    IllegalStateException("The registration of '$id' changed while it was cancelled."),
                    retryable = true
                )

                DurableSchedulerAdapter.WriteResult.TriggerMismatch -> BackendResult.Success(Unit)
            }
        }
    }

    /**
     * Writes the cancelled state of a work item whose row of the scheduler is already gone.
     *
     * The write of the state may fail - and the failure is **ambiguous**: the commit may have
     * happened all the same, and an exception does not prove that it did not. The state is
     * therefore read back before anything else is written:
     *
     * - the state says that the work item is cancelled: the cancellation is complete, and the
     *   error of the storage is only a diagnostic;
     * - the state still claims that the work item is queued: the state is written again, so
     *   that the work item does not look active - the row of the scheduler is gone, so it
     *   will not run either way - and the failure is reported to the caller.
     */
    private fun settleCancellation(id: String): BackendResult<Unit> {
        try {
            writeCancelledState(id)
            return BackendResult.Success(Unit)
        } catch (cancelled: CancellationException) {
            // The state of the work item is settled all the same - and the cancellation is
            // passed on to the caller: it is not a storage failure.
            try {
                settleStateOfUnregisteredWorkItem(id)
            } catch (retryCancelled: CancellationException) {
                if (retryCancelled !== cancelled) cancelled.addSuppressed(retryCancelled)
            }
            throw cancelled
        } catch (cause: @Suppress("TooGenericExceptionCaught") Throwable) {
            val readBack = runCatching { store.metaOf(id) }
            (readBack.exceptionOrNull() as? CancellationException)?.let { throw it }
            val state = readBack.getOrNull()?.state
            if (state == DurableWorkState.CANCELLED) {
                // The commit did happen: the work item is cancelled, although the storage
                // reported an error. The cancellation is complete.
                log(
                    Logger.Level.WARN,
                    "The cancellation of '$id' reported an error, but the state of the work item " +
                        "says that it is cancelled"
                )
                return BackendResult.Success(Unit)
            }
            // The state does not describe the cancellation. The work item is not registered any
            // more, so it may not look queued: the state is written again.
            settleStateOfUnregisteredWorkItem(id)
            return BackendResult.Failure(cause)
        }
    }

    /**
     * Writes the cancelled state of a work item whose row of the scheduler is already gone.
     *
     * The write may fail as well - and then the metadata still claims that the work item is
     * queued. The caller receives the cancellation failure. Once storage is writable again,
     * startup reconciliation marks the orphaned metadata as unresolved and records the reason.
     * The original payload was stored in the deleted scheduler row and is unavailable to recovery.
     */
    private fun settleStateOfUnregisteredWorkItem(id: String) {
        val failure = runCatching { writeCancelledState(id) }.exceptionOrNull()
        if (failure is CancellationException) throw failure
        if (failure != null) {
            log(
                Logger.Level.WARN,
                "The cancellation of '$id' failed and its state could not be settled either; " +
                    "the work item is not registered, but its metadata still claims that it " +
                    "is queued",
                failure
            )
        }
    }

    /**
     * Settles the state of a work item that is not registered any more.
     *
     * The work item may still look queued if a previous cancellation removed its scheduler row
     * before committing the terminal state. The caller receives any metadata read failure
     * through [cancel].
     */
    private fun settleAbsentRegistration(id: String): BackendResult<Unit> {
        val meta = store.metaOf(id) ?: return BackendResult.Success(Unit)
        if (meta.state != DurableWorkState.ENQUEUED) return BackendResult.Success(Unit)
        return settleCancellation(id)
    }

    /** Writes the cancelled state of a work item. */
    private fun writeCancelledState(id: String) {
        store.transaction { connection ->
            store.updateMeta(
                connection = connection,
                workId = id,
                state = DurableWorkState.CANCELLED,
                now = config.clock.millis()
            )
        }
    }

    /**
     * Cancels many work items and reports what really happened.
     *
     * Every work item is cancelled on its own path - the mutation lock of its own work id -
     * and a failure of one of them does not stop the others: the caller has to know which
     * part of the cancellation happened.
     */
    private fun cancelEach(ids: List<String>): CancellationSummary {
        var cancelled = 0
        var running = 0
        var refused = 0
        var failure: Throwable? = null
        ids.forEach { id ->
            when (val result = cancel(id)) {
                is BackendResult.Success -> cancelled++
                is BackendResult.Rejected -> {
                    if (result.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING) {
                        running++
                    } else {
                        refused++
                    }
                }
                is BackendResult.Failure -> if (failure == null) failure = result.cause
                else -> Unit
            }
        }
        return CancellationSummary(ids.size, cancelled, running, refused, failure)
    }

    /**
     * The result of a cancellation of many work items.
     *
     * The cancellation of many work items is **partial** by nature: some of them may have been
     * cancelled, some of them may have been running, and some of them may have failed. The
     * summary carries all of it, so that the result of the operation is honest.
     */
    private class CancellationSummary(
        val total: Int,
        val cancelled: Int,
        val running: Int,
        val refused: Int,
        val failure: Throwable?
    )

    /** The failure of a cancellation of many work items. */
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
        val ids = store.schedulerRows()
            .filter { it.taskName == DurableSchedulerAdapter.WORK_TASK }
            .map { it.taskInstance }
        val summary = cancelEach(ids)
        when {
            summary.failure != null -> failureOf(summary, "work items")
            summary.running > 0 -> BackendResult.Rejected(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                "${summary.running} of ${ids.size} work items were running and were not cancelled."
            )
            summary.refused > 0 -> BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "${summary.refused} of ${ids.size} work items were not cancelled: they are " +
                    "registered under a task name this backend does not own."
            )
            else -> BackendResult.Success(Unit)
        }
    }

    override fun cancelByTag(tag: String): BackendResult<Unit> = cancellationResult {
        val ids = store.workIdsByTag(tag)
        val summary = cancelEach(ids)
        when {
            summary.failure != null -> failureOf(summary, "work items with the tag '$tag'")
            summary.running > 0 -> BackendResult.Rejected(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                "${summary.running} of ${ids.size} work items with the tag '$tag' were running."
            )
            summary.refused > 0 -> BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "${summary.refused} of ${ids.size} work items with the tag '$tag' were not " +
                    "cancelled: they are registered under a task name this backend does not own."
            )
            else -> BackendResult.Success(Unit)
        }
    }

    override fun cancelByWorkerKey(workerKey: String): BackendResult<Unit> = cancellationResult {
        val ids = store.workIdsByWorkerKey(workerKey)
        val summary = cancelEach(ids)
        when {
            summary.failure != null -> failureOf(summary, "work items of '$workerKey'")
            summary.running > 0 -> BackendResult.Rejected(
                RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                "${summary.running} of ${ids.size} work items of '$workerKey' were running."
            )
            summary.refused > 0 -> BackendResult.Rejected(
                RejectionReason.INVALID_REQUEST,
                "${summary.refused} of ${ids.size} work items of '$workerKey' were not cancelled: " +
                    "they are registered under a task name this backend does not own."
            )
            else -> BackendResult.Success(Unit)
        }
    }

    // ── Observation ─────────────────────────────────────────────────────────────────

    /**
     * The state of a work item, as a flow of its changes.
     *
     * The state of a durable work item lives in the database, so the observation reads it again
     * and again: it emits the state it read and then every change of it, until the state is
     * terminal. The poll is bounded, so a collector never waits for a state that never comes.
     *
     * The flow is live for the same reason the in-process backend's one is live: the state of a
     * work item is observed while it runs, not only after it finished.
     */
    override fun observeTaskState(id: String): BackendResult<Flow<TaskState>> {
        notReady()?.let { return it }
        return BackendResult.Success(observeState(id))
    }

    /** The persisted state of a work item, as a flow of its changes. */
    private fun observeState(id: String): Flow<TaskState> = flow {
        val deadline = System.currentTimeMillis() + OBSERVATION_TIMEOUT_MILLIS
        var last: TaskState? = null
        while (true) {
            val state = stateOf(id)
            if (state != last) {
                emit(state)
                last = state
            }
            if (state.kind.isTerminalState()) return@flow
            if (System.currentTimeMillis() >= deadline) return@flow
            // The wait happens off the collector's dispatcher: the state lives in a database,
            // so the poll follows the wall clock and not the clock of a test.
            withContext(Dispatchers.IO) { delay(OBSERVATION_POLL_MILLIS) }
        }
    }

    override suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>> {
        notReady()?.let { return it }
        val rows = store.allMeta().filter { row ->
            (query.tags.isEmpty() || query.tags.any { row.workId in store.workIdsByTag(it) }) &&
                (query.workerKeys.isEmpty() || query.workerKeys.any { it == row.workerKey }) &&
                (query.states.isEmpty() || stateKind(row.state) in query.states)
        }
        return BackendResult.Success(rows.map { QueriedTask(it.workId, stateOf(it)) })
    }

    override suspend fun getExecutionHistory(limit: Int): BackendResult<List<ExecutionRecord>> {
        notReady()?.let { return it }
        val records = store.allMeta()
            .filter { it.lastStartedAt != null }
            .take(limit.coerceAtLeast(0))
            .map { row ->
                val started = row.lastStartedAt ?: row.updatedAt
                val ended = row.lastFinishedAt ?: row.updatedAt
                ExecutionRecord(
                    id = UUID.randomUUID().toString(),
                    chainId = row.workId,
                    status = when (row.state) {
                        DurableWorkState.SUCCEEDED -> ExecutionStatus.SUCCESS
                        DurableWorkState.FAILED -> ExecutionStatus.FAILURE
                        DurableWorkState.CANCELLED -> ExecutionStatus.SKIPPED
                        DurableWorkState.UNRESOLVED -> ExecutionStatus.ABANDONED
                        else -> ExecutionStatus.FAILURE
                    },
                    startedAtMs = started,
                    endedAtMs = ended,
                    durationMs = (ended - started).coerceAtLeast(0),
                    totalSteps = 1,
                    completedSteps = if (row.state == DurableWorkState.SUCCEEDED) 1 else 0,
                    errorMessage = row.lastError ?: row.unresolvedReason,
                    retryCount = row.attempt,
                    platform = PLATFORM,
                    workerClassNames = listOf(row.workerKey)
                )
            }
        return BackendResult.Success(records)
    }

    override suspend fun clearExecutionHistory(): BackendResult<Unit> {
        notReady()?.let { return it }
        store.transaction { connection ->
            store.allMeta()
                .filter { it.state.isTerminal() }
                .forEach { store.deleteMeta(connection, it.workId) }
        }
        return BackendResult.Success(Unit)
    }

    // ── Lifecycle ───────────────────────────────────────────────────────────────────

    /**
     * Stops the local execution resources and leaves the persisted work alone.
     *
     * The scheduler is stopped, so nothing is claimed any more. The registrations, their
     * payloads and their chain checkpoints stay in the database: a close is not a cancel, and
     * the caller-owned `DataSource` is never closed.
     */
    override suspend fun close() {
        closed = true
        ready = false
        bridgeJob.cancel()
        adapter?.stop()
        registrationGate.clear()
        adapter = null
        executionHost = null
    }

    // ── Diagnostics and retention ───────────────────────────────────────────────────

    /**
     * How many executions wait at the registration boundary right now.
     *
     * An execution that waits there is an execution whose registration did not commit its
     * metadata yet: the scheduler claimed the row of a registration that is still being
     * written. The worker of such an execution does not run before the metadata is committed.
     */
    internal fun waitingExecutions(): Int = registrationGate.waitingCount()

    /**
     * The work items this build could not resolve.
     *
     * A renamed worker key, an unsupported payload version or a corrupt record end up here:
     * they are never executed blindly and never dropped. The payload bytes are preserved in the
     * database, so that the consumer can repair the item.
     */
    fun unresolvedWork(): List<DurableUnresolvedWork> {
        val quarantined = store.quarantined().map { item ->
            DurableUnresolvedWork(item.workId, item.reason, item.quarantinedAt)
        }
        // The work items that are unresolved or interrupted are visible as well: a renamed
        // worker key and an ambiguous interruption are both things the application has to
        // decide about, and neither of them may disappear silently.
        val ambiguous = store.allMeta()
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
        return (quarantined + ambiguous).distinctBy { it.workId }.sortedBy { it.workId }
    }

    /**
     * Removes the metadata of the work items that finished before [beforeEpochMillis].
     *
     * The retention policy only ever prunes **terminal** work: a pending, a retrying or an
     * unresolved registration is never touched by a purge. The scheduler rows of the pruned work
     * are left alone - a finished one-time work item has no scheduler row any more, and a
     * periodic one keeps its registration.
     */
    fun purgeTerminalHistory(beforeEpochMillis: Long): Int = store.transaction { connection ->
        val rows = store.allMeta().filter { it.state.isTerminal() && it.updatedAt < beforeEpochMillis }
        rows.forEach { store.deleteMeta(connection, it.workId) }
        rows.size
    }

    /**
     * The metadata of the persisted work, as JSON lines.
     *
     * The export contains the identity, the state and the timestamps - **not** the worker input:
     * the input is the caller's data and may hold secrets. It is the tool for a backup of the
     * library's own bookkeeping, not a dump of the payload.
     */
    fun exportMetadata(): String = store.allMeta().joinToString("\n") { row ->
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

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

    // ── The execution ───────────────────────────────────────────────────────────────

    /**
     * Refuses to run a work item whose registration is not committed.
     *
     * A worker that runs without the bookkeeping that describes it has a side effect nobody
     * asked for - and a registration that failed may even have been compensated away while the
     * worker was already running. The work item is therefore reported as unresolved with its
     * diagnostic, and the row of the registration is not left behind: a registration that may
     * not run must not be claimed again.
     *
     * The bookkeeping of **another** registration is not touched: the diagnostic of this work
     * item belongs to this work item, and the metadata of a work item that another registration
     * owns is not this one's to write. The row of another registration is not removed either -
     * it belongs to that registration.
     */
    private fun refuseToRun(
        payload: DurableWorkPayload,
        meta: DurableMetaRow?,
        row: DurableSchedulerRow?,
        rowPayload: DurableWorkPayload?,
        registration: DurableRegistrationState?
    ): DurableExecution {
        val reason = refusalReason(payload, meta, rowPayload, registration)
        markUnresolved(
            payload = payload,
            meta = meta,
            reason = reason,
            removeRegistration = false,
            updateMetadata = ownsMetadata(payload, meta, rowPayload, registration)
        )
        return DurableExecution(completionAfterRefusal(payload, row, rowPayload, registration))
    }

    /** Why the work item was not run. */
    private fun refusalReason(
        payload: DurableWorkPayload,
        meta: DurableMetaRow?,
        rowPayload: DurableWorkPayload?,
        registration: DurableRegistrationState?
    ): String = when {
        registration?.outcome == DurableRegistrationOutcome.INCONSISTENT ->
            "The metadata commit of '${payload.workId}' could not be confirmed; " +
                "the work was not run"
        registration == null ->
            "The outcome of the scheduler claim for '${payload.workId}' is unknown; the work was not run"
        meta == null ->
            "The registration of '${payload.workId}' has no metadata; the work was not run"
        rowPayload != null && rowPayload != payload ->
            "The registration of '${payload.workId}' was replaced by another one; " +
                "the work was not run"
        else ->
            "The metadata of '${payload.workId}' describes another registration; " +
                "the work was not run"
    }

    /**
     * Whether the metadata of the work item belongs to this registration.
     *
     * The metadata of a work item that another registration owns is not this one's to write -
     * it belongs to that registration.
     */
    private fun ownsMetadata(
        payload: DurableWorkPayload,
        meta: DurableMetaRow?,
        rowPayload: DurableWorkPayload?,
        registration: DurableRegistrationState?
    ): Boolean {
        val foreign = rowPayload != null && rowPayload != payload
        val restored = registration?.previous != null
        val describes = meta == null || meta.workerKey == payload.workerKey
        return !restored && !foreign && describes
    }

    /**
     * What the engine is told after the work item was refused.
     *
     * The row of a registration that may not run is removed, so that it is not claimed again.
     * The row of **another** registration is left alone: it belongs to that registration.
     */
    private fun completionAfterRefusal(
        payload: DurableWorkPayload,
        row: DurableSchedulerRow?,
        rowPayload: DurableWorkPayload?,
        registration: DurableRegistrationState?
    ): CompletionHandler<DurableWorkPayload> {
        val previous = registration?.previous
        if (previous != null) {
            // The previous registration is given back: the row keeps the work id, and the
            // registration that was there before is in the database again.
            return rescheduleWithCompletion(previous.payload, previous.executionTimeMillis)
        }
        if (row == null || rowPayload == null || rowPayload == payload) {
            // The row belongs to this registration: it is removed, so that it is not claimed
            // again.
            return removeCompletion()
        }
        // The row belongs to another registration: it is left alone.
        return rescheduleWithCompletion(rowPayload, row.executionTimeMillis)
    }

    /**
     * Runs one claimed registration.
     *
     * The policy decisions live here: the retry decision, the backoff, the terminal state and
     * the cadence of a periodic registration. The engine is only told *when* to run the work
     * again.
     */
    @Suppress("CyclomaticComplexMethod") // The execution policy has one branch per outcome.
    private suspend fun executeWork(
        payload: DurableWorkPayload,
        dueAtEpochMillis: Long,
        claimVersion: Long,
        workerExecutor: JvmWorkExecutor
    ): DurableExecution {
        // A worker runs only when the registration of its work item is committed. The scheduler
        // polls between the two writes of a registration, so it may claim the row of a
        // registration whose metadata is not written yet. The execution waits for that
        // registration here: a worker that runs in that window has its side effect without the
        // bookkeeping that describes it - and a registration that failed may even be compensated
        // away while the worker is already running.
        val observed = registrationGate.await(payload.workId, claimVersion)
        val (meta, refusal) = registrationGate.withMutationLock(payload.workId) {
            val owner = registrationGate.owner(payload.workId, claimVersion)
            val registration = observed?.takeIf { it === owner && it.identity == payload }
            val meta = store.metaOf(payload.workId)
            val row = store.schedulerRow(payload.workId)
            val rowPayload = row?.let(::decodeRowPayload)
            val describes = meta != null &&
                meta.workerKey == payload.workerKey &&
                meta.payloadVersion == payload.schemaVersion
            val ownsRow = row?.picked == true && row.version == claimVersion && rowPayload == payload
            val refusal = when {
                !ownsRow -> {
                    log(Logger.Level.WARN, "The scheduler claim for '${payload.workId}' no longer owns its row")
                    // The completion checks the claim again before touching the scheduler.
                    DurableExecution(removeCompletion())
                }
                registration?.outcome != DurableRegistrationOutcome.CONSISTENT || !describes ->
                    refuseToRun(payload, meta, row, rowPayload, registration)
                else -> null
            }
            meta to refusal
        }
        if (refusal != null) return refusal
        checkNotNull(meta)
        val now = config.clock.millis()
        val attempt = meta.attempt

        // The persisted state of a chain is read **before** anything runs: a state that cannot
        // be interpreted is not guessed. A chain in such a state runs no worker at all - it is
        // reported as unresolved work, with the diagnostic that says what was wrong.
        val readableState = when (val chainState = chainStateOf(payload, meta)) {
            is ChainState.Damaged -> {
                markUnresolved(payload, meta, chainState.reason, removeRegistration = false)
                return DurableExecution(removeCompletion())
            }
            is ChainState.Readable -> chainState
        }

        // Work that is past its deadline is stale: it is skipped, not failed, and it is not
        // revived by a replay either.
        if (payload.deadlineEpochMillis != null && now >= payload.deadlineEpochMillis) {
            store.transaction { connection ->
                store.updateMeta(
                    connection, payload.workId, DurableWorkState.CANCELLED,
                    error = "Deadline exceeded", finishedAt = now, now = now
                )
            }
            return DurableExecution(removeCompletion())
        }

        // A claim that follows a failed run is a **retry**, not a missed occurrence: the
        // retry keeps its own attempt counter and its own deadline, and it never counts as
        // an occurrence of the periodic cadence.
        val isRetry = meta.nextAttemptAt != null
        // The occurrences of a replay that is already running. They are persisted, so that a
        // process death in the middle of the replay resumes the replay instead of losing it.
        val replayInProgress = meta.replayRemaining > 0
        var replayOwed = 0

        if (payload.isPeriodic() && !isRetry) {
            if (replayInProgress) {
                // The replay was interrupted by the death of a process. The owed occurrences are
                // the ones that were persisted - they are not computed again: the schedule
                // moved when the process died, and a new computation would lose the
                // occurrences that were already owed.
                replayOwed = meta.replayRemaining
            } else {
                val interval = payload.intervalMillis() ?: 0L
                val decision = MissedRunPolicy.decide(
                    policy = payload.missedRunPolicy,
                    dueAtEpochMillis = dueAtEpochMillis,
                    nowEpochMillis = now,
                    intervalMillis = interval,
                    isIdempotent = payload.isIdempotent,
                    deadlineEpochMillis = payload.deadlineEpochMillis
                )
                if (decision.action == MissedRunPolicy.Action.SKIP && decision.missedOccurrences > 0) {
                    // The occurrences were missed and the policy says: skip them and wait for the
                    // next regular one. The next occurrence is derived from the occurrence that
                    // was missed, not from the moment of the recovery, so a restart does not move
                    // the schedule - and no catch-up burst is produced.
                    store.transaction { connection ->
                        store.updateMeta(
                            connection = connection,
                            workId = payload.workId,
                            state = DurableWorkState.ENQUEUED,
                            finishedAt = now,
                            now = now
                        )
                    }
                    return DurableExecution(rescheduleAtCompletion(decision.nextOccurrenceEpochMillis))
                }
                if (decision.action == MissedRunPolicy.Action.REPLAY && decision.replayCount > 0) {
                    // This run is the first of the replayed occurrences; the rest are owed. The
                    // count survives a restart, so a crash in the middle of the replay resumes
                    // the replay instead of starting it over.
                    replayOwed = decision.replayCount
                } else if (decision.action == MissedRunPolicy.Action.RUN_ONCE) {
                    // The missed occurrences are collapsed into this one run: it is the only run
                    // that the policy owes, and the cadence continues afterwards.
                    replayOwed = 1
                }
            }
        }

        store.transaction { connection ->
            store.updateMeta(
                connection = connection,
                workId = payload.workId,
                state = DurableWorkState.RUNNING,
                startedAt = now,
                replayRemaining = if (replayOwed > 0) replayOwed else null,
                replayOccurrence = if (replayOwed > 0) meta.replayOccurrence else null,
                now = now
            )
        }

        val plan = planFor(payload, readableState)
        val outcome = workerExecutor.execute(plan, attempt) { progress ->
            when (progress) {
                is JvmChainProgress.StageStarted -> {
                    // The stage that is about to run is persisted before its first worker
                    // starts: it is the boundary of the execution whose outcome would be
                    // unknown if the process died inside the stage.
                    store.transaction { connection ->
                        store.markStageStarted(
                            connection = connection,
                            workId = payload.workId,
                            stageIndex = progress.stageIndex,
                            now = config.clock.millis()
                        )
                    }
                }

                is JvmChainProgress.StageCompleted -> {
                    // The chain checkpoint: the stages that completed and the output of the
                    // last one are persisted together, so that a chain that is recovered
                    // after a process death continues instead of starting over - and the next
                    // stage gets the same input it would have gotten without the death.
                    store.transaction { connection ->
                        store.updateChainCheckpoint(
                            connection = connection,
                            workId = payload.workId,
                            completedStepIndex = progress.completedStages,
                            chainOutput = progress.output?.toString(),
                            now = config.clock.millis()
                        )
                    }
                }
            }
        }
        val finishedAt = config.clock.millis()

        return when (val result = outcome.result) {
            is WorkerResult.Success -> {
                if (payload.isPeriodic()) {
                    val current = store.metaOf(payload.workId)
                    val remaining = current?.replayRemaining ?: 0
                    if (remaining > 0) {
                        // One owed occurrence completed. The ones that are still owed run right
                        // after this one - and the count of the owed occurrences survives a
                        // restart, so a crash in the middle of the replay resumes it.
                        val owed = remaining - 1
                        store.transaction { connection ->
                            store.updateMeta(
                                connection = connection,
                                workId = payload.workId,
                                state = DurableWorkState.ENQUEUED,
                                attempt = 0,
                                clearError = true,
                                clearNextAttemptAt = true,
                                replayRemaining = owed,
                                replayOccurrence = (current?.replayOccurrence ?: 0) + 1,
                                finishedAt = finishedAt,
                                now = finishedAt
                            )
                        }
                        return DurableExecution(
                            if (owed > 0) {
                                rescheduleAtCompletion(finishedAt)
                            } else {
                                rescheduleCompletion(nextDelayMillis(payload))
                            }
                        )
                    }
                    store.transaction { connection ->
                        store.updateMeta(
                            connection = connection,
                            workId = payload.workId,
                            state = DurableWorkState.ENQUEUED,
                            attempt = 0,
                            clearError = true,
                            clearNextAttemptAt = true,
                            replayRemaining = 0,
                            finishedAt = finishedAt,
                            now = finishedAt
                        )
                    }
                    DurableExecution(rescheduleCompletion(nextDelayMillis(payload)))
                } else {
                    store.transaction { connection ->
                        store.updateMeta(
                            connection = connection,
                            workId = payload.workId,
                            state = DurableWorkState.SUCCEEDED,
                            clearError = true,
                            clearNextAttemptAt = true,
                            finishedAt = finishedAt,
                            now = finishedAt
                        )
                    }
                    DurableExecution(removeCompletion())
                }
            }

            is WorkerResult.Failure -> finishFailed(payload, attempt, outcome, result.message, finishedAt)

            is WorkerResult.Retry -> finishFailed(payload, attempt, outcome, result.reason, finishedAt)
        }
    }

    /** Releases an owner after removal or transfers it to a row rescheduled by this claim. */
    private fun finishClaim(payload: DurableWorkPayload, claimVersion: Long, complete: () -> Unit) {
        registrationGate.withMutationLock(payload.workId) {
            val row = store.schedulerRow(payload.workId)
            if (row?.picked != true || row.version != claimVersion || decodeRowPayload(row) != payload) {
                return@withMutationLock
            }
            val owner = registrationGate.owner(payload.workId, claimVersion)?.takeIf { it.identity == payload }
            complete()
            val next = store.schedulerRow(payload.workId)
            // Rescheduling updates the claimed version once, then the next pick increments it again.
            val successor = next?.takeIf { it.claimVersion == claimVersion + 2 }?.let { nextRow ->
                val previous = owner?.previous
                val nextPayload = previous?.payload ?: payload
                val authorized = previous?.canRun ?: (owner?.outcome == DurableRegistrationOutcome.CONSISTENT)
                if (authorized && nextPayload == decodeRowPayload(nextRow)) {
                    DurableRegistrationState(DurableRegistrationOutcome.CONSISTENT, nextPayload, nextRow.claimVersion)
                } else {
                    null
                }
            }
            registrationGate.publish(payload.workId, successor)
        }
    }

    /** Applies the existing replay policy only to a claim whose registration was committed. */
    private fun handleDeadClaim(payload: DurableWorkPayload, claimVersion: Long): DurableExecution {
        val owner = registrationGate.owner(payload.workId, claimVersion)?.takeIf { it.identity == payload }
        if (owner?.outcome != DurableRegistrationOutcome.CONSISTENT) {
            val row = store.schedulerRow(payload.workId)
            return refuseToRun(payload, store.metaOf(payload.workId), row, row?.let(::decodeRowPayload), owner)
        }
        return when (val decision = onDeadExecution(payload)) {
            is DurableSchedulerAdapter.DeadDecision.Revive ->
                DurableExecution(rescheduleAtCompletion(decision.atEpochMillis))
            DurableSchedulerAdapter.DeadDecision.Cancel -> DurableExecution(removeCompletion())
        }
    }

    /**
     * The outcome of a failed run: another attempt, or the terminal failure.
     *
     * The retry decision is the library's, not the engine's: the engine's own retry policy is
     * neutralised, and the attempt counter and the backoff deadline are persisted, so that they
     * survive a restart.
     */
    private fun finishFailed(
        payload: DurableWorkPayload,
        attempt: Int,
        outcome: dev.brewkits.kmpworkmanager.jvm.JvmExecutionOutcome,
        message: String,
        finishedAt: Long
    ): DurableExecution {
        val constraints = constraintsOf(payload.retryPolicy)
        val attemptCap = (outcome.result as? WorkerResult.Retry)?.attemptCap
        val executor = this.executor
        val canRetry = executor != null && executor.canRetry(constraints, attempt, attemptCap)
        return if (canRetry) {
            val delay = executor.backoffDelay(constraints, attempt)
            store.transaction { connection ->
                store.updateMeta(
                    connection = connection,
                    workId = payload.workId,
                    state = DurableWorkState.ENQUEUED,
                    attempt = attempt + 1,
                    error = message,
                    nextAttemptAt = finishedAt + delay,
                    finishedAt = finishedAt,
                    now = finishedAt
                )
            }
            DurableExecution(rescheduleCompletion(delay))
        } else {
            store.transaction { connection ->
                store.updateMeta(
                    connection = connection,
                    workId = payload.workId,
                    state = DurableWorkState.FAILED,
                    error = message,
                    finishedAt = finishedAt,
                    now = finishedAt
                )
            }
            DurableExecution(removeCompletion())
        }
    }

    /** The delay until the next run of a periodic registration: a fixed delay after the run. */
    private fun nextDelayMillis(payload: DurableWorkPayload): Long {
        val trigger = payload.trigger as? DurableTrigger.Periodic ?: return 0L
        val flex = trigger.flexMs ?: 0L
        val periodDelay = trigger.intervalMs - flex / 2L
        return periodDelay.coerceAtLeast(1L)
    }

    // ── The recovery ───────────────────────────────────────────────────────────────

    /**
     * Reconciles the persisted work with the current process.
     *
     * - A registration whose payload cannot be read is **quarantined**: the bytes are preserved,
     *   the reason is recorded, and the work item is reported as unresolved.
     * - A registration whose worker key the host cannot resolve is **quarantined** as well: it is
     *   not executed blindly, and it is not deleted either.
     * - A registration of a foreign writer (a task name this backend does not own) is **left
     *   alone**: it is counted and reported, never adopted and never deleted.
     * - A registration without metadata gets one, so that the state, the tags and the query see
     *   the work that is really registered.
     * - The attempt counter and the chain checkpoint are restored from the metadata.
     * - A registration that was claimed by a dead process is left to the engine's lease: the
     *   engine releases it after [DurableBackendConfig.missedHeartbeatsLimit] missed heartbeats.
     */
    @Suppress("CyclomaticComplexMethod") // One branch per state the recovery has to reconcile.
    private fun recover(host: BackendExecutionHost) {
        val rows = store.schedulerRows()
        var foreign = 0
        var unresolved = 0
        var interrupted = 0
        rows.forEach { row ->
            if (row.taskName != DurableSchedulerAdapter.WORK_TASK) {
                foreign++
                log(
                    Logger.Level.WARN,
                    "A registration under the task name '${row.taskName}' was found and left " +
                        "untouched: this backend does not own that task name."
                )
                return@forEach
            }
            val payload = try {
                DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8))
            } catch (cause: @Suppress("TooGenericExceptionCaught") Throwable) {
                val reason = when (cause) {
                    is UnsupportedPayloadVersionException ->
                        "Unsupported payload version ${cause.foundVersion}"
                    else -> "The payload could not be read: ${cause.message}"
                }
                quarantine(row, reason)
                unresolved++
                return@forEach
            }
            if (!host.supports(payload.workerKey)) {
                quarantine(row, "The worker key '${payload.workerKey}' is not registered any more")
                unresolved++
                return@forEach
            }
            val meta = store.metaOf(payload.workId)
            if (meta == null) {
                // The registration exists but the metadata does not: a crash between the two
                // writes. The metadata is recreated from the payload - the work item is not
                // lost, and it is not registered twice.
                //
                // The exception is a registration that was **claimed** by a process whose
                // bookkeeping was lost: the work item was handed to a worker, and the worker
                // may have had its side effect. The chain checkpoint lives in the metadata
                // table, so the progress of the chain is lost with it - the chain would run
                // from its first stage again. That is only allowed when every stage of it may
                // be repeated; a chain with a stage that may not be repeated is reported as
                // interrupted work instead of being run again.
                if (row.picked && !mayRunFromItsFirstStage(payload)) {
                    markInterrupted(
                        payload,
                        "The registration was claimed by a process whose metadata was lost; " +
                            "the progress of the work is unknown and the work was not run again"
                    )
                    interrupted++
                    return@forEach
                }
                store.transaction { connection ->
                    store.upsertMetadata(connection, payload, DurableWorkState.ENQUEUED)
                }
                return@forEach
            }
            if (payload.updatedAtEpochMillis > meta.updatedAt) {
                // The registration is newer than the metadata: the process died between the
                // write of the row and the write of the metadata. The metadata is refreshed
                // from the row, so that both describe the same registration - the state, the
                // attempt counter and the chain checkpoint stay, they belong to the library.
                store.transaction { connection ->
                    store.refreshMetadata(connection, payload)
                }
            }
            // The persisted state of a chain is read before the work item is handed back to
            // the scheduler: a state that cannot be interpreted is damaged state, and the
            // chain is not run. It is reported as unresolved work - with its diagnostic - and
            // its registration is removed, so that the engine does not claim it again.
            val chainState = chainStateOf(payload, meta)
            if (chainState is ChainState.Damaged) {
                markUnresolved(payload, meta, chainState.reason, removeRegistration = !row.picked)
                unresolved++
                return@forEach
            }
            if (meta.state.isTerminal()) {
                // The work item is over - the process died between the commit of the terminal
                // state and the removal of the registration. The registration is removed now,
                // so that a finished work item never runs again after a restart.
                if (!row.picked) {
                    store.transaction { connection ->
                        store.deleteSchedulerRow(connection, row.taskInstance)
                    }
                }
                return@forEach
            }
            if (meta.state == DurableWorkState.RUNNING) {
                // The execution was interrupted: the process died while the work was running.
                // The registration is still claimed by the dead process, so the engine
                // releases it when the lease expires - and the dead-execution handler applies
                // the idempotency contract of issue #40.
                interrupted++
                return@forEach
            }
        }

        // The work items whose state says "running" but whose registration is gone: the
        // process died between the start of the execution and the commit of its outcome, and
        // the registration was removed meanwhile. The payload is not part of the metadata, so
        // the item cannot be registered again - it stays visible as interrupted work instead
        // of being dropped.
        store.allMeta()
            .filter { it.state == DurableWorkState.RUNNING }
            .filter { meta ->
                rows.none {
                    it.taskName == DurableSchedulerAdapter.WORK_TASK && it.taskInstance == meta.workId
                }
            }
            .forEach { meta ->
                store.transaction { connection ->
                    store.updateMeta(
                        connection = connection,
                        workId = meta.workId,
                        state = DurableWorkState.INTERRUPTED,
                        unresolvedReason = "The registration of the interrupted work item is " +
                            "gone; the outcome is unknown and the work was not replayed",
                        finishedAt = meta.updatedAt,
                        now = config.clock.millis()
                    )
                }
                interrupted++
            }

        // The work items whose metadata claims that they are queued, but whose registration is
        // gone: the process died between the removal of the row of the scheduler and the write
        // of the terminal state - a cancellation that was in flight, or a run whose terminal
        // state was lost. The work item can not be registered again: the payload is not part of
        // the metadata, and a registration is never created out of a metadata row alone. It
        // stays visible as unresolved work with its diagnostic - it may not look queued, and no
        // worker may run for it.
        //
        // The reconciliation is idempotent: a metadata that is already unresolved is not
        // touched again, and a work item that has a registration is left alone.
        store.allMeta()
            .filter { it.state == DurableWorkState.ENQUEUED }
            .filter { meta ->
                rows.none {
                    it.taskName == DurableSchedulerAdapter.WORK_TASK && it.taskInstance == meta.workId
                }
            }
            .forEach { meta ->
                store.transaction { connection ->
                    store.updateMeta(
                        connection = connection,
                        workId = meta.workId,
                        state = DurableWorkState.UNRESOLVED,
                        unresolvedReason = "The registration of the work item is gone; the work " +
                            "item is not registered again and its outcome is unknown",
                        finishedAt = meta.updatedAt,
                        now = config.clock.millis()
                    )
                }
                unresolved++
            }

        if (foreign > 0 || unresolved > 0 || interrupted > 0) {
            log(
                Logger.Level.WARN,
                "The recovery found $foreign foreign registration(s), $unresolved unresolved " +
                    "work item(s) and $interrupted interrupted execution(s). The unresolved and " +
                    "the interrupted items are listed by unresolvedWork()."
            )
        }
    }

    /**
     * The decision about an execution whose process died.
     *
     * The heartbeat timeout of the engine is a **failure-detection heuristic**: it says that
     * the process stopped reporting, not that the external side effect of the worker did not
     * happen. The idempotency assertion of the work item decides what happens next:
     *
     * - an **idempotent** work item may run again: this is the at-least-once path;
     * - a **non-idempotent** work item is not replayed: it stays visible as interrupted work
     *   until the application decides what to do with it.
     *
     * The attempt counter and the retry ceiling belong to the library, so an interrupted run
     * counts as an attempt - exactly like an ordinary failure.
     *
     * For a **chain** the decision is not made by the flag of the whole work item: it is made by
     * the stage that was running when the process died. The flag of the work item is the flag of
     * a single task, and a chain does not have one - the stages carry it, and the stage that was
     * interrupted is the one whose workers may have had a side effect.
     */
    private fun onDeadExecution(payload: DurableWorkPayload): DurableSchedulerAdapter.DeadDecision {
        val now = config.clock.millis()
        val meta = store.metaOf(payload.workId)
        val state = meta?.state
        if (state == DurableWorkState.SUCCEEDED ||
            state == DurableWorkState.FAILED ||
            state == DurableWorkState.CANCELLED
        ) {
            // The work item is over: the registration is only left over from a crash between
            // the commit of the terminal state and the removal of the row. It is removed now:
            // a finished work item never runs again.
            return DurableSchedulerAdapter.DeadDecision.Cancel
        }
        val attempt = meta?.attempt ?: payload.attempt
        val constraints = constraintsOf(payload.retryPolicy)
        val executor = this.executor
        val canRetry = executor != null && executor.canRetry(constraints, attempt, null)
        // The persisted state of a chain is read before the replay decision: an unknown stage
        // is not a proof that the work may be repeated. A state that cannot be interpreted is
        // damaged state - the chain is not replayed, it is reported as unresolved work.
        val chainState = chainStateOf(payload, meta)
        if (chainState is ChainState.Damaged) {
            markUnresolved(payload, meta, chainState.reason, removeRegistration = false)
            return DurableSchedulerAdapter.DeadDecision.Cancel
        }
        val replayable = mayRunAgain(payload)
        return if (replayable && canRetry) {
            store.transaction { connection ->
                if (meta == null) {
                    store.upsertMetadata(connection, payload, DurableWorkState.ENQUEUED)
                }
                store.updateMeta(
                    connection = connection,
                    workId = payload.workId,
                    state = DurableWorkState.ENQUEUED,
                    attempt = attempt + 1,
                    error = "The execution was interrupted; the work is run again",
                    clearNextAttemptAt = true,
                    finishedAt = now,
                    now = now
                )
            }
            DurableSchedulerAdapter.DeadDecision.Revive(now)
        } else if (replayable) {
            // The retry ceiling is reached: the work item is terminally failed.
            store.transaction { connection ->
                if (meta == null) {
                    store.upsertMetadata(connection, payload, DurableWorkState.FAILED)
                }
                store.updateMeta(
                    connection = connection,
                    workId = payload.workId,
                    state = DurableWorkState.FAILED,
                    error = "The execution was interrupted and the retry ceiling is reached",
                    finishedAt = now,
                    now = now
                )
            }
            DurableSchedulerAdapter.DeadDecision.Cancel
        } else {
            // The outcome of the interrupted execution is unknown: the work is not replayed.
            // The item stays visible with its diagnostic - the evidence of the interrupted
            // execution is not deleted, and the application decides what to do with it.
            store.transaction { connection ->
                if (meta == null) {
                    store.upsertMetadata(connection, payload, DurableWorkState.INTERRUPTED)
                }
                store.updateMeta(
                    connection = connection,
                    workId = payload.workId,
                    state = DurableWorkState.INTERRUPTED,
                    unresolvedReason = interruptionReason(payload),
                    finishedAt = now,
                    now = now
                )
            }
            DurableSchedulerAdapter.DeadDecision.Cancel
        }
    }

    /**
     * Whether the interrupted execution may be run again.
     *
     * The answer depends on **what was running** when the process died:
     *
     * - a **single** work item: the assertion of the caller decides, exactly as before;
     * - a **chain** whose stage was running: the stage may only be repeated when *every* worker
     *   of it may be repeated - one worker that is not idempotent is enough to make the outcome
     *   of the whole stage unknown, and the workers of a stage run in parallel;
     * - a **chain** that died *between* two stages: no worker of the chain was running, so no
     *   outcome is unknown and the chain continues at its checkpoint.
     *
     * The stages that are already checkpointed do not influence the decision: their outcome is
     * known, and the chain does not run them again anyway.
     */
    private fun mayRunAgain(payload: DurableWorkPayload): Boolean {
        val stages = payload.chainSteps
        if (stages.isEmpty()) {
            // Not a chain: the assertion of the caller is the whole contract.
            return payload.isIdempotent
        }
        val running = store.runningStageOf(payload.workId)
        if (running == null) {
            // The process died between two stages: nothing of the chain was running.
            return true
        }
        // The state of the chain was checked before: the running stage is a stage of the
        // chain. An index that names no stage is not a proof of idempotency - it is damaged
        // state, and the chain is not replayed.
        val stage = stages.getOrNull(running) ?: return false
        return stage.all { it.isIdempotent }
    }

    /**
     * Whether the work item may be run again from its beginning.
     *
     * The checkpoint of a chain lives in the metadata table. A work item whose metadata was
     * lost lost its progress with it, and a chain would run from its first stage again. That
     * is only allowed when every stage of the chain may be repeated - the assertion of the
     * caller covers the repeat of a stage whose outcome is unknown. A chain with a stage that
     * may not be repeated is not run again.
     *
     * A single work item carries its own assertion in the payload, so it is decided there.
     */
    private fun mayRunFromItsFirstStage(payload: DurableWorkPayload): Boolean =
        if (payload.chainSteps.isEmpty()) {
            payload.isIdempotent
        } else {
            payload.chainSteps.all { stage -> stage.all { step -> step.isIdempotent } }
        }

    /**
     * Reports a work item whose execution may have happened and whose outcome is unknown.
     *
     * The item stays visible as interrupted work - with its diagnostic - and its registration
     * is removed: a registration whose bookkeeping is lost must not be claimed again, or the
     * scheduler would run it over and over.
     */
    private fun markInterrupted(payload: DurableWorkPayload, reason: String) {
        val now = config.clock.millis()
        store.transaction { connection ->
            store.upsertMetadata(connection, payload, DurableWorkState.INTERRUPTED)
            store.updateMeta(
                connection = connection,
                workId = payload.workId,
                state = DurableWorkState.INTERRUPTED,
                unresolvedReason = reason,
                finishedAt = now,
                now = now
            )
            store.deleteSchedulerRow(connection, payload.workId)
        }
        log(Logger.Level.WARN, "The work item '${payload.workId}' is interrupted: $reason")
    }

    /**
     * The diagnostic of an interrupted work item: why it was not replayed.
     *
     * The reason is the evidence the consumer needs: it says that the outcome of the work is
     * unknown and that the library refused to repeat it on its own.
     */
    private fun interruptionReason(payload: DurableWorkPayload): String =
        if (payload.chainSteps.isEmpty()) {
            "The execution was interrupted; the outcome is unknown and the work was not replayed"
        } else {
            "The execution was interrupted in a chain stage that may not be repeated; the " +
                "outcome of that stage is unknown and the chain was not replayed"
        }

    // ── The state of a chain ───────────────────────────────────────────────────────────────

    /**
     * The verdict about the persisted state of a chain.
     *
     * The state of a chain is **persisted**: the checkpoint, the output of the last confirmed
     * stage and the stage that was running. A state that cannot be interpreted is not a state
     * the library may guess its way through - it is damaged state, and the chain must not run.
     */
    private sealed interface ChainState {

        /** The persisted state can be interpreted. */
        data class Readable(
            /** The number of stages the checkpoint confirms. */
            val completedStepIndex: Int,
            /** The output of the last confirmed stage, restored from the checkpoint. */
            val previousOutput: JsonObject?
        ) : ChainState

        /** The persisted state is damaged: the chain must not run. */
        data class Damaged(val reason: String) : ChainState
    }

    /** The output of the last confirmed stage of a chain, as it is persisted. */
    private sealed interface PersistedOutput {
        /** There is no output: the chain has no confirmed stage, or its stage returned none. */
        data object Absent : PersistedOutput

        /** The output is there and it is a JSON object: it can be restored. */
        data class Restored(val output: JsonObject) : PersistedOutput

        /** The output is there but it cannot be read as the JSON object of a stage. */
        data class Damaged(val reason: String) : PersistedOutput
    }

    /**
     * Reads the persisted state of a chain.
     *
     * The state is read, not guessed:
     *
     * - the checkpoint names the stages that are confirmed. It has to name a stage of the
     *   chain: a checkpoint outside of the chain is damaged state;
     * - the running stage names the stage whose outcome would be unknown if the process died
     *   inside it. It has to be a stage of the chain, and it has to be the stage the checkpoint
     *   does not confirm yet: any other combination is damaged state;
     * - the output of the last confirmed stage has to be readable when the next stage merges
     *   it. An output that cannot be read is not "no output": the stage that merges it would
     *   run with another input than it would have run with.
     */
    private fun chainStateOf(payload: DurableWorkPayload, meta: DurableMetaRow?): ChainState {
        val stages = payload.chainSteps
        if (stages.isEmpty()) {
            // Not a chain: there is no checkpoint and no output to interpret.
            return ChainState.Readable(completedStepIndex = 0, previousOutput = null)
        }
        val completed = meta?.completedStepIndex ?: 0
        if (completed < 0 || completed > stages.size) {
            return ChainState.Damaged(
                "The chain checkpoint names $completed confirmed stages, but the chain has " +
                    "${stages.size} stages"
            )
        }
        val running = store.runningStageOf(payload.workId)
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
        return when (val output = restoredChainOutput(payload.workId)) {
            is PersistedOutput.Damaged ->
                if (mergesPreviousOutput(stages, completed)) {
                    ChainState.Damaged(output.reason)
                } else {
                    // The remaining stages do not need the output: the chain continues.
                    ChainState.Readable(completed, previousOutput = null)
                }
            is PersistedOutput.Restored -> ChainState.Readable(completed, output.output)
            PersistedOutput.Absent -> ChainState.Readable(completed, previousOutput = null)
        }
    }

    /**
     * Whether the stage that follows the checkpoint merges the output of the stage before it.
     *
     * Only the first stage of the remaining chain can need the restored output: the stages
     * after it merge the output of their own predecessor, which the executor produces in the
     * same run.
     */
    private fun mergesPreviousOutput(
        stages: List<List<DurableChainStep>>,
        completedStepIndex: Int
    ): Boolean = stages.getOrNull(completedStepIndex)?.any { it.mergeOutputFromPreviousStep } ?: false

    /**
     * Reports a work item whose persisted state cannot be interpreted.
     *
     * The work item runs no worker: a worker that gets an input the library cannot vouch for may
     * have a side effect nobody asked for. The diagnostic is kept, the payload bytes are
     * preserved in the quarantine table, and the registration is removed - a registration
     * whose state cannot be interpreted must not be claimed again, or the scheduler would run
     * it over and over.
     */
    private fun markUnresolved(
        payload: DurableWorkPayload,
        meta: DurableMetaRow?,
        reason: String,
        removeRegistration: Boolean,
        updateMetadata: Boolean = true
    ) {
        val now = config.clock.millis()
        store.transaction { connection ->
            store.quarantinePayload(
                connection = connection,
                workId = payload.workId,
                reason = reason,
                payloadBytes = DurablePayloadCodec.encode(payload).toByteArray(Charsets.UTF_8),
                now = now
            )
            if (removeRegistration) {
                store.deleteSchedulerRow(connection, payload.workId)
            }
            if (updateMetadata) {
                if (meta == null) {
                    store.upsertMetadata(connection, payload, DurableWorkState.UNRESOLVED)
                }
                store.updateMeta(
                    connection = connection,
                    workId = payload.workId,
                    state = DurableWorkState.UNRESOLVED,
                    unresolvedReason = reason,
                    finishedAt = now,
                    now = now
                )
            }
        }
        log(Logger.Level.WARN, "The work item '${payload.workId}' is unresolved: $reason")
    }

    /** The payload of a registration as it is stored right now, or null when there is none. */
    private fun currentPayloadOf(workId: String): DurableWorkPayload? =
        store.schedulerRow(workId)?.let(::decodeRowPayload)

    private fun decodeRowPayload(row: DurableSchedulerRow): DurableWorkPayload? =
        runCatching { DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8)) }
            .getOrNull()

    /** Moves a registration that cannot be executed into the quarantine table. */
    private fun quarantine(row: DurableSchedulerRow, reason: String) {
        val now = config.clock.millis()
        store.transaction { connection ->
            store.quarantine(connection, row.taskInstance, reason, row.taskData, now)
            store.upsertMetadata(
                connection = connection,
                payload = DurableWorkPayload(
                    workId = row.taskInstance,
                    workerKey = "",
                    trigger = DurableTrigger.OneTime(0),
                    updatedAtEpochMillis = now,
                    createdAtEpochMillis = now
                ),
                state = DurableWorkState.UNRESOLVED
            )
            store.updateMeta(
                connection = connection,
                workId = row.taskInstance,
                state = DurableWorkState.UNRESOLVED,
                unresolvedReason = reason,
                now = now
            )
        }
        log(Logger.Level.WARN, "The work item '${row.taskInstance}' is unresolved: $reason")
    }

    // ── Payload building ────────────────────────────────────────────────────────────

    private fun payloadFor(request: BackendTaskRequest): DurableWorkPayload {
        val now = config.clock.millis()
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
            // The missed-run policy of the registration: the default of the backend, unless
            // the caller carries one of its own.
            missedRunPolicy = config.missedRunPolicy,
            anchorEpochMillis = if (request.trigger is TaskTrigger.Periodic) now else null,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now
        )
    }

    private fun chainPayloadFor(request: BackendChainRequest): DurableWorkPayload {
        val now = config.clock.millis()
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

    /** The runtime plan of a persisted payload: the same model the in-process backend uses. */
    private fun planFor(payload: DurableWorkPayload, state: ChainState.Readable): JvmTaskPlan {
        val constraints = constraintsOf(payload.retryPolicy)
        if (payload.chainSteps.isEmpty()) {
            return JvmSinglePlan(
                id = payload.workId,
                workerKey = payload.workerKey,
                inputJson = payload.inputJson,
                schedule = JvmSchedule.OneShot(0),
                constraints = constraints,
                tags = payload.tags.toSet(),
                deadlineEpochMillis = payload.deadlineEpochMillis,
                policy = ExistingPolicy.REPLACE,
                isIdempotent = payload.isIdempotent
            )
        }
        // The checkpoint counts the stages of the **original** chain. The plan continues at the
        // stage the checkpoint names and carries its position, so that the checkpoint of the
        // next stage counts the stages that are really done: an index relative to the
        // remaining stages would name an earlier stage after the second restart.
        // The checkpoint was read before: it names a stage of the chain, or the chain is not
        // run at all. It is not clamped into the chain - a clamped checkpoint would run
        // stages that are confirmed already, or would claim a chain that never ran.
        val completedStepIndex = state.completedStepIndex
        val remaining = payload.chainSteps.drop(completedStepIndex)
        return JvmChainPlan(
            id = payload.workId,
            steps = remaining.map { stage ->
                stage.map { step ->
                    JvmChainStep(
                        workerKey = step.workerKey,
                        inputJson = step.inputJson,
                        constraints = constraintsOf(step.retryPolicy),
                        deadlineMs = step.deadlineEpochMillis,
                        mergeOutputFromPreviousStep = step.mergeOutputFromPreviousStep,
                        isIdempotent = step.isIdempotent
                    )
                }
            },
            tags = payload.tags.toSet(),
            deadlineEpochMillis = payload.deadlineEpochMillis,
            policy = ExistingPolicy.REPLACE,
            firstStepIndex = completedStepIndex,
            // The output of the stage before the first stage of the plan: the checkpoint
            // restored it, and the stage that merges the previous output needs it.
            previousOutput = state.previousOutput
        )
    }

    /**
     * The output of the last confirmed stage of a chain, as it is persisted.
     *
     * The output is stored as the JSON of the object the worker returned. Three states are told
     * apart: there is no output at all, the output is there and it can be read, and the output
     * is there but it cannot be read. The last one is damaged state: it is not read as "no
     * output", because the stage that merges the output would run with another input than it
     * would have run with.
     */
    @Suppress("SwallowedException", "TooGenericExceptionCaught") // The type of the exception is the decision.
    private fun restoredChainOutput(workId: String): PersistedOutput {
        val stored = store.chainOutputOf(workId) ?: return PersistedOutput.Absent
        val element = try {
            Json.parseToJsonElement(stored)
        } catch (cause: Throwable) {
            // The type of the exception is the decision: a broken output is damaged state,
            // and the diagnostic says that it is broken. The message of the exception is not
            // repeated: the output is the worker's own data.
            return PersistedOutput.Damaged(
                "The output of the last confirmed stage of the chain is not valid JSON"
            )
        }
        val output = element as? JsonObject ?: return PersistedOutput.Damaged(
            "The output of the last confirmed stage of the chain is not a JSON object"
        )
        return PersistedOutput.Restored(output)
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

    /** The instant the work is due. */
    private fun executionTimeFor(payload: DurableWorkPayload): Instant = when (val trigger = payload.trigger) {
        is DurableTrigger.OneTime -> Instant.ofEpochMilli(config.clock.millis() + trigger.delayMs)
        is DurableTrigger.Exact -> Instant.ofEpochMilli(trigger.atEpochMillis)
        is DurableTrigger.Periodic -> Instant.ofEpochMilli(config.clock.millis() + trigger.initialDelayMs)
    }

    // ── Internals ───────────────────────────────────────────────────────────────────

    /**
     * Fails fast when the `DataSource` hands out connections with autocommit disabled.
     *
     * The scheduler engine does not commit its own writes when autocommit is disabled, so a
     * successful enqueue would not be durable. The backend does not commit on the caller's
     * behalf and does not change the pool configuration: the `DataSource` belongs to the
     * application, and the fix belongs there.
     */
    private fun requireAutoCommitEnabled() {
        dataSource.connection.use { connection ->
            require(connection.autoCommit) {
                "The scheduler DataSource must hand out connections with autoCommit = true: the " +
                    "scheduler engine does not commit its own writes when autocommit is disabled, " +
                    "so a successful enqueue would not be durable. The DataSource belongs to the " +
                    "application - fix the pool configuration."
            }
        }
    }

    /** Runs the blocking storage work on the IO dispatcher. */
    private suspend fun <T> withContextSync(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun validateId(id: String, workerKey: String): BackendResult.Rejected? = if (id.isBlank() ||
        workerKey.isBlank()
    ) {
        BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Task id and worker key must not be blank")
    } else {
        null
    }

    private fun notReady(): BackendResult.Rejected? = if (closed || !ready) {
        BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
    } else {
        null
    }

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
            "The durable JVM backend cannot honour this constraint; no operating system is involved"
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

    private fun stateOf(row: DurableMetaRow): TaskState = when (row.state) {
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

    private fun stateOf(id: String): TaskState = store.metaOf(id)?.let { stateOf(it) } ?: TaskState.Unknown

    /** The query filter of a persisted state. The states of the library, not of the scheduler. */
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
        /** The platform identifier of the records this backend writes. */
        const val PLATFORM: String = "jvm-durable"

        /** How often the observation of a work item reads the persisted state again. */
        private const val OBSERVATION_POLL_MILLIS: Long = 50L

        /** How long the observation of a work item follows it at most. */
        private const val OBSERVATION_TIMEOUT_MILLIS: Long = 10_000L

        private const val TAG = "KmpWorkManagerDurable"
    }
}

/** A work item that this build could not resolve. */
data class DurableUnresolvedWork(
    val workId: String,
    val reason: String,
    val quarantinedAtEpochMillis: Long
)

/** Whether a state is a state a work item does not leave any more. */
private fun TaskState.Kind.isTerminalState(): Boolean =
    this == TaskState.Kind.SUCCEEDED || this == TaskState.Kind.FAILED || this == TaskState.Kind.CANCELLED
