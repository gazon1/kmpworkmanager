package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.PooledConnection
import androidx.sqlite.SQLiteStatement

/**
 * The SQL of the scheduler-owned tables, executed through Room's public connection API.
 *
 * The object is stateless: every function takes the connection of the current Room
 * transaction (or a read snapshot), so the caller decides the transaction boundary.
 */
@Suppress("TooManyFunctions")
internal object SchedulerStore {

    private const val META_COLUMNS =
        "work_id, worker_key, payload_version, state, attempt, is_idempotent, created_at, " +
            "updated_at, last_started_at, last_finished_at, last_error, unresolved_reason, " +
            "completed_step_index, terminal, next_attempt_at, replay_remaining, replay_occurrence, " +
            "chain_output, running_step_index, current_execution_id, current_is_follow_up, " +
            "follow_up_pending, follow_up_execution_id, follow_up_payload_json, deferred_due_ms, " +
            "deferred_attempt, deferred_next_attempt_at, deferred_last_error, " +
            SchedulerSchema.META_CURRENT_IS_IMMEDIATE

    private const val TASK_COLUMNS =
        "work_id, payload_json, due_at_ms, status, claim_owner, lease_expires_at_ms, version, " +
            "created_at_ms, updated_at_ms, last_error"

    private const val EXECUTION_COLUMNS =
        "execution_id, work_id, worker_key, attempt, status, started_at_ms, finished_at_ms, " +
            "message, output_json"

    // ── Task rows ───────────────────────────────────────────────────────────────────────

    suspend fun taskRow(connection: PooledConnection, workId: String): SchedulerTaskRow? =
        connection.queryRows(
            "SELECT $TASK_COLUMNS FROM ${SchedulerSchema.TASK_TABLE} WHERE work_id = ?",
            workId
        ) { it.toTaskRow() }.firstOrNull()

    suspend fun allTasks(connection: PooledConnection): List<SchedulerTaskRow> =
        connection.queryRows(
            "SELECT $TASK_COLUMNS FROM ${SchedulerSchema.TASK_TABLE} ORDER BY work_id"
        ) { it.toTaskRow() }

    suspend fun taskCount(connection: PooledConnection): Int =
        connection.scalarInt("SELECT count(*) FROM ${SchedulerSchema.TASK_TABLE}") ?: 0

    suspend fun deleteTaskRow(connection: PooledConnection, workId: String): Int =
        connection.updateCount("DELETE FROM ${SchedulerSchema.TASK_TABLE} WHERE work_id = ?", workId)

    private fun SQLiteStatement.toTaskRow(): SchedulerTaskRow = SchedulerTaskRow(
        workId = getText(0),
        payloadJson = getText(1),
        dueAtMs = getLong(2),
        status = SchedulerTaskStatus.valueOf(getText(3)),
        claimOwner = nullableText(4),
        leaseExpiresAtMs = nullableLong(5),
        version = getLong(6),
        createdAtMs = getLong(7),
        updatedAtMs = getLong(8),
        lastError = nullableText(9)
    )

    // ── Metadata ────────────────────────────────────────────────────────────────────────

    suspend fun metaRow(connection: PooledConnection, workId: String): MetaRow? =
        connection.queryRows(
            "SELECT $META_COLUMNS FROM ${SchedulerSchema.META_TABLE} WHERE work_id = ?",
            workId
        ) { it.toMetaRow() }.firstOrNull()

    suspend fun allMeta(connection: PooledConnection): List<MetaRow> =
        connection.queryRows(
            "SELECT $META_COLUMNS FROM ${SchedulerSchema.META_TABLE} ORDER BY updated_at DESC, work_id ASC"
        ) { it.toMetaRow() }

    suspend fun registrationMetadata(connection: PooledConnection, workId: String): RegistrationMetadata {
        val row = metaRow(connection, workId)
        val tags = tagsOf(connection, workId)
        return RegistrationMetadata(row, tags, row?.chainOutput, row?.runningStepIndex)
    }

    suspend fun tagsOf(connection: PooledConnection, workId: String): Set<String> =
        connection.queryRows(
            "SELECT tag FROM ${SchedulerSchema.TAG_TABLE} WHERE work_id = ?",
            workId
        ) { it.getText(0) }.toSet()

