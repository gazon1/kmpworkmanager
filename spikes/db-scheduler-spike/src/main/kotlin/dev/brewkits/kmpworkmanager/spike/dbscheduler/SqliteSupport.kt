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

    /** Wraps the connection so the spike can observe that borrowers close what they take. */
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
            method.invoke(raw, *(args ?: emptyArray()))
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
     * DDL for the db-scheduler table, adapted from db-scheduler's own SQLite test schema
     * (`db-scheduler/src/test/resources/sqlite_tables.sql`, Apache-2.0). db-scheduler ships no DDL
     * in its artifact, so the embedding application owns the schema.
     */
    val DDL: String = """
        create table if not exists $TABLE_NAME (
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

    val INDEXES: List<String> = listOf(
        "create index if not exists execution_time_idx on $TABLE_NAME (execution_time)",
        "create index if not exists last_heartbeat_idx on $TABLE_NAME (last_heartbeat)",
    )

    fun initialize(dataSource: DataSource) {
        dataSource.connection.use { connection ->
            // The schema belongs to the application, not to the engine: it is always committed,
            // even when the DataSource hands out connections with autocommit disabled.
            val originalAutoCommit = connection.autoCommit
            connection.autoCommit = true
            try {
                connection.createStatement().use { statement ->
                    statement.execute(DDL)
                    INDEXES.forEach { statement.execute(it) }
                }
            } finally {
                connection.autoCommit = originalAutoCommit
            }
        }
    }
}

