package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.PooledConnection
import androidx.room3.RoomDatabase
import androidx.room3.useReaderConnection

/** Raised when the database carries a schema version this build does not understand. */
class UnsupportedSchemaVersionException(val foundVersion: Int) : IllegalStateException(
    "The database uses schema version $foundVersion, but this build understands " +
        "${SchedulerSchema.CURRENT_VERSION}. The database was NOT migrated, NOT recreated and " +
        "NOT emptied: fix the situation or use a build that understands the schema."
)

/** Raised when the storage is not usable at all. */
class StorageUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/** Raised when a second engine tries to own a database that another live engine already owns. */
class DurableOwnershipException(
    val ownerId: String,
    val leaseExpiresAtMillis: Long
) : IllegalStateException(
    "The durable scheduler database is owned by another live engine until epoch millis " +
        "$leaseExpiresAtMillis ($ownerId). The first release supports one engine owner per " +
        "database: this engine did not take over and did not claim any work."
)

/**
 * The scheduler-owned Room schema and its ordered migrations.
 *
 * The scheduler tables are deliberately **not** Room entities and are not part of the
 * consumer's `@Database` entity list. They are created and migrated through Room's public
 * connection/transaction API after the database opens, under their own version row in
 * [SCHEMA_TABLE]. A Room migration preserves these tables; a destructive all-tables Room
 * migration is prohibited by the integration contract (see ADR-005).
 */
@Suppress("TooManyFunctions")
object SchedulerSchema {

    /** The schema version this build reads and writes. */
    const val CURRENT_VERSION: Int = 4

    /** The legacy db-scheduler table the shipped JVM durable backend used. */
    const val LEGACY_SCHEDULER_TABLE: String = "scheduled_tasks"

    /** The task name the legacy db-scheduler backend owned and registered work under. */
    const val LEGACY_WORK_TASK: String = "kmp-work"

    const val TASK_TABLE: String = "kmp_scheduler_task"
    const val META_TABLE: String = "kmp_work_meta"
    const val TAG_TABLE: String = "kmp_work_tag"
    const val QUARANTINE_TABLE: String = "kmp_work_quarantine"
    const val SCHEMA_TABLE: String = "kmp_work_schema"

    /**
     * The metadata column that marks the current execution as the *immediate* one.
     *
     * An immediate execution is the execution a run-now request started; a scheduled execution
     * is the one the scheduler started when the task was due. The two differ in what a run-now
     * request that arrives while the execution runs has to do: it is coalesced into a running
     * immediate execution and reserves the follow-up of a running scheduled execution.
     */
    internal const val META_CURRENT_IS_IMMEDIATE: String = "current_execution_is_immediate"
    const val EXECUTION_TABLE: String = "kmp_work_execution"
    const val OWNER_TABLE: String = "kmp_scheduler_owner"

    /** All tables owned by the durable engine. */
    val ownedTables: Set<String> = setOf(
        TASK_TABLE, META_TABLE, TAG_TABLE, QUARANTINE_TABLE, SCHEMA_TABLE, EXECUTION_TABLE, OWNER_TABLE
    )

    private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

    fun validateTableName(tableName: String): String {
        require(IDENTIFIER.matches(tableName)) {
            "Invalid table name '${tableName}': expected a plain SQL identifier (letters, " +
                "digits and underscore, not starting with a digit)."
        }
        return tableName
    }

    fun metaDdlV1(): String = """
        CREATE TABLE IF NOT EXISTS $META_TABLE (
            work_id varchar(200) not null primary key,
            worker_key varchar(200) not null,
            payload_version integer not null,
            state varchar(32) not null,
            attempt integer not null default 0,
            is_idempotent integer not null default 1,
            created_at integer not null,
            updated_at integer not null,
            last_started_at integer,
            last_finished_at integer,
            last_error text,
            unresolved_reason text,
            completed_step_index integer not null default 0,
            terminal integer not null default 0
        )
    """.trimIndent()

    fun tagDdl(): String = """
        CREATE TABLE IF NOT EXISTS $TAG_TABLE (
            work_id varchar(200) not null,
            tag varchar(100) not null,
            primary key (work_id, tag)
        )
    """.trimIndent()

    fun quarantineDdl(): String = """
        CREATE TABLE IF NOT EXISTS $QUARANTINE_TABLE (
            work_id varchar(200) not null primary key,
            reason text not null,
            payload blob,
            quarantined_at integer not null
        )
    """.trimIndent()

    fun schemaDdl(): String = """
        CREATE TABLE IF NOT EXISTS $SCHEMA_TABLE (
            id integer not null primary key,
            version integer not null
        )
    """.trimIndent()