    suspend fun workIdsByTag(connection: PooledConnection, tag: String): List<String> =
        connection.queryRows(
            "SELECT work_id FROM ${SchedulerSchema.TAG_TABLE} WHERE tag = ? ORDER BY work_id",
            tag
        ) { it.getText(0) }

    suspend fun workIdsByWorkerKey(connection: PooledConnection, workerKey: String): List<String> =
        connection.queryRows(
            "SELECT work_id FROM ${SchedulerSchema.META_TABLE} WHERE worker_key = ? ORDER BY work_id",
            workerKey
        ) { it.getText(0) }

    suspend fun upsertMetadata(connection: PooledConnection, payload: DurableWorkPayload, state: DurableWorkState) {
        connection.updateCount(
            """
            INSERT INTO ${SchedulerSchema.META_TABLE} (
                work_id, worker_key, payload_version, state, attempt, is_idempotent,
                created_at, updated_at, completed_step_index, terminal, chain_output,
                running_step_index, next_attempt_at, replay_remaining, replay_occurrence,
                current_execution_id, current_is_follow_up, follow_up_pending,
                follow_up_execution_id, follow_up_payload_json, deferred_due_ms,
                deferred_attempt, deferred_next_attempt_at, deferred_last_error
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, NULL, NULL, NULL, 0, 0, NULL, 0, 0, NULL, NULL, NULL, NULL, NULL, NULL)
            ON CONFLICT(work_id) DO UPDATE SET
                worker_key = excluded.worker_key,
                payload_version = excluded.payload_version,
                state = excluded.state,
                attempt = excluded.attempt,
                is_idempotent = excluded.is_idempotent,
                updated_at = excluded.updated_at,
                completed_step_index = excluded.completed_step_index,
                terminal = 0,
                chain_output = NULL,
                running_step_index = NULL,
                next_attempt_at = NULL,
                replay_remaining = 0,
                replay_occurrence = 0,
                current_execution_id = NULL,
                current_is_follow_up = 0,
                ${SchedulerSchema.META_CURRENT_IS_IMMEDIATE} = 0,
                follow_up_pending = 0,
                follow_up_execution_id = NULL,
                follow_up_payload_json = NULL,
                deferred_due_ms = NULL,
                deferred_attempt = NULL,
                deferred_next_attempt_at = NULL,
                deferred_last_error = NULL
            """.trimIndent(),
            payload.workId,
            payload.workerKey,
            payload.schemaVersion,
            state.name,
            payload.attempt,
            if (payload.isIdempotent) 1 else 0,
            payload.createdAtEpochMillis,
            payload.updatedAtEpochMillis,
            payload.completedStepIndex
        )
        replaceTags(connection, payload.workId, payload.tags)
    }

    suspend fun refreshMetadata(connection: PooledConnection, payload: DurableWorkPayload) {
        connection.updateCount(
            """
            UPDATE ${SchedulerSchema.META_TABLE}
            SET worker_key = ?, payload_version = ?, is_idempotent = ?, updated_at = ?
            WHERE work_id = ?
            """.trimIndent(),
            payload.workerKey,
            payload.schemaVersion,
            if (payload.isIdempotent) 1 else 0,
            payload.updatedAtEpochMillis,
            payload.workId
        )
        replaceTags(connection, payload.workId, payload.tags)
    }

