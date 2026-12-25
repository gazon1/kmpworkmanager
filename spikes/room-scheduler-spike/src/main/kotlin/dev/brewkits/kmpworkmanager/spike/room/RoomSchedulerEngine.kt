package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.PooledConnection
import androidx.room3.RoomDatabase
import androidx.room3.useReaderConnection
import androidx.sqlite.SQLiteStatement
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * Explicit synchronization seams for the deterministic transaction and crash tests.
 * The production prototype would not need them; the spike drives visibility, failure and
 * cancellation at the exact statement boundary without sleeping.
 */
class EngineHooks {
    /** Inside the registration transaction, after the scheduler row is written, before metadata. */
    var afterSchedulerRowInRegistration: (suspend () -> Unit)? = null

    /** Inside the registration transaction, after both writes and before the commit. */
    var afterBothWritesInRegistration: (suspend () -> Unit)? = null

    /** Inside the claim transaction, before the guarded claim UPDATE. */
    var beforeClaimUpdate: (suspend () -> Unit)? = null

    /** Inside the completion transaction, after scheduler removal, before metadata update. */
    var afterSchedulerRemovalInCompletion: (suspend () -> Unit)? = null

    /** Inside the reschedule transaction, after the scheduler update, before metadata update. */
    var afterSchedulerUpdateInReschedule: (suspend () -> Unit)? = null
}

/**
 * The minimal Room-based durable scheduler slice (issue #83).
 *
 * - Every write runs through Room's public [RoomDatabase.withWriteTransaction] (IMMEDIATE).
 * - No connection is held while a worker runs: [claimNext] returns a detached [ClaimedWork].
 * - The engine never closes the caller-owned [RoomDatabase].
 */
