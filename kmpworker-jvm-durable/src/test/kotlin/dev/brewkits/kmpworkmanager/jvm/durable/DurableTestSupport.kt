
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.io.File
import java.io.PrintWriter
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger as JavaLogger
import javax.sql.DataSource
import kotlinx.coroutines.CancellationException

/**
 * The test support of the durable backend.
 *
 * Everything here is a **consumer-side** helper: the tests use the public API of the backend
 * exactly like an application would, and they own the database file themselves.
 */

/** The value of a successful result. */
internal fun <T> BackendResult<T>.value(): T = when (this) {
    is BackendResult.Success -> value
    else -> error("expected a successful result, got $this")
}

/**
 * A caller-owned JDBC `DataSource` over a single SQLite file.
 *
 * The backend must never close it: the tests assert exactly that (see the ownership test).
 */
internal class TestSqliteDataSource(
    private val file: File,
    private val busyTimeoutMillis: Int = 5_000,
    private val autoCommit: Boolean = true
) : DataSource {

    /** Set when the owner closes the data source. */
    @Volatile
    var closeRequested: Boolean = false
        private set

    /** How many connections were handed out. */
    val openedConnections = AtomicInteger()

    /** How many connections were closed again by their borrower. */
    val closedConnections = AtomicInteger()

    val url: String = "jdbc:sqlite:${file.absolutePath}"

    override fun getConnection(): Connection {
        if (closeRequested) throw SQLException("The data source was closed by its owner")
        val raw = DriverManager.getConnection(url)
        openedConnections.incrementAndGet()
        raw.createStatement().use { statement ->
            statement.execute("pragma journal_mode=WAL")
            statement.execute("pragma busy_timeout=${busyTimeoutMillis}")
            statement.execute("pragma synchronous=NORMAL")
        }
        // Set last: switching off autocommit before the pragmas would put the pragma into an
        // implicit transaction, which SQLite rejects for the journal mode.
        raw.autoCommit = autoCommit
        return trackingConnection(raw)
    }

    private fun trackingConnection(raw: Connection): Connection {
        val closed = booleanArrayOf(false)
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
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

    override fun getParentLogger(): JavaLogger = JavaLogger.getLogger("sqlite")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false

    /** Simulates the owner closing the pool: the backend must not do this itself. */
    fun closeAsOwner() {
        closeRequested = true
    }
}

/**
 * A `DataSource` that fails on demand.
 *
 * The failure injection is the point of the storage tests: a transaction that fails before the
 * commit must not report a success, and it must not leave a half-written registration behind.
 */
internal class FailingDataSource(
    private val delegate: DataSource,
    /** When the failure happens: before the statement, at the commit, or at the close. */
    var failOn: String = "statement",
    /** The number of statements that are allowed to succeed before the failure starts. */
    private val failAfter: Int = 0
) : DataSource {

    private val counter = AtomicInteger()

    /**
     * Whether the injected failure is active.
     *
     * The tests switch it off while the backend starts - the schema has to be created before
     * the failure is injected - and switch it on for the operation under test.
     */
    @Volatile
    var enabled: Boolean = true

    var cancelOnStatementFailure: Boolean = false

    override fun getConnection(): Connection {
        val raw = delegate.getConnection()
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { proxy, method, args ->
            if (enabled) {
                when (method.name) {
                    "createStatement", "prepareStatement" -> {
                        val index = counter.getAndIncrement()
                        if (index >= failAfter && shouldFail(method.name, args)) {
                            if (cancelOnStatementFailure) {
                                throw CancellationException("injected cancellation at statement $index")
                            }
                            throw SQLException("injected failure at statement ${index}")
                        }
                    }
                    "commit" -> {
                        if (failOn == "commit") throw SQLException("injected failure at commit")
                    }
                    "close" -> {
                        if (failOn == "close") throw SQLException("injected failure at close")
                    }
                }
            }
            method.invoke(raw, *(args ?: emptyArray()))
        } as Connection
    }

    private fun shouldFail(statement: String, args: Array<out Any?>?): Boolean = when (failOn) {
        "statement" -> true
        "prepare" -> statement == "prepareStatement"
        "create" -> statement == "createStatement"
        "meta-read" -> statement == "prepareStatement" &&
            args?.getOrNull(0) == "select * from ${DurableSchema.META_TABLE} where work_id = ?"
        "registration-meta-read" -> (args?.getOrNull(0) as? String)?.startsWith("select m.*, t.tag") == true
        "scheduler-row-read" -> (args?.getOrNull(0) as? String)
            ?.endsWith("where task_name = ? and task_instance = ?") == true
        "scheduler-rows-read" -> (args?.getOrNull(0) as? String)
            ?.startsWith("select ${SchedulerReadGate.SCHEDULER_ROWS_READ} from ") == true
        "tag-index-read" -> args?.getOrNull(0) ==
            "select work_id from ${DurableSchema.TAG_TABLE} where tag = ? order by work_id"
        "worker-index-read" -> args?.getOrNull(0) ==
            "select work_id from ${DurableSchema.META_TABLE} where worker_key = ? order by work_id"
        else -> false
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): JavaLogger = JavaLogger.getLogger("failing")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

/**
 * A `DataSource` that blocks the writes of the metadata table.
 *
 * The split between the scheduler row and the metadata is the point of the transition crash
 * test: the wrapper stops the process between the two writes, so that the parent can kill it
 * exactly there. The block happens *before* the statement runs, so the metadata of the work
 * item is never written.
 */
internal class MetaBlockingDataSource(
    private val delegate: DataSource,
    /** The file that is written when the block begins. */
    private val marker: File
) : DataSource {

    /** Whether the block is active. The tests switch it on after the startup. */
    @Volatile
    var enabled: Boolean = false

    override fun getConnection(): Connection {
        val raw = delegate.getConnection()
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { proxy, method, args ->
            if (enabled && method.name == "prepareStatement") {
                val sql = args?.getOrNull(0) as? String ?: ""
                if (sql.startsWith("insert into ${DurableSchema.META_TABLE}")) {
                    marker.writeText("blocked")
                    // The process waits here until it is killed: the metadata is not written.
                    CountDownLatch(1).await()
                }
            }
            method.invoke(raw, *(args ?: emptyArray()))
        } as Connection
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): JavaLogger = JavaLogger.getLogger("blocking")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

/**
 * A `DataSource` that blocks the write of the running marker of a chain stage.
 *
 * The crash test of a process death **between** two stages of a chain needs the process to
 * stop in exactly that window: the checkpoint of the first stage is committed, no stage is
 * running, and the second stage has not started. The window is a few statements wide, so it
 * cannot be hit by a sleep - the wrapper blocks the statement that would open the second
 * stage, so that the process stays in the window until the parent kills it.
 *
 * The block happens *before* the statement runs: the marker of the stage is never written, and
 * the persisted state stays the one of a process that died between two stages.
 */
internal class StageMarkerBlockingDataSource(
    private val delegate: DataSource,
    /** The file that is written when the block begins. */
    private val marker: File,
    /**
     * The number of the running-marker write that is blocked.
     *
     * The first marker of a chain belongs to its first stage, so the marker of the stage after
     * the first one is the second write.
     */
    private val blockAt: Int
) : DataSource {

    /** How many running markers were written - the ones that were blocked included. */
    private val markers = AtomicInteger()

    override fun getConnection(): Connection {
        val raw = delegate.getConnection()
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { proxy, method, args ->
            if (method.name == "prepareStatement") {
                val sql = args?.getOrNull(0) as? String ?: ""
                // The marker of a stage is the only write that puts a stage index into the
                // running marker: the checkpoint of a stage clears it instead.
                if (sql.contains(RUNNING_MARKER_WRITE) && markers.incrementAndGet() == blockAt) {
                    marker.writeText("blocked")
                    // The process waits here until it is killed: the marker is not written.
                    while (true) Thread.sleep(50)
                }
            }
            method.invoke(raw, *(args ?: emptyArray()))
        } as Connection
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): JavaLogger = JavaLogger.getLogger("blocking")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false

    companion object {
        /** The fragment of the statement that writes the marker of a running stage. */
        const val RUNNING_MARKER_WRITE: String = "running_step_index = ?"
    }
}

/**
 * An execution host that records what it was asked to run.
 *
 * The host is the only bridge between the backend and the workers, so it is also the place where
 * the tests observe the executions.
 */
internal class RecordingHost(
    /** The worker keys the host can resolve. Empty means "every key". */
    private val supported: Set<String> = emptySet(),
    private val onExecute: suspend (BackendExecutionRequest) -> WorkerResult =
        { WorkerResult.Success("done") }
) : BackendExecutionHost {

    /** Every execution request the backend made. */
    val requests = CopyOnWriteArrayList<BackendExecutionRequest>()

    /** The log of the backend. */
    val logs = CopyOnWriteArrayList<String>()

    override suspend fun execute(request: BackendExecutionRequest): WorkerResult {
        requests += request
        return onExecute(request)
    }

    override fun supports(workerKey: String): Boolean =
        supported.isEmpty() || workerKey in supported

    /** The logger of the backend under test. */
    fun logger(): BackendLogger = BackendLogger { level, tag, message, cause ->
        logs += "${level}: ${tag}: ${message}"
    }

    /** The number of executions of a work item. */
    fun countOf(workId: String): Int = requests.count { it.taskId == workId }
}

/**
 * A `DataSource` that holds the metadata write of a registration at its boundary.
 *
 * A registration is two writes: the row of the scheduler first, the metadata of the work item
 * in its own transaction afterwards. This wrapper opens the window between them: the metadata
 * write stops before its statement runs, so the row of the registration is visible to the
 * scheduler while the metadata does not exist. The test decides when the write continues - and
 * whether it fails at its commit.
 *
 * The gate holds **one** write: the first metadata write that reaches it. The writes after it
 * pass, so that the same gate can serve a registration that follows the blocked one.
 */
internal class MetadataWriteGate(
    private val delegate: DataSource
) : DataSource {

    /** Whether the gate is armed. The tests switch it on after the startup. */
    @Volatile
    var enabled: Boolean = false

    /** Whether the metadata write fails when it continues. */
    @Volatile
    var failTheWrite: Boolean = false

    /** Throws after delegating the metadata commit to the real connection. */
    var failAfterCommit: Boolean = false

    /** Fails the tag insert after the metadata upsert and before commit. */
    var failTagWrite: Boolean = false

    /** Holds the caller only after the first metadata commit has succeeded. */
    var holdAfterCommit: Boolean = false

    private val reached = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val blocked = AtomicInteger(0)

    /** Waits until a metadata write reached the gate. */
    fun awaitReached(timeoutMillis: Long = 10_000): Boolean =
        reached.await(timeoutMillis, TimeUnit.MILLISECONDS)

    /** Lets the blocked metadata write continue. */
    fun release() {
        release.countDown()
    }

    override fun getConnection(): Connection {
        val raw = delegate.getConnection()
        // Whether this connection holds the metadata write of the registration: only that
        // write fails at its commit when the gate is told to fail it.
        var holdsMetadata = false
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { proxy, method, args ->
            if (enabled) {
                when (method.name) {
                    "prepareStatement" -> {
                        val sql = args?.getOrNull(0) as? String ?: ""
                        if (holdsMetadata && failTagWrite && sql.startsWith("insert into ${DurableSchema.TAG_TABLE}")) {
                            throw SQLException("injected failure while replacing registration tags")
                        }
                        // The write of the metadata is the insert of the metadata table: the
                        // reads of the metadata and the writes of the state are not held.
                        if (sql.contains(DurableSchema.META_TABLE) && sql.contains("insert into")) {
                            if (blocked.getAndIncrement() == 0) {
                                holdsMetadata = true
                                if (!holdAfterCommit) waitForRelease()
                            }
                        }
                    }
                    "commit" -> {
                        if (holdsMetadata && failTheWrite) {
                            throw SQLException("injected failure at the commit of the metadata")
                        }
                        if (holdsMetadata && (holdAfterCommit || failAfterCommit)) {
                            val result = method.invoke(raw, *(args ?: emptyArray()))
                            if (holdAfterCommit) waitForRelease()
                            if (failAfterCommit) throw SQLException("injected failure after the commit of the metadata")
                            return@newProxyInstance result
                        }
                    }
                }
            }
            method.invoke(raw, *(args ?: emptyArray()))
        } as Connection
    }

    private fun waitForRelease() {
        reached.countDown()
        release.await()
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): JavaLogger = JavaLogger.getLogger("gate")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

/**
 * A `DataSource` that intercepts the write of the **state** of a work item.
 *
 * The cancellation of a work item is two writes: the row of the scheduler and the state of the
 * work item in the metadata table. The gate holds the second one, so that a test can decide
 * what the storage does with it:
 *
 * - [Failure.STATEMENT] - the write fails: the state is not written at all;
 * - [Failure.COMMIT] - the commit fails: the transaction is rolled back, the state is not
 *   written;
 * - [Failure.AFTER_COMMIT] - the commit happens and the storage reports an error all the
 *   same: the **ambiguous** result of a commit, which an exception does not disprove;
 * - blocking - the write waits: the process stays between the two writes, until it is killed.
 *
 * By default the gate intercepts the first matching write and lets repair writes pass.
 * A test can intercept every matching write to keep storage unavailable through the repair.
 */
internal class MetadataStateGate(
    private val delegate: DataSource,
    /** The file that is written when the write blocks - the crash test waits for it. */
    private val marker: File? = null
) : DataSource {

    /** What the storage does with the intercepted write. */
    enum class Failure { NONE, STATEMENT, COMMIT, AFTER_COMMIT }

    /** Whether the gate is armed. The tests switch it on after the startup. */
    @Volatile
    var enabled: Boolean = false

    /** What the storage does with the intercepted write. */
    @Volatile
    var failure: Failure = Failure.NONE

    /** Whether the write waits for the release instead of failing. */
    @Volatile
    var blocking: Boolean = false

    /** Only the write of this work id is intercepted; `null` intercepts every write. */
    @Volatile
    var workId: String? = null

    @Volatile
    var interceptEveryWrite: Boolean = false

    private val reached = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val intercepted = AtomicInteger(0)

    /** Waits until a state write reached the gate. */
    fun awaitReached(timeoutMillis: Long = 10_000): Boolean =
        reached.await(timeoutMillis, TimeUnit.MILLISECONDS)

    /** Lets the blocked state write continue. */
    fun release() {
        release.countDown()
    }

    override fun getConnection(): Connection {
        val raw = delegate.getConnection()
        // The state write of this connection, when it is the one that is intercepted.
        var stateWrite: StateWrite? = null
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { proxy, method, args ->
            when {
                method.name == "prepareStatement" && enabled && isStateWrite(args) -> {
                    val write = StateWrite()
                    stateWrite = write
                    stateStatement(method.invoke(raw, *(args ?: emptyArray())) as PreparedStatement, write)
                }

                method.name == "commit" && stateWrite?.intercepted == true -> {
                    when (failure) {
                        Failure.COMMIT -> throw SQLException(
                            "injected failure at the commit of the state of the work item"
                        )

                        Failure.AFTER_COMMIT -> {
                            // The commit happens, and the storage reports an error all the same:
                            // the result of the commit is ambiguous.
                            method.invoke(raw, *(args ?: emptyArray()))
                            throw SQLException(
                                "injected failure after the commit of the state of the work item"
                            )
                        }

                        else -> method.invoke(raw, *(args ?: emptyArray()))
                    }
                }

                else -> method.invoke(raw, *(args ?: emptyArray()))
            }
        } as Connection
    }

    /** Whether the statement writes the state of a work item. */
    private fun isStateWrite(args: Array<out Any?>?): Boolean {
        val sql = args?.getOrNull(0) as? String ?: return false
        return sql.contains("update ${DurableSchema.META_TABLE} set state = ?")
    }

    /** The state write of one connection. */
    private class StateWrite {
        /** Whether this write is the one the gate intercepts. */
        var intercepted: Boolean = false
    }

    /**
     * Wraps the statement of a state write, so that the gate knows which work item it writes.
     *
     * The work id is the last value that is bound to the statement, and the gate acts when the
     * statement runs - not when it is prepared.
     */
    private fun stateStatement(statement: PreparedStatement, write: StateWrite): PreparedStatement {
        val bound = StringBuilder()
        return java.lang.reflect.Proxy.newProxyInstance(
            PreparedStatement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "setString" -> {
                    val value = args?.getOrNull(1) as? String
                    if (value != null) {
                        bound.setLength(0)
                        bound.append(value)
                    }
                    method.invoke(statement, *(args ?: emptyArray()))
                }

                "executeUpdate" -> {
                    val target = workId
                    if ((target == null || bound.toString() == target) &&
                        (interceptEveryWrite || intercepted.getAndIncrement() == 0)
                    ) {
                        write.intercepted = true
                        reached.countDown()
                        if (blocking) {
                            marker?.writeText("blocked")
                            // The write waits here: the crash test kills the process in this
                            // window, and the other test releases it.
                            release.await()
                        }
                        if (failure == Failure.STATEMENT) {
                            throw SQLException("injected failure at the state of the work item")
                        }
                    }
                    method.invoke(statement, *(args ?: emptyArray()))
                }

                else -> method.invoke(statement, *(args ?: emptyArray()))
            }
        } as PreparedStatement
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): JavaLogger = JavaLogger.getLogger("gate")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

/**
 * A `DataSource` that holds the read of the scheduler rows.
 *
 * A registration starts with a read: it looks up the row of the work id before it writes it.
 * This wrapper holds that read, so that a test can stop a registration **before** its first
 * write - the window between the decision of the caller and the mutation of the database.
 *
 * The gate holds **one** read: the first one that reaches it. The reads after it pass, so that
 * the same gate can serve the registration that follows the blocked one.
 */
internal class SchedulerReadGate(
    private val delegate: DataSource
) : DataSource {

    /** Whether the gate is armed. The tests switch it on after the startup. */
    @Volatile
    var enabled: Boolean = false

    private val reached = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val blocked = AtomicInteger(0)

    /** Waits until a read of the scheduler rows reached the gate. */
    fun awaitReached(timeoutMillis: Long = 10_000): Boolean =
        reached.await(timeoutMillis, TimeUnit.MILLISECONDS)

    /** Lets the blocked read continue. */
    fun release() {
        release.countDown()
    }

    override fun getConnection(): Connection {
        val raw = delegate.getConnection()
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { proxy, method, args ->
            if (enabled && method.name == "prepareStatement") {
                val sql = args?.getOrNull(0) as? String ?: ""
                if (sql.contains(SCHEDULER_ROWS_READ) && blocked.getAndIncrement() == 0) {
                    reached.countDown()
                    // The read waits here: the registration did not write anything yet.
                    release.await()
                }
            }
            method.invoke(raw, *(args ?: emptyArray()))
        } as Connection
    }

    override fun getConnection(username: String?, password: String?): Connection = getConnection()

    override fun getLogWriter(): java.io.PrintWriter? = null

    override fun setLogWriter(out: java.io.PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): java.util.logging.Logger =
        java.util.logging.Logger.getLogger("gate")

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

    override fun isWrapperFor(iface: Class<*>?): Boolean = false

    companion object {
        /** The fragment of the statement that reads the rows of the scheduler table. */
        const val SCHEDULER_ROWS_READ: String =
            "task_name, task_instance, task_data, execution_time, picked, version"
    }
}

/** Holds the first successful scheduler claim after its SQL update and before the callback. */
internal class SchedulerClaimGate(private val delegate: DataSource) : DataSource by delegate {
    private val picked = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val claims = AtomicInteger()

    fun awaitClaim(): Boolean = picked.await(10, TimeUnit.SECONDS)

    fun release() = released.countDown()

    override fun getConnection(): Connection {
        val connection = delegate.connection
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { _, method, args ->
            val result = method.invoke(connection, *(args ?: emptyArray()))
            val sql = args?.getOrNull(0) as? String
            if (method.name == "prepareStatement" &&
                sql?.contains("set picked = ?, picked_by = ?, last_heartbeat = ?, version = version + 1") == true
            ) {
                val statement = result as PreparedStatement
                java.lang.reflect.Proxy.newProxyInstance(
                    PreparedStatement::class.java.classLoader,
                    arrayOf(PreparedStatement::class.java)
                ) { _, operation, parameters ->
                    val updated = operation.invoke(statement, *(parameters ?: emptyArray()))
                    if (operation.name == "getUpdateCount" && updated == 1 && claims.getAndIncrement() == 0) {
                        picked.countDown()
                        released.await()
                    }
                    updated
                }
            } else {
                result
            }
        } as Connection
    }
}

/** The configuration of the tests: a fast engine, so that the tests do not have to wait long. */
internal fun testConfig(
    heartbeat: Duration = Duration.ofMillis(200),
    // The engine refuses a limit below four: the lease has to survive a slow poll.
    missedHeartbeats: Int = 4,
    // The number of threads of the scheduler engine. More than one thread is needed when one
    // execution waits for a registration while another one has to run.
    threads: Int = 1
): DurableBackendConfig = DurableBackendConfig(
    threads = threads,
    pollingInterval = Duration.ofMillis(50),
    heartbeatInterval = heartbeat,
    missedHeartbeatsLimit = missedHeartbeats,
    shutdownMaxWait = Duration.ofSeconds(5),
    defaultMaxRetries = 2
)

/** A one-time request with a delay of [delayMillis]. */
internal fun oneTime(
    id: String,
    workerKey: String = "worker",
    delayMillis: Long = 0,
    inputJson: String? = null,
    policy: ExistingPolicy = ExistingPolicy.REPLACE,
    tags: Set<String> = emptySet(),
    isIdempotent: Boolean = true,
    constraints: Constraints = Constraints()
): BackendTaskRequest = BackendTaskRequest(
    id = id,
    trigger = TaskTrigger.OneTime(initialDelayMs = delayMillis),
    workerKey = workerKey,
    inputJson = inputJson,
    constraints = constraints,
    tags = tags,
    policy = policy,
    isIdempotent = isIdempotent
)

/** A periodic request with an interval of [intervalMillis]. */
internal fun periodic(
    id: String,
    workerKey: String = "worker",
    // The SPI contract asks for at least fifteen minutes.
    intervalMillis: Long = 900_000,
    initialDelayMillis: Long = 0,
    inputJson: String? = null,
    policy: ExistingPolicy = ExistingPolicy.REPLACE,
    tags: Set<String> = emptySet(),
    isIdempotent: Boolean = true
): BackendTaskRequest = BackendTaskRequest(
    id = id,
    trigger = TaskTrigger.Periodic(
        intervalMs = intervalMillis,
        initialDelayMs = initialDelayMillis
    ),
    workerKey = workerKey,
    inputJson = inputJson,
    tags = tags,
    policy = policy,
    isIdempotent = isIdempotent
)

/**
 * Waits until [condition] holds.
 *
 * The engine runs in its own threads, so the tests have to wait for it - but they wait for a
 * *state*, never for a fixed sleep: the assertion is the condition, not the duration.
 */
internal fun awaitCondition(
    timeoutMillis: Long = 10_000,
    description: String = "the condition",
    condition: () -> Boolean
) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(20)
    }
    if (!condition()) {
        throw AssertionError("Timed out after ${timeoutMillis}ms waiting for ${description}")
    }
}

/**
 * Waits up to [timeoutMillis] until [condition] holds and reports whether it held.
 *
 * A **negative** assertion - "this must not happen" - cannot wait for a condition that is
 * expected to stay false: it can only give the other side a fair chance to happen and then
 * report what it saw. The wait is bounded, so the test never hangs.
 */
internal fun awaitConditionOrFalse(
    timeoutMillis: Long = 10_000,
    description: String = "the condition",
    condition: () -> Boolean
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        Thread.sleep(20)
    }
    return condition()
}

/** The directory of the test databases. */
internal fun workDirectory(): File {
    val configured = System.getProperty("durable.workDir")
    val directory = if (configured != null) File(configured) else File("build/durable-work")
    directory.mkdirs()
    return directory
}

/** A fresh, empty database file. */
internal fun newDatabaseFile(name: String): File {
    val file = File(workDirectory(), name + "-" + System.nanoTime() + ".db")
    file.parentFile?.mkdirs()
    if (file.exists()) file.delete()
    return file
}

/** Starts a backend on [dataSource] with [host] as its execution bridge. */
internal fun DurableJvmBackend.start(host: RecordingHost) {
    start(
        BackendContext(
            host,
            host.logger(),
            dev.brewkits.kmpworkmanager.backend.BackendConfiguration()
        )
    )
}

/** The receipt of a successful enqueue. */
internal fun BackendResult<ScheduleReceipt>.receipt(): ScheduleReceipt = value()