    /**
     * Updates only the request-owned metadata of an UPDATE registration.
     *
     * The execution-owned columns (state, attempt, error, retry deadline, replay bookkeeping,
     * chain checkpoint/output, running marker and follow-up/deferred state) are left untouched.
     */
    suspend fun updateRequestMetadata(
        connection: PooledConnection,
        payload: DurableWorkPayload,
        now: Long
    ) {
        connection.updateCount(
            """
            INSERT INTO ${SchedulerSchema.META_TABLE} (
                work_id, worker_key, payload_version, state, attempt, is_idempotent,
                created_at, updated_at, completed_step_index, terminal, chain_output,
                running_step_index, next_attempt_at, replay_remaining, replay_occurrence,
                current_execution_id, current_is_follow_up, follow_up_pending,
                follow_up_execution_id, follow_up_payload_json, deferred_due_ms,
                deferred_attempt, deferred_next_attempt_at, deferred_last_error
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, NULL, NULL, NULL, 0, 0, NULL, 0, 0, NULL, NULL, NULL, NULL, NULL, NULL)
            ON CONFLICT(work_id) DO UPDATE SET
                worker_key = excluded.worker_key,
                payload_version = excluded.payload_version,
                is_idempotent = excluded.is_idempotent,
                updated_at = excluded.updated_at
            """.trimIndent(),
            payload.workId,
            payload.workerKey,
            payload.schemaVersion,
            DurableWorkState.ENQUEUED.name,
            payload.attempt,
            if (payload.isIdempotent) 1 else 0,
            payload.createdAtEpochMillis,
            now,
            payload.completedStepIndex
        )
        replaceTags(connection, payload.workId, payload.tags)
    }

    @Suppress("LongParameterList", "CyclomaticComplexMethod", "TooManyFunctions", "SpreadOperator")
    suspend fun updateMeta(
        connection: PooledConnection,
        workId: String,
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
        now: Long,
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
        setRunningStepIndex: Boolean = false
    ) {
        val sets = mutableListOf("state = ?", "updated_at = ?")
        val values = mutableListOf<Any?>(state.name, now)
        fun set(column: String, value: Any?) {
            sets += "$column = ?"
            values += value
        }
        if (attempt != null) set("attempt", attempt)
        if (error != null) set("last_error", error)
        if (clearError) set("last_error", null)
        if (unresolvedReason != null) set("unresolved_reason", unresolvedReason)
        if (startedAt != null) set("last_started_at", startedAt)
        if (finishedAt != null) set("last_finished_at", finishedAt)
        if (completedStepIndex != null) set("completed_step_index", completedStepIndex)
        if (nextAttemptAt != null) set("next_attempt_at", nextAttemptAt)
        if (clearNextAttemptAt) set("next_attempt_at", null)
        if (replayRemaining != null) set("replay_remaining", replayRemaining)
        if (replayOccurrence != null) set("replay_occurrence", replayOccurrence)
        if (terminal != null) set("terminal", if (terminal) 1 else 0)
        if (setCurrentExecutionId) set("current_execution_id", currentExecutionId)
        if (currentIsFollowUp != null) set("current_is_follow_up", if (currentIsFollowUp) 1 else 0)
        if (followUpPending != null) set("follow_up_pending", if (followUpPending) 1 else 0)
        if (setFollowUpExecutionId) set("follow_up_execution_id", followUpExecutionId)
        if (setFollowUpPayloadJson) set("follow_up_payload_json", followUpPayloadJson)
        if (setDeferredDueMs) set("deferred_due_ms", deferredDueMs)
        if (setDeferredAttempt) set("deferred_attempt", deferredAttempt)
        if (setDeferredNextAttemptAt) set("deferred_next_attempt_at", deferredNextAttemptAt)
        if (setDeferredLastError) set("deferred_last_error", deferredLastError)
        if (setRunningStepIndex) set("running_step_index", runningStepIndex)

        // The immediate marker belongs to the execution that is current: a new current
        // execution or a follow-up is never the immediate one of an earlier request, so the
        // marker is cleared with them. An explicit value wins, because the request that
        // books the immediate execution sets it in the same update.
        var immediate: Boolean? = null
        if (setCurrentExecutionId) immediate = false
        if (currentIsFollowUp != null) immediate = false
        if (currentExecutionIsImmediate != null) immediate = currentExecutionIsImmediate
        if (immediate != null) {
            set(SchedulerSchema.META_CURRENT_IS_IMMEDIATE, if (immediate) 1 else 0)
        }

        connection.updateCount(
            "UPDATE ${SchedulerSchema.META_TABLE} SET ${sets.joinToString(", ")} WHERE work_id = ?",
            *(values + workId).toTypedArray()
        )
    }

    suspend fun replaceTags(connection: PooledConnection, workId: String, tags: List<String>) {
        connection.updateCount(
            "DELETE FROM ${SchedulerSchema.TAG_TABLE} WHERE work_id = ?",
            workId
        )
        tags.distinct().forEach { tag ->
            connection.updateCount(
                "INSERT INTO ${SchedulerSchema.TAG_TABLE} (work_id, tag) VALUES (?, ?)",
                workId, tag
            )
        }
    }

