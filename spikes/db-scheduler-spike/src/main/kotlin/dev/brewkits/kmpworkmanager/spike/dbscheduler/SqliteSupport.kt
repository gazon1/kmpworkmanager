package dev.brewkits.kmpworkmanager.spike.dbscheduler

import java.io.File
import java.io.PrintWriter
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * Minimal consumer-owned JDBC `DataSource` over a single SQLite file.
 *
 * The spike deliberately owns the `DataSource` so it can prove that db-scheduler neither closes it
 * nor takes ownership of it (see `DataSourceOwnershipTest`). Every connection is opened on demand
 * with WAL journaling and a busy timeout, because SQLite serialises writers and the db-scheduler
 * `fetch` polling strategy writes from several threads.
 */
class SqliteDataSource(
    private val file: File,
    private val busyTimeoutMillis: Int = 5_000,
    private val autoCommit: Boolean = true,
) : DataSource {

    @Volatile
    var closeRequested: Boolean = false
        private set

    /** Number of connections handed out. Used to show that the engine only closes connections. */
    val openedConnections = java.util.concurrent.atomic.AtomicInteger()

    /** Number of connections that were closed again by their borrower. */
    val closedConnections = java.util.concurrent.atomic.AtomicInteger()

    val url: String = "jdbc:sqlite:${file.absolutePath}"

    override fun getConnection(): Connection {
        if (closeRequested) {
            throw SQLException("DataSource was closed by its owner")
        }
        val raw = DriverManager.getConnection(url)
        openedConnections.incrementAndGet()
        raw.createStatement().use { statement ->
            statement.execute("PRAGMA journal_mode=WAL")
            statement.execute("PRAGMA busy_timeout=$busyTimeoutMillis")
            statement.execute("PRAGMA synchronous=NORMAL")
        }
        // Set last: switching off autocommit before the pragmas would put the pragma into an
        // implicit transaction, which SQLite rejects for `journal_mode`.
        raw.autoCommit = autoCommit
        return trackingConnection(raw)
    }

    /**
     * Wraps the connection so the spike can observe that borrowers close what they take.
     *
     * The wrapper must not change what the caller sees: a reflective call wraps every failure in
     * an [java.lang.reflect.InvocationTargetException], and the JDK proxy would hide a JDBC
     * [SQLException] behind an [java.lang.reflect.UndeclaredThrowableException]. The original
     * exception is therefore rethrown unchanged - an experiment must measure the engine's
     * behaviour, not the behaviour of the measuring tool.
     */
    private fun trackingConnection(raw: Connection): Connection {
        val closed = booleanArrayOf(false)
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { proxy, method, args ->
            if (method.name == "close" && !closed[0]) {
                closed[0] = true
                closedConnections.incrementAndGet()
            }
            try {
                method.invoke(raw, *(args ?: emptyArray()))
            } catch (wrapped: java.lang.reflect.InvocationTargetException) {
                throw wrapped.targetException
            }
        } as Connection
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): Logger = Logger.getLogger("sqlite")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false

    /** Simulates the owner closing the pool. db-scheduler must never do this itself. */
    fun closeAsOwner() {
        closeRequested = true
    }
}

/** Schema ownership for the spike. */
object SqliteSchema {
    const val TABLE_NAME: String = "scheduled_tasks"

    /**
     * The scheduler table name ends up in DDL, so it is restricted to a plain SQL identifier.
     * A configurable name must never be able to inject SQL into the schema statements.
     */
    private val TABLE_NAME_PATTERN: Regex = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /**
     * Validates a scheduler table name and returns it. Fails fast on anything that is not a plain
     * SQL identifier, so an invalid name can never reach a schema statement.
     */
    fun validateTableName(tableName: String): String {
        require(TABLE_NAME_PATTERN.matches(tableName)) {
            "Invalid scheduler table name '" + tableName + "': expected a plain SQL identifier " +
                "(letters, digits and underscore, not starting with a digit)."
        }
        return tableName
    }

    /**
     * DDL for the db-scheduler table, adapted from db-scheduler's own SQLite test schema
     * (`db-scheduler/src/test/resources/sqlite_tables.sql`, Apache-2.0). db-scheduler ships no DDL
     * in its artifact, so the embedding application owns the schema.
     */
    fun ddlFor(tableName: String): String {
        val table = validateTableName(tableName)
        return """
            create table if not exists $table (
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

    /**
     * Index names are derived from the table name: SQLite index names live in the schema namespace,
     * so a fixed name would silently collide as soon as a second scheduler table exists in the
     * same database file.
     */
    fun indexesFor(tableName: String): List<String> {
        val table = validateTableName(tableName)
        return listOf(
            "create index if not exists ${table}_execution_time_idx on $table (execution_time)",
            "create index if not exists ${table}_last_heartbeat_idx on $table (last_heartbeat)",
        )
    }

    /** DDL for the default table, kept for the spike's default configuration. */
    val DDL: String = ddlFor(TABLE_NAME)

    /** Indexes for the default table, kept for the spike's default configuration. */
    val INDEXES: List<String> = indexesFor(TABLE_NAME)

    /**
     * Creates the scheduler table and its indexes if they do not exist yet.
     *
     * The table name is the one the engine is configured with, so the application-owned schema and
     * the engine always agree on where the scheduler state lives.
     */
    fun initialize(dataSource: DataSource, tableName: String = TABLE_NAME) {
        val ddl = ddlFor(tableName)
        val indexes = indexesFor(tableName)
        dataSource.connection.use { connection ->
            // The schema belongs to the application, not to the engine: it is always committed,
            // even when the DataSource hands out connections with autocommit disabled.
            val originalAutoCommit = connection.autoCommit
            connection.autoCommit = true
            try {
                connection.createStatement().use { statement ->
                    statement.execute(ddl)
                    indexes.forEach { statement.execute(it) }
                }
            } finally {
                connection.autoCommit = originalAutoCommit
            }
        }
    }
}
