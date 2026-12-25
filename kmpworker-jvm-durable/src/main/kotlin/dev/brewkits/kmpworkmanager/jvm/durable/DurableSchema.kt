
package dev.brewkits.kmpworkmanager.jvm.durable

import java.sql.Connection

/**
 * The schema of the durable backend: the scheduler table, the library's own metadata tables and
 * the schema version.
 *
 * ## Ownership
 *
 * The scheduler table belongs to the **scheduler engine** - it holds the due time, the claim and
 * the lease. The metadata tables belong to **KMP WorkManager** - they hold the work identity,
 * the state, the tags and the history. The two are never merged: the scheduler table is not
 * duplicated in the metadata table, and the metadata table does not keep a second copy of the
 * due-time queue.
 *
 * ## Versioning
 *
 * The schema version lives in its own table. A database with a **newer** version than this build
 * understands is refused: continuing would mean writing rows that the newer release has to
 * migrate, and that is how work gets lost. A database with an **older** version is migrated in
 * order, one step at a time; a migration never drops a row it does not understand.
 *
 * The migrations are **ordered and additive**. Every step moves the database from version n to
 * version n + 1 and nothing else, so an interrupted migration leaves the database at a version
 * this build understands and the next start simply continues.
 *
 * ## The SQL dialect
 *
 * The statements below are the SQLite dialect: SQLite is the first embedded desktop use case.
 * A consumer that uses another database owns the DDL of the scheduler table (see
 * [DurableBackendConfig.schedulerTableDdl]) - the library's own tables use the SQLite dialect
 * in this release.
 */
// The schema object is a catalogue of constants and the DDL statements themselves: splitting it
// would only scatter the migration steps over several files and make the ordered list of steps
// harder to read, not easier.
@Suppress("TooManyFunctions")
object DurableSchema {

    /** The schema version this build reads and writes. */
    const val SCHEMA_VERSION: Int = 3

    /** The default name of the scheduler table. The engine is configured with the same name. */
    const val DEFAULT_SCHEDULER_TABLE: String = "scheduled_tasks"

    /** The table that holds the library's own metadata: state, identity and history. */
    const val META_TABLE: String = "kmp_work_meta"

    /** The table that holds the tag index, so that a tag cancellation stays a single query. */
    const val TAG_TABLE: String = "kmp_work_tag"

    /** The table that holds the schema version. */
    const val SCHEMA_TABLE: String = "kmp_work_schema"

    /**
     * The table that holds work items this build could not resolve.
     *
     * A registration whose payload cannot be read, or whose worker key is unknown, is moved
     * here: the evidence - the payload bytes - is preserved, the reason is recorded, and the
     * scheduler queue is not allowed to spin on a row that can never run. Nothing is dropped
     * silently, and the consumer can repair or export the item.
     */
    const val QUARANTINE_TABLE: String = "kmp_work_quarantine"

    /**
     * A table name reaches a schema statement, so it is restricted to a plain SQL identifier.
     *
     * A configurable name must never be able to inject SQL into the schema statements.
     */
    private val IDENTIFIER: Regex = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /** Validates a table name and returns it. Fails fast on anything that is not an identifier. */
    fun validateTableName(tableName: String): String {
        require(IDENTIFIER.matches(tableName)) {
            "Invalid table name '${tableName}': expected a plain SQL identifier (letters, " +
                "digits and underscore, not starting with a digit)."
        }
        return tableName
    }

