package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
            completionTimes += System.currentTimeMillis()
            failWith?.let { throw it }
            return result
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            cancelled = true
            throw cancellation
        }
    }
}
