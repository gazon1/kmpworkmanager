package dev.brewkits.kmpworkmanager.utils

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger as KermitLogger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.StaticConfig
import co.touchlab.kermit.platformLogWriter
import kotlinx.atomicfu.atomic

/**
 * Professional logging utility for KMP WorkManager.
 *
 * This is a thin, source-compatible facade over [Kermit](https://github.com/touchlab/Kermit).
 * The public surface — the [Level] enum, [v]/[d]/[i]/[w]/[e] methods, [setMinLevel],
 * [setCustomLogger], and the [CustomLogger] interface — is unchanged. Kermit types never appear
 * in the public API; the underlying engine and its writers are an internal implementation detail.
 *
 * Severity mapping to Kermit:
 *  - [Level.VERBOSE]     -> [Severity.Verbose]
 *  - [Level.DEBUG_LEVEL] -> [Severity.Debug]
 *  - [Level.INFO]        -> [Severity.Info]
 *  - [Level.WARN]        -> [Severity.Warn]
 *  - [Level.ERROR]       -> [Severity.Error]
 *
 * Each configuration change publishes a fully-built, immutable [Snapshot] through an atomic
 * compare-and-set loop: setters retry on contention and update only their own field, so a
 * concurrent level change and custom-logger change never clobber each other. A logging call
 * reads the current snapshot once, so it can never observe a half-constructed logger/writer
 * list. In-flight logs during a reconfiguration resolve against either the old or the new
 * complete configuration; messages are never routed to a partially-built writer list.
 */
// The logging facade intentionally exposes five levels in both eager String and lazy lambda forms.
@Suppress("TooManyFunctions")
object Logger {

    enum class Level {
        VERBOSE,      // High-frequency operational details
        DEBUG_LEVEL,  // Development-time debugging information
        INFO,         // General informational messages
        WARN,         // Potentially harmful situations
        ERROR         // Error events that might still allow the app to continue
    }

    /**
     * An immutable, fully-constructed logging configuration. The Kermit [logger] owns the
     * severity filter and the writer list for one generation of configuration.
     */
    private class Snapshot(
        val minLevel: Level,
        val customLogger: CustomLogger?,
        val logger: KermitLogger,
    )

    /**
     * Cached platform writer. Kermit provides the expect/actual: Logcat on Android and the
     * unified-logging (`os_log`/`os.Logger`) writer on iOS. The Apple writer passes log text to
     * the logging system as a data argument (a fixed `%@`/`%s`-style format with the message as
     * an argument), so `%`, `%@`, and `%s` in caller text are emitted literally rather than
     * being interpreted as format specifiers.
     */
    private val platformWriter: LogWriter by lazy { platformLogWriter() }

    private val state = atomic(buildSnapshot(Level.VERBOSE, null))

    private fun buildSnapshot(minLevel: Level, custom: CustomLogger?): Snapshot {
        // Exclusive routing: when a custom logger is installed it is the ONLY writer, so the
        // platform sink is bypassed (preserving the historical behavior — custom logging was
        // never additive). Passing null to setCustomLogger rebuilds the list with the platform
        // writer and restores native output.
        val writers: List<LogWriter> = if (custom != null) {
            listOf(CustomLoggerWriter(custom))
        } else {
            listOf(platformWriter)
        }
        val config = StaticConfig(
            minSeverity = minLevel.toKermitSeverity(),
            logWriterList = writers,
        )
        return Snapshot(minLevel, custom, KermitLogger(config, ""))
    }

    /**
     * Set the minimum log level. Logs below this level are filtered out before any message
     * lambda is evaluated or writer invoked.
     *
     * Example:
     * ```
     * Logger.setMinLevel(Logger.Level.INFO)  // Only log INFO, WARN, ERROR
     * ```
     */
    fun setMinLevel(level: Level) {
        while (true) {
            val current = state.value
            val next = buildSnapshot(level, current.customLogger)
            if (state.compareAndSet(current, next)) return
        }
    }

    /**
     * Set a custom logger implementation. When non-null, ALL logs are routed exclusively to
     * [logger] and platform output (Logcat/NSLog/os_log) is bypassed. Pass `null` to remove the
     * custom logger and restore the platform writer.
     *
     * Example:
     * ```
     * Logger.setCustomLogger(object : CustomLogger {
     *     override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
     *         // Send to analytics service
     *     }
     * })
     * ```
     */
    fun setCustomLogger(logger: CustomLogger?) {
        while (true) {
            val current = state.value
            val next = buildSnapshot(current.minLevel, logger)
            if (state.compareAndSet(current, next)) return
        }
    }

    // ── Eager String API (source-compatible with the previous facade) ──────────────────────

    /**
     * Log verbose message - high-frequency operational details.
     *
     * Examples: Individual enqueue/dequeue operations, byte-level I/O
     */
    fun v(tag: String, message: String, throwable: Throwable? = null) {
        state.value.logger.v(message, throwable, tag)
    }

    /**
     * Log debug message - verbose information for development
     */
    fun d(tag: String, message: String, throwable: Throwable? = null) {
        state.value.logger.d(message, throwable, tag)
    }

