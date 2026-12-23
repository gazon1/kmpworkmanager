package dev.brewkits.kmpworkmanager.sample.utils

import co.touchlab.kermit.Logger as KermitLogger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.StaticConfig
import co.touchlab.kermit.platformLogWriter
import dev.brewkits.kmpworkmanager.sample.logs.LogStoreBridge

/**
 * Sample app logging entry point.
 *
 * This is a thin facade over Kermit (issue #15). It preserves the sample's existing [Level]
 * enum and `d/i/w/e(tag, message, throwable)` call shape so workers, the log viewer, and
 * [dev.brewkits.kmpworkmanager.sample.logs.LogStore] keep working unchanged. The previous
 * hand-written expect/actual platform logger and per-log coroutine launch were removed:
 *
 *  - Kermit's [platformLogWriter] handles normal platform output (Logcat on Android, the
 *    unified logging system on iOS). iOS log text is passed to os_log as data, so `%` in
 *    messages is emitted literally rather than interpreted as a format string.
 *  - [LogStoreBridge] is a Kermit [co.touchlab.kermit.LogWriter] that forwards every record to
 *    the in-app [dev.brewkits.kmpworkmanager.sample.logs.LogStore] through a bounded, ordered
 *    queue with an explicit lifecycle.
 *
 * The sample owns this configuration; nothing here is added to the published library artifact.
 */
object Logger {

    enum class Level {
        DEBUG_LEVEL,
        INFO,
        WARN,
        ERROR
    }

    // App-lifetime bridge that feeds the in-app log viewer. The bridge owns its consumer scope;
    // it lives for the process, matching the previous loggerScope behavior.
    private val logStoreBridge = LogStoreBridge()

    private val kermit = KermitLogger(
        StaticConfig(
            // The sample historically forwarded every level to both the platform and LogStore;
            // keep the lowest threshold so none of the four sample levels are filtered.
            minSeverity = Severity.Verbose,
            logWriterList = listOf(platformLogWriter(), logStoreBridge),
        ),
        "",
    )

    /**
     * Log debug message - verbose information for development
     */
    fun d(tag: String, message: String, throwable: Throwable? = null) {
        kermit.d(message, throwable, tag)
    }

    /**
     * Log info message - general informational messages
     */
    fun i(tag: String, message: String, throwable: Throwable? = null) {
        kermit.i(message, throwable, tag)
    }

    /**
     * Log warning message - potentially harmful situations
     */
    fun w(tag: String, message: String, throwable: Throwable? = null) {
        kermit.w(message, throwable, tag)
    }

    /**
     * Log error message - error events that might still allow the app to continue
     */
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        kermit.e(message, throwable, tag)
    }
}

/**
 * Predefined log tags for consistent logging across the sample app
 */
object LogTags {
    const val SCHEDULER = "TaskScheduler"
    const val WORKER = "TaskWorker"
    const val CHAIN = "TaskChain"
    const val ALARM = "ExactAlarm"
    const val PERMISSION = "Permission"
    const val PUSH = "PushNotification"
    const val TAG_DEBUG = "Debug"
    const val ERROR = "Error"
    const val QUEUE = "TaskQueue"
    const val UI = "UI"
    const val PLATFORM = "Platform"
}
