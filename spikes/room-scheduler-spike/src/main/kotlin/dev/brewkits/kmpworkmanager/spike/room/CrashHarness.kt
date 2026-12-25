package dev.brewkits.kmpworkmanager.spike.room

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * Child-JVM entry point for the process-level crash scenarios.
 *
 * After the committed operation is visible, the child prints one marker line and blocks with the
 * Room database open. The test process reads the marker and kills this JVM with SIGKILL. No
 * clean shutdown or close() runs.
 *
 * Modes:
 * - `enqueue <dbFile> <workId>`: registers a pending task and prints `ENQUEUED <workId>`.
 * - `claim <dbFile> <workId>`: claims the due task and prints
 *   `CLAIMED <workId> <version> <leaseExpiresAtMs>`, then blocks.
 */
object CrashHarness {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size >= 3) { "usage: CrashHarness <enqueue|claim> <dbFile> <workId>" }
        val mode = args[0]
        val file = File(args[1])
        val workId = args[2]
        val db = RoomDatabaseFactory.open(file)
        val clock = SystemSpikeClock
        val engine = RoomSchedulerEngine(db, clock)
        runBlocking {
            SchedulerSchema.ensureSchema(db)
            when (mode) {
                "enqueue" -> {
                    val result = engine.register(
                        WorkRegistration(
                            id = workId,
                            workerKey = "CrashWorker",
                            payloadJson = """{"case":"$workId"}""",
                            initialDueAtMs = clock.nowMs(),
                            policy = ExistingPolicy.KEEP,
                        ),
                    )
                    check(result is BackendResult.Success) {
                        "enqueue failed in crash child: $result"
                    }
                    println("ENQUEUED $workId")
                    System.out.flush()
                }

                "claim" -> {
                    val claimed = engine.claimNext(owner = "child-owner", leaseMs = 60_000L)
                    check(claimed != null && claimed.workId == workId) {
                        "claim failed in crash child: claimed=$claimed expected=$workId"
                    }
                    println("CLAIMED ${claimed.workId} ${claimed.version} ${claimed.leaseExpiresAtMs}")
                    System.out.flush()
                }

                else -> error("unknown mode: $mode")
            }
        }
        // The parent kills this process with SIGKILL. Wait without holding any Room connection.
        CountDownLatch(1).await()
    }
}
