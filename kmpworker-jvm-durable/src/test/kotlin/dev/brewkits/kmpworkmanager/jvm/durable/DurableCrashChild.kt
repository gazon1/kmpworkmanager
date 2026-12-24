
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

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
 * - `chain-restart` - a chain of three stages: the first stage completes, and the process dies
 *   when the second stage starts - the checkpoint of the first stage was committed;
 * - `chain-output` - the same, and the first stage returns an output: the stage that follows it
 *   merges that output, and the process dies before it runs;
 * - `chain-interrupted` - the second stage starts and the process dies **inside** it: the
 *   outcome of that stage is unknown. Whether that stage may be repeated is the `idempotent`
 *   argument of the child;
 * - `chain-between` - the first stage completes, its checkpoint is committed, and the process
 *   dies **between** two stages: no stage is running and the second stage did not start;
 * - `replay` - the process dies in the middle of the replay of the missed occurrences: the
 *   occurrences that are owed are persisted, and the replay continues after the restart;
 * - `transition` - the process dies between the two writes of a transition: the scheduler row
 *   of the replacement was committed, its metadata was not;
 * - `cancel` - the process dies between the two writes of a cancellation: the row of
 *   the scheduler is gone, the state of the work item is not written;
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

        val delegate = TestSqliteDataSource(database)
        // The wrapper blocks the write of the metadata table when the mode needs a process
        // death between the two writes of a transition.
        val blocking = MetaBlockingDataSource(delegate, File(markers, "blocked"))
        // The wrapper of the `chain-between` mode blocks the marker of the stage after the
        // first one: the process stays in the window between two stages until the parent
        // kills it.
        // The wrapper of the `cancel` mode blocks the write of the **state** of the work
        // item: the process stays between the two writes of a cancellation - the row of the
        // scheduler is gone, the state is not written - until the parent kills it.
        val stateGate = MetadataStateGate(blocking, File(markers, "blocked-state"))
        val dataSource: javax.sql.DataSource = if (mode == "chain-between") {
            StageMarkerBlockingDataSource(blocking, File(markers, "blocked-stage"), blockAt = 2)
        } else if (mode == "cancel") {
            stateGate
        } else {
            blocking
        }
        val backend = DurableJvmBackend(
            dataSource,
            DurableBackendConfig(
                threads = 1,
                pollingInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(200),
                missedHeartbeatsLimit = 4,
                shutdownMaxWait = Duration.ofSeconds(2),
                defaultMaxRetries = 2,
                // The replay of the missed occurrences is an explicit opt-in: the child
                // registers a periodic work item with it, so that the crash happens in the
                // middle of a replay.
                missedRunPolicy = DurableMissedRunPolicy(
                    kind = MissedRunPolicy.Kind.REPLAY_ALL.name,
                    maxOccurrences = 2
                )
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

            "chain-restart", "chain-output", "chain-interrupted", "chain-between" -> {
                // The chain is registered only when it is not registered yet: a child that
                // continues a chain after a process death must not replace the registration -
                // a replacement would reset the checkpoint of the chain.
                if (!isRegistered(database, workId)) {
                    runBlocking {
                        backend.enqueueChain(
                            BackendChainRequest(
                                id = workId,
                                steps = chainStepsOf(mode, idempotent),
                                policy = ExistingPolicy.REPLACE
                            )
                        )
                    }
                }
            }

            "replay" -> runBlocking {
                backend.enqueue(
                    BackendTaskRequest(
                        id = workId,
                        trigger = TaskTrigger.Periodic(
                            intervalMs = 3_600_000,
                            // The registration is armed far in the future: the occurrence is
                            // moved into the past afterwards, so that the engine cannot claim
                            // the work before the missed occurrences exist.
                            initialDelayMs = 60_000
                        ),
                        workerKey = "worker",
                        policy = ExistingPolicy.REPLACE,
                        isIdempotent = idempotent
                    )
                )
                // Three occurrences are missed: the policy replays two of them at most.
                moveIntoThePast(database, workId, 3 * 3_600_000)
                File(markers, "enqueued").writeText("enqueued")
            }

            "transition" -> {
                // The first registration of the work item is committed completely.
                runBlocking {
                    backend.enqueue(
                        BackendTaskRequest(
                            id = workId,
                            trigger = TaskTrigger.OneTime(initialDelayMs = 60_000),
                            workerKey = "worker-a",
                            policy = ExistingPolicy.REPLACE,
                            isIdempotent = idempotent
                        )
                    )
                }
                File(markers, "committed").writeText("committed")
                // The replacement is written: the scheduler row is committed, and the process
                // dies before the metadata of the replacement is written.
                blocking.enabled = true
                runBlocking {
                    backend.enqueue(
                        BackendTaskRequest(
                            id = workId,
                            trigger = TaskTrigger.OneTime(initialDelayMs = 60_000),
                            workerKey = "worker-b",
                            policy = ExistingPolicy.REPLACE,
                            isIdempotent = idempotent
                        )
                    )
                }
            }

            "cancel" -> {
                // The work item is registered completely.
                runBlocking {
                    backend.enqueue(
                        BackendTaskRequest(
                            id = workId,
                            trigger = TaskTrigger.OneTime(initialDelayMs = 60_000),
                            workerKey = "worker",
                            policy = ExistingPolicy.REPLACE,
                            isIdempotent = idempotent
                        )
                    )
                }
                File(markers, "committed").writeText("committed")
                // The cancellation removes the row of the scheduler, and the process dies
                // before the state of the work item is written.
                stateGate.enabled = true
                stateGate.blocking = true
                runBlocking { backend.cancel(workId) }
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

/**
 * Moves the due time of a registration into the past.
 *
 * The child owns the database file, so it may write to it directly: that is how an occurrence
 * that was missed while the process was down is simulated.
 */
private fun moveIntoThePast(database: File, workId: String, millis: Long) {
    val connection = java.sql.DriverManager.getConnection("jdbc:sqlite:${database.absolutePath}")
    try {
        connection.prepareStatement(
            "update scheduled_tasks set execution_time = ? where task_instance = ?"
        ).use { statement ->
            statement.setTimestamp(1, java.sql.Timestamp(System.currentTimeMillis() - millis))
            statement.setString(2, workId)
            statement.executeUpdate()
        }
    } finally {
        connection.close()
    }
}

/**
 * Whether the work item is already registered in the database.
 *
 * The child that continues a chain after a process death finds the registration of the dead
 * process: it must not register the chain again.
 */
private fun isRegistered(database: File, workId: String): Boolean {
    val connection = java.sql.DriverManager.getConnection("jdbc:sqlite:${database.absolutePath}")
    return try {
        connection.prepareStatement(
            "select count(*) from scheduled_tasks where task_instance = ?"
        ).use { statement ->
            statement.setString(1, workId)
            statement.executeQuery().use { rs ->
                val registered = rs.next() && rs.getInt(1) > 0
                registered
            }
        }
    } finally {
        connection.close()
    }
}

/** The steps of the chain modes of the child. */
private fun chainStepsOf(mode: String, idempotent: Boolean): List<List<TaskRequest>> = when (mode) {
    "chain-restart" -> listOf(
        listOf(TaskRequest(workerClassName = "step-1")),
        listOf(TaskRequest(workerClassName = "step-2")),
        listOf(TaskRequest(workerClassName = "step-3"))
    )
    "chain-output" -> listOf(
        listOf(TaskRequest(workerClassName = "step-1")),
        listOf(
            TaskRequest(
                workerClassName = "step-2",
                inputJson = """{"base":"x"}""",
                mergeOutputFromPreviousStep = true
            )
        )
    )
    "chain-between" -> listOf(
        listOf(TaskRequest(workerClassName = "step-1")),
        listOf(TaskRequest(workerClassName = "step-2"))
    )
    else -> listOf(
        listOf(TaskRequest(workerClassName = "step-1")),
        listOf(TaskRequest(workerClassName = "step-2", isIdempotent = idempotent))
    )
}

/** The execution bridge of the child process. */
private class CrashHost(
    private val markers: File,
    private val mode: String
) : BackendExecutionHost {

    /** How many workers of the chain the child ran. */
    private val invocations = java.util.concurrent.atomic.AtomicInteger()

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

            "replay" -> {
                // The first replayed occurrence runs and the process dies: the occurrences
                // that are still owed are persisted, and the replay continues after the
                // restart.
                File(markers, "run-1").writeText("run")
                Runtime.getRuntime().halt(DurableCrashChild.CRASH_EXIT_CODE)
            }

            "chain-restart", "chain-output", "chain-interrupted" -> {
                val number = invocations.incrementAndGet()
                File(markers, "ran-" + request.workerKey + "-" + number).writeText("ran")
                if (number == 1) {
                    // The first stage completes: the executor commits its checkpoint before the
                    // second stage starts.
                    if (mode == "chain-output") {
                        return WorkerResult.Success(
                            "done",
                            buildJsonObject { put("token", JsonPrimitive("abc123")) }
                        )
                    }
                    return WorkerResult.Success("done")
                }
                // The second stage: the process dies while it runs, with the checkpoint of the
                // first stage committed. The outcome of the second stage is unknown - and it is
                // the stage that decides whether the chain may be replayed.
                File(markers, "effect-" + request.workerKey).writeText("effect")
                File(markers, "died").writeText("died")
                Runtime.getRuntime().halt(DurableCrashChild.CRASH_EXIT_CODE)
            }

            "chain-between" -> {
                // The first stage completes: its checkpoint is committed by the backend, and
                // the marker of the second stage is blocked - the worker of the second stage
                // never starts. The parent kills the process in that window.
                File(markers, "ran-" + request.workerKey).writeText("ran")
            }
        }
        return WorkerResult.Success("done")
    }

    override fun supports(workerKey: String): Boolean = true
}
