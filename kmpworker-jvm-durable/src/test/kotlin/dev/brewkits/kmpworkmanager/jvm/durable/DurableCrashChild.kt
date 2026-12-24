
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendConfiguration
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.io.File
import java.time.Duration
import kotlinx.coroutines.runBlocking

/**
 * The child process of the crash tests (issue #45).
 *
 * The child is a real JVM with its own database connection: it is killed, not asked to shut
 * down. The modes are the **control points** of the crash matrix:
 *
 * - `enqueue` - the process exits right after the registration was committed;
 * - `claim` - the process waits inside the worker, so that the parent can kill it while the work
 *   item is claimed and before the worker did anything;
 * - `effect` - the process performs the external side effect and dies immediately afterwards, so
 *   that the outcome of the side effect is ambiguous;
 * - `chain` - the first step of a chain completes, the second one dies: the checkpoint of the
 *   first step was committed;
 * - `close` - the process closes the backend gracefully.
 *
 * The child communicates through marker files: the parent waits for a marker and then kills the
 * process. There is no sleep-based synchronisation anywhere.
 */
object DurableCrashChild {

    /** The main class the parent launches. */
    const val MAIN_CLASS: String = "dev.brewkits.kmpworkmanager.jvm.durable.DurableCrashChild"

    /** The exit code of a process that died inside a worker. */
    const val CRASH_EXIT_CODE: Int = 9

    @JvmStatic
    fun main(args: Array<String>) {
        val database = File(args[0])
        val mode = args[1]
        val markers = File(args[2])
        val workId = args[3]
        val idempotent = args[4].toBoolean()
        markers.mkdirs()

        val dataSource = TestSqliteDataSource(database)
        val backend = DurableJvmBackend(
            dataSource,
            DurableBackendConfig(
                threads = 1,
                pollingInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(200),
                missedHeartbeatsLimit = 4,
                shutdownMaxWait = Duration.ofSeconds(2),
                defaultMaxRetries = 2
            )
        )
        val host = CrashHost(markers, mode)
        backend.start(BackendContext(host, BackendLogger { _, _, _, _ -> }, BackendConfiguration()))

        when (mode) {
            "chain" -> runBlocking {
                backend.enqueueChain(
                    BackendChainRequest(
                        id = workId,
                        steps = listOf(
                            listOf(TaskRequest(workerClassName = "step-1")),
                            listOf(TaskRequest(workerClassName = "step-2"))
                        ),
                        policy = ExistingPolicy.REPLACE
                    )
                )
            }

            else -> runBlocking {
                backend.enqueue(
                    BackendTaskRequest(
                        id = workId,
                        trigger = TaskTrigger.OneTime(
                            // The modes that assert on the *pending* state register the work far
                            // in the future: a work that is due at once would be claimed by the
                            // parent as soon as it starts its own backend, and the assertion would
                            // depend on a race instead of on the behaviour under test.
                            initialDelayMs = if (mode == "enqueue" || mode == "close") 60_000 else 0
                        ),
                        workerKey = "worker",
                        policy = ExistingPolicy.REPLACE,
                        isIdempotent = idempotent
                    )
                )
            }
        }

        when (mode) {
            // The process leaves right after the registration was committed.
            "enqueue" -> {
                File(markers, "enqueued").writeText("enqueued")
                Runtime.getRuntime().halt(0)
            }
            // The process leaves without closing the backend.
            "close" -> {
                File(markers, "enqueued").writeText("enqueued")
                runBlocking { backend.close() }
                Runtime.getRuntime().halt(0)
            }
            else -> {
                // The worker does the rest: it writes its markers and dies where the mode
                // says it has to die.
                while (true) Thread.sleep(50)
            }
        }
    }
}

/** The execution bridge of the child process. */
private class CrashHost(
    private val markers: File,
    private val mode: String
) : BackendExecutionHost {

    override suspend fun execute(request: BackendExecutionRequest): WorkerResult {
        File(markers, "claimed-" + request.workerKey).writeText("claimed")
        when (mode) {
            "claim" -> {
                // The worker waits: the parent kills the process while the work item is claimed
                // and before the worker did anything at all.
                val proceed = File(markers, "proceed")
                val deadline = System.currentTimeMillis() + 60_000
                while (!proceed.exists() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                File(markers, "effect-" + request.workerKey).writeText("effect")
            }

            "effect" -> {
                // The external side effect happened, and the process dies before the outcome is
                // committed: the outcome is ambiguous.
                File(markers, "effect-" + request.workerKey).writeText("effect")
                Runtime.getRuntime().halt(DurableCrashChild.CRASH_EXIT_CODE)
            }

            "chain" -> {
                if (request.workerKey == "step-2") {
                    File(markers, "effect-" + request.workerKey).writeText("effect")
                    Runtime.getRuntime().halt(DurableCrashChild.CRASH_EXIT_CODE)
                }
            }
        }
        return WorkerResult.Success("done")
    }

    override fun supports(workerKey: String): Boolean = true
}