    fun taskDdl(): String = """
        CREATE TABLE IF NOT EXISTS $TASK_TABLE (
            work_id varchar(200) not null primary key,
            payload_json text not null,
            due_at_ms integer not null,
            status varchar(16) not null,
            claim_owner varchar(100),
            lease_expires_at_ms integer,
            version integer not null default 0,
            created_at_ms integer not null,
            updated_at_ms integer not null,
            last_error text
        )
    """.trimIndent()

    fun executionDdl(): String = """
        CREATE TABLE IF NOT EXISTS $EXECUTION_TABLE (
            execution_id varchar(100) not null primary key,
            work_id varchar(200) not null,
            worker_key varchar(200) not null,
            attempt integer not null,
            status varchar(16) not null,
            started_at_ms integer not null,
            finished_at_ms integer,
            message text,
            output_json text
        )
    """.trimIndent()

    fun ownerDdl(): String = """
        CREATE TABLE IF NOT EXISTS $OWNER_TABLE (
            id integer not null primary key check (id = 1),
            owner_id varchar(100) not null,
            lease_expires_at_ms integer not null,
            updated_at_ms integer not null
        )
    """.trimIndent()

    fun indexes(): List<String> = listOf(
        "CREATE INDEX IF NOT EXISTS ${TAG_TABLE}_tag_idx ON $TAG_TABLE (tag)",
        "CREATE INDEX IF NOT EXISTS ${META_TABLE}_worker_key_idx ON $META_TABLE (worker_key)",
        "CREATE INDEX IF NOT EXISTS ${META_TABLE}_state_idx ON $META_TABLE (state)",
        "CREATE INDEX IF NOT EXISTS ${TASK_TABLE}_due_idx ON $TASK_TABLE (status, due_at_ms, work_id)",
        "CREATE INDEX IF NOT EXISTS ${TASK_TABLE}_lease_idx ON $TASK_TABLE (status, lease_expires_at_ms)",
        "CREATE INDEX IF NOT EXISTS ${EXECUTION_TABLE}_work_idx ON $EXECUTION_TABLE (work_id, started_at_ms)",
        "CREATE INDEX IF NOT EXISTS ${EXECUTION_TABLE}_started_idx ON $EXECUTION_TABLE (started_at_ms)"
    )

    /**
     * Reads the schema version, or null when the database has no scheduler schema yet.
     *
     * A scheduler table without the version table is an incompatible database, not a fresh
     * one: the caller fails closed instead of recreating over durable work.
     */
    suspend fun readVersion(connection: PooledConnection): Int? {
        if (!connection.tableExists(SCHEMA_TABLE)) return null
        return connection.scalarInt("SELECT version FROM $SCHEMA_TABLE WHERE id = 1")
    }

    /**
     * Creates the schema or migrates it to [CURRENT_VERSION] in one Room write transaction.
     *
     * The steps are ordered and additive; an interrupted migration rolls back with the
     * transaction, so the database stays at a version this build understands and the next
     * start simply retries. Nothing is dropped on the way.
     */
    /** Test synchronization seams for interrupted migrations; production leaves them null. */
    class SchemaHooks {
        /** Inside the v4 migration after the new tables and columns, before adoption. */
        var afterTablesCreated: (suspend () -> Unit)? = null
        /** Inside the v4 migration after the legacy rows were adopted, before the version write. */
        var afterLegacyRowsMigrated: (suspend () -> Unit)? = null
        /** Right before the schema version row is updated. */
        var beforeVersionWrite: (suspend (Int) -> Unit)? = null
    }

    suspend fun initialize(
        db: RoomDatabase,
        legacyTableName: String = LEGACY_SCHEDULER_TABLE,
        nowMillis: Long = platformEpochMillis(),
        hooks: SchemaHooks = SchemaHooks()
    ): Int = db.schedulerWrite { connection ->
        val existingVersion = readVersion(connection)
        if (existingVersion != null && existingVersion > CURRENT_VERSION) {
            throw UnsupportedSchemaVersionException(existingVersion)
        }

        if (existingVersion == null) {
            val schedulerTablesPresent = ownedTables.any { connection.tableExists(it) } ||
                connection.tableExists(legacyTableName)
            if (schedulerTablesPresent) {
                throw StorageUnavailableException(
                    "The database contains scheduler tables without $SCHEMA_TABLE version " +
                        "information. The engine fails closed instead of treating incompatible " +
                        "durable data as a fresh database."
                )
            }
            migrateFrom(connection, current = 0, legacyTableName, nowMillis, hooks)
            hooks.beforeVersionWrite?.invoke(CURRENT_VERSION)
            writeVersion(connection, CURRENT_VERSION)
            return@schedulerWrite currentVersion(connection)
        }

        val current = existingVersion
        if (current < 1) {
            throw StorageUnavailableException("Unsupported scheduler schema version $current")
        }
        if (current == CURRENT_VERSION) {
            verifyCurrentSchema(connection)
            ensureCurrentShape(connection)
            return@schedulerWrite current
        }
        migrateFrom(connection, current = current, legacyTableName, nowMillis, hooks)
        hooks.beforeVersionWrite?.invoke(CURRENT_VERSION)
        writeVersion(connection, CURRENT_VERSION)
        currentVersion(connection)
    }

