package dev.brewkits.kmpworkmanager.durable.room

/** A monotonic-enough wall clock in epoch milliseconds. Tests inject a mutable clock. */
fun interface DurableClock {
    fun nowMillis(): Long
}

internal expect fun platformEpochMillis(): Long

internal expect fun <T> runBlockingCompat(block: suspend () -> T): T
