@file:Suppress("TooGenericExceptionCaught", "SwallowedException", "LoopWithTooManyJumpStatements")

package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.PooledConnection
import androidx.room3.RoomDatabase
import androidx.room3.useReaderConnection
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import kotlin.random.Random

/** Raised when this engine instance no longer owns the database. */
internal class OwnershipLostException(message: String) : IllegalStateException(message)

internal data class OwnerRow(
    val ownerId: String,
    val leaseExpiresAtMs: Long,
    val updatedAtMs: Long
)

internal sealed interface RegistrationResult {
    data class Success(val outcome: RegistrationOutcome, val executionId: String? = null) : RegistrationResult
    data class Rejected(val reason: RejectionReason, val message: String?) : RegistrationResult
    data class Unsupported(val capability: BackendCapability, val message: String?) : RegistrationResult
}

internal enum class RegistrationOutcome { CREATED, KEPT, REPLACED, UPDATED, FOLLOW_UP_QUEUED, COALESCED }

internal sealed interface RunNowResult {
    data class Started(val executionId: String) : RunNowResult
    data class Coalesced(val executionId: String) : RunNowResult
    data class Queued(val executionId: String) : RunNowResult
    data object Unknown : RunNowResult
    data object Cancelled : RunNowResult
    data object DeadlinePassed : RunNowResult
    data class Failed(val message: String) : RunNowResult
}

internal sealed interface ExpiredClaim {
    data class Decoded(val claim: ClaimedWork, val meta: MetaRow?, val rawPayloadJson: String) : ExpiredClaim
    data class Undecodable(val row: SchedulerTaskRow, val reason: String) : ExpiredClaim
}

internal data class PollResult(
    val claim: ClaimedWork? = null,
    val ownershipLost: Boolean = false
)

/**
 * The Room-backed durable scheduler engine.
 *
 * The engine owns due-work decisions, atomic claim, owner+version fencing, leases, absolute
 * retry deadlines, startup recovery, the single-owner lease and guarded state transitions.
 * Room owns durable state, schema versioning/migrations and the transaction boundary.
 *
 * Every write is one Room IMMEDIATE write transaction. A claim is returned as detached data:
 * no Room connection or transaction is held while a worker executes.
 */
