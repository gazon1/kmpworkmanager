package dev.brewkits.kmpworkmanager.backend

import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The runtime's clock seam.
 *
 * Two different readings are needed, and they must not be mixed:
 * - a wall-clock reading in Unix epoch milliseconds, used for the *timestamps* of telemetry
 *   events, because a consumer compares them with other wall-clock timestamps;
 * - a monotonic reading, used for the *durations*, because a duration must not change when the
 *   system clock is adjusted while a worker runs.
 *
 * Both providers are replaceable so a test can drive the runtime with a controlled clock
 * instead of a wall-clock sleep. They are internal: no hook, configuration or telemetry state
 * is exposed through them.
 */
internal object RuntimeClock {

    /** Wall clock, in Unix epoch milliseconds. */
    var epochMillisProvider: () -> Long = { currentTimeMillis() }

    /** Monotonic source used for durations. */
    var durationSource: TimeSource = TimeSource.Monotonic

    /** The current wall-clock timestamp in Unix epoch milliseconds. */
    fun epochMillis(): Long = epochMillisProvider()

    /** Marks the start of a measured interval. */
    fun markNow(): TimeMark = durationSource.markNow()

    /** The milliseconds elapsed since [mark]; never negative. */
    fun elapsedMillis(mark: TimeMark): Long = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
}
