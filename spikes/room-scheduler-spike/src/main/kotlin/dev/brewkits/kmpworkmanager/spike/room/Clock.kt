package dev.brewkits.kmpworkmanager.spike.room

/** Injected time source: the prototype never reads the wall clock directly. */
fun interface SpikeClock {
    fun nowMs(): Long
}

/** Mutable clock for deterministic lease, deadline and retry tests. */
class MutableClock(var nowMs: Long) : SpikeClock {
    override fun nowMs(): Long = nowMs
    fun advanceBy(ms: Long) {
        nowMs += ms
    }
}

object SystemSpikeClock : SpikeClock {
    override fun nowMs(): Long = System.currentTimeMillis()
}