    private suspend fun currentVersion(connection: PooledConnection): Int {
        val version = readVersion(connection)
            ?: throw StorageUnavailableException("The scheduler schema version row disappeared during migration")
        check(version == CURRENT_VERSION) {
            "The scheduler schema version is $version after migration, expected $CURRENT_VERSION"
        }
        return version
    }

    /**
     * Adds the columns of the current metadata shape that a database of an earlier build may
     * still be missing.
     *
     * The column is additive and has a default, so a database that already carries it is left
     * untouched and a database that does not get the column without losing a row. The step is
     * idempotent and runs on every start, so the engine never reads a metadata row that does
     * not have the shape it expects.
     */
    private suspend fun ensureCurrentShape(connection: PooledConnection) {
        connection.addColumnIfMissing(META_TABLE, META_CURRENT_IS_IMMEDIATE, "integer not null default 0")
    }

    private suspend fun verifyCurrentSchema(connection: PooledConnection) {
        val missing = listOf(TASK_TABLE, META_TABLE, TAG_TABLE, QUARANTINE_TABLE, EXECUTION_TABLE, OWNER_TABLE)
            .filterNot { connection.tableExists(it) }
        if (missing.isNotEmpty()) {
            throw StorageUnavailableException(
                "The scheduler schema reports version $CURRENT_VERSION but the table(s) " +
                    "${missing.joinToString()} are missing. The engine fails closed instead of " +
                    "recreating over incompatible or partially wiped durable data."
            )
        }
    }

    private suspend fun writeVersion(connection: PooledConnection, version: Int) {
        connection.updateCount("DELETE FROM $SCHEMA_TABLE")
        connection.updateCount(
            "INSERT INTO $SCHEMA_TABLE (id, version) VALUES (1, ?)",
            version
        )
    }

    private suspend fun migrateFrom(
        connection: PooledConnection,
        current: Int,
        legacyTableName: String,
        nowMillis: Long,
        hooks: SchemaHooks
    ) {
        val target = validateTableName(legacyTableName)
        if (current < 1) {
            connection.execSql(metaDdlV1())
            connection.execSql(tagDdl())
            connection.execSql(quarantineDdl())
            connection.execSql(schemaDdl())
            connection.execSql(indexes().first())
            connection.execSql(indexes()[1])
            connection.execSql(indexes()[2])
        }
        if (current < 2) {
            connection.addColumnIfMissing(META_TABLE, "next_attempt_at", "integer")
            connection.addColumnIfMissing(META_TABLE, "replay_remaining", "integer not null default 0")
            connection.addColumnIfMissing(META_TABLE, "replay_occurrence", "integer not null default 0")
        }
        if (current < 3) {
            connection.addColumnIfMissing(META_TABLE, "chain_output", "text")
            connection.addColumnIfMissing(META_TABLE, "running_step_index", "integer")
        }
        if (current < 4) {
            migrateToVersion4(connection, target, nowMillis, hooks)
        }
        ensureCurrentShape(connection)
    }

