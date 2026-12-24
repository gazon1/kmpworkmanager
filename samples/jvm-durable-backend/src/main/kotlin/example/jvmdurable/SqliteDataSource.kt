package example.jvmdurable

import java.io.File
import java.io.PrintWriter
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.logging.Logger as JavaLogger
import javax.sql.DataSource

/**
 * The database of the consumer: a JDBC `DataSource` over one SQLite file.
 *
 * The consumer owns it - the backend never closes it, and the backend never changes the
 * configuration of the pool it is given.
 */
class SqliteDataSource(private val file: File) : DataSource {

    private val url: String = "jdbc:sqlite:${file.absolutePath}"

    override fun getConnection(): Connection {
        val connection = DriverManager.getConnection(url)
        connection.createStatement().use { statement ->
            statement.execute("pragma journal_mode=WAL")
            statement.execute("pragma busy_timeout=5000")
        }
        return connection
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): JavaLogger = JavaLogger.getLogger("sqlite")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
