package dev.brewkits.kmpworkmanager.durable.room

/** The state a durable work item is in. The library owns these states, not the scheduler. */
enum class DurableWorkState {
    ENQUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    UNRESOLVED,
    INTERRUPTED;

    fun isTerminal(): Boolean = this == SUCCEEDED || this == FAILED || this == CANCELLED
}

internal enum class SchedulerTaskStatus { PENDING, CLAIMED }

internal data class SchedulerTaskRow(
    val workId: String,
    val payloadJson: String,
    val dueAtMs: Long,
    val status: SchedulerTaskStatus,
    val claimOwner: String?,
    val leaseExpiresAtMs: Long?,
    val version: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastError: String?
)

internal data class MetaRow(
    val workId: String,
    val workerKey: String,
    val payloadVersion: Int,
    val state: DurableWorkState,
    val attempt: Int,
    val isIdempotent: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val lastStartedAt: Long?,
    val lastFinishedAt: Long?,
    val lastError: String?,
    val unresolvedReason: String?,
    val completedStepIndex: Int,
    val terminal: Boolean,
    val nextAttemptAt: Long?,
    val replayRemaining: Int,
    val replayOccurrence: Int,
    val chainOutput: String?,
    val runningStepIndex: Int?,
    val currentExecutionId: String?,
    val currentIsFollowUp: Boolean,
    /**
     * Whether the current execution is the *immediate* one - the execution a run-now request
     * started - instead of a scheduled one the scheduler started when the task was due.
     */
    val currentExecutionIsImmediate: Boolean,
    val followUpPending: Boolean,
    val followUpExecutionId: String?,
    val followUpPayloadJson: String?,
    val deferredDueMs: Long?,
    val deferredAttempt: Int?,
    val deferredNextAttemptAt: Long?,
    val deferredLastError: String?
)

internal data class ExecutionRow(
    val executionId: String,
    val workId: String,
    val workerKey: String,
    val attempt: Int,
    val status: ExecutionDbStatus,
    val startedAtMs: Long,
    val finishedAtMs: Long?,
    val message: String?,
    val outputJson: String?
)

internal enum class ExecutionDbStatus { RUNNING, SUCCEEDED, FAILED, CANCELLED, SKIPPED, ABANDONED }

internal data class RegistrationMetadata(
    val row: MetaRow?,
    val tags: Set<String>,
    val chainOutput: String?,
    val runningStage: Int?
)

/**
 * A claim as it is handed to the worker: detached data, no Room connection or transaction
 * held. Every mutation of the claimed row afterwards is fenced by owner + version.
 */
internal data class ClaimedWork(
    val workId: String,
    val payload: DurableWorkPayload,
    val payloadJson: String,
    val dueAtMs: Long,
    val owner: String,
    val version: Long,
    val leaseExpiresAtMs: Long,
    val executionId: String,
    val attempt: Int,
    val isFollowUp: Boolean,
    val claimedAtMs: Long
)

/** A work item this build could not resolve; the payload bytes are preserved in quarantine. */
data class DurableQuarantinedItem(
    val workId: String,
    val reason: String,
    val payloadBytes: ByteArray,
    val quarantinedAt: Long
)

/** A work item this build could not resolve or that stopped with an ambiguous outcome. */
data class DurableUnresolvedWork(
    val workId: String,
    val reason: String,
    val quarantinedAtEpochMillis: Long
)

internal data class RecoveryCounts(
    var foreign: Int = 0,
    var unresolved: Int = 0,
    var interrupted: Int = 0
)

internal sealed interface CancelOutcome {
    data object Cancelled : CancelOutcome
    data object CurrentlyExecuting : CancelOutcome
}

internal sealed interface FencedResult<out R> {
    data class Applied<R>(val value: R) : FencedResult<R>
    data object Stale : FencedResult<Nothing>
}

internal class StaleClaimException(message: String) : IllegalStateException(message)

