package dev.brewkits.kmpworkmanager.utils

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger as KermitLogger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.StaticConfig
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import kotlinx.atomicfu.atomic

/**
 * Logging facade for KMP WorkManager.
 *
 * The facade is a thin, source-compatible wrapper over [Kermit](https://github.com/touchlab/Kermit).
 * The public surface — the [Level] enum, the [v]/[d]/[i]/[w]/[e] methods, [setMinLevel],
 * [setCustomLogger] and the [CustomLogger] interface — never exposes a Kermit type; the engine
 * and its writers stay an internal implementation detail.
 *
 * Severity mapping to Kermit:
 *  - [Level.VERBOSE]     -> [Severity.Verbose]
 *  - [Level.DEBUG_LEVEL] -> [Severity.Debug]
 *  - [Level.INFO]        -> [Severity.Info]
 *  - [Level.WARN]        -> [Severity.Warn]
 *  - [Level.ERROR]       -> [Severity.Error]
 *
 * Platform output is deliberately *not* Kermit's platform writer. Core is a platform-neutral
 * artifact and must not bind to a platform logging API itself, so every record is published to
 * the [PlatformLogSink] supplied by the host artifact (the Android facade registers one, found
 * through `java.util.ServiceLoader`). Core therefore stays free of platform dependencies while
 * the host decides where the text ends up — Logcat on Android, the unified logging system on
 * Apple platforms once an iOS backend exists.
 *
 * Each configuration change publishes a fully-built, immutable [Snapshot] through an atomic
 * compare-and-set loop: setters retry on contention and update only their own field, so a
 * concurrent level change and custom-logger change never clobber each other. A logging call
 * reads the current snapshot once, so it can never observe a half-constructed writer list.
 * In-flight logs during a reconfiguration resolve against either the old or the new complete
 * configuration; messages are never routed to a partially-built writer list.
 */
// The logging facade intentionally exposes five levels in both eager String and lazy lambda forms.
@Suppress("TooManyFunctions")
@OptIn(InternalKmpWorkManagerApi::class)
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
     * The platform writer. It forwards each record — level, tag, message and the original
     * throwable — to the host-provided [PlatformLogSink].
     */
    private val platformWriter: LogWriter by lazy { PlatformSinkWriter(defaultLogSink()) }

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
     * [logger] and platform output (Logcat and friends) is bypassed. Pass `null` to remove the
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
     * Log error message - potentially harmful situations that might still allow the app to continue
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

    /**
     * Platform-independent logging entry point. Used by the backend runtime, which logs through
     * the [dev.brewkits.kmpworkmanager.backend.BackendLogger] contract and must not know how a
     * record is finally delivered.
     */
    internal fun log(level: Level, tag: String, message: String, throwable: Throwable?) {
        state.value.logger.log(level.toKermitSeverity(), tag, throwable, message)
    }

    // ── Test seam (internal; not part of the published API) ────────────────────────────────

    /** The active writer list for the current configuration. Tests use this to assert routing. */
    internal val activeWriters: List<LogWriter>
        get() = state.value.logger.config.logWriterList
}

/**
 * Logging sink supplied by the host artifact, for legacy process-wide logging.
 *
 * The record is passed through unchanged — level, caller tag, message text and the original
 * throwable — so the host can route it to its own logging system without re-parsing text.
 */
@InternalKmpWorkManagerApi
fun interface PlatformLogSink {
    fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?)
}

@OptIn(InternalKmpWorkManagerApi::class)
internal expect fun defaultLogSink(): PlatformLogSink

/**
 * Routes a Kermit [LogWriter.log] callback to the host's [PlatformLogSink], mapping the Kermit
 * [Severity] back to the public [Logger.Level]. The original [Throwable] is passed through
 * untouched (it is not stringified here); the host decides how to record it.
 */
@OptIn(InternalKmpWorkManagerApi::class)
internal class PlatformSinkWriter(
    private val sink: PlatformLogSink,
) : LogWriter() {
    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
        sink.log(severity.toLibraryLevel(), tag, message, throwable)
    }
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
 * log destination: the platform writer (Logcat and friends) is bypassed. Pass `null` to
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
