package dev.brewkits.kmpworkmanager.sample.logs

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Severity
import dev.brewkits.kmpworkmanager.sample.utils.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock

/**
 * Forwards Kermit log records to the in-app [LogStore].
 *
 * Kermit calls [log] synchronously on the logging thread, while [LogStore.add] is a `suspend`
 * function. This writer bridges that gap with an explicit bounded queue instead of launching one
 * coroutine per log statement:
 *
 *  - **Boundedness:** a fixed-capacity [Channel] ([DEFAULT_CAPACITY]) with
 *    [BufferOverflow.DROP_OLDEST]. A burst of logs can never create unbounded pending work and
 *    [log] never blocks the caller waiting for the store. When the queue is full the oldest
 *    pending record is evicted to make room for the newest one (logs are diagnostic; recent
 *    history is more useful than preserving every record under a storm).
 *  - **Ordering:** a single consumer coroutine drains the FIFO channel and awaits each
 *    [LogStore.add] before reading the next record, so entries are stored in send order.
 *  - **Lifecycle:** the bridge owns a [CoroutineScope]. [shutdown] closes the channel and cancels
 *    the scope, stopping the consumer and releasing the writer. Production installs one
 *    app-lifetime bridge via the sample [Logger]; tests create and shut down their own.
 */
class LogStoreBridge(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val capacity: Int = DEFAULT_CAPACITY,
) : LogWriter() {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // DROP_OLDEST: trySend never suspends and never fails on a full buffer; it evicts the oldest
    // pending element and inserts the new one.
    private val channel = Channel<LogEntry>(
        capacity = capacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val consumer = scope.launch {
        for (entry in channel) {
            LogStore.add(entry)
        }
    }

    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
        val entry = LogEntry(
            timestamp = Clock.System.now().toEpochMilliseconds(),
            level = severity.toSampleLogLevel(),
            tag = tag,
            message = if (throwable != null) {
                "${message}\n${throwable.stackTraceToString()}"
            } else {
                message
            },
        )
        // Non-blocking. A closed channel (after shutdown) makes trySend return a failed result
        // rather than throwing; the bridge is being torn down, so that result is intentionally
        // ignored.
        channel.trySend(entry)
    }

    /**
     * Drain is not awaited here; close the channel (no further sends) and cancel the owned
     * scope, which stops the consumer. Safe to call once.
     */
    fun shutdown() {
        channel.close()
        scope.cancel()
    }

    /** Whether the single consumer coroutine is still running. Used by lifecycle tests. */
    internal val isConsumerActive: Boolean
        get() = consumer.isActive

    internal companion object {
        const val DEFAULT_CAPACITY = 64
    }
}

/**
 * Map Kermit [Severity] to the sample's existing four-level representation. The sample has no
 * verbose level: both Kermit verbose and debug map to [Logger.Level.DEBUG_LEVEL]. Assert (which
 * the sample never logs) is folded into error rather than dropped.
 */
internal fun Severity.toSampleLogLevel(): Logger.Level = when (this) {
    Severity.Verbose, Severity.Debug -> Logger.Level.DEBUG_LEVEL
    Severity.Info -> Logger.Level.INFO
    Severity.Warn -> Logger.Level.WARN
    Severity.Error, Severity.Assert -> Logger.Level.ERROR
}