/**
 * The persisted next state of the scheduler row after a claimed run.
 *
 * The backend (which owns KMP retry/periodic/follow-up policy) computes it; the engine only
 * stores and fences it.
 */
internal sealed interface SchedulerNext {
    data object Remove : SchedulerNext

    /**
     * Keeps the work registered for another run at [dueAtMs].
     *
     * [payloadJson] null means the payload of the claimed row stays as it is.
     */
    data class Schedule(
        val dueAtMs: Long,
        val payloadJson: String? = null,
        val lastError: String? = null
    ) : SchedulerNext
}

/**
 * Deterministic synchronization seams for the engine tests (visibility, rollback, crash
 * windows). Production code leaves every hook null; the engine has no sleeps in its
 * correctness path.
 */
internal class EngineHooks {
    var beforeRegistrationWrite: (suspend () -> Unit)? = null
    var afterRegistrationTaskWrite: (suspend () -> Unit)? = null
    var beforeClaimUpdate: (suspend () -> Unit)? = null
    var afterClaimUpdate: (suspend () -> Unit)? = null
    var beforeRescheduleTask: (suspend () -> Unit)? = null
    var beforeDeleteTask: (suspend () -> Unit)? = null
    var beforeMetaUpdate: (suspend () -> Unit)? = null
    var beforeReleaseOwner: (suspend () -> Unit)? = null
}