@Suppress("LargeClass", "TooManyFunctions")
internal class RoomSchedulerEngine(
    val db: RoomDatabase,
    val clock: DurableClock,
    val ownerId: String = newId("owner"),
    val leaseDurationMs: Long = 4_000L,
    val ownerLeaseDurationMs: Long = leaseDurationMs * 2,
    private val executionRetention: Int = 500,
    val hooks: EngineHooks = EngineHooks()
) {
    private var ownerLeaseKnownUntil: Long = 0L
    private var ownerRenewedAt: Long = 0L

    @Volatile
    var closed: Boolean = false
        private set

    fun close() {
        closed = true
    }

    // ── Schema and ownership ────────────────────────────────────────────────────────────

    suspend fun initializeSchema(
        legacyTable: String,
        now: Long = clock.nowMillis(),
        schemaHooks: SchedulerSchema.SchemaHooks = SchedulerSchema.SchemaHooks()
    ): Int = SchedulerSchema.initialize(db, legacyTable, now, schemaHooks)

    suspend fun acquireOwner(now: Long = clock.nowMillis()): Long = db.schedulerWrite { connection ->
        val existing = connection.queryRows(
            "SELECT owner_id, lease_expires_at_ms, updated_at_ms FROM ${SchedulerSchema.OWNER_TABLE} WHERE id = 1"
        ) {
            OwnerRow(it.getText(0), it.getLong(1), it.getLong(2))
        }.firstOrNull()
        if (existing != null && existing.ownerId != ownerId && existing.leaseExpiresAtMs > now) {
            throw DurableOwnershipException(existing.ownerId, existing.leaseExpiresAtMs)
        }
        val lease = now + ownerLeaseDurationMs
        connection.updateCount(
            """
            INSERT INTO ${SchedulerSchema.OWNER_TABLE} (id, owner_id, lease_expires_at_ms, updated_at_ms)
            VALUES (1, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                owner_id = excluded.owner_id,
                lease_expires_at_ms = excluded.lease_expires_at_ms,
                updated_at_ms = excluded.updated_at_ms
            """.trimIndent(),
            ownerId, lease, now
        )
        ownerLeaseKnownUntil = lease
        ownerRenewedAt = now
        lease
    }

    suspend fun renewOwner(now: Long = clock.nowMillis()): Boolean {
        if (closed) return false
        val renewed = db.schedulerWrite { connection ->
            if (closed) return@schedulerWrite false
            val lease = now + ownerLeaseDurationMs
            val changed = connection.updateCount(
                "UPDATE ${SchedulerSchema.OWNER_TABLE} SET lease_expires_at_ms = ?, updated_at_ms = ? " +
                    "WHERE id = 1 AND owner_id = ?",
                lease, now, ownerId
            )
            if (changed == 1) {
                ownerLeaseKnownUntil = lease
                ownerRenewedAt = now
                true
            } else {
                false
            }
        }
        return renewed
    }

    suspend fun releaseOwner() {
        db.schedulerWrite { connection ->
            hooks.beforeReleaseOwner?.invoke()
            connection.updateCount(
                "DELETE FROM ${SchedulerSchema.OWNER_TABLE} WHERE id = 1 AND owner_id = ?",
                ownerId
            )
        }
    }

    suspend fun ownerInfo(): OwnerRow? = db.useReaderConnection { connection ->
        connection.queryRows(
            "SELECT owner_id, lease_expires_at_ms, updated_at_ms FROM ${SchedulerSchema.OWNER_TABLE} WHERE id = 1"
        ) { OwnerRow(it.getText(0), it.getLong(1), it.getLong(2)) }.firstOrNull()
    }

    /**
     * Renews the owner lease when half of it has elapsed.
     *
     * @return false when this engine is no longer the owner.
     */
    suspend fun ensureOwnership(now: Long = clock.nowMillis()): Boolean {
        if (closed) return false
        val remaining = ownerLeaseKnownUntil - now
        if (remaining <= 0L || remaining < ownerLeaseDurationMs / 2) {
            return renewOwner(now)
        }
        return true
    }

    suspend fun isCurrentOwner(now: Long = clock.nowMillis()): Boolean = db.useReaderConnection { connection ->
        connection.isOwner(ownerId, now)
    }

    private suspend fun PooledConnection.isOwner(ownerId: String, now: Long): Boolean {
        val count = scalarInt(
            "SELECT count(*) FROM ${SchedulerSchema.OWNER_TABLE} " +
                "WHERE id = 1 AND owner_id = ? AND lease_expires_at_ms > ?",
            ownerId, now
        ) ?: 0
        return count == 1
    }

    private suspend fun PooledConnection.requireOwner(now: Long) {
        if (!isOwner(ownerId, now)) {
            throw OwnershipLostException(
                "The engine '${ownerId}' no longer owns the database; the operation was refused"
            )
        }
    }

    // ── Registration ────────────────────────────────────────────────────────────────────

    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    suspend fun register(
        payload: DurableWorkPayload,
        payloadJson: String,
        dueAtMs: Long,
        policy: ExistingPolicy,
        now: Long = clock.nowMillis()
    ): RegistrationResult = db.schedulerWrite { connection ->
        connection.requireOwner(now)
        val row = SchedulerStore.taskRow(connection, payload.workId)
        val meta = SchedulerStore.metaRow(connection, payload.workId)
        when (policy) {
            ExistingPolicy.KEEP -> {
                if (row != null) {
                    return@schedulerWrite RegistrationResult.Success(RegistrationOutcome.KEPT)
                }
                insertRegistration(connection, payload, payloadJson, dueAtMs, now)
                RegistrationResult.Success(RegistrationOutcome.CREATED)
            }

            ExistingPolicy.REPLACE -> {
                if (row != null && row.status == SchedulerTaskStatus.CLAIMED) {
                    return@schedulerWrite RegistrationResult.Rejected(
                        RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                        "The work item '${payload.workId}' is running right now; it was not replaced."
                    )
                }
                if (row == null) {
                    insertRegistration(connection, payload, payloadJson, dueAtMs, now)
                } else {
                    connection.updateCount(
                        """
                        UPDATE ${SchedulerSchema.TASK_TABLE}
                        SET payload_json = ?, due_at_ms = ?, status = 'PENDING', claim_owner = NULL,
                            lease_expires_at_ms = NULL, last_error = NULL, version = version + 1,
                            updated_at_ms = ?
                        WHERE work_id = ? AND status = 'PENDING' AND version = ?
                        """.trimIndent(),
                        payloadJson, dueAtMs, now, payload.workId, row.version
                    )
                    SchedulerStore.upsertMetadata(connection, payload, DurableWorkState.ENQUEUED)
                }
                RegistrationResult.Success(RegistrationOutcome.REPLACED)
            }

            ExistingPolicy.UPDATE -> {
                if (row == null) {
                    return@schedulerWrite RegistrationResult.Rejected(
                        RejectionReason.UNKNOWN_TASK,
                        "There is no registration for '${payload.workId}' to update. " +
                            "REPLACE is the operation that creates a missing registration."
                    )
                }
                if (row.status == SchedulerTaskStatus.CLAIMED) {
                    return@schedulerWrite RegistrationResult.Rejected(
                        RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                        "The work item '${payload.workId}' is running right now; it was not replaced."
                    )
                }
                val current = runCatching { DurablePayloadCodec.decode(row.payloadJson) }.getOrNull()
                    ?: return@schedulerWrite RegistrationResult.Rejected(
                        RejectionReason.INVALID_REQUEST,
                        "The persisted payload of '${payload.workId}' cannot be read; it was not updated."
                    )
                if (current.trigger::class != payload.trigger::class) {
                    return@schedulerWrite RegistrationResult.Rejected(
                        RejectionReason.INVALID_REQUEST,
                        "The trigger kind of '${payload.workId}' cannot be changed by an update: " +
                            "an update keeps the schedule of the registration. REPLACE is the " +
                            "operation that changes the trigger."
                    )
                }
                val merged = payload.copy(
                    trigger = current.trigger,
                    attempt = meta?.attempt ?: current.attempt,
                    anchorEpochMillis = current.anchorEpochMillis,
                    createdAtEpochMillis = current.createdAtEpochMillis,
                    completedStepIndex = meta?.completedStepIndex ?: current.completedStepIndex
                )
                val mergedJson = DurablePayloadCodec.encode(merged)
                connection.updateCount(
                    """
                    UPDATE ${SchedulerSchema.TASK_TABLE}
                    SET payload_json = ?, version = version + 1, updated_at_ms = ?
                    WHERE work_id = ? AND status = 'PENDING' AND version = ?
                    """.trimIndent(),
                    mergedJson, now, payload.workId, row.version
                )
                hooks.afterRegistrationTaskWrite?.invoke()
                SchedulerStore.updateRequestMetadata(connection, merged, now)
                RegistrationResult.Success(RegistrationOutcome.UPDATED)
            }

            ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> {
                if (row == null) {
                    insertRegistration(connection, payload, payloadJson, dueAtMs, now)
                    return@schedulerWrite RegistrationResult.Success(RegistrationOutcome.CREATED)
                }
                if (row.status == SchedulerTaskStatus.PENDING) {
                    return@schedulerWrite RegistrationResult.Success(RegistrationOutcome.COALESCED)
                }
                if (meta?.followUpPending == true) {
                    return@schedulerWrite RegistrationResult.Success(
                        RegistrationOutcome.COALESCED,
                        executionId = meta.followUpExecutionId
                    )
                }
                val followUpId = newId("exec")
                SchedulerStore.insertExecution(
                    connection, followUpId, payload.workId, payload.workerKey, 0, now
                )
                val currentMeta = meta ?: run {
                    val currentPayload = runCatching { DurablePayloadCodec.decode(row.payloadJson) }
                        .getOrDefault(payload)
                    SchedulerStore.upsertMetadata(connection, currentPayload, DurableWorkState.RUNNING)
                    SchedulerStore.metaRow(connection, payload.workId)
                }
                SchedulerStore.updateMeta(
                    connection = connection,
                    workId = payload.workId,
                    state = DurableWorkState.RUNNING,
                    now = now,
                    currentExecutionId = currentMeta?.currentExecutionId ?: followUpId,
                    setCurrentExecutionId = currentMeta?.currentExecutionId == null,
                    followUpPending = true,
                    followUpExecutionId = followUpId,
                    setFollowUpExecutionId = true,
                    followUpPayloadJson = payloadJson,
                    setFollowUpPayloadJson = true
                )
                RegistrationResult.Success(RegistrationOutcome.FOLLOW_UP_QUEUED, followUpId)
            }
        }
    }

    private suspend fun insertRegistration(
        connection: PooledConnection,
        payload: DurableWorkPayload,
        payloadJson: String,
        dueAtMs: Long,
        now: Long
    ) {
        hooks.beforeRegistrationWrite?.invoke()
        connection.updateCount(
            """
            INSERT OR REPLACE INTO ${SchedulerSchema.TASK_TABLE} (
                work_id, payload_json, due_at_ms, status, claim_owner, lease_expires_at_ms,
                version, created_at_ms, updated_at_ms, last_error
            ) VALUES (?, ?, ?, 'PENDING', NULL, NULL, ?, ?, ?, NULL)
            """.trimIndent(),
            payload.workId, payloadJson, dueAtMs, newVersionSeed(), now, now
        )
        hooks.afterRegistrationTaskWrite?.invoke()
        SchedulerStore.upsertMetadata(connection, payload, DurableWorkState.ENQUEUED)
    }

    // ── Claim, heartbeat and fenced transitions ─────────────────────────────────────────

    @Suppress("CyclomaticComplexMethod")
    suspend fun claimNext(
        now: Long = clock.nowMillis(),
        leaseMs: Long = leaseDurationMs,
        limit: Int = 8
    ): PollResult = try {
        val claim = db.schedulerWrite { connection ->
            if (!connection.isOwner(ownerId, now)) {
                throw OwnershipLostException("The engine '${ownerId}' lost the database ownership")
            }
            val candidates = connection.queryRows(
                """
                SELECT t.work_id, t.version
                FROM ${SchedulerSchema.TASK_TABLE} t
                JOIN ${SchedulerSchema.META_TABLE} m ON m.work_id = t.work_id
                WHERE t.status = 'PENDING' AND t.due_at_ms <= ? AND m.state = 'ENQUEUED'
                ORDER BY t.due_at_ms ASC, t.work_id ASC
                LIMIT ?
                """.trimIndent(),
                now, limit
            ) { it.getText(0) to it.getLong(1) }

            for ((workId, version) in candidates) {
                val row = SchedulerStore.taskRow(connection, workId) ?: continue
                val payload = try {
                    DurablePayloadCodec.decode(row.payloadJson)
                } catch (cause: Throwable) {
                    val reason = when (cause) {
                        is UnsupportedPayloadVersionException ->
                            "Unsupported payload version ${cause.foundVersion}"
                        else -> "The payload could not be read: ${cause.message}"
                    }
                    SchedulerStore.quarantinePayload(
                        connection, workId, reason, row.payloadJson.encodeToByteArray(), now
                    )
                    SchedulerStore.updateMeta(
                        connection, workId, DurableWorkState.UNRESOLVED,
                        unresolvedReason = reason, now = now
                    )
                    SchedulerStore.deleteTaskRow(connection, workId)
                    continue
                }
                val meta = SchedulerStore.metaRow(connection, workId) ?: continue
                val newVersion = row.version + 1
                hooks.beforeClaimUpdate?.invoke()
                val changed = connection.updateCount(
                    """
                    UPDATE ${SchedulerSchema.TASK_TABLE}
                    SET status = 'CLAIMED', claim_owner = ?, lease_expires_at_ms = ?,
                        version = ?, updated_at_ms = ?
                    WHERE work_id = ? AND status = 'PENDING' AND version = ? AND due_at_ms <= ?
                    """.trimIndent(),
                    ownerId, now + leaseMs, newVersion, now, workId, version, now
                )
                if (changed != 1) continue
                hooks.afterClaimUpdate?.invoke()

                val preassigned = meta.currentExecutionId?.takeIf { id ->
                    SchedulerStore.executionRow(connection, id)?.status == ExecutionDbStatus.RUNNING
                }
                val executionId = preassigned ?: newId("exec")
                // A preassigned execution that is not a follow-up is the execution a run-now
                // request booked: it is the *immediate* execution of the task. The scheduler
                // starts a scheduled execution otherwise, and a follow-up stays a follow-up.
                val immediate = preassigned != null && !meta.currentIsFollowUp
                SchedulerStore.insertExecution(
                    connection, executionId, workId, payload.workerKey, meta.attempt, now
                )
                val metaChanged = connection.updateCount(
                    """
                    UPDATE ${SchedulerSchema.META_TABLE}
                    SET state = ?, last_started_at = ?, current_execution_id = ?, updated_at = ?,
                        running_step_index = NULL, ${SchedulerSchema.META_CURRENT_IS_IMMEDIATE} = ?
                    WHERE work_id = ? AND state = 'ENQUEUED'
                    """.trimIndent(),
                    DurableWorkState.RUNNING.name, now, executionId, now, if (immediate) 1 else 0, workId
                )
                check(metaChanged == 1) {
                    "The registration/execution gate of '$workId' lost its metadata"
                }
                return@schedulerWrite ClaimedWork(
                    workId = workId,
                    payload = payload,
                    payloadJson = row.payloadJson,
                    dueAtMs = row.dueAtMs,
                    owner = ownerId,
                    version = newVersion,
                    leaseExpiresAtMs = now + leaseMs,
                    executionId = executionId,
                    attempt = meta.attempt,
                    isFollowUp = meta.currentIsFollowUp,
                    claimedAtMs = now
                )
            }
            null
        }
        PollResult(claim = claim)
    } catch (lost: OwnershipLostException) {
        PollResult(ownershipLost = true)
    }

    /** Extends the lease of a claim with a single owner/version-guarded update. */
    suspend fun heartbeat(
        claim: ClaimedWork,
        now: Long = clock.nowMillis(),
        leaseMs: Long = leaseDurationMs
    ): Boolean {
        if (closed) return false
        return db.schedulerWrite { connection ->
            if (closed) return@schedulerWrite false
            if (!connection.isOwner(ownerId, now)) return@schedulerWrite false
            connection.updateCount(
                """
                UPDATE ${SchedulerSchema.TASK_TABLE}
                SET lease_expires_at_ms = ?, updated_at_ms = ?
                WHERE work_id = ? AND status = 'CLAIMED' AND claim_owner = ? AND version = ?
                """.trimIndent(),
                now + leaseMs, now, claim.workId, claim.owner, claim.version
            ) == 1
        }
    }

    private fun ensureOpen() {
        check(!closed) { "The Room scheduler engine is closed" }
    }

    /**
     * Runs [block] in one Room write transaction, fenced by the claim's owner and version.
     *
     * A stale owner (whose claim was recovered or taken over) matches zero rows and the block
     * is never invoked: no metadata, scheduler row or execution outcome is mutated.
     */
    suspend fun <R> withClaim(
        claim: ClaimedWork,
        now: Long,
        block: suspend ClaimTransaction.() -> R
    ): FencedResult<R> {
        ensureOpen()
        return db.schedulerWrite { connection ->
            ensureOpen()
            if (!connection.isOwner(ownerId, now)) {
                throw OwnershipLostException("The engine '${ownerId}' lost the database ownership")
            }
            val owns = connection.scalarInt(
                """
                SELECT count(*) FROM ${SchedulerSchema.TASK_TABLE}
                WHERE work_id = ? AND status = 'CLAIMED' AND claim_owner = ? AND version = ?
                """.trimIndent(),
                claim.workId, claim.owner, claim.version
            ) ?: 0
            if (owns != 1) return@schedulerWrite FencedResult.Stale
            val result = ClaimTransaction(connection, claim, now, hooks).block()
            FencedResult.Applied(result)
        }
    }

    // ── Cancellation ────────────────────────────────────────────────────────────────────

    suspend fun cancel(workId: String, now: Long = clock.nowMillis()): CancelOutcome =
        db.schedulerWrite { connection ->
            connection.requireOwner(now)
            val row = SchedulerStore.taskRow(connection, workId)
            val meta = SchedulerStore.metaRow(connection, workId)
            if (row == null) {
                if (meta?.state == DurableWorkState.ENQUEUED) {
                    settleCancelled(connection, workId, meta, now)
                } else {
                    cancelPendingExecutions(connection, meta, now)
                }
                return@schedulerWrite CancelOutcome.Cancelled
            }
            if (row.status == SchedulerTaskStatus.CLAIMED) {
                return@schedulerWrite CancelOutcome.CurrentlyExecuting
            }
            // The durable cancellation intent is written before the pending row is removed, in
            // the same transaction.
            settleCancelled(connection, workId, meta, now)
            val removed = connection.updateCount(
                """
                DELETE FROM ${SchedulerSchema.TASK_TABLE}
                WHERE work_id = ? AND status = 'PENDING' AND version = ?
                """.trimIndent(),
                workId, row.version
            )
            check(removed == 1) { "The guarded cancellation of '$workId' lost its row" }
            CancelOutcome.Cancelled
        }

    private suspend fun settleCancelled(
        connection: PooledConnection,
        workId: String,
        meta: MetaRow?,
        now: Long
    ) {
        cancelPendingExecutions(connection, meta, now)
        SchedulerStore.updateMeta(
            connection = connection,
            workId = workId,
            state = DurableWorkState.CANCELLED,
            clearNextAttemptAt = true,
            followUpPending = false,
            currentIsFollowUp = false,
            setCurrentExecutionId = true,
            currentExecutionId = null,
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
    }

    private suspend fun cancelPendingExecutions(connection: PooledConnection, meta: MetaRow?, now: Long) {
        if (meta == null) return
        val pending = buildSet {
            meta.currentExecutionId?.let { id ->
                if (SchedulerStore.executionRow(connection, id)?.status == ExecutionDbStatus.RUNNING) add(id)
            }
            if (meta.followUpPending) meta.followUpExecutionId?.let { add(it) }
        }
        pending.forEach { id ->
            SchedulerStore.finishExecution(
                connection, id, ExecutionDbStatus.CANCELLED, "The work item was cancelled", null, now
            )
        }
    }

    // ── Run-now ─────────────────────────────────────────────────────────────────────────

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    suspend fun runNow(workId: String, now: Long = clock.nowMillis()): RunNowResult =
        db.schedulerWrite { connection ->
            connection.requireOwner(now)
            val row = SchedulerStore.taskRow(connection, workId)
            val meta = SchedulerStore.metaRow(connection, workId)
            if (row == null) {
                return@schedulerWrite if (meta?.state == DurableWorkState.CANCELLED) {
                    RunNowResult.Cancelled
                } else {
                    RunNowResult.Unknown
                }
            }
            if (meta?.state == DurableWorkState.CANCELLED) return@schedulerWrite RunNowResult.Cancelled
            val payload = runCatching { DurablePayloadCodec.decode(row.payloadJson) }.getOrNull()
                ?: return@schedulerWrite RunNowResult.Failed("The persisted payload cannot be read")
            val nowMeta = meta ?: return@schedulerWrite RunNowResult.Failed("The metadata is missing")
            val deadline = payload.deadlineEpochMillis
            if (deadline != null && now >= deadline) {
                return@schedulerWrite RunNowResult.DeadlinePassed
            }
            if (row.status == SchedulerTaskStatus.CLAIMED) {
                if (nowMeta.followUpPending && nowMeta.followUpExecutionId != null) {
                    return@schedulerWrite RunNowResult.Queued(nowMeta.followUpExecutionId)
                }
                // A run-now request that arrives while the *immediate* execution of the task
                // runs is coalesced into it: the running execution satisfies the request and
                // no second execution starts next to it.
                val runningImmediate = nowMeta.currentExecutionId?.takeIf { id ->
                    nowMeta.currentExecutionIsImmediate &&
                        SchedulerStore.executionRow(connection, id)?.status == ExecutionDbStatus.RUNNING
                }
                if (runningImmediate != null) {
                    return@schedulerWrite RunNowResult.Coalesced(runningImmediate)
                }
                val followUpId = newId("exec")
                SchedulerStore.insertExecution(
                    connection, followUpId, workId, payload.workerKey, 0, now
                )
                SchedulerStore.updateMeta(
                    connection = connection,
                    workId = workId,
                    state = DurableWorkState.RUNNING,
                    followUpPending = true,
                    followUpExecutionId = followUpId,
                    setFollowUpExecutionId = true,
                    followUpPayloadJson = row.payloadJson,
                    setFollowUpPayloadJson = true,
                    now = now
                )
                return@schedulerWrite RunNowResult.Queued(followUpId)
            }
            // PENDING
            val pendingImmediate = nowMeta.currentExecutionId?.takeIf { id ->
                row.dueAtMs <= now && SchedulerStore.executionRow(connection, id)?.status == ExecutionDbStatus.RUNNING
            }
            if (pendingImmediate != null) {
                return@schedulerWrite RunNowResult.Coalesced(pendingImmediate)
            }
            val executionId = newId("exec")
            SchedulerStore.insertExecution(
                connection, executionId, workId, payload.workerKey, nowMeta.attempt, now
            )
            val deferredDue = nowMeta.deferredDueMs ?: row.dueAtMs.takeIf { it > now }
            connection.updateCount(
                """
                UPDATE ${SchedulerSchema.TASK_TABLE}
                SET due_at_ms = ?, version = version + 1, updated_at_ms = ?
                WHERE work_id = ? AND status = 'PENDING' AND version = ?
                """.trimIndent(),
                now, now, workId, row.version
            )
            SchedulerStore.updateMeta(
                connection = connection,
                workId = workId,
                state = DurableWorkState.ENQUEUED,
                currentExecutionId = executionId,
                setCurrentExecutionId = true,
                currentIsFollowUp = false,
                currentExecutionIsImmediate = true,
                setDeferredDueMs = true,
                deferredDueMs = deferredDue,
                now = now
            )
            RunNowResult.Started(executionId)
        }

    // ── Expired claims and recovery support ─────────────────────────────────────────────

    suspend fun expiredClaims(now: Long = clock.nowMillis()): List<ExpiredClaim> =
        db.schedulerWrite { connection ->
            val rows = connection.queryRows(
                """
                SELECT work_id, payload_json, due_at_ms, status, claim_owner, lease_expires_at_ms,
                       version, created_at_ms, updated_at_ms, last_error
                FROM ${SchedulerSchema.TASK_TABLE}
                WHERE status = 'CLAIMED' AND (lease_expires_at_ms IS NULL OR lease_expires_at_ms <= ?)
                ORDER BY work_id ASC
                """.trimIndent(),
                now
            ) {
                SchedulerTaskRow(
                    workId = it.getText(0),
                    payloadJson = it.getText(1),
                    dueAtMs = it.getLong(2),
                    status = SchedulerTaskStatus.valueOf(it.getText(3)),
                    claimOwner = if (it.isNull(4)) null else it.getText(4),
                    leaseExpiresAtMs = if (it.isNull(5)) null else it.getLong(5),
                    version = it.getLong(6),
                    createdAtMs = it.getLong(7),
                    updatedAtMs = it.getLong(8),
                    lastError = if (it.isNull(9)) null else it.getText(9)
                )
            }
            rows.map { row ->
                val meta = SchedulerStore.metaRow(connection, row.workId)
                try {
                    val payload = DurablePayloadCodec.decode(row.payloadJson)
                    ExpiredClaim.Decoded(
                        ClaimedWork(
                            workId = row.workId,
                            payload = payload,
                            payloadJson = row.payloadJson,
                            dueAtMs = row.dueAtMs,
                            owner = row.claimOwner ?: "",
                            version = row.version,
                            leaseExpiresAtMs = row.leaseExpiresAtMs ?: 0L,
                            executionId = meta?.currentExecutionId
                                ?: "recovered-${row.workId}-${row.version}",
                            attempt = meta?.attempt ?: payload.attempt,
                            isFollowUp = meta?.currentIsFollowUp ?: false,
                            claimedAtMs = row.updatedAtMs
                        ),
                        meta,
                        row.payloadJson
                    )
                } catch (cause: Throwable) {
                    val reason = when (cause) {
                        is UnsupportedPayloadVersionException ->
                            "Unsupported payload version ${cause.foundVersion}"
                        else -> "The payload could not be read: ${cause.message}"
                    }
                    ExpiredClaim.Undecodable(row, reason)
                }
            }
        }

    // ── Read helpers ────────────────────────────────────────────────────────────────────

    suspend fun taskRow(workId: String): SchedulerTaskRow? = db.useReaderConnection {
        SchedulerStore.taskRow(it, workId)
    }

    suspend fun metaRow(workId: String): MetaRow? = db.useReaderConnection {
        SchedulerStore.metaRow(it, workId)
    }

    suspend fun allTasks(): List<SchedulerTaskRow> = db.useReaderConnection {
        SchedulerStore.allTasks(it)
    }

    suspend fun executionRow(executionId: String): ExecutionRow? = db.useReaderConnection {
        SchedulerStore.executionRow(it, executionId)
    }

    suspend fun executions(limit: Int): List<ExecutionRow> = db.useReaderConnection {
        SchedulerStore.executions(it, limit)
    }

    suspend fun pruneExecutions() {
        db.schedulerWrite { connection ->
            SchedulerStore.pruneExecutions(connection, executionRetention)
        }
    }

    suspend fun <R> writeTransaction(now: Long, block: suspend (PooledConnection) -> R): R =
        db.schedulerWrite { connection ->
            connection.requireOwner(now)
            block(connection)
        }

    suspend fun <R> read(block: suspend (PooledConnection) -> R): R = db.useReaderConnection { block(it) }

    suspend fun closeAndPrune() {
        pruneExecutions()
    }

    companion object {
        private var idCounter: Long = 0L

        internal fun newId(prefix: String): String {
            val counter = ++idCounter
            val random = Random.nextLong().toULong().toString(16)
            return "$prefix-${platformEpochMillis()}-$random-$counter"
        }

        /** A fresh fencing seed for a newly created scheduler row. */
        internal fun newVersionSeed(): Long = Random.nextLong().toULong().toLong() and 0x3fff_ffff_ffff_ffffL
    }
}
