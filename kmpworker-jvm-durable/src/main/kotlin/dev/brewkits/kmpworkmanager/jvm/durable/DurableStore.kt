package dev.brewkits.kmpworkmanager.jvm.durable

import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

/** The state a durable work item is in. The library owns these states, not the scheduler. */
enum class DurableWorkState {
    /** Registered and waiting for its due time. */
    ENQUEUED,

    /** Claimed and running. */
    RUNNING,

    /** Finished successfully. */
    SUCCEEDED,

    /** Finished with a terminal failure. */
    FAILED,

    /** Cancelled by the caller. */
    CANCELLED,

    /**
     * The work item could not be resolved: the worker key is unknown, the payload version is not
     * supported, or the record is corrupt.
     *
     * Unresolved work is never dropped and never executed blindly: it stays visible with a
     * diagnostic, so that the consumer can repair it.
     */
    UNRESOLVED,

    /**
     * The execution was interrupted and its outcome is unknown.
     *
     * A work item that was interrupted *after* its external side effect may have happened must
     * not be replayed blindly - that is what a non-idempotent work item is. The item stays
     * visible, with a diagnostic, until the application decides what to do with it.
     */
    INTERRUPTED;

    /**
     * Whether the work item is over.
     *
     * A terminal work item is never run again - not by a retry, not by a recovery and not by
     * a replay. The states that wait for something (ENQUEUED, RUNNING) are not terminal.
     */
    fun isTerminal(): Boolean = this == SUCCEEDED || this == FAILED || this == CANCELLED
}

/** One row of the library's metadata table. */
data class DurableMetaRow(
    val workId: String,
    val workerKey: String,
    val payloadVersion: Int,
    val state: DurableWorkState,
    val attempt: Int,
    val isIdempotent: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val lastStartedAt: Long? = null,
    val lastFinishedAt: Long? = null,
    val lastError: String? = null,
    val unresolvedReason: String? = null,
    val completedStepIndex: Int = 0,
    val terminal: Boolean = false,
    /** When the next attempt may start, in epoch millis. It survives a restart. */
    val nextAttemptAt: Long? = null,
    /** How many replayed occurrences are still owed. It survives a restart. */
    val replayRemaining: Int = 0,
    /** The 0-based index of the last replayed occurrence. It survives a restart. */
    val replayOccurrence: Int = 0
)

/** A raw row of the scheduler table, read straight from the database. */
data class DurableSchedulerRow(
    val taskName: String,
    val taskInstance: String,
    val taskData: ByteArray,
    val executionTimeMillis: Long,
    val picked: Boolean,
    val version: Long
)

/** The metadata and tag index of one registration, read from the same database snapshot. */
internal data class DurableRegistrationMetadata(
    val row: DurableMetaRow?,
    val tags: Set<String>,
    val chainOutput: String?,
    val runningStage: Int?
)

/**
 * The JDBC access of the durable backend.
 *
 * The store owns the **library's** tables - the metadata table, the tag index and the schema
 * version - and it reads the scheduler table for reconciliation and diagnostics. It never writes
 * the scheduler table except for the one documented compatibility case (the payload-only update
 * of a periodic registration, see [updateSchedulerPayloadIfUnchanged]).
 *
 * The metadata row and tag index of a registration are written in one [transaction].
 * The scheduler row is written separately by the scheduler adapter.
 */