    suspend fun deleteMeta(connection: PooledConnection, workId: String) {
        connection.updateCount("DELETE FROM ${SchedulerSchema.TAG_TABLE} WHERE work_id = ?", workId)
        connection.updateCount("DELETE FROM ${SchedulerSchema.META_TABLE} WHERE work_id = ?", workId)
    }

    suspend fun markStageStarted(
        connection: PooledConnection,
        workId: String,
        executionId: String,
        stageIndex: Int,
        now: Long
    ): Int = connection.updateCount(
        """
        UPDATE ${SchedulerSchema.META_TABLE}
        SET state = ?, running_step_index = ?, updated_at = ?
        WHERE work_id = ? AND current_execution_id = ?
        """.trimIndent(),
        DurableWorkState.RUNNING.name, stageIndex, now, workId, executionId
    )

    suspend fun updateChainCheckpoint(
        connection: PooledConnection,
        workId: String,
        executionId: String,
        completedStepIndex: Int,
        chainOutput: String?,
        now: Long
    ): Int = connection.updateCount(
        """
        UPDATE ${SchedulerSchema.META_TABLE}
        SET state = ?, updated_at = ?,
            completed_step_index = max(completed_step_index, ?),
            chain_output = CASE WHEN completed_step_index >= ? THEN chain_output ELSE ? END,
            running_step_index = CASE WHEN completed_step_index >= ? THEN running_step_index ELSE NULL END
        WHERE work_id = ? AND current_execution_id = ?
        """.trimIndent(),
        DurableWorkState.RUNNING.name, now, completedStepIndex, completedStepIndex, chainOutput,
        completedStepIndex, workId, executionId
    )

    // ── Quarantine ──────────────────────────────────────────────────────────────────────

    suspend fun quarantinePayload(
        connection: PooledConnection,
        workId: String,
        reason: String,
        payloadBytes: ByteArray,
        now: Long
    ) {
        connection.updateCount(
            """
            INSERT INTO ${SchedulerSchema.QUARANTINE_TABLE} (work_id, reason, payload, quarantined_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(work_id) DO UPDATE SET
                reason = excluded.reason,
                payload = excluded.payload,
                quarantined_at = excluded.quarantined_at
            """.trimIndent(),
            workId, reason, payloadBytes, now
        )
    }

    suspend fun quarantined(connection: PooledConnection): List<DurableQuarantinedItem> =
        connection.queryRows(
            "SELECT work_id, reason, payload, quarantined_at FROM ${SchedulerSchema.QUARANTINE_TABLE} ORDER BY work_id"
        ) { statement ->
            DurableQuarantinedItem(
                workId = statement.getText(0),
                reason = statement.getText(1),
                payloadBytes = if (statement.isNull(2)) ByteArray(0) else statement.getBlob(2),
                quarantinedAt = statement.getLong(3)
            )
        }

    suspend fun deleteQuarantined(connection: PooledConnection, workId: String) {
        connection.updateCount("DELETE FROM ${SchedulerSchema.QUARANTINE_TABLE} WHERE work_id = ?", workId)
    }

    // ── Execution ledger ────────────────────────────────────────────────────────────────

    suspend fun insertExecution(
        connection: PooledConnection,
        executionId: String,
        workId: String,
        workerKey: String,
        attempt: Int,
        startedAtMs: Long
    ) {
        connection.updateCount(
            """
            INSERT OR REPLACE INTO ${SchedulerSchema.EXECUTION_TABLE}
                (execution_id, work_id, worker_key, attempt, status, started_at_ms, finished_at_ms, message, output_json)
            VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, NULL)
            """.trimIndent(),
            executionId, workId, workerKey, attempt, ExecutionDbStatus.RUNNING.name, startedAtMs
        )
    }

    suspend fun finishExecution(
        connection: PooledConnection,
        executionId: String,
        status: ExecutionDbStatus,
        message: String?,
        outputJson: String?,
        finishedAtMs: Long
    ) {
        connection.updateCount(
            """
            UPDATE ${SchedulerSchema.EXECUTION_TABLE}
            SET status = ?, message = ?, output_json = ?, finished_at_ms = ?
            WHERE execution_id = ?
            """.trimIndent(),
            status.name, message, outputJson, finishedAtMs, executionId
        )
    }

