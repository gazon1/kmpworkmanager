package dev.brewkits.kmpworkmanager.durable.room

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * The child JVM of the SIGKILL crash scenarios.
 *
 * It commits the boundary under test, prints it by creating [marker], and then waits without
 * holding any Room connection or transaction while a worker "runs". The parent kills it with
 * SIGKILL and verifies what survived.
 */
object RoomCrashChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val scenario = args[0]
        val dbPath = args[1]
        val marker = File(args[2])
        val sideEffect = File(args[3])
        val clock = DurableClock { System.currentTimeMillis() }
        val db = reopenTestDatabase(dbPath, BundledSQLiteDriver())

        if (scenario == "try-owner") {
            val backend = RoomDurableBackend(
                db,
                RoomDurableConfig(
                    pollingIntervalMs = 30L,
                    heartbeatIntervalMs = 100L,
                    missedHeartbeatsLimit = 4,
                    clock = clock
                )
            )
            try {
                backend.start(backendContext(RecordingHost()))
                marker.writeText("acquired")
                runBlockingCompat { backend.close() }
            } catch (refusal: DurableOwnershipException) {
                marker.writeText("refused")
            }
            db.close()
            return
        }

        val host = RecordingHost { request ->
            if (scenario == "chain-checkpoint" && request.workerKey == "chain-first") {
                WorkerResult.Success("stage1", buildJsonObject { put("token", "t1") })
            } else {
                sideEffect.appendText("${request.workerKey}:${request.taskId}:${request.attempt}\n")
                marker.writeText("started")
                while (true) Thread.sleep(1_000)
                @Suppress("UNREACHABLE_CODE")
                WorkerResult.Success("never")
            }
        }
        val backend = RoomDurableBackend(
            db,
            RoomDurableConfig(
                pollingIntervalMs = 30L,
                heartbeatIntervalMs = 100L,
                missedHeartbeatsLimit = 4,
                shutdownMaxWaitMs = 1_000L,
                defaultMaxRetries = 2,
                clock = clock
            )
        )
        backend.start(backendContext(host))

        when (scenario) {
            "hold-owner" -> {
                marker.writeText("owner")
            }
            "enqueue" -> {
                runBlockingCompat {
                    backend.enqueue(
                        oneTime("enqueue-survive", delayMillis = 60_000L, inputJson = "committed")
                    ).receipt()
                }
                marker.writeText("enqueued")
            }
            "claim-idempotent" -> runBlockingCompat {
                backend.enqueue(oneTime("claimed-idem", isIdempotent = true)).receipt()
            }
            "claim-non-idempotent" -> runBlockingCompat {
                backend.enqueue(oneTime("claimed-nonidem", isIdempotent = false)).receipt()
            }
            "chain-checkpoint" -> runBlockingCompat {
                backend.enqueueChain(
                    BackendChainRequest(
                        id = "chain-crash",
                        steps = listOf(
                            listOf(TaskRequest("chain-first")),
                            listOf(TaskRequest("chain-second", inputJson = "{}", mergeOutputFromPreviousStep = true))
                        )
                    )
                ).receipt()
            }
            else -> error("unknown crash scenario: $scenario")
        }
        while (true) Thread.sleep(1_000)
    }
}
