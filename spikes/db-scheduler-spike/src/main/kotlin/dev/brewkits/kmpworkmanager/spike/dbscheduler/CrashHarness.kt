package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.io.File

/**
 * Child-process entry point used by the crash scenarios.
 *
 * The scenarios need a *real* process death: a clean `close()` would release resources and give a
 * false positive. The harness therefore ends with `Runtime.halt`, which skips shutdown hooks and
 * finalizers exactly like a kill -9.
 *
 * Usage:
 *   enqueue <dbFile> <workId> <workerKey> <delayMillis>
 *   run     <dbFile> <workId> <markerFile> <holdMillis>
 *   replace <dbFile> <workId> <delayMillis>
 */
object CrashHarness {

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "enqueue" -> enqueue(args)
            "run" -> run(args)
            "replace" -> replace(args)
            else -> error("Unknown mode: ${args.firstOrNull()}")
        }
    }

    private fun enqueue(args: Array<String>) {
        val dbFile = File(args[1])
        val workId = args[2]
        val workerKey = args[3]
        val delayMillis = args[4].toLong()

        val dataSource = SqliteDataSource(dbFile)
        val backend = DurableSpikeBackend(dataSource, failingHost())
        val outcome = backend.enqueue(
            BackendTaskRequest(
                id = workId,
                trigger = TaskTrigger.OneTime(initialDelayMs = delayMillis),
                workerKey = workerKey,
                inputJson = "{\"spike\":true}",
            )
        )
        println("enqueued=$outcome")
        System.out.flush()
        // Simulate a crash right after the durable commit: no close(), no shutdown hook.
        Runtime.getRuntime().halt(0)
    }

    private fun run(args: Array<String>) {
        val dbFile = File(args[1])
        val workId = args[2]
        val markerFile = File(args[3])
        val holdMillis = args[4].toLong()

        val dataSource = SqliteDataSource(dbFile)
        val backend = DurableSpikeBackend(dataSource, holdingHost(workId, markerFile, holdMillis))
        backend.enqueue(
            BackendTaskRequest(
                id = workId,
                trigger = TaskTrigger.OneTime(),
                workerKey = "worker",
                inputJson = "{\"spike\":true}",
            )
        )
        backend.start()
        println("started")
        System.out.flush()
        // Stay alive until the parent kills us.
        Thread.sleep(Long.MAX_VALUE)
    }

    /**
     * Registers a one-time item and then replaces it with a periodic one, crashing exactly at the
     * point where the replacement write is about to happen.
     *
     * This is the scenario the old design could not survive: the work item was removed first and
     * created afterwards, so a crash in between lost it. With one task name the replacement is a
     * single UPDATE, and the item is still registered when the process dies.
     */
    private fun replace(args: Array<String>) {
        val dbFile = File(args[1])
        val workId = args[2]
        val delayMillis = args[3].toLong()

        val dataSource = SqliteDataSource(dbFile)
        val backend = DurableSpikeBackend(dataSource, failingHost())
        backend.enqueue(
            BackendTaskRequest(
                id = workId,
                trigger = TaskTrigger.OneTime(initialDelayMs = delayMillis),
                workerKey = "worker",
                inputJson = "{\"spike\":true}",
            )
        )
        println("registered=$workId")
        System.out.flush()

        backend.faultInjector = { label ->
            if (label == DurableSpikeBackend.FAULT_BEFORE_WRITE) {
                println("crash-at=$label")
                System.out.flush()
                Runtime.getRuntime().halt(9)
            }
        }
        backend.enqueue(
            BackendTaskRequest(
                id = workId,
                trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L, initialDelayMs = delayMillis),
                workerKey = "worker",
                inputJson = "{\"spike\":true}",
            )
        )
        // The replacement must have been interrupted by the fault injector.
        error("the replacement was expected to crash before the write")
    }

    private fun holdingHost(workId: String, markerFile: File, holdMillis: Long) =
        BackendExecutionHost { request ->
            if (request.taskId == workId) {
                markerFile.parentFile?.mkdirs()
                markerFile.writeText("executing ${request.taskId}")
                Thread.sleep(holdMillis)
            }
            WorkerResult.Success("done")
        }

    private fun failingHost() = BackendExecutionHost { request ->
        WorkerResult.Failure("worker should never run in this mode: " + request.taskId)
    }
}