    suspend fun executionRow(connection: PooledConnection, executionId: String): ExecutionRow? =
        connection.queryRows(
            "SELECT $EXECUTION_COLUMNS FROM ${SchedulerSchema.EXECUTION_TABLE} WHERE execution_id = ?",
            executionId
        ) { it.toExecutionRow() }.firstOrNull()

    suspend fun executions(connection: PooledConnection, limit: Int): List<ExecutionRow> =
        connection.queryRows(
            "SELECT $EXECUTION_COLUMNS FROM ${SchedulerSchema.EXECUTION_TABLE} " +
                "ORDER BY started_at_ms DESC, execution_id DESC LIMIT ?",
            limit
        ) { it.toExecutionRow() }

    suspend fun deleteTerminalExecutions(connection: PooledConnection) {
        connection.updateCount(
            "DELETE FROM ${SchedulerSchema.EXECUTION_TABLE} WHERE status != ?",
            ExecutionDbStatus.RUNNING.name
        )
    }

    suspend fun pruneExecutions(connection: PooledConnection, keep: Int) {
        connection.updateCount(
            """
            DELETE FROM ${SchedulerSchema.EXECUTION_TABLE}
            WHERE status != ? AND execution_id NOT IN (
                SELECT execution_id FROM ${SchedulerSchema.EXECUTION_TABLE}
                WHERE status != ? ORDER BY started_at_ms DESC, execution_id DESC LIMIT ?
            )
            """.trimIndent(),
            ExecutionDbStatus.RUNNING.name, ExecutionDbStatus.RUNNING.name, keep.coerceAtLeast(0)
        )
    }

    private fun SQLiteStatement.toExecutionRow(): ExecutionRow = ExecutionRow(
        executionId = getText(0),
        workId = getText(1),
        workerKey = getText(2),
        attempt = getInt(3),
        status = runCatching { ExecutionDbStatus.valueOf(getText(4)) }
            .getOrDefault(ExecutionDbStatus.FAILED),
        startedAtMs = getLong(5),
        finishedAtMs = nullableLong(6),
        message = nullableText(7),
        outputJson = nullableText(8)
    )

    // ── Row mapping ─────────────────────────────────────────────────────────────────────

    private fun SQLiteStatement.toMetaRow(): MetaRow = MetaRow(
        workId = getText(0),
        workerKey = getText(1),
        payloadVersion = getInt(2),
        state = runCatching { DurableWorkState.valueOf(getText(3)) }
            .getOrDefault(DurableWorkState.UNRESOLVED),
        attempt = getInt(4),
        isIdempotent = getInt(5) != 0,
        createdAt = getLong(6),
        updatedAt = getLong(7),
        lastStartedAt = nullableLong(8),
        lastFinishedAt = nullableLong(9),
        lastError = nullableText(10),
        unresolvedReason = nullableText(11),
        completedStepIndex = getInt(12),
        terminal = getInt(13) != 0,
        nextAttemptAt = nullableLong(14),
        replayRemaining = getInt(15),
        replayOccurrence = getInt(16),
        chainOutput = nullableText(17),
        runningStepIndex = nullableInt(18),
        currentExecutionId = nullableText(19),
        currentIsFollowUp = getInt(20) != 0,
        followUpPending = getInt(21) != 0,
        followUpExecutionId = nullableText(22),
        followUpPayloadJson = nullableText(23),
        deferredDueMs = nullableLong(24),
        deferredAttempt = nullableInt(25),
        deferredNextAttemptAt = nullableLong(26),
        deferredLastError = nullableText(27),
        currentExecutionIsImmediate = getInt(28) != 0
    )

    private fun SQLiteStatement.nullableLong(index: Int): Long? = if (isNull(index)) null else getLong(index)

    private fun SQLiteStatement.nullableInt(index: Int): Int? = if (isNull(index)) null else getInt(index)

    private fun SQLiteStatement.nullableText(index: Int): String? = if (isNull(index)) null else getText(index)
}