    /**
     * Version 4 is the Room scheduler schema: the new scheduler table, the execution ledger, the
     * owner lease and the follow-up columns of the metadata, plus the adoption of every
     * `kmp-work` registration the shipped db-scheduler store still holds.
     *
     * Foreign rows of the legacy table (another task name) are preserved and never adopted.
     */
    private suspend fun migrateToVersion4(
        connection: PooledConnection,
        legacyTable: String,
        nowMillis: Long,
        hooks: SchemaHooks
    ) {
        connection.execSql(taskDdl())
        connection.execSql(executionDdl())
        connection.execSql(ownerDdl())
        indexes().drop(3).forEach { connection.execSql(it) }
        connection.addColumnIfMissing(META_TABLE, "current_execution_id", "text")
        connection.addColumnIfMissing(META_TABLE, "current_is_follow_up", "integer not null default 0")
        connection.addColumnIfMissing(META_TABLE, "follow_up_pending", "integer not null default 0")
        connection.addColumnIfMissing(META_TABLE, "follow_up_execution_id", "text")
        connection.addColumnIfMissing(META_TABLE, "follow_up_payload_json", "text")
        connection.addColumnIfMissing(META_TABLE, "deferred_due_ms", "integer")
        connection.addColumnIfMissing(META_TABLE, "deferred_attempt", "integer")
        connection.addColumnIfMissing(META_TABLE, "deferred_next_attempt_at", "integer")
        connection.addColumnIfMissing(META_TABLE, "deferred_last_error", "text")
        hooks.afterTablesCreated?.invoke()

        if (!connection.tableExists(legacyTable)) {
            hooks.afterLegacyRowsMigrated?.invoke()
            return
        }
        val legacyRows = connection.queryRows(
            "SELECT task_instance, CAST(task_data AS TEXT), CAST(execution_time AS TEXT), picked, version " +
                "FROM $legacyTable WHERE task_name = ?",
            LEGACY_WORK_TASK
        ) { statement ->
            LegacySchedulerRow(
                workId = statement.getText(0),
                payloadJson = statement.getText(1) ?: "",
                executionTimeMillis = parseLegacyTime(statement.getText(2)),
                picked = statement.getInt(3) != 0,
                version = statement.getLong(4)
            )
        }
        for (row in legacyRows) {
            val status = if (row.picked) "CLAIMED" else "PENDING"
            val owner: String? = if (row.picked) "legacy-process" else null
            val lease: Long? = if (row.picked) 0L else null
            connection.updateCount(
                """
                INSERT OR IGNORE INTO $TASK_TABLE (
                    work_id, payload_json, due_at_ms, status, claim_owner, lease_expires_at_ms,
                    version, created_at_ms, updated_at_ms, last_error
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)
                """.trimIndent(),
                row.workId,
                row.payloadJson,
                row.executionTimeMillis,
                status,
                owner,
                lease,
                row.version + 1,
                nowMillis,
                nowMillis
            )
        }
        hooks.afterLegacyRowsMigrated?.invoke()
    }

    /**
     * Reads the execution time column of the legacy table.
     *
     * Xerial JDBC stores a `Timestamp` as epoch milliseconds in a numeric column; a database
     * written by another JDBC customization may carry an ISO-8601 timestamp instead. Both are
     * accepted, and anything else is reported as 0 (the recovery still preserves the row).
     */
    internal fun parseLegacyTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        raw.toLongOrNull()?.let { return it }
        return parseIsoUtcMillis(raw) ?: 0L
    }

    /** Parses `yyyy-MM-dd HH:mm:ss[.SSS]` or `yyyy-MM-ddTHH:mm:ss[.SSS]` as UTC epoch millis. */
    @Suppress("CyclomaticComplexMethod", "ComplexCondition")
    internal fun parseIsoUtcMillis(raw: String): Long? {
        val normalized = raw.trim().replace(' ', 'T')
        val dateTime = normalized.substringBefore('Z').substringBefore('+')
        val parts = dateTime.split('T')
        if (parts.size != 2) return null
        val date = parts[0].split('-')
        val time = parts[1].split(':')
        if (date.size != 3 || time.size != 3) return null
        val year = date[0].toIntOrNull() ?: return null
        val month = date[1].toIntOrNull() ?: return null
        val day = date[2].toIntOrNull() ?: return null
        val hour = time[0].toIntOrNull() ?: return null
        val minute = time[1].toIntOrNull() ?: return null
        val secondPart = time[2]
        val second = secondPart.substringBefore('.').toIntOrNull() ?: return null
        val millis = secondPart.substringAfter('.', "").padEnd(3, '0').take(3).toIntOrNull() ?: 0
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        val days = daysFromCivil(year, month, day)
        return ((days * 24 + hour) * 60 + minute) * 60_000L + second * 1_000L + millis
    }

    /** Howard Hinnant's civil-date algorithm, days since 1970-01-01. */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        var y = year.toLong()
        if (month <= 2) y -= 1
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    private data class LegacySchedulerRow(
        val workId: String,
        val payloadJson: String,
        val executionTimeMillis: Long,
        val picked: Boolean,
        val version: Long
    )

    /** Reads the schema state straight from the database, for diagnostics and tests. */
    suspend fun inspect(db: RoomDatabase): SchedulerSchemaState = db.useReaderConnection { connection ->
        val tables = connection.queryRows(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
        ) { it.getText(0) }
        SchedulerSchemaState(
            version = readVersion(connection) ?: 0,
            schedulerTables = tables.filter { it in ownedTables },
            legacyTablePresent = tables.contains(LEGACY_SCHEDULER_TABLE)
        )
    }
}

/** The schema state of a database, for diagnostics and migration tests. */
data class SchedulerSchemaState(
    val version: Int,
    val schedulerTables: List<String>,
    val legacyTablePresent: Boolean
)
