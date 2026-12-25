package dev.brewkits.kmpworkmanager.spike.room

import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Required test 11: process-level SIGKILL crash boundaries. */
class ProcessCrashTest {
    private fun runChildUntilMarker(
        dbFile: File,
        mode: String,
        workId: String,
        expectedPrefix: String,
    ): String {
        val classpath = System.getProperty("room.testClasspath")
            ?: error("room.testClasspath is not set; crash child cannot start")
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(
            java,
            "-cp", classpath,
            CrashHarness::class.java.name,
            mode,
            dbFile.absolutePath,
            workId,
        ).redirectErrorStream(true).start()

        try {
            val executor = Executors.newSingleThreadExecutor()
            val output = StringBuilder()
            val future = executor.submit<String> {
                val reader = process.inputStream.bufferedReader()
                val first = reader.readLine() ?: ""
                while (first.isEmpty() && reader.ready()) {
                    output.append(reader.readLine()).append('\n')
                }
                first
            }
            val line = try {
                future.get(60, TimeUnit.SECONDS)
            } catch (timeout: TimeoutException) {
                process.destroyForcibly()
                throw AssertionError(
                    "child did not emit its marker in time; alive=${process.isAlive}; output=$output; " +
                        "command=[$java -cp ${classpath.length}chars ${CrashHarness::class.java.name} $mode $workId]",
                )
            } finally {
                executor.shutdownNow()
            }
            assertTrue(
                line.startsWith(expectedPrefix),
                "unexpected child marker '$line' (expected prefix '$expectedPrefix')",
            )
            return line
        } finally {
            process.destroyForcibly()
            assertTrue(
                process.waitFor(10, TimeUnit.SECONDS),
                "child JVM did not die after SIGKILL",
            )
        }
    }

    @Test
    fun `a committed enqueue survives a SIGKILL of the child process`(): Unit = runBlocking {
        val dir = RoomTestSupport.workDir("crash-enqueue")
        val file = File(dir, "consumer.db")
        val marker = runChildUntilMarker(file, "enqueue", "crash-enqueued-1", "ENQUEUED crash-enqueued-1")
        assertEquals("ENQUEUED crash-enqueued-1", marker.trim())

        val clock = MutableClock(System.currentTimeMillis() + 1_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            val row = assertNotNull(opened.engine.row("crash-enqueued-1"))
            assertEquals(TaskStatus.PENDING, row.status)
            assertEquals(MetaState.ENQUEUED, opened.engine.metadata("crash-enqueued-1")?.state)
            val claim = assertNotNull(
                opened.engine.claimNext(owner = "parent-after-crash", leaseMs = 1_000L, nowMs = clock.nowMs()),
            )
            assertEquals("crash-enqueued-1", claim.workId)
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `an in-flight claim killed by SIGKILL is recovered from its expired lease`(): Unit = runBlocking {
        val dir = RoomTestSupport.workDir("crash-claim")
        val file = File(dir, "consumer.db")
        val parentClock = MutableClock(1_000L)
        val initial = RoomTestSupport.openInitialized(file, parentClock)
        try {
            initial.engine.registerNew("crash-claim-1", dueAtMs = 1_000L, isIdempotent = true)
        } finally {
            initial.db.close()
        }

        val marker = runChildUntilMarker(file, "claim", "crash-claim-1", "CLAIMED crash-claim-1")
        assertTrue(marker.startsWith("CLAIMED crash-claim-1 "))

        val recoveryClock = MutableClock(0L)
        val reopened = RoomTestSupport.openInitialized(file, recoveryClock)
        try {
            val row = assertNotNull(reopened.engine.row("crash-claim-1"))
            assertEquals(TaskStatus.CLAIMED, row.status)
            assertEquals("child-owner", row.claimOwner)
            assertEquals(1L, row.version)
            val leaseExpiry = assertNotNull(row.leaseExpiresAtMs)
            assertEquals(MetaState.RUNNING, reopened.engine.metadata("crash-claim-1")?.state)
            assertEquals(1, row.attempt)

            recoveryClock.nowMs = leaseExpiry + 1L
            val report = reopened.engine.recoverExpiredLeases(recoveryClock.nowMs())
            assertEquals(RecoveryReport(expiredFound = 1, replayed = 1, interrupted = 0, skipped = 0), report)
            assertEquals(TaskStatus.PENDING, reopened.engine.row("crash-claim-1")?.status)
            assertEquals(MetaState.ENQUEUED, reopened.engine.metadata("crash-claim-1")?.state)

            val secondClaim = assertNotNull(
                reopened.engine.claimNext(
                    owner = "parent-recovery",
                    leaseMs = 5_000L,
                    nowMs = recoveryClock.nowMs(),
                ),
            )
            assertEquals("crash-claim-1", secondClaim.workId)
            assertEquals(2, secondClaim.attempt, "at-least-once replay after a killed claim")
        } finally {
            reopened.db.close()
        }
    }
}
