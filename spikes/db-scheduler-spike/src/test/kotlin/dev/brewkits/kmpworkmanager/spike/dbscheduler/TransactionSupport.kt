package dev.brewkits.kmpworkmanager.spike.dbscheduler

import java.io.PrintWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * The measuring tools of the transaction experiments of issue #73.
 *
 * They live in their own file because two experiments need them: the experiment of the shared
 * transaction and the experiment of the shared **database**. Neither of them changes the engine's
 * behaviour - they only record what the engine does.
 */

/**
 * A `DataSource` that hands the ambient transaction of the calling thread to whoever borrows a
 * connection - and nothing else.
 *
 * This is the wrapper the shared-transaction design would need. It exists to measure what it
 * costs: the engine closes the connection it borrows after every statement, so the wrapper has
 * to neutralise the `close()` - and the engine's polling threads borrow their own connections,
 * because the ambient transaction is bound to one thread only.
 */
internal class TransactionAwareDataSource(
    private val delegate: DataSource,
    /** Whether the wrapper protects the ambient connection from the borrower's `close()`. */
    private val neutraliseClose: Boolean = true,
) : DataSource {

    private val ambient = ThreadLocal<Connection?>()

    /** The identity hashes of the underlying connections this wrapper handed out. */
    val borrowedConnections = CopyOnWriteArrayList<Int>()

    fun bind(connection: Connection?) {
        ambient.set(connection)
    }

    fun unbind() {
        ambient.remove()
    }

    override fun getConnection(): Connection {
        val bound = ambient.get() ?: return delegate.connection
        borrowedConnections.add(System.identityHashCode(bound))
        if (!neutraliseClose) return bound
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            if (method.name == "close") {
                // The engine closes what it borrows: the ambient transaction must survive it.
                null
            } else {
                // The reflection wrapper must not hide the JDBC failure behind an
                // InvocationTargetException: the engine has to see the SQLException.
                invokeUnwrapped(bound, method, args)
            }
        } as Connection
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): Logger = Logger.getLogger("tx-aware")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

/**
 * A `DataSource` that **observes** the statements the engine executes.
 *
 * The wrapper changes nothing about the engine: it only records the SQL, the thread, the
 * connection and the outcome of every statement. The claim scenarios need it because the
 * interesting moment - the engine's attempt to claim a row - is invisible from the outside: a
 * sleep would only guess it.
 */
internal class StatementObserver(private val delegate: DataSource) : DataSource {

    /** One executed statement. The outcome is filled in when the statement returns. */
    class Attempt(
        val sql: String,
        val thread: String,
        val connectionId: Int,
        val autoCommit: Boolean,
    ) {
        @Volatile
        var failed: Boolean = false

        @Volatile
        var error: String? = null

        @Volatile
        var durationMillis: Long = -1
    }

    private val attempts = CopyOnWriteArrayList<Attempt>()

    /** The statements the engine prepared - and the ones it closed again. */
    private val preparedStatements = CopyOnWriteArrayList<String>()

    private val closedStatements = CopyOnWriteArrayList<String>()

    /** Fires when the engine **starts** the claim statement. */
    val claimStarted = CountDownLatch(1)

    /** Fires when a claim statement failed - a busy database, for example. */
    val claimFailed = CountDownLatch(1)

    /** Fires when a claim statement succeeded. */
    val claimSucceeded = CountDownLatch(1)

    fun claimAttempts(): List<Attempt> = attempts.filter { isClaim(it.sql) }

    /** The statements that were prepared and never closed again. */
    fun leakedStatements(): List<String> =
        preparedStatements.filter { sql -> closedStatements.none { it === sql } }

    override fun getConnection(): Connection {
        val raw = delegate.connection
        val connectionId = System.identityHashCode(raw)
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            if (method.name == "prepareStatement" &&
                args != null && args.isNotEmpty() && args[0] is String
            ) {
                val sql = args[0] as String
                val statement = invokeUnwrapped(raw, method, args) as PreparedStatement
                preparedStatements.add(sql)
                observe(statement, sql, connectionId)
            } else {
                invokeUnwrapped(raw, method, args)
            }
        } as Connection
    }

    private fun observe(
        statement: PreparedStatement,
        sql: String,
        connectionId: Int,
    ): PreparedStatement = Proxy.newProxyInstance(
        PreparedStatement::class.java.classLoader,
        arrayOf(PreparedStatement::class.java),
    ) { _, method, args ->
        if (method.name == "executeUpdate" || method.name == "execute") {
            val attempt = Attempt(
                sql = sql,
                thread = Thread.currentThread().name,
                connectionId = connectionId,
                autoCommit = runCatching { statement.connection.autoCommit }.getOrDefault(true),
            )
            attempts.add(attempt)
            if (isClaim(sql)) claimStarted.countDown()
            val started = System.currentTimeMillis()
            try {
                val result = invokeUnwrapped(statement, method, args)
                attempt.durationMillis = System.currentTimeMillis() - started
                if (isClaim(sql)) claimSucceeded.countDown()
                result
            } catch (failure: Throwable) {
                attempt.durationMillis = System.currentTimeMillis() - started
                attempt.failed = true
                attempt.error = failure.javaClass.name + ": " + failure.message
                if (isClaim(sql)) claimFailed.countDown()
                throw failure
            }
        } else if (method.name == "close") {
            closedStatements.add(sql)
            invokeUnwrapped(statement, method, args)
        } else {
            invokeUnwrapped(statement, method, args)
        }
    } as PreparedStatement

    /**
     * The claim of db-scheduler's fetch polling strategy: an optimistic, version-guarded
     * update of the row.
     */
    private fun isClaim(sql: String): Boolean = sql.contains("set picked = ?, picked_by = ?")

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): Logger = Logger.getLogger("statement-observer")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

/**
 * Invokes [method] on [target] and rethrows the **original** exception.
 *
 * A reflective call wraps every failure in an [InvocationTargetException]. The engine would see
 * that wrapper instead of the JDBC exception it has to handle, so the wrapper is removed here.
 */
internal fun invokeUnwrapped(target: Any, method: Method, args: Array<out Any?>?): Any? =
    try {
        method.invoke(target, *(args ?: emptyArray()))
    } catch (wrapped: InvocationTargetException) {
        throw wrapped.targetException
    }