    /**
     * The DDL of the scheduler table.
     *
     * db-scheduler ships no DDL in its artifact: the embedding application owns the schema. The
     * DDL below is the SQLite flavour of the engine's own test schema; a consumer that uses
     * another database supplies its own DDL through [DurableBackendConfig.schedulerTableDdl].
     */
    fun schedulerDdl(tableName: String = DEFAULT_SCHEDULER_TABLE): String {
        val table = validateTableName(tableName)
        return """
            create table if not exists ${table} (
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

    /** The indexes of the scheduler table. */
    fun schedulerIndexes(tableName: String = DEFAULT_SCHEDULER_TABLE): List<String> {
        val table = validateTableName(tableName)
        return listOf(
            "create index if not exists ${table}_execution_time_idx on ${table} (execution_time)",
            "create index if not exists ${table}_last_heartbeat_idx on ${table} (last_heartbeat)"
        )
    }

    /**
     * The DDL of the metadata table, as it looked in **schema version 1**.
     *
     * The version 1 shape is kept here on purpose: the migration to version 2 has to be able to
     * add its columns to a table that really exists in that shape, and a test proves it.
     */
    fun metaDdlV1(): String = """
        create table if not exists ${META_TABLE} (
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

    /**
     * The DDL of the metadata table of **schema version 3** - the current shape.
     *
     * Version 2 added the retry deadline and the replay bookkeeping: without them a restart
     * could not tell how many attempts a work item had already made, and a missed-run replay
     * could not resume where it stopped. Version 3 added the chain recovery columns: the output
     * of the last completed stage - so that the next stage gets the same input after a restart -
     * and the stage that was running - so that a recovery knows whose outcome is unknown.
     */
    fun metaDdl(): String = """
        create table if not exists ${META_TABLE} (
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
            terminal integer not null default 0,
            next_attempt_at integer,
            replay_remaining integer not null default 0,
            replay_occurrence integer not null default 0,
            chain_output text,
            running_step_index integer
        )
    """.trimIndent()

    /** The DDL of the tag index. */
    fun tagDdl(): String = """
        create table if not exists ${TAG_TABLE} (
            work_id varchar(200) not null,
            tag varchar(100) not null,
            primary key (work_id, tag)
        )
    """.trimIndent()

    /** The DDL of the quarantine table. */
    fun quarantineDdl(): String = """
        create table if not exists ${QUARANTINE_TABLE} (
            work_id varchar(200) not null primary key,
            reason text not null,
            payload blob,
            quarantined_at integer not null
        )
    """.trimIndent()

    /** The DDL of the schema version table. */
    fun schemaDdl(): String = """
        create table if not exists ${SCHEMA_TABLE} (
            id integer not null primary key,
            version integer not null
        )
    """.trimIndent()

    /** The index of the tag table: a tag cancellation looks the work ids up by tag. */
    fun tagIndexes(): List<String> = listOf(
        "create index if not exists ${TAG_TABLE}_tag_idx on ${TAG_TABLE} (tag)"
    )

    /** The index of the metadata table: a worker-key cancellation looks the work ids up by key. */
    fun metaIndexes(): List<String> = listOf(
        "create index if not exists ${META_TABLE}_worker_key_idx on ${META_TABLE} (worker_key)",
        "create index if not exists ${META_TABLE}_state_idx on ${META_TABLE} (state)"
    )

    /**
     * The ordered migrations of the schema.
     *
     * Every entry moves the database from version n - 1 to version n. A migration is additive:
     * it adds a column or a table and never drops or rewrites a row. A row that this build does
     * not understand therefore survives an upgrade and is reported as unresolved work.
     */
    val MIGRATIONS: List<Pair<Int, (Connection) -> Unit>> = listOf(
        1 to { connection ->
            // Version 1 is the initial schema: the tables below are it.
            connection.createStatement().use { statement ->
                statement.execute(metaDdlV1())
                metaIndexes().forEach { statement.execute(it) }
                statement.execute(tagDdl())
                tagIndexes().forEach { statement.execute(it) }
                statement.execute(quarantineDdl())
                statement.execute(schemaDdl())
            }
        },
        2 to { connection ->
            // Version 2 adds the retry deadline and the replay bookkeeping.
            addColumnIfMissing(connection, META_TABLE, "next_attempt_at", "integer")
            addColumnIfMissing(connection, META_TABLE, "replay_remaining", "integer not null default 0")
            addColumnIfMissing(connection, META_TABLE, "replay_occurrence", "integer not null default 0")
        },
        3 to { connection ->
            // Version 3 adds the chain recovery columns: the output of the last completed
            // stage and the stage that was running when the process died. Both are nullable:
            // a row of an older version keeps its data and simply has no chain recovery yet.
            addColumnIfMissing(connection, META_TABLE, "chain_output", "text")
            addColumnIfMissing(connection, META_TABLE, "running_step_index", "integer")
        }
    )

    /**
     * Adds a column to a table if the table does not have it yet.
     *
     * The column list of the table is read first: alter table ... add column fails on an
     * existing column, and a migration that is run twice has to be a no-op.
     */
    fun addColumnIfMissing(connection: Connection, table: String, column: String, definition: String) {
        val columns = connection.createStatement().use { statement ->
            statement.executeQuery("pragma table_info(${table})").use { rs ->
                val names = mutableListOf<String>()
                while (rs.next()) names += rs.getString("name")
                names
            }
        }
        if (columns.contains(column)) return
        connection.createStatement().use { statement ->
            statement.execute("alter table ${table} add column ${column} ${definition}")
        }
    }

    /**
     * Reads the schema version of the database, or null when the database has no schema yet.
     *
     * A database that has rows but no version table is a database of a foreign writer: the caller
     * reports it instead of adopting it silently.
     */
    fun readVersion(connection: Connection): Int? {
        val exists = connection.createStatement().use { statement ->
            statement.executeQuery(
                "select count(*) from sqlite_master where type = 'table' and name = '${SCHEMA_TABLE}'"
            ).use { rs -> rs.next() && rs.getInt(1) > 0 }
        }
        if (!exists) return null
        return connection.createStatement().use { statement ->
            statement.executeQuery("select version from ${SCHEMA_TABLE} where id = 1").use { rs ->
                if (rs.next()) rs.getInt(1) else null
            }
        }
    }

    /** Writes the schema version of the database. */
    fun writeVersion(connection: Connection, version: Int) {
        connection.createStatement().use { statement ->
            statement.executeUpdate("delete from ${SCHEMA_TABLE}")
            statement.executeUpdate("insert into ${SCHEMA_TABLE} (id, version) values (1, ${version})")
        }
    }
}
