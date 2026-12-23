package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Shared fixtures for the spike tests. */
object SpikeSupport {

    val workRoot: File = File(System.getProperty("spike.workDir") ?: "build/spike-work")

    fun freshDir(name: String): File {
        val dir = File(workRoot, name)
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    fun dbFile(dir: File, name: String = "spike.db"): File = File(dir, name)

    /** Blocks until [condition] holds or the timeout expires. Returns whether it held. */
    fun awaitUntil(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(25)
        }
        return condition()
    }

    /**
     * Inserts a scheduler row directly, bypassing the engine.
     *
     * The spike asserts on real SQLite rows, never on mocks. This helper creates the state the
     * adapter does not own: a row under a foreign task name, or the same instance id registered
     * under two task names.
     */
    fun insertRawRow(
        dataSource: DataSource,
        tableName: String = SqliteSchema.TABLE_NAME,
        taskName: String,
        taskInstance: String,
        payload: WorkEnvelope = WorkEnvelope(
            workId = taskInstance,
            workerKey = "worker",
            triggerKind = WorkEnvelope.TRIGGER_ONE_TIME,
        ),
        executionTimeMillis: Long = System.currentTimeMillis(),
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into " + tableName +
                    " (task_name, task_instance, task_data, execution_time, picked, version)" +
                    " values (?, ?, ?, ?, 0, 1)"
            ).use { statement ->
                statement.setString(1, taskName)
                statement.setString(2, taskInstance)
                statement.setBytes(3, EnvelopeCodec.encode(payload).toByteArray(Charsets.UTF_8))
                statement.setTimestamp(4, java.sql.Timestamp.from(java.time.Instant.ofEpochMilli(executionTimeMillis)))
                statement.executeUpdate()
            }
        }
    }

    fun testClasspath(): String =
        requireNotNull(System.getProperty("spike.testClasspath")) { "spike.testClasspath not set" }

    fun javaExecutable(): String =
        File(System.getProperty("java.home"), "bin/java").absolutePath
}

/** A worker that records every invocation and can be told to block or to fail. */
class RecordingWorker(
    val key: String = "worker",
    private val blockMillis: Long = 0,
    private val failWith: Throwable? = null,
    private val result: WorkerResult = WorkerResult.Success("ok"),
    /** When set, the worker waits for this latch before it completes - a deterministic block. */
    private val gate: CountDownLatch? = null,
) : BackendExecutionHost {
    val invocations = AtomicInteger()
    val started = CountDownLatch(1)
    @Volatile
    var cancelled = false
        private set
    @Volatile
    var lastInput: String? = null
        private set
    val completionTimes = java.util.Collections.synchronizedList(mutableListOf<Long>())

    override suspend fun execute(request: dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest): WorkerResult {
        invocations.incrementAndGet()
        lastInput = request.inputJson
        started.countDown()
        try {
            if (blockMillis > 0) {
                kotlinx.coroutines.delay(blockMillis)
            }
            gate?.let { latch ->
                // Suspend instead of blocking the scheduler thread, so the engine keeps its
                // heartbeat while the worker waits.
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { latch.await() }
            }
            completionTimes += System.currentTimeMillis()
            failWith?.let { throw it }
            return result
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            cancelled = true
            throw cancellation
        }
    }
}