    /**
     * Log info message - general informational messages
     */
    fun i(tag: String, message: String, throwable: Throwable? = null) {
        state.value.logger.i(message, throwable, tag)
    }

    /**
     * Log warning message - potentially harmful situations
     */
    fun w(tag: String, message: String, throwable: Throwable? = null) {
        state.value.logger.w(message, throwable, tag)
    }

    /**
     * Log error message - error events that might still allow the app to continue
     */
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        state.value.logger.e(message, throwable, tag)
    }

    // ── Lazy message-lambda overloads ─────────────────────────────────────────────────────
    // The lambda is only invoked when the configured minimum severity allows the message
    // through, so expensive string construction is skipped for filtered levels. Existing
    // call sites that pass a plain String keep using the eager overloads above.

    /** Lazy verbose log. The [message] lambda is not evaluated below the configured threshold. */
    fun v(tag: String, throwable: Throwable? = null, message: () -> String) {
        state.value.logger.v(throwable, tag, message)
    }

    /** Lazy debug log. The [message] lambda is not evaluated below the configured threshold. */
    fun d(tag: String, throwable: Throwable? = null, message: () -> String) {
        state.value.logger.d(throwable, tag, message)
    }

    /** Lazy info log. The [message] lambda is not evaluated below the configured threshold. */
    fun i(tag: String, throwable: Throwable? = null, message: () -> String) {
        state.value.logger.i(throwable, tag, message)
    }

    /** Lazy warning log. The [message] lambda is not evaluated below the configured threshold. */
    fun w(tag: String, throwable: Throwable? = null, message: () -> String) {
        state.value.logger.w(throwable, tag, message)
    }

    /** Lazy error log. The [message] lambda is not evaluated below the configured threshold. */
    fun e(tag: String, throwable: Throwable? = null, message: () -> String) {
        state.value.logger.e(throwable, tag, message)
    }

    // ── Test seam (internal; not part of the published API) ────────────────────────────────

    /** The active writer list for the current configuration. Tests use this to assert routing. */
    internal val activeWriters: List<LogWriter>
        get() = state.value.logger.config.logWriterList
}

/**
 * Routes a Kermit [LogWriter.log] callback to the library's [CustomLogger] interface, mapping
 * the Kermit [Severity] back to the public [Logger.Level]. The original [Throwable] is passed
 * through untouched (it is not stringified here); custom implementations decide how to record it.
 */
internal class CustomLoggerWriter(
    private val custom: CustomLogger,
) : LogWriter() {
    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
        custom.log(severity.toLibraryLevel(), tag, message, throwable)
    }
}

internal fun Logger.Level.toKermitSeverity(): Severity = when (this) {
    Logger.Level.VERBOSE -> Severity.Verbose
    Logger.Level.DEBUG_LEVEL -> Severity.Debug
    Logger.Level.INFO -> Severity.Info
    Logger.Level.WARN -> Severity.Warn
    Logger.Level.ERROR -> Severity.Error
}

internal fun Severity.toLibraryLevel(): Logger.Level = when (this) {
    Severity.Verbose -> Logger.Level.VERBOSE
    Severity.Debug -> Logger.Level.DEBUG_LEVEL
    Severity.Info -> Logger.Level.INFO
    Severity.Warn -> Logger.Level.WARN
    Severity.Error -> Logger.Level.ERROR
    // The library never emits Assert; map it to the highest supported level rather than dropping.
    Severity.Assert -> Logger.Level.ERROR
}

/**
 * Custom logger interface for delegating log output.
 * Implement this interface to send logs to custom destinations (analytics, crash reporting, etc.)
 *
 * When a [CustomLogger] is configured via [Logger.setCustomLogger], it becomes the exclusive
 * log destination: the platform writer (Logcat/iOS unified logging) is bypassed. Pass `null` to
 * [Logger.setCustomLogger] to restore native platform output.
 *
 * Example:
 * ```
 * class FirebaseLogger : CustomLogger {
 *     override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
 *         when (level) {
 *             Logger.Level.ERROR -> FirebaseCrashlytics.log("ERROR: [$tag] $message")
 *             Logger.Level.WARN -> FirebaseCrashlytics.log("WARN: [$tag] $message")
 *             else -> println("[$tag] $message")
 *         }
 *         throwable?.let { FirebaseCrashlytics.recordException(it) }
 *     }
 * }
 * ```
 */
interface CustomLogger {
    /**
     * Log a message with the specified level, tag, and optional throwable.
     *
     * @param level The log level (VERBOSE, DEBUG_LEVEL, INFO, WARN, ERROR)
     * @param tag The log tag for categorization
     * @param message The log message
     * @param throwable Optional exception to log (the original object, not a stringified stack trace)
     */
    fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?)
}

/**
 * Predefined log tags for consistent logging across the app
 */
object LogTags {
    const val SCHEDULER = "TaskScheduler"
    const val WORKER = "TaskWorker"
    const val CHAIN = "TaskChain"
    const val QUEUE = "Queue"
    const val ALARM = "ExactAlarm"
    const val PERMISSION = "Permission"
    const val PUSH = "PushNotification"
    const val TAG_DEBUG = "Debug"
    const val ERROR = "Error"
}
