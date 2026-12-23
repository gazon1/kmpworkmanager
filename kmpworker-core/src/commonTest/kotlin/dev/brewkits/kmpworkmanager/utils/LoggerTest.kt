package dev.brewkits.kmpworkmanager.utils

import co.touchlab.kermit.Severity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/**
 * Unit tests for the Logger facade backed by Kermit (issue #14).
 *
 * Covers: level/severity mapping, minimum-level filtering, tag and throwable propagation,
 * lazy message evaluation, the CustomLogger writer adapter, exclusive custom routing,
 * restoring the platform writer, and concurrent reconfiguration/logging.
 */
class LoggerTest {

    private val capturedLogs = mutableListOf<LogEntry>()

    private val testLogger = object : CustomLogger {
        override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
            capturedLogs.add(LogEntry(level, tag, message, throwable))
        }
    }

    @BeforeTest
    fun setup() {
        capturedLogs.clear()
        Logger.setMinLevel(Logger.Level.VERBOSE)
        Logger.setCustomLogger(null)
    }

    @AfterTest
    fun teardown() {
        // Reset to defaults so global Logger state does not leak between tests/classes.
        Logger.setMinLevel(Logger.Level.VERBOSE)
        Logger.setCustomLogger(null)
    }

    // ── Severity mapping ──────────────────────────────────────────────────────────────────

    @Test
    fun severityMappings_areOneToOneWithKermit() {
        assertEquals(Severity.Verbose, Logger.Level.VERBOSE.toKermitSeverity())
        assertEquals(Severity.Debug, Logger.Level.DEBUG_LEVEL.toKermitSeverity())
        assertEquals(Severity.Info, Logger.Level.INFO.toKermitSeverity())
        assertEquals(Severity.Warn, Logger.Level.WARN.toKermitSeverity())
        assertEquals(Severity.Error, Logger.Level.ERROR.toKermitSeverity())

        assertEquals(Logger.Level.VERBOSE, Severity.Verbose.toLibraryLevel())
        assertEquals(Logger.Level.DEBUG_LEVEL, Severity.Debug.toLibraryLevel())
        assertEquals(Logger.Level.INFO, Severity.Info.toLibraryLevel())
        assertEquals(Logger.Level.WARN, Severity.Warn.toLibraryLevel())
        assertEquals(Logger.Level.ERROR, Severity.Error.toLibraryLevel())
        // Kermit Assert is not a level the library logs; fold it into ERROR rather than drop it.
        assertEquals(Logger.Level.ERROR, Severity.Assert.toLibraryLevel())
    }

    // ── Default behavior / basic delegation ───────────────────────────────────────────────

    @Test
    fun testDefaultBehavior() {
        // Route to the recording logger to avoid platform-specific output in plain JVM tests.
        Logger.setCustomLogger(testLogger)
        Logger.d("TEST", "Debug message")
        Logger.i("TEST", "Info message")
        Logger.w("TEST", "Warning message")
        Logger.e("TEST", "Error message")
        assertEquals(4, capturedLogs.size)
    }

    // ── Minimum-level filtering ────────────────────────────────────────────────────────────

    @Test
    fun testLevelFiltering_Info() {
        Logger.setMinLevel(Logger.Level.INFO)
        Logger.setCustomLogger(testLogger)

        Logger.v("TEST", "Verbose - should be filtered")
        Logger.d("TEST", "Debug - should be filtered")
        Logger.i("TEST", "Info - should pass")
        Logger.w("TEST", "Warning - should pass")
        Logger.e("TEST", "Error - should pass")

        assertEquals(3, capturedLogs.size, "Should have 3 logs (INFO, WARN, ERROR)")
        assertEquals(Logger.Level.INFO, capturedLogs[0].level)
        assertEquals(Logger.Level.WARN, capturedLogs[1].level)
        assertEquals(Logger.Level.ERROR, capturedLogs[2].level)
    }

    @Test
    fun testLevelFiltering_Warn() {
        Logger.setMinLevel(Logger.Level.WARN)
        Logger.setCustomLogger(testLogger)

        Logger.v("TEST", "Verbose - filtered")
        Logger.d("TEST", "Debug - filtered")
        Logger.i("TEST", "Info - filtered")
        Logger.w("TEST", "Warning - should pass")
        Logger.e("TEST", "Error - should pass")

        assertEquals(2, capturedLogs.size, "Should have 2 logs (WARN, ERROR)")
        assertEquals(Logger.Level.WARN, capturedLogs[0].level)
        assertEquals(Logger.Level.ERROR, capturedLogs[1].level)
    }

    @Test
    fun testLevelFiltering_Error() {
        Logger.setMinLevel(Logger.Level.ERROR)
        Logger.setCustomLogger(testLogger)

        Logger.v("TEST", "Verbose - filtered")
        Logger.d("TEST", "Debug - filtered")
        Logger.i("TEST", "Info - filtered")
        Logger.w("TEST", "Warning - filtered")
        Logger.e("TEST", "Error - should pass")

        assertEquals(1, capturedLogs.size, "Should have 1 log (ERROR)")
        assertEquals(Logger.Level.ERROR, capturedLogs[0].level)
    }

    // ── Tag / message / throwable propagation through the adapter ─────────────────────────

    @Test
    fun customLoggerAdapter_receivesLevelTagMessageAndNullThrowable() {
        Logger.setCustomLogger(testLogger)

        val testMessage = "Test message"
        val testTag = "TEST_TAG"
        Logger.i(testTag, testMessage)

        assertEquals(1, capturedLogs.size)
        val record = capturedLogs[0]
        assertEquals(Logger.Level.INFO, record.level)
        assertEquals(testTag, record.tag)
        assertEquals(testMessage, record.message)
        assertNull(record.throwable)
    }

    @Test
    fun customLoggerAdapter_propagatesTheOriginalThrowableInstance() {
        Logger.setCustomLogger(testLogger)

        val testException = RuntimeException("Test exception")
        Logger.e("TEST", "Error occurred", testException)

        assertEquals(1, capturedLogs.size)
        val record = capturedLogs[0]
        assertEquals(Logger.Level.ERROR, record.level)
        // The original throwable must reach the writer — not a stringified stack trace or copy.
        assertSame(testException, record.throwable)
        assertEquals("Test exception", record.throwable?.message)
    }

    // ── Lazy message evaluation ────────────────────────────────────────────────────────────

    @Test
    fun lazyMessageLambda_isNotEvaluatedBelowTheConfiguredThreshold() {
        Logger.setMinLevel(Logger.Level.ERROR)
        Logger.setCustomLogger(testLogger)

        var verboseEvaluated = false
        Logger.v("TEST") {
            verboseEvaluated = true
            "verbose lazy message"
        }
        assertFalse(verboseEvaluated, "Verbose lambda must not run when min level is ERROR")
        assertEquals(0, capturedLogs.size, "filtered lazy log must not reach the writer")

        var infoEvaluated = false
        Logger.i("TEST") {
            infoEvaluated = true
            "info lazy message"
        }
        assertFalse(infoEvaluated, "Info lambda must not run when min level is ERROR")
    }

    @Test
    fun lazyMessageLambda_isEvaluatedAndDeliveredWhenEnabled() {
        Logger.setMinLevel(Logger.Level.VERBOSE)
        Logger.setCustomLogger(testLogger)

        var evaluated = false
        Logger.e("TEST", RuntimeException("boom")) {
            evaluated = true
            "lazy error message"
        }

        assertTrue(evaluated, "Enabled lazy log must evaluate its message lambda")
        assertEquals(1, capturedLogs.size)
        assertEquals(Logger.Level.ERROR, capturedLogs[0].level)
        assertEquals("lazy error message", capturedLogs[0].message)
        assertNotNull(capturedLogs[0].throwable)
    }

    // ── Volume / filtering sanity ─────────────────────────────────────────────────────────

    @Test
    fun testSpamReduction() {
        // Simulate production config (INFO level)
        Logger.setMinLevel(Logger.Level.INFO)
        Logger.setCustomLogger(testLogger)

        repeat(50) { Logger.v("TEST", "Verbose spam") }
        repeat(30) { Logger.d("TEST", "Debug spam") }
        repeat(20) { Logger.i("TEST", "Info message") }
        repeat(15) { Logger.w("TEST", "Warning message") }
        repeat(7) { Logger.e("TEST", "Error message") }

        // VERBOSE (50) + DEBUG (30) filtered; INFO (20) + WARN (15) + ERROR (7) pass.
        assertEquals(42, capturedLogs.size, "Should reduce 122 logs to 42")
    }

    // ── Exclusive custom routing + restoring the platform writer ───────────────────────────

    @Test
    fun customLoggerIsExclusive_andNullRestoresPlatformWriter() {
        val custom = object : CustomLogger {
            override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {}
        }

        Logger.setCustomLogger(custom)
        val customWriters = Logger.activeWriters
        assertEquals(1, customWriters.size, "custom mode installs exactly one writer")
        assertTrue(
            customWriters.single() is CustomLoggerWriter,
            "the sole writer must be the custom-logger adapter (platform writer is bypassed)",
        )

        // Switching to a different no-op logger: the first logger stops receiving, and routing
        // stays exclusive to the new custom writer.
        val noop = object : CustomLogger {
            override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {}
        }
        Logger.setCustomLogger(noop)
        val swappedWriters = Logger.activeWriters
        assertEquals(1, swappedWriters.size)
        assertTrue(swappedWriters.single() is CustomLoggerWriter)

        // null removes the custom logger and restores the platform writer.
        Logger.setCustomLogger(null)
        val platformWriters = Logger.activeWriters
        assertEquals(1, platformWriters.size, "platform mode installs exactly one writer")
        assertFalse(
            platformWriters.single() is CustomLoggerWriter,
            "after null, the custom adapter must be gone and the platform writer restored",
        )
    }

    @Test
    fun testSetCustomLoggerToNullStopsPreviousLogger() {
        Logger.setCustomLogger(testLogger)
        Logger.i("TEST", "First message")
        assertEquals(1, capturedLogs.size)

        // Switch to a separate no-op logger — verifies testLogger is no longer receiving logs.
        // (Setting null would route to the platform writer, which is not asserted in plain JVM tests;
        // the writer-list restoration is covered by customLoggerIsExclusive_andNullRestoresPlatformWriter.)
        val noopLogger = object : CustomLogger {
            override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {}
        }
        Logger.setCustomLogger(noopLogger)
        Logger.i("TEST", "Second message - should not be captured in testLogger")

        assertEquals(1, capturedLogs.size)
    }

    // ── Level ordering ────────────────────────────────────────────────────────────────────

    @Test
    fun testLevelOrdering() {
        val levels = listOf(
            Logger.Level.VERBOSE,
            Logger.Level.DEBUG_LEVEL,
            Logger.Level.INFO,
            Logger.Level.WARN,
            Logger.Level.ERROR
        )

        for (i in 0 until levels.size - 1) {
            assertTrue(
                levels[i].ordinal < levels[i + 1].ordinal,
                "${levels[i]} should have lower ordinal than ${levels[i + 1]}"
            )
        }
    }

    // ── Concurrent reconfiguration + logging: no torn/partial state ────────────────────────

    @Test
    fun concurrentReconfigurationAndLoggingNeverPublishesPartialState() = runTest {
        val noopA = object : CustomLogger {
            override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {}
        }
        val noopB = object : CustomLogger {
            override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {}
        }

        // Start from a stable custom (exclusive) routing so the parallel phase never emits to the
        // unmocked platform writer.
        Logger.setCustomLogger(noopA)

        val jobs = List(8) {
            launch(Dispatchers.Default) {
                repeat(200) { i ->
                    when (i % 5) {
                        0 -> Logger.setMinLevel(Logger.Level.values()[i % 5])
                        1 -> Logger.setCustomLogger(noopA)
                        2 -> Logger.setCustomLogger(noopB)
                        3 -> Logger.d("CONC", "debug $i")
                        else -> Logger.e("CONC", "error $i")
                    }

                    // Every published snapshot is immutable and complete: exactly one writer,
                    // always the custom adapter while a non-null logger is installed.
                    val writers = Logger.activeWriters
                    assertEquals(1, writers.size, "config must never expose a partial writer list")
                    assertTrue(
                        writers.single() is CustomLoggerWriter,
                        "reconfiguration must never mix custom and platform writers",
                    )
                }
            }
        }
        jobs.joinAll()

        Logger.setCustomLogger(null)
        Logger.setMinLevel(Logger.Level.VERBOSE)
    }

    /**
     * Behavioral regression for the lost-update race between the two independent configuration
     * setters. The structural concurrency test above only asserts the writer-list shape; it does
     * not prove that a concurrent [Logger.setMinLevel] and [Logger.setCustomLogger] both survive.
     *
     * Every round starts from VERBOSE + no custom logger, then releases exactly two concurrent
     * actions on a barrier: A sets the level to ERROR, B installs a recording logger. After both
     * finish, verification logging happens sequentially — the concurrent phase only calls
     * setters, so capturedLogs is never mutated from worker threads. The expected end state is
     * (ERROR, recording logger): INFO is filtered while ERROR is recorded, and the logger receives
     * only the ERROR message. The test exercises public Logger behavior only and uses no delay.
     */
    @Test
    fun concurrentIndependentConfigurationUpdatesPreserveBothValues() = runTest {
        val iterations = 300
        try {
            repeat(iterations) { iteration ->
                // Known initial configuration; also restored between every concurrent round.
                Logger.setMinLevel(Logger.Level.VERBOSE)
                Logger.setCustomLogger(null)
                capturedLogs.clear()

                val startGate = CompletableDeferred<Unit>()

                // Action A: level writer.
                val levelJob = launch(Dispatchers.Default) {
                    startGate.await()
                    Logger.setMinLevel(Logger.Level.ERROR)
                }
                // Action B: custom-logger writer.
                val loggerJob = launch(Dispatchers.Default) {
                    startGate.await()
                    Logger.setCustomLogger(testLogger)
                }

                // Synchronized start without sleep or arbitrary delay.
                startGate.complete(Unit)
                listOf(levelJob, loggerJob).joinAll()

                // Both setters have completed; verification log calls are sequential.
                capturedLogs.clear()
                val infoToken = "regression-info-should-be-filtered-$iteration"
                val errorToken = "regression-error-should-be-recorded-$iteration"
                Logger.i("REGRESSION", infoToken)  // below ERROR: filtered if the level write survived
                Logger.e("REGRESSION", errorToken) // allowed: recorded if the logger write survived

                val messages = capturedLogs.map { it.message }
                val infoRecorded = messages.any { it.contains("info-should-be-filtered") }
                val errorRecorded = messages.any { it.contains("error-should-be-recorded") }

                // Independent property 1: the custom logger stayed installed and received ERROR.
                assertTrue(
                    errorRecorded,
                    "iteration $iteration: customLogger update was lost; the recording logger " +
                        "received no ERROR message after concurrent setMinLevel/setCustomLogger",
                )
                // Independent property 2: the ERROR threshold stayed, so INFO was filtered.
                assertFalse(
                    infoRecorded,
                    "iteration $iteration: minLevel update was lost/reverted; INFO was not " +
                        "filtered at the ERROR threshold after concurrent setter calls",
                )
                // Strong end-state proof: only the single ERROR record reached the logger.
                assertEquals(
                    1,
                    capturedLogs.size,
                    "iteration $iteration: expected exactly one (ERROR) record, got $messages",
                )
            }
        } finally {
            // Restore global configuration even if an assertion above fails.
            Logger.setMinLevel(Logger.Level.VERBOSE)
            Logger.setCustomLogger(null)
            capturedLogs.clear()
        }
    }

    private data class LogEntry(
        val level: Logger.Level,
        val tag: String,
        val message: String,
        val throwable: Throwable?
    )
}
