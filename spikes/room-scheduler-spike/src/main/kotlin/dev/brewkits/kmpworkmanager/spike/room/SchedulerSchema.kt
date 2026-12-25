package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.PooledConnection
import androidx.room3.RoomDatabase
import androidx.room3.useReaderConnection

/**
 * Scheduler-owned schema created and migrated through Room's public connection API.
 *
 * The scheduler tables are deliberately NOT Room entities: Room must open and validate a database
 * that contains tables it does not model, and Room migrations must preserve them.
 */
object SchedulerSchema {
    const val CURRENT_VERSION = 2
    const val SCHEDULER_TABLE = "scheduler_task"
    const val META_TABLE = "kmp_work_meta"
    const val VERSION_TABLE = "kmp_scheduler_schema"

    val schedulerTables = listOf(SCHEDULER_TABLE, META_TABLE, VERSION_TABLE)
    val schedulerIndexes = listOf("idx_scheduler_due", "idx_scheduler_lease", "idx_work_meta_state")

    private val v1Tables = listOf(
        """
        CREATE TABLE IF NOT EXISTS scheduler_task (
            work_id TEXT PRIMARY KEY NOT NULL,
            worker_key TEXT NOT NULL,
            payload_json TEXT NOT NULL,
            payload_version INTEGER NOT NULL,
            trigger_kind TEXT NOT NULL,
            trigger_ms INTEGER NOT NULL,
            is_idempotent INTEGER NOT NULL,
            max_retries INTEGER NOT NULL,
            attempt INTEGER NOT NULL,
            due_at_ms INTEGER NOT NULL,
            status TEXT NOT NULL,
            claim_owner TEXT,
            lease_expires_at_ms INTEGER,
            version INTEGER NOT NULL,
            created_at_ms INTEGER NOT NULL,
            updated_at_ms INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS kmp_work_meta (
            work_id TEXT PRIMARY KEY NOT NULL,
            worker_key TEXT NOT NULL,
            state TEXT NOT NULL,
            attempt INTEGER NOT NULL,
            max_retries INTEGER NOT NULL,
            next_attempt_at_ms INTEGER,
            is_idempotent INTEGER NOT NULL,
            payload_version INTEGER NOT NULL,
            updated_at_ms INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS kmp_scheduler_schema (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            version INTEGER NOT NULL
        )
        """.trimIndent(),
    )

    private val v1Indexes = listOf(
        "CREATE INDEX IF NOT EXISTS idx_scheduler_due ON scheduler_task (status, due_at_ms, work_id)",
        "CREATE INDEX IF NOT EXISTS idx_scheduler_lease ON scheduler_task (status, lease_expires_at_ms)",
        "CREATE INDEX IF NOT EXISTS idx_work_meta_state ON kmp_work_meta (state)",
    )

    private val v2Migrations = listOf(
        "ALTER TABLE scheduler_task ADD COLUMN last_error TEXT",
        "ALTER TABLE kmp_work_meta ADD COLUMN terminal_reason TEXT",
    )

    class SchemaHooks {
        /** Runs inside the schema transaction after the base schema is created and before v2. */
        var afterBaseSchema: (suspend () -> Unit)? = null

        /** Runs inside the schema transaction after the v2 ALTERs, before the version update. */
        var afterV2Alter: (suspend () -> Unit)? = null
    }

    suspend fun ensureSchema(db: RoomDatabase, hooks: SchemaHooks = SchemaHooks()) {
        db.roomWriteTransaction { scope ->
            if (scope.tableExists(SCHEDULER_TABLE) && !scope.tableExists(VERSION_TABLE)) {
                error("Unversioned scheduler schema: scheduler tables exist without $VERSION_TABLE")
            }
            var version = scope.readSchemaVersion()
            if (version == 0) {
                v1Tables.forEach { scope.execSql(it) }
                v1Indexes.forEach { scope.execSql(it) }
                hooks.afterBaseSchema?.invoke()
                scope.execSql("INSERT OR REPLACE INTO $VERSION_TABLE (id, version) VALUES (1, 1)")
                version = 1
            }
            if (version < CURRENT_VERSION) {
                if (version != 1) error("Unsupported scheduler schema version $version")
                v2Migrations.forEach { scope.execSql(it) }
                hooks.afterV2Alter?.invoke()
                scope.execSql("UPDATE $VERSION_TABLE SET version = $CURRENT_VERSION WHERE id = 1")
            }
            val finalVersion = scope.readSchemaVersion()
            check(finalVersion == CURRENT_VERSION) {
                "Scheduler schema version is $finalVersion, expected $CURRENT_VERSION"
            }
        }
    }

    /** Installs only the v1 base schema: used to test the transactional v1 -> v2 migration. */
    suspend fun installVersion1(db: RoomDatabase) {
        db.roomWriteTransaction { scope ->
            v1Tables.forEach { scope.execSql(it) }
            v1Indexes.forEach { scope.execSql(it) }
            scope.execSql("INSERT OR REPLACE INTO $VERSION_TABLE (id, version) VALUES (1, 1)")
        }
    }

    suspend fun currentVersion(db: RoomDatabase): Int {
        return db.useReaderConnection { transactor ->
            if (!transactor.tableExists(VERSION_TABLE)) {
                0
            } else {
                transactor.scalarInt("SELECT version FROM $VERSION_TABLE WHERE id = 1") ?: 0
            }
        }
    }

    suspend fun inspect(db: RoomDatabase): SchedulerSchemaState {
        return db.useReaderConnection { connection ->
            val tables = connection.queryRows(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
            ) { it.getText(0) }
            val indexes = connection.queryRows(
                "SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%' ORDER BY name"
            ) { it.getText(0) }
            SchedulerSchemaState(
                version = if (connection.tableExists(VERSION_TABLE)) {
                    connection.scalarInt("SELECT version FROM $VERSION_TABLE WHERE id = 1") ?: 0
                } else {
                    0
                },
                schedulerTables = tables.filter { it in schedulerTables },
                schedulerIndexes = indexes.filter { it in schedulerIndexes },
            )
        }
    }

    internal suspend fun PooledConnection.readSchemaVersion(): Int {
        if (!tableExists(VERSION_TABLE)) return 0
        return scalarInt("SELECT version FROM $VERSION_TABLE WHERE id = 1") ?: 0
    }

    internal suspend fun PooledConnection.tableExists(name: String): Boolean {
        val count = scalarInt(
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = ?",
            name,
        ) ?: 0
        return count == 1
    }
}