internal class ClaimTransaction(
    private val connection: androidx.room3.PooledConnection,
    val claim: ClaimedWork,
    private val now: Long,
    private val hooks: EngineHooks = EngineHooks()
) {
    suspend fun meta(): MetaRow? = SchedulerStore.metaRow(connection, claim.workId)

    suspend fun task(): SchedulerTaskRow? = SchedulerStore.taskRow(connection, claim.workId)

    suspend fun upsertMeta(payload: DurableWorkPayload, state: DurableWorkState) {
        SchedulerStore.upsertMetadata(connection, payload, state)
    }

    suspend fun updateMeta(
        state: DurableWorkState,
        attempt: Int? = null,
        error: String? = null,
        unresolvedReason: String? = null,
        startedAt: Long? = null,
        finishedAt: Long? = null,
        completedStepIndex: Int? = null,
        nextAttemptAt: Long? = null,
        replayRemaining: Int? = null,
        replayOccurrence: Int? = null,
        terminal: Boolean? = null,
        clearNextAttemptAt: Boolean = false,
        clearError: Boolean = false,
        currentExecutionId: String? = null,
        setCurrentExecutionId: Boolean = false,
        currentIsFollowUp: Boolean? = null,
        currentExecutionIsImmediate: Boolean? = null,
        followUpPending: Boolean? = null,
        followUpExecutionId: String? = null,
        setFollowUpExecutionId: Boolean = false,
        followUpPayloadJson: String? = null,
        setFollowUpPayloadJson: Boolean = false,
        deferredDueMs: Long? = null,
        setDeferredDueMs: Boolean = false,
        deferredAttempt: Int? = null,
        setDeferredAttempt: Boolean = false,
        deferredNextAttemptAt: Long? = null,
        setDeferredNextAttemptAt: Boolean = false,
        deferredLastError: String? = null,
        setDeferredLastError: Boolean = false,
        runningStepIndex: Int? = null,
        setRunningStepIndex: Boolean = false,
        now: Long? = null
    ) {
        hooks.beforeMetaUpdate?.invoke()
        SchedulerStore.updateMeta(
            connection = connection,
            workId = claim.workId,
            state = state,
            attempt = attempt,
            error = error,
            unresolvedReason = unresolvedReason,
            startedAt = startedAt,
            finishedAt = finishedAt,
            completedStepIndex = completedStepIndex,
            nextAttemptAt = nextAttemptAt,
            replayRemaining = replayRemaining,
            replayOccurrence = replayOccurrence,
            terminal = terminal,
            clearNextAttemptAt = clearNextAttemptAt,
            clearError = clearError,
            now = now ?: this.now,
            currentExecutionId = currentExecutionId,
            setCurrentExecutionId = setCurrentExecutionId,
            currentIsFollowUp = currentIsFollowUp,
            currentExecutionIsImmediate = currentExecutionIsImmediate,
            followUpPending = followUpPending,
            followUpExecutionId = followUpExecutionId,
            setFollowUpExecutionId = setFollowUpExecutionId,
            followUpPayloadJson = followUpPayloadJson,
            setFollowUpPayloadJson = setFollowUpPayloadJson,
            deferredDueMs = deferredDueMs,
            setDeferredDueMs = setDeferredDueMs,
            deferredAttempt = deferredAttempt,
            setDeferredAttempt = setDeferredAttempt,
            deferredNextAttemptAt = deferredNextAttemptAt,
            setDeferredNextAttemptAt = setDeferredNextAttemptAt,
            deferredLastError = deferredLastError,
            setDeferredLastError = setDeferredLastError,
            runningStepIndex = runningStepIndex,
            setRunningStepIndex = setRunningStepIndex
        )
    }

    suspend fun replaceTags(tags: List<String>) {
        SchedulerStore.replaceTags(connection, claim.workId, tags)
    }

    suspend fun markStageStarted(stageIndex: Int, now: Long = this.now) {
        val changed = SchedulerStore.markStageStarted(
            connection, claim.workId, claim.executionId, stageIndex, now
        )
        check(changed == 1) { "The chain stage marker of '${claim.workId}' lost its execution" }
    }

    suspend fun updateChainCheckpoint(completedStepIndex: Int, chainOutput: String?, now: Long = this.now) {
        val changed = SchedulerStore.updateChainCheckpoint(
            connection, claim.workId, claim.executionId, completedStepIndex, chainOutput, now
        )
        check(changed == 1) { "The chain checkpoint of '${claim.workId}' lost its execution" }
    }

    suspend fun rescheduleTask(next: SchedulerNext.Schedule): Boolean {
        hooks.beforeRescheduleTask?.invoke()
        val payloadJson = next.payloadJson ?: claim.payloadJson
        val changed = connection.updateCount(
            """
            UPDATE ${SchedulerSchema.TASK_TABLE}
            SET status = 'PENDING', claim_owner = NULL, lease_expires_at_ms = NULL,
                due_at_ms = ?, payload_json = ?, last_error = ?, version = version + 1,
                updated_at_ms = ?
            WHERE work_id = ? AND status = 'CLAIMED' AND claim_owner = ? AND version = ?
            """.trimIndent(),
            next.dueAtMs, payloadJson, next.lastError, now,
            claim.workId, claim.owner, claim.version
        )
        check(changed == 1) { "The guarded reschedule of '${claim.workId}' lost its claim" }
        return true
    }

    suspend fun deleteTask(): Boolean {
        hooks.beforeDeleteTask?.invoke()
        val changed = connection.updateCount(
            """
            DELETE FROM ${SchedulerSchema.TASK_TABLE}
            WHERE work_id = ? AND status = 'CLAIMED' AND claim_owner = ? AND version = ?
            """.trimIndent(),
            claim.workId, claim.owner, claim.version
        )
        check(changed == 1) { "The guarded removal of '${claim.workId}' lost its claim" }
        return true
    }

    suspend fun finishExecution(
        status: ExecutionDbStatus,
        message: String?,
        outputJson: String?,
        finishedAtMs: Long = now
    ) {
        SchedulerStore.finishExecution(connection, claim.executionId, status, message, outputJson, finishedAtMs)
    }

    suspend fun quarantine(reason: String, payloadBytes: ByteArray, now: Long = this.now) {
        SchedulerStore.quarantinePayload(connection, claim.workId, reason, payloadBytes, now)
    }
}