@Suppress("TooManyFunctions") // One operation per table of the library's own schema.
class DurableStore(
    private val dataSource: DataSource,
    private val schedulerTable: String = DurableSchema.DEFAULT_SCHEDULER_TABLE,
    /**
     * The DDL of the scheduler table, when the consumer owns it.
     *
     * `null` means "use the built-in SQLite DDL". A consumer whose database has another
     * dialect supplies its own statement - and then it owns the indexes of the table as well,
     * because the built-in ones are written for SQLite.
     */
    private val schedulerTableDdl: String? = null
) {

    /**
     * Runs [block] in one transaction.
     *
     * The connection is borrowed from the caller's DataSource and given back; the DataSource
     * itself is never closed and its pool configuration is never changed. The auto-commit flag of
     * the borrowed connection is restored before the connection goes back to the pool.
     */
    fun <T> transaction(block: (Connection) -> T): T {
        val connection = dataSource.connection
        try {
            val original = connection.autoCommit
            connection.autoCommit = false
            try {
                val result = block(connection)
                connection.commit()
                return result
            } catch (cause: @Suppress("TooGenericExceptionCaught") Throwable) {
                // The rollback may fail as well - the original cause is the interesting one.
                @Suppress("TooGenericExceptionCaught")
                runCatching { connection.rollback() }
                throw cause
            } finally {
                runCatching { connection.autoCommit = original }
            }
        } finally {
            // Only the borrowed connection is given back: the DataSource and its pool belong to
            // the caller and are never closed here.
            runCatching { connection.close() }
        }
    }

    /** Reads through a borrowed connection. */
    fun <T> read(block: (Connection) -> T): T {
        val connection = dataSource.connection
        try {
            return block(connection)
        } finally {
            runCatching { connection.close() }
        }
    }

    // ── Schema ─────────────────────────────────────────────────────────────────────────────

    /**
     * Creates the schema if it is missing and migrates it to the current version.
     *
     * The migration is *ordered* and *safe*: a database of an older version is migrated step by
     * step, and a database of a newer version is refused. Nothing is dropped on the way - a row
     * that this build does not understand stays in the table and is reported as unresolved work.
     *
     * @return the version the database has after the migration.
     */
    fun initialize(): Int = transaction { connection ->
        val version = DurableSchema.readVersion(connection)
        if (version != null && version > DurableSchema.SCHEMA_VERSION) {
            throw UnsupportedSchemaVersionException(version)
        }
        // The scheduler table belongs to the engine, but db-scheduler ships no DDL: the
        // embedding application owns it. A consumer whose database has another dialect
        // supplies its own DDL - and then it owns the indexes too.
        connection.createStatement().use { statement ->
            val custom = schedulerTableDdl
            if (custom != null) {
                statement.execute(custom)
            } else {
                statement.execute(DurableSchema.schedulerDdl(schedulerTable))
                DurableSchema.schedulerIndexes(schedulerTable).forEach { statement.execute(it) }
            }
        }
        val current = version ?: 0
        // The migrations are applied in order, one version at a time. Each of them is additive,
        // so an interrupted migration leaves the database at a version this build understands.
        DurableSchema.MIGRATIONS
            .filter { it.first > current }
            .sortedBy { it.first }
            .forEach { (target, migration) ->
                migration(connection)
                DurableSchema.writeVersion(connection, target)
            }
        DurableSchema.writeVersion(connection, DurableSchema.SCHEMA_VERSION)
        DurableSchema.SCHEMA_VERSION
    }

    // ── Metadata ───────────────────────────────────────────────────────────────────────────

    /** Writes the metadata row of a registration, replacing the previous one. */
    fun upsertMetadata(connection: Connection, payload: DurableWorkPayload, state: DurableWorkState) {
        connection.prepareStatement(
            """
            insert into ${DurableSchema.META_TABLE} (
                work_id, worker_key, payload_version, state, attempt, is_idempotent,
                created_at, updated_at, completed_step_index, terminal, chain_output,
                running_step_index
            ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, null, null)
            on conflict(work_id) do update set
                worker_key = excluded.worker_key,
                payload_version = excluded.payload_version,
                state = excluded.state,
                attempt = excluded.attempt,
                is_idempotent = excluded.is_idempotent,
                updated_at = excluded.updated_at,
                completed_step_index = excluded.completed_step_index,
                terminal = excluded.terminal,
                chain_output = null,
                running_step_index = null
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, payload.workId)
            statement.setString(2, payload.workerKey)
            statement.setInt(3, payload.schemaVersion)
            statement.setString(4, state.name)
            statement.setInt(5, payload.attempt)
            statement.setInt(6, if (payload.isIdempotent) 1 else 0)
            statement.setLong(7, payload.createdAtEpochMillis)
            statement.setLong(8, payload.updatedAtEpochMillis)
            statement.setInt(9, payload.completedStepIndex)
            statement.setInt(10, 0)
            statement.executeUpdate()
        }
        replaceTags(connection, payload.workId, payload.tags)
    }

    /**
     * Marks the stage of a chain that is about to run.
     *
     * The running stage is the **boundary of the unknown**: if the process dies while the stage
     * runs, the outcome of that stage is unknown, and the recovery has to know which stage it
     * was. The marker is written before the first worker of the stage starts and removed when
     * the stage completes, so that a death *between* two stages is not mistaken for a death
     * inside a stage.
     */
    internal fun markStageStarted(connection: Connection, workId: String, stageIndex: Int, now: Long) {
        connection.prepareStatement(
            "update ${DurableSchema.META_TABLE} set state = ?, running_step_index = ?, " +
                "updated_at = ? where work_id = ?"
        ).use { statement ->
            statement.setString(1, DurableWorkState.RUNNING.name)
            statement.setInt(2, stageIndex)
            statement.setLong(3, now)
            statement.setString(4, workId)
            statement.executeUpdate()
        }
    }

    /**
     * Writes the checkpoint of a chain: the stages that are done and the output of the last one.
     *
     * The two belong together: a checkpoint without the output of its stage would feed the next
     * stage with the wrong input after a restart, and an output without its checkpoint would
     * describe a stage that never completed. One statement, one transaction: the row is either
     * the old one or the new one, never a mixture of the two.
     *
     * The checkpoint never moves backwards: a chain that is recovered after a process death
     * continues at the stage its checkpoint names, and a stale write cannot undo that. A stale
     * write does not touch the output either - the output belongs to the stage the checkpoint
     * names, so the two can never describe different stages.
     */
    internal fun updateChainCheckpoint(
        connection: Connection,
        workId: String,
        completedStepIndex: Int,
        chainOutput: String?,
        now: Long
    ) {
        connection.prepareStatement(
            "update ${DurableSchema.META_TABLE} set state = ?, updated_at = ?, " +
                "completed_step_index = max(completed_step_index, ?), " +
                "chain_output = case when completed_step_index >= ? then chain_output else ? end, " +
                "running_step_index = case when completed_step_index >= ? then running_step_index " +
                "else null end where work_id = ?"
        ).use { statement ->
            statement.setString(1, DurableWorkState.RUNNING.name)
            statement.setLong(2, now)
            statement.setInt(3, completedStepIndex)
            statement.setInt(4, completedStepIndex)
            statement.setString(5, chainOutput)
            statement.setInt(6, completedStepIndex)
            statement.setString(7, workId)
            statement.executeUpdate()
        }
    }

    /** The output of the last completed stage of a chain, or null when there is none. */
    internal fun chainOutputOf(workId: String): String? = read { connection ->
        connection.prepareStatement(
            "select chain_output from ${DurableSchema.META_TABLE} where work_id = ?"
        ).use { statement ->
            statement.setString(1, workId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString("chain_output") else null
            }
        }
    }

    /** The stage of a chain that was running when the process died, or null when there was none. */
    internal fun runningStageOf(workId: String): Int? = read { connection ->
        connection.prepareStatement(
            "select running_step_index from ${DurableSchema.META_TABLE} where work_id = ?"
        ).use { statement ->
            statement.setString(1, workId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getInt("running_step_index").takeIf { !rs.wasNull() } else null
            }
        }
    }

    /**
     * Refreshes the metadata of a registration whose payload is newer than the metadata.
     *
     * The process died between the write of the scheduler row and the write of the metadata:
     * the row is the truth, and the metadata has to describe *it*. Only the fields that belong
     * to the payload are refreshed - the state, the attempt counter and the chain checkpoint
     * belong to the library and are kept.
     */
    fun refreshMetadata(connection: Connection, payload: DurableWorkPayload) {
        connection.prepareStatement(
            """
            update ${DurableSchema.META_TABLE} set
                worker_key = ?,
                payload_version = ?,
                is_idempotent = ?,
                updated_at = ?
            where work_id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, payload.workerKey)
            statement.setInt(2, payload.schemaVersion)
            statement.setInt(3, if (payload.isIdempotent) 1 else 0)
            statement.setLong(4, payload.updatedAtEpochMillis)
            statement.setString(5, payload.workId)
            statement.executeUpdate()
        }
        replaceTags(connection, payload.workId, payload.tags)
    }

    /** Writes a metadata row without touching the registration itself. */
    @Suppress("CyclomaticComplexMethod") // One branch per column that may be written.
    fun updateMeta(
        connection: Connection,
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
        /** Removes the retry deadline: the work item is not waiting for a retry any more. */
        clearNextAttemptAt: Boolean = false,
        /** Removes the error of the previous run. */
        clearError: Boolean = false,
        now: Long
    ) {
        val sets = mutableListOf("state = ?", "updated_at = ?")
        val values = mutableListOf<Any?>(state.name, now)
        if (attempt != null) {
            sets += "attempt = ?"
            values += attempt
        }
        if (error != null) {
            sets += "last_error = ?"
            values += error
        }
        if (clearError) {
            sets += "last_error = ?"
            values += null
        }
        if (unresolvedReason != null) {
            sets += "unresolved_reason = ?"
            values += unresolvedReason
        }
        if (startedAt != null) {
            sets += "last_started_at = ?"
            values += startedAt
        }
        if (finishedAt != null) {
            sets += "last_finished_at = ?"
            values += finishedAt
        }
        if (completedStepIndex != null) {
            sets += "completed_step_index = ?"
            values += completedStepIndex
        }
        if (nextAttemptAt != null) {
            sets += "next_attempt_at = ?"
            values += nextAttemptAt
        }
        if (clearNextAttemptAt) {
            sets += "next_attempt_at = ?"
            values += null
        }
        if (replayRemaining != null) {
            sets += "replay_remaining = ?"
            values += replayRemaining
        }
        if (replayOccurrence != null) {
            sets += "replay_occurrence = ?"
            values += replayOccurrence
        }
        if (terminal != null) {
            sets += "terminal = ?"
            values += if (terminal) 1 else 0
        }
        connection.prepareStatement(
            "update ${DurableSchema.META_TABLE} set ${sets.joinToString(", ")} where work_id = ?"
        ).use { statement ->
            values.forEachIndexed { index, value ->
                when (value) {
                    null -> statement.setNull(index + 1, java.sql.Types.VARCHAR)
                    is Long -> statement.setLong(index + 1, value)
                    is Int -> statement.setInt(index + 1, value)
                    is Boolean -> statement.setInt(index + 1, if (value) 1 else 0)
                    else -> statement.setString(index + 1, value.toString())
                }
            }
            statement.setString(values.size + 1, workId)
            statement.executeUpdate()
        }
    }

    /** Replaces the tag index of a work item. */
    fun replaceTags(connection: Connection, workId: String, tags: List<String>) {
        connection.prepareStatement("delete from ${DurableSchema.TAG_TABLE} where work_id = ?").use {
            it.setString(1, workId)
            it.executeUpdate()
        }
        tags.distinct().forEach { tag ->
            connection.prepareStatement(
                "insert into ${DurableSchema.TAG_TABLE} (work_id, tag) values (?, ?)"
            ).use {
                it.setString(1, workId)
                it.setString(2, tag)
                it.executeUpdate()
            }
        }
    }

    /** The metadata row of a work item, or null when there is none. */
    fun metaOf(workId: String): DurableMetaRow? = read { connection ->
        connection.prepareStatement(
            "select * from ${DurableSchema.META_TABLE} where work_id = ?"
        ).use { statement ->
            statement.setString(1, workId)
            statement.executeQuery().use { rs ->
                if (rs.next()) readMetaRow(rs) else null
            }
        }
    }

    internal fun registrationMetadata(workId: String): DurableRegistrationMetadata =
        read { connection -> registrationMetadata(connection, workId) }

    internal fun registrationMetadata(connection: Connection, workId: String): DurableRegistrationMetadata =
        connection.prepareStatement(
            """
            select m.*, t.tag
            from (select ? as work_id) requested
            left join ${DurableSchema.META_TABLE} m on m.work_id = requested.work_id
            left join ${DurableSchema.TAG_TABLE} t on t.work_id = requested.work_id
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, workId)
            statement.executeQuery().use { rs ->
                check(rs.next()) { "The metadata snapshot query returned no rows" }
                val row = if (rs.getString("work_id") != null) readMetaRow(rs) else null
                val chainOutput = rs.getString("chain_output")
                val runningStage = rs.getInt("running_step_index").takeIf { !rs.wasNull() }
                val tags = buildSet {
                    do {
                        rs.getString("tag")?.let { add(it) }
                    } while (rs.next())
                }
                DurableRegistrationMetadata(row, tags, chainOutput, runningStage)
            }
        }

    /** Every metadata row, newest first. */
    fun allMeta(): List<DurableMetaRow> = read { connection ->
        connection.prepareStatement(
            "select * from ${DurableSchema.META_TABLE} order by updated_at desc, work_id asc"
        ).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<DurableMetaRow>()
                while (rs.next()) rows += readMetaRow(rs)
                rows
            }
        }
    }

    /** The work ids that carry [tag]. */
    fun workIdsByTag(tag: String): List<String> = read { connection ->
        connection.prepareStatement(
            "select work_id from ${DurableSchema.TAG_TABLE} where tag = ? order by work_id"
        ).use { statement ->
            statement.setString(1, tag)
            statement.executeQuery().use { rs ->
                val ids = mutableListOf<String>()
                while (rs.next()) ids += rs.getString(1)
                ids
            }
        }
    }

    /** The work ids that run [workerKey]. */
    fun workIdsByWorkerKey(workerKey: String): List<String> = read { connection ->
        connection.prepareStatement(
            "select work_id from ${DurableSchema.META_TABLE} where worker_key = ? order by work_id"
        ).use { statement ->
            statement.setString(1, workerKey)
            statement.executeQuery().use { rs ->
                val ids = mutableListOf<String>()
                while (rs.next()) ids += rs.getString(1)
                ids
            }
        }
    }

    /** Removes the metadata row and the tag index of a work item. */
    fun deleteMeta(connection: Connection, workId: String) {
        connection.prepareStatement("delete from ${DurableSchema.TAG_TABLE} where work_id = ?").use {
            it.setString(1, workId)
            it.executeUpdate()
        }
        connection.prepareStatement("delete from ${DurableSchema.META_TABLE} where work_id = ?").use {
            it.setString(1, workId)
            it.executeUpdate()
        }
    }

    // ── Scheduler table ────────────────────────────────────────────────────────────────────

    /** Every row of the scheduler table, read straight from the database. */
    fun schedulerRows(): List<DurableSchedulerRow> = read { connection ->
        connection.prepareStatement(
            "select task_name, task_instance, task_data, execution_time, picked, version " +
                "from ${schedulerTable} order by task_name, task_instance"
        ).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<DurableSchedulerRow>()
                while (rs.next()) {
                    rows += readSchedulerRow(rs)
                }
                rows
            }
        }
    }

    internal fun schedulerRow(workId: String): DurableSchedulerRow? = read { connection ->
        connection.prepareStatement(
            "select task_name, task_instance, task_data, execution_time, picked, version " +
                "from ${schedulerTable} where task_name = ? and task_instance = ?"
        ).use { statement ->
            statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
            statement.setString(2, workId)
            statement.executeQuery().use { rs -> if (rs.next()) readSchedulerRow(rs) else null }
        }
    }

    private fun readSchedulerRow(rs: ResultSet): DurableSchedulerRow = DurableSchedulerRow(
        taskName = rs.getString("task_name"),
        taskInstance = rs.getString("task_instance"),
        taskData = rs.getBytes("task_data") ?: ByteArray(0),
        executionTimeMillis = rs.getTimestamp("execution_time")?.time ?: 0L,
        picked = rs.getBoolean("picked"),
        version = rs.getLong("version")
    )

    /**
     * Writes the payload of a registration, but only if the row is still the one that was read.
     *
     *     update <table> set task_data = ?, version = version + 1
     *     where task_name = ? and task_instance = ? and picked = ? and version = ?
     *
     * db-scheduler 17.3.0 has no public payload-only update API: reschedule needs a new
     * execution time, and writing one would move a periodic registration into the past. The
     * compatibility write therefore stays inside the adapter: it updates the payload, leaves
     * the schedule alone, and refuses to touch a row the scheduler has claimed. The version
     * precondition makes the write fail instead of overwriting a row that changed meanwhile.
     *
     * @return the number of updated rows: 1 when the payload was written, 0 when the row changed.
     */
    fun updateSchedulerPayloadIfUnchanged(
        connection: Connection,
        taskName: String,
        workId: String,
        expectedVersion: Long,
        payloadBytes: ByteArray
    ): Int = connection.prepareStatement(
        "update ${schedulerTable} set task_data = ?, version = version + 1 " +
            "where task_name = ? and task_instance = ? and picked = ? and version = ?"
    ).use { statement ->
        statement.setBytes(1, payloadBytes)
        statement.setString(2, taskName)
        statement.setString(3, workId)
        statement.setBoolean(4, false)
        statement.setLong(5, expectedVersion)
        statement.executeUpdate()
    }

    /** The rows of the scheduler table that belong to [taskName]. */
    fun schedulerRowsOf(taskName: String): List<DurableSchedulerRow> =
        schedulerRows().filter { it.taskName == taskName }

    /** The task names under which a work id is registered. */
    fun taskNamesOf(workId: String): List<String> = schedulerRows()
        .filter { it.taskInstance == workId }
        .map { it.taskName }

    /**
     * Moves a registration that cannot be executed into the quarantine table.
     *
     * The payload bytes are preserved, so that the consumer can repair the item and register it
     * again. The scheduler row is removed, because a row that can never be decoded would make
     * the engine fail on every poll.
     */
    fun quarantine(
        connection: Connection,
        workId: String,
        reason: String,
        payloadBytes: ByteArray,
        now: Long
    ) {
        quarantinePayload(connection, workId, reason, payloadBytes, now)
        deleteSchedulerRow(connection, workId)
    }

    /**
     * Preserves the payload bytes of a work item in the quarantine table.
     *
     * The scheduler row is not touched: the caller decides when the registration goes away.
     * A work item whose persisted state cannot be interpreted keeps its payload, so that the
     * consumer can repair the item and register it again.
     */
    internal fun quarantinePayload(
        connection: Connection,
        workId: String,
        reason: String,
        payloadBytes: ByteArray,
        now: Long
    ) {
        connection.prepareStatement(
            """
            insert into ${DurableSchema.QUARANTINE_TABLE} (work_id, reason, payload, quarantined_at)
            values (?, ?, ?, ?)
            on conflict(work_id) do update set
                reason = excluded.reason,
                payload = excluded.payload,
                quarantined_at = excluded.quarantined_at
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, workId)
            statement.setString(2, reason)
            statement.setBytes(3, payloadBytes)
            statement.setLong(4, now)
            statement.executeUpdate()
        }
    }

    /**
     * Removes the scheduler row of a work item without an explicit transaction.
     *
     * The connection of the caller is in the auto-commit mode, so the delete is durable the
     * moment it returns. This is the compensation of a failed registration: it has to work even
     * when the transaction that failed was the commit of a write.
     */
    fun deleteSchedulerRowImmediately(workId: String, taskName: String = schedulerTable) {
        read { connection ->
            connection.prepareStatement(
                "delete from ${taskName} where task_name = ? and task_instance = ?"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, workId)
                statement.executeUpdate()
            }
        }
    }

    /**
     * Removes the scheduler row of a work item, unless the scheduler claimed it.
     *
     * This is the compensation of a failed registration, and it is the compensation of a
     * registration that the scheduler claimed in the meantime: a claimed row belongs to the
     * execution that is running, and that execution removes the row when it is done. A
     * compensation that deleted a claimed row would leave the scheduler without a
     * registration - its heartbeat would fail, and its execution would be reported as dead
     * although the process is alive.
     */
    internal fun deleteSchedulerRowIfNotPicked(workId: String, expectedVersion: Long): Boolean =
        read { connection ->
            connection.prepareStatement(
                "delete from ${schedulerTable} where task_name = ? and task_instance = ? and picked = ? and version = ?"
            ).use { statement ->
                statement.setString(1, DurableSchedulerAdapter.WORK_TASK)
                statement.setString(2, workId)
                statement.setBoolean(3, false)
                statement.setLong(4, expectedVersion)
                statement.executeUpdate() == 1
            }
        }

    /** Removes the scheduler row of a work item. */
    fun deleteSchedulerRow(connection: Connection, workId: String, taskName: String = schedulerTable) {
        connection.prepareStatement("delete from ${taskName} where task_name = ? and task_instance = ?").use {
            it.setString(1, DurableSchedulerAdapter.WORK_TASK)
            it.setString(2, workId)
            it.executeUpdate()
        }
    }

    /** The work items this build could not resolve, with the reason and the preserved payload. */
    fun quarantined(): List<DurableQuarantinedItem> = read { connection ->
        connection.prepareStatement(
            "select work_id, reason, payload, quarantined_at from ${DurableSchema.QUARANTINE_TABLE} " +
                "order by work_id"
        ).use { statement ->
            statement.executeQuery().use { rs ->
                val items = mutableListOf<DurableQuarantinedItem>()
                while (rs.next()) {
                    items += DurableQuarantinedItem(
                        workId = rs.getString("work_id"),
                        reason = rs.getString("reason"),
                        payloadBytes = rs.getBytes("payload") ?: ByteArray(0),
                        quarantinedAt = rs.getLong("quarantined_at")
                    )
                }
                items
            }
        }
    }

    /** Removes a quarantined item - after the consumer repaired and re-registered it. */
    fun deleteQuarantined(connection: Connection, workId: String) {
        connection.prepareStatement("delete from ${DurableSchema.QUARANTINE_TABLE} where work_id = ?").use {
            it.setString(1, workId)
            it.executeUpdate()
        }
    }

    // ── Internals ───────────────────────────────────────────────────────────────────────────

    private fun readMetaRow(rs: ResultSet): DurableMetaRow = DurableMetaRow(
        workId = rs.getString("work_id"),
        workerKey = rs.getString("worker_key"),
        payloadVersion = rs.getInt("payload_version"),
        state = runCatching { DurableWorkState.valueOf(rs.getString("state")) }
            .getOrDefault(DurableWorkState.UNRESOLVED),
        attempt = rs.getInt("attempt"),
        isIdempotent = rs.getInt("is_idempotent") != 0,
        createdAt = rs.getLong("created_at"),
        updatedAt = rs.getLong("updated_at"),
        lastStartedAt = rs.getTimestamp("last_started_at")?.time,
        lastFinishedAt = rs.getTimestamp("last_finished_at")?.time,
        lastError = rs.getString("last_error"),
        unresolvedReason = rs.getString("unresolved_reason"),
        completedStepIndex = rs.getInt("completed_step_index"),
        terminal = rs.getInt("terminal") != 0,
        nextAttemptAt = rs.getLong("next_attempt_at").takeIf { !rs.wasNull() },
        replayRemaining = rs.getInt("replay_remaining"),
        replayOccurrence = rs.getInt("replay_occurrence")
    )
}

/** Raised when the database carries a schema version this build does not understand. */
class UnsupportedSchemaVersionException(val foundVersion: Int) : IllegalStateException(
    "The database uses schema version ${foundVersion}, but this build understands " +
        "${DurableSchema.SCHEMA_VERSION}. The database was NOT migrated, NOT recreated and NOT " +
        "emptied: fix the situation or use a build that understands the schema."
)

/** Raised when the storage is not usable at all. */
class StorageUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/** Reports a storage failure as a SQLException-free exception. */
internal fun storageFailure(message: String, cause: Throwable): StorageUnavailableException =
    StorageUnavailableException(message, cause)

/** A work item that this build could not resolve. The payload bytes are preserved. */
data class DurableQuarantinedItem(
    val workId: String,
    val reason: String,
    val payloadBytes: ByteArray,
    val quarantinedAt: Long
)
