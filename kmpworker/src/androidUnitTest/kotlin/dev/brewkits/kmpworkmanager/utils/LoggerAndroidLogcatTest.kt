package dev.brewkits.kmpworkmanager.utils

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Android platform smoke coverage for the Kermit-backed logger (issue #14).
 *
 * The common [LoggerTest] routes through a recording CustomLogger; this class verifies the
 * default platform writer (Kermit `LogcatWriter` -> `android.util.Log`) actually emits to
 * Logcat and, critically, that `%`, `%@`, and `%s` in caller text are emitted as literal
 * content rather than interpreted as format specifiers. Robolectric shadows `android.util.Log`,
 * so the output is observable via [ShadowLog] without a device.
 */
@RunWith(RobolectricTestRunner::class)
class LoggerAndroidLogcatTest {

    @BeforeTest
    fun setup() {
        ShadowLog.clear()
        // Platform routing: no custom logger, lowest threshold so all levels reach LogcatWriter.
        Logger.setCustomLogger(null)
        Logger.setMinLevel(Logger.Level.VERBOSE)
    }

    @AfterTest
    fun teardown() {
        Logger.setCustomLogger(null)
        Logger.setMinLevel(Logger.Level.VERBOSE)
        ShadowLog.clear()
    }

    @Test
    fun percentSpecifiersAreEmittedLiterallyToLogcat() {
        val hostile = listOf(
            "20% complete",
            "task id: %@%@%@%@",
            "worker: %s%s%s",
            "100%",
        )

        for (text in hostile) {
            Logger.i(LOG_TAG, text)
        }

        val allText = ShadowLog.getLogs().joinToString("\n") { it.msg }
        for (text in hostile) {
            assertTrue(
                allText.contains(text),
                "expected literal Logcat message '$text' in:\n$allText",
            )
        }
    }

    @Test
    fun tagAndThrowableReachLogcat() {
        val failure = RuntimeException("logcat-smoke-boom")
        Logger.e(LOG_TAG, "something failed", failure)

        val matching = ShadowLog.getLogs().filter { it.tag == LOG_TAG }
        assertTrue(matching.isNotEmpty(), "expected Logcat entries under tag $LOG_TAG")

        val joined = matching.joinToString("\n") { it.msg }
        assertTrue(joined.contains("something failed"), "message should reach Logcat, was:\n$joined")
        // LogcatWriter calls Log.e(tag, msg, throwable); Robolectric records the throwable, and
        // its stack trace text is also present in the formatted output.
        val hasThrowable = matching.any { it.throwable != null } || joined.contains("logcat-smoke-boom")
        assertTrue(hasThrowable, "original throwable detail should reach Logcat, was:\n$joined")
    }

    private companion object {
        const val LOG_TAG = "KmpWorkerLogcatSmoke"
    }
}