class RoomSchedulerEngine(
    private val db: RoomDatabase,
    private val clock: SpikeClock,
    private val defaultLeaseMs: Long = DEFAULT_LEASE_MS,
    val hooks: EngineHooks = EngineHooks(),
) {
    var closed: Boolean = false
        private set

    /** Releases engine state only. The caller-owned RoomDatabase stays open. */
    fun close() {
        closed = true
    }

    private fun checkOpen() {
        check(!closed) {
            "RoomSchedulerEngine is closed; the caller-owned RoomDatabase was not closed"
        }
    }

    fun newOwner(): String = "owner-${clock.nowMs()}-${UUID.randomUUID()}"

    suspend fun register(request: WorkRegistration): BackendResult<RegistrationReceipt> {
        checkOpen()
        if (request.id.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "work id must not be blank")
        }
        if (request.workerKey.isBlank()) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "worker key must not be blank")
        }
        if (request.maxRetries < 0) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "maxRetries must be >= 0")
        }
        if (request.payloadVersion < 1) {
            return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "payloadVersion must be >= 1")
        }
        val now = clock.nowMs()
        return try {
            db.roomWriteTransaction { scope ->
                val existing = scope.selectRow(request.id)
                if (existing != null) {
                    when (request.policy) {
                        ExistingPolicy.KEEP -> {
                            BackendResult.Success(
                                RegistrationReceipt(request.id, RegistrationOutcome.KEPT),
                            )
                        }

                        ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> BackendResult.Unsupported(
                            BackendCapability.FOLLOW_UP_SCHEDULING,
                            "follow-up execution is outside the storage/claim slice",
                        )

                        ExistingPolicy.REPLACE -> {
                            if (existing.status == TaskStatus.CLAIMED) {
                                return@roomWriteTransaction BackendResult.Rejected(
                                    RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                                    "cannot replace ${request.id}: it is currently executing",
                                )
                            }
                            val rowChanged = scope.updateCount(
                                """
                                UPDATE scheduler_task
                                SET worker_key = ?, payload_json = ?, payload_version = ?,
                                    trigger_kind = ?, trigger_ms = ?, is_idempotent = ?,
                                    max_retries = ?, attempt = 0, due_at_ms = ?,
                                    status = 'PENDING', claim_owner = NULL,
                                    lease_expires_at_ms = NULL, last_error = NULL,
                                    version = version + 1, updated_at_ms = ?
                                WHERE work_id = ? AND status = 'PENDING' AND version = ?
                                """.trimIndent(),
                                request.workerKey, request.payloadJson, request.payloadVersion,
                                request.triggerKind, request.triggerMs, request.isIdempotent,
                                request.maxRetries, request.initialDueAtMs, now,
                                request.id, existing.version,
                            )
                            check(rowChanged == 1) {
                                "guarded replace lost its row for ${request.id}"
                            }
                            hooks.afterSchedulerRowInRegistration?.invoke()
                            val metaChanged = scope.updateCount(
                                """
                                UPDATE kmp_work_meta
                                SET worker_key = ?, state = 'ENQUEUED', attempt = 0,
                                    max_retries = ?, next_attempt_at_ms = NULL,
                                    is_idempotent = ?, payload_version = ?,
                                    terminal_reason = NULL, updated_at_ms = ?
                                WHERE work_id = ?
                                """.trimIndent(),
                                request.workerKey, request.maxRetries, request.isIdempotent,
                                request.payloadVersion, now, request.id,
                            )
                            check(metaChanged == 1) {
                                "metadata missing for ${request.id} during replace"
                            }
                            hooks.afterBothWritesInRegistration?.invoke()
                            BackendResult.Success(
                                RegistrationReceipt(request.id, RegistrationOutcome.REPLACED),
                            )
                        }

                        ExistingPolicy.UPDATE -> {
                            if (existing.status == TaskStatus.CLAIMED) {
                                return@roomWriteTransaction BackendResult.Rejected(
                                    RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                                    "cannot update ${request.id}: it is currently executing",
                                )
                            }
                            val rowChanged = scope.updateCount(
                                """
                                UPDATE scheduler_task
                                SET worker_key = ?, payload_json = ?, payload_version = ?,
                                    is_idempotent = ?, max_retries = ?,
                                    version = version + 1, updated_at_ms = ?
                                WHERE work_id = ? AND status = 'PENDING' AND version = ?
                                """.trimIndent(),
                                request.workerKey, request.payloadJson, request.payloadVersion,
                                request.isIdempotent, request.maxRetries, now,
                                request.id, existing.version,
                            )
                            check(rowChanged == 1) {
                                "guarded update lost its row for ${request.id}"
                            }
                            hooks.afterSchedulerRowInRegistration?.invoke()
                            val metaChanged = scope.updateCount(
                                """
                                UPDATE kmp_work_meta
                                SET worker_key = ?, max_retries = ?, is_idempotent = ?,
                                    payload_version = ?, updated_at_ms = ?
                                WHERE work_id = ?
                                """.trimIndent(),
                                request.workerKey, request.maxRetries, request.isIdempotent,
                                request.payloadVersion, now, request.id,
                            )
                            check(metaChanged == 1) {
                                "metadata missing for ${request.id} during update"
                            }
                            hooks.afterBothWritesInRegistration?.invoke()
                            BackendResult.Success(
                                RegistrationReceipt(request.id, RegistrationOutcome.UPDATED),
                            )
                        }
                    }
                } else {
                    when (request.policy) {
                        ExistingPolicy.UPDATE -> return@roomWriteTransaction BackendResult.Rejected(
                            RejectionReason.UNKNOWN_TASK,
                            "cannot update unknown work id ${request.id}",
                        )

                        ExistingPolicy.QUEUE_ONE_FOLLOW_UP -> return@roomWriteTransaction BackendResult.Unsupported(
                            BackendCapability.FOLLOW_UP_SCHEDULING,
                            "follow-up execution is outside the storage/claim slice",
                        )

                        ExistingPolicy.KEEP, ExistingPolicy.REPLACE -> {
                            scope.updateCount(
                                """
                                INSERT INTO scheduler_task (
                                    work_id, worker_key, payload_json, payload_version,
                                    trigger_kind, trigger_ms, is_idempotent, max_retries,
                                    attempt, due_at_ms, status, claim_owner,
                                    lease_expires_at_ms, version, created_at_ms, updated_at_ms
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 'PENDING', NULL, NULL, 0, ?, ?)
                                """.trimIndent(),
                                request.id, request.workerKey, request.payloadJson,
                                request.payloadVersion, request.triggerKind, request.triggerMs,
                                request.isIdempotent, request.maxRetries, request.initialDueAtMs,
                                now, now,
                            )
                            hooks.afterSchedulerRowInRegistration?.invoke()
                            scope.updateCount(
                                """
                                INSERT INTO kmp_work_meta (
                                    work_id, worker_key, state, attempt, max_retries,
                                    next_attempt_at_ms, is_idempotent, payload_version,
                                    updated_at_ms
                                ) VALUES (?, ?, 'ENQUEUED', 0, ?, NULL, ?, ?, ?)
                                """.trimIndent(),
                                request.id, request.workerKey, request.maxRetries,
                                request.isIdempotent, request.payloadVersion, now,
                            )
                            hooks.afterBothWritesInRegistration?.invoke()
                            BackendResult.Success(
                                RegistrationReceipt(request.id, RegistrationOutcome.CREATED),
                            )
                        }
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    /**
     * Claims the earliest due pending task in one transaction. The claim is a single guarded
     * UPDATE (`status = 'PENDING'`, expected version, due_at <= now); metadata must be ENQUEUED
     * or the claim rolls back (the registration/execution gate).
     */
    suspend fun claimNext(
        owner: String = newOwner(),
        leaseMs: Long = defaultLeaseMs,
        nowMs: Long = clock.nowMs(),
        limit: Int = 16,
    ): ClaimedWork? {
        checkOpen()
        require(leaseMs > 0) { "leaseMs must be > 0" }
        return db.roomWriteTransaction { scope ->
            val candidates = scope.queryRows(
                """
                SELECT t.work_id, t.version
                FROM scheduler_task t
                JOIN kmp_work_meta m ON m.work_id = t.work_id
                WHERE t.status = 'PENDING' AND t.due_at_ms <= ? AND m.state = 'ENQUEUED'
                ORDER BY t.due_at_ms ASC, t.work_id ASC
                LIMIT ?
                """.trimIndent(),
                nowMs, limit,
            ) { statement -> statement.getText(0) to statement.getLong(1) }

            for ((workId, version) in candidates) {
                if (scope.tryClaim(workId, version, owner, leaseMs, nowMs)) {
                    val row = scope.selectRow(workId)
                        ?: error("claimed row disappeared in the same transaction: $workId")
                    val metadata = scope.selectMeta(workId)
                        ?: error("claimed metadata disappeared in the same transaction: $workId")
                    check(metadata.state == MetaState.RUNNING) {
                        "metadata state after claim must be RUNNING, was ${metadata.state}"
                    }
                    return@roomWriteTransaction ClaimedWork(
                        workId = row.workId,
                        workerKey = row.workerKey,
                        payloadJson = row.payloadJson,
                        payloadVersion = row.payloadVersion,
                        triggerKind = row.triggerKind,
                        triggerMs = row.triggerMs,
                        attempt = row.attempt,
                        maxRetries = row.maxRetries,
                        isIdempotent = row.isIdempotent,
                        owner = owner,
                        version = row.version,
                        leaseExpiresAtMs = row.leaseExpiresAtMs ?: error("claim left no lease"),
                        claimedAtMs = nowMs,
                    )
                }
            }
            null
        }
    }

    /**
     * Claims a specific row version. Used to prove the exclusive version-guarded UPDATE with
     * concurrent claimants.
     */
    suspend fun claimTask(
        workId: String,
        expectedVersion: Long,
        owner: String,
        leaseMs: Long = defaultLeaseMs,
        nowMs: Long = clock.nowMs(),
    ): Boolean {
        checkOpen()
        require(leaseMs > 0) { "leaseMs must be > 0" }
        return db.roomWriteTransaction { scope ->
            scope.tryClaim(workId, expectedVersion, owner, leaseMs, nowMs)
        }
    }

    /** Extends the lease with a single owner/version-guarded UPDATE. Returns null if stale. */
    suspend fun heartbeat(
        claim: ClaimedWork,
        leaseMs: Long = defaultLeaseMs,
        nowMs: Long = clock.nowMs(),
    ): ClaimedWork? {
        checkOpen()
        require(leaseMs > 0) { "leaseMs must be > 0" }
        val newLease = nowMs + leaseMs
        return db.roomWriteTransaction { scope ->
            val changed = scope.updateCount(
                """
                UPDATE scheduler_task
                SET lease_expires_at_ms = ?, version = version + 1, updated_at_ms = ?
                WHERE work_id = ? AND status = 'CLAIMED' AND claim_owner = ? AND version = ?
                """.trimIndent(),
                newLease, nowMs, claim.workId, claim.owner, claim.version,
            )
            if (changed == 1) {
                claim.copy(version = claim.version + 1, leaseExpiresAtMs = newLease)
            } else {
                null
            }
        }
    }

    /** Removes the scheduler row and records the terminal metadata atomically. */
    suspend fun complete(
        claim: ClaimedWork,
        terminalState: MetaState = MetaState.SUCCEEDED,
        outcomeJson: String? = null,
        nowMs: Long = clock.nowMs(),
    ): Boolean {
        checkOpen()
        require(terminalState == MetaState.SUCCEEDED || terminalState == MetaState.FAILED) {
            "terminalState must be SUCCEEDED or FAILED, was $terminalState"
        }
        return db.roomWriteTransaction { scope ->
            val removed = scope.updateCount(
                """
                DELETE FROM scheduler_task
                WHERE work_id = ? AND status = 'CLAIMED' AND claim_owner = ? AND version = ?
                """.trimIndent(),
                claim.workId, claim.owner, claim.version,
            )
            if (removed != 1) {
                return@roomWriteTransaction false
            }
            hooks.afterSchedulerRemovalInCompletion?.invoke()
            val metaChanged = scope.updateCount(
                """
                UPDATE kmp_work_meta
                SET state = ?, terminal_reason = ?, next_attempt_at_ms = NULL, updated_at_ms = ?
                WHERE work_id = ? AND state = 'RUNNING'
                """.trimIndent(),
                terminalState.name, outcomeJson, nowMs, claim.workId,
            )
            check(metaChanged == 1) {
                "metadata completion did not match for ${claim.workId}"
            }
            true
        }
    }

    /**
     * Reschedules a claimed task with an absolute persisted deadline. The caller (KMP policy)
     * decides the deadline; the storage layer does not compute retry policy.
     */
    suspend fun reschedule(
        claim: ClaimedWork,
        nextAttemptAtMs: Long,
        reason: String? = null,
        nowMs: Long = clock.nowMs(),
    ): Boolean {
        checkOpen()
        return db.roomWriteTransaction { scope ->
            val changed = scope.updateCount(
                """
                UPDATE scheduler_task
                SET status = 'PENDING', claim_owner = NULL, lease_expires_at_ms = NULL,
                    due_at_ms = ?, last_error = ?, version = version + 1, updated_at_ms = ?
                WHERE work_id = ? AND status = 'CLAIMED' AND claim_owner = ? AND version = ?
                """.trimIndent(),
                nextAttemptAtMs, reason, nowMs, claim.workId, claim.owner, claim.version,
            )
            if (changed != 1) {
                return@roomWriteTransaction false
            }
            hooks.afterSchedulerUpdateInReschedule?.invoke()
            val metaChanged = scope.updateCount(
                """
                UPDATE kmp_work_meta
                SET state = 'ENQUEUED', next_attempt_at_ms = ?, terminal_reason = NULL,
                    updated_at_ms = ?
                WHERE work_id = ? AND state = 'RUNNING'
                """.trimIndent(),
                nextAttemptAtMs, nowMs, claim.workId,
            )
            check(metaChanged == 1) {
                "metadata reschedule did not match for ${claim.workId}"
            }
            true
        }
    }

    /**
     * Cancels a pending task. The cancellation intent is written before the row is removed, in
     * the same Room transaction. A running item is rejected with
     * [RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING].
     */
    suspend fun cancel(workId: String, nowMs: Long = clock.nowMs()): BackendResult<Unit> {
        checkOpen()
        return try {
            db.roomWriteTransaction { scope ->
                val row = scope.selectRow(workId)
                if (row == null) {
                    return@roomWriteTransaction BackendResult.Success(Unit)
                }
                if (row.status == TaskStatus.CLAIMED) {
                    return@roomWriteTransaction BackendResult.Rejected(
                        RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING,
                        "cannot cancel $workId: it is currently executing",
                    )
                }
                val metaChanged = scope.updateCount(
                    """
                    UPDATE kmp_work_meta
                    SET state = 'CANCELLED', next_attempt_at_ms = NULL, updated_at_ms = ?
                    WHERE work_id = ? AND state = 'ENQUEUED'
                    """.trimIndent(),
                    nowMs, workId,
                )
                check(metaChanged == 1) { "metadata missing for cancellation of $workId" }
                val removed = scope.updateCount(
                    """
                    DELETE FROM scheduler_task
                    WHERE work_id = ? AND status = 'PENDING' AND version = ?
                    """.trimIndent(),
                    workId, row.version,
                )
                check(removed == 1) { "guarded cancellation lost its row for $workId" }
                BackendResult.Success(Unit)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            BackendResult.Failure(failure)
        }
    }

    /**
     * Startup reconciliation of expired claims.
     *
     * Policy: an expired claim of an idempotent task is returned to PENDING (at-least-once
     * replay). An expired claim of a non-idempotent task has an ambiguous outcome, so its
     * scheduler row is removed and the metadata becomes INTERRUPTED and stays visible. Pending
     * rows (including a future retry deadline) are never touched.
     */
    suspend fun recoverExpiredLeases(nowMs: Long = clock.nowMs()): RecoveryReport {
        checkOpen()
        return db.roomWriteTransaction { scope ->
            val expired = scope.queryRows(
                """
                SELECT t.work_id, t.version, m.is_idempotent
                FROM scheduler_task t
                JOIN kmp_work_meta m ON m.work_id = t.work_id
                WHERE t.status = 'CLAIMED'
                  AND t.lease_expires_at_ms IS NOT NULL
                  AND t.lease_expires_at_ms <= ?
                ORDER BY t.work_id ASC
                """.trimIndent(),
                nowMs,
            ) { statement ->
                ExpiredClaim(
                    workId = statement.getText(0),
                    version = statement.getLong(1),
                    isIdempotent = statement.getInt(2) == 1,
                )
            }
            var replayed = 0
            var interrupted = 0
            var skipped = 0
            for (row in expired) {
                if (row.isIdempotent) {
                    val changed = scope.updateCount(
                        """
                        UPDATE scheduler_task
                        SET status = 'PENDING', claim_owner = NULL, lease_expires_at_ms = NULL,
                            version = version + 1, updated_at_ms = ?
                        WHERE work_id = ? AND status = 'CLAIMED' AND version = ?
                        """.trimIndent(),
                        nowMs, row.workId, row.version,
                    )
                    if (changed != 1) {
                        skipped++
                        continue
                    }
                    val metaChanged = scope.updateCount(
                        """
                        UPDATE kmp_work_meta
                        SET state = 'ENQUEUED', updated_at_ms = ?
                        WHERE work_id = ? AND state = 'RUNNING'
                        """.trimIndent(),
                        nowMs, row.workId,
                    )
                    check(metaChanged == 1) {
                        "metadata recovery did not match for ${row.workId}"
                    }
                    replayed++
                } else {
                    val removed = scope.updateCount(
                        """
                        DELETE FROM scheduler_task
                        WHERE work_id = ? AND status = 'CLAIMED' AND version = ?
                        """.trimIndent(),
                        row.workId, row.version,
                    )
                    if (removed != 1) {
                        skipped++
                        continue
                    }
                    val metaChanged = scope.updateCount(
                        """
                        UPDATE kmp_work_meta
                        SET state = 'INTERRUPTED', next_attempt_at_ms = NULL,
                            terminal_reason = ?, updated_at_ms = ?
                        WHERE work_id = ? AND state = 'RUNNING'
                        """.trimIndent(),
                        AMBIGUOUS_NON_IDEMPOTENT_REASON, nowMs, row.workId,
                    )
                    check(metaChanged == 1) {
                        "metadata recovery did not match for ${row.workId}"
                    }
                    interrupted++
                }
            }
            RecoveryReport(
                expiredFound = expired.size,
                replayed = replayed,
                interrupted = interrupted,
                skipped = skipped,
            )
        }
    }

    suspend fun row(workId: String): SchedulerRow? = db.useReaderConnection { it.selectRow(workId) }

    suspend fun metadata(workId: String): WorkMetadata? =
        db.useReaderConnection { it.selectMeta(workId) }

    suspend fun dueTaskIds(nowMs: Long = clock.nowMs(), limit: Int = 100): List<String> =
        db.useReaderConnection { scope ->
            scope.queryRows(
                """
                SELECT work_id FROM scheduler_task
                WHERE status = 'PENDING' AND due_at_ms <= ?
                ORDER BY due_at_ms ASC, work_id ASC
                LIMIT ?
                """.trimIndent(),
                nowMs, limit,
            ) { it.getText(0) }
        }

    private data class ExpiredClaim(
        val workId: String,
        val version: Long,
        val isIdempotent: Boolean,
    )

    private suspend fun PooledConnection.tryClaim(
        workId: String,
        expectedVersion: Long,
        owner: String,
        leaseMs: Long,
        nowMs: Long,
    ): Boolean {
        hooks.beforeClaimUpdate?.invoke()
        val changed = updateCount(
            """
            UPDATE scheduler_task
            SET status = 'CLAIMED', claim_owner = ?, lease_expires_at_ms = ?,
                attempt = attempt + 1, version = version + 1, updated_at_ms = ?
            WHERE work_id = ? AND status = 'PENDING' AND version = ? AND due_at_ms <= ?
            """.trimIndent(),
            owner, nowMs + leaseMs, nowMs, workId, expectedVersion, nowMs,
        )
        if (changed == 0) return false
        val metaChanged = updateCount(
            """
            UPDATE kmp_work_meta
            SET state = 'RUNNING', attempt = attempt + 1, updated_at_ms = ?
            WHERE work_id = ? AND state = 'ENQUEUED'
            """.trimIndent(),
            nowMs, workId,
        )
        check(metaChanged == 1) {
            "registration/execution gate: metadata is missing or not ENQUEUED for $workId"
        }
        return true
    }

    companion object {
        const val DEFAULT_LEASE_MS: Long = 60_000L
        const val AMBIGUOUS_NON_IDEMPOTENT_REASON: String =
            "lease expired: non-idempotent execution outcome is unknown"
    }
}

internal suspend fun PooledConnection.selectRow(workId: String): SchedulerRow? {
    val rows = queryRows(
        """
        SELECT work_id, worker_key, payload_json, payload_version, trigger_kind, trigger_ms,
               is_idempotent, max_retries, attempt, due_at_ms, status, claim_owner,
               lease_expires_at_ms, version, created_at_ms, updated_at_ms, last_error
        FROM scheduler_task WHERE work_id = ?
        """.trimIndent(),
        workId,
    ) { statement -> statement.toSchedulerRow() }
    return rows.singleOrNull()
}

internal suspend fun PooledConnection.selectMeta(workId: String): WorkMetadata? {
    val rows = queryRows(
        """
        SELECT work_id, worker_key, state, attempt, max_retries, next_attempt_at_ms,
               is_idempotent, payload_version, updated_at_ms, terminal_reason
        FROM kmp_work_meta WHERE work_id = ?
        """.trimIndent(),
        workId,
    ) { statement -> statement.toWorkMetadata() }
    return rows.singleOrNull()
}

private fun SQLiteStatement.toSchedulerRow(): SchedulerRow = SchedulerRow(
    workId = getText(0),
    workerKey = getText(1),
    payloadJson = getText(2),
    payloadVersion = getInt(3),
    triggerKind = getText(4),
    triggerMs = getLong(5),
    isIdempotent = getInt(6) == 1,
    maxRetries = getInt(7),
    attempt = getInt(8),
    dueAtMs = getLong(9),
    status = TaskStatus.valueOf(getText(10)),
    claimOwner = if (isNull(11)) null else getText(11),
    leaseExpiresAtMs = if (isNull(12)) null else getLong(12),
    version = getLong(13),
    createdAtMs = getLong(14),
    updatedAtMs = getLong(15),
    lastError = if (isNull(16)) null else getText(16),
)

private fun SQLiteStatement.toWorkMetadata(): WorkMetadata = WorkMetadata(
    workId = getText(0),
    workerKey = getText(1),
    state = MetaState.valueOf(getText(2)),
    attempt = getInt(3),
    maxRetries = getInt(4),
    nextAttemptAtMs = if (isNull(5)) null else getLong(5),
    isIdempotent = getInt(6) == 1,
    payloadVersion = getInt(7),
    updatedAtMs = getLong(8),
    terminalReason = if (isNull(9)) null else getText(9),
)
