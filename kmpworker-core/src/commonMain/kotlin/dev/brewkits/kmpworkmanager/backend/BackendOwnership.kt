package dev.brewkits.kmpworkmanager.backend

import kotlinx.atomicfu.atomic

/**
 * Tracks which backend *instance* each live runtime owns.
 *
 * A backend instance carries OS registrations, worker callbacks and (usually) a handle on a
 * scheduler that cannot be shared by two independent runtimes: the second runtime would
 * receive callbacks meant for the first, and closing one runtime would tear down the other's
 * registrations. The SPI therefore requires one backend instance per runtime, and this
 * registry turns the requirement into a deterministic rejection instead of a silent
 * cross-talk bug.
 *
 * The registry holds *identity* (reference equality), not equality: two distinct backend
 * instances that happen to implement `equals` alike are still two owners. Only the ownership
 * fact lives here — no configuration, telemetry or history state is process-wide.
 */
internal object BackendOwnership {

    /** Identity wrapper: two tokens are equal only when they wrap the very same instance. */
    private class Token(val owner: Any) {
        override fun equals(other: Any?): Boolean = other is Token && other.owner === owner
        override fun hashCode(): Int = owner.hashCode()
    }

    private val owned = atomic(emptySet<Token>())

    /**
 * Claims [backend] for a runtime that is about to start it.
     *
     * @throws IllegalStateException when the instance is already owned by a live runtime.
     */
    fun acquire(backend: PlatformBackend) {
        val token = Token(backend)
        while (true) {
            val current = owned.value
            if (current.any { it.owner === backend }) {
                throw IllegalStateException(
                    "Backend instance '${backend.descriptor.id.value}' is already owned by another " +
                        "runtime. Create one backend instance per runtime; a backend cannot be " +
                        "shared between runtimes."
                )
            }
            if (owned.compareAndSet(current, current + token)) return
        }
    }

    /** Releases a claimed backend. Releasing an unclaimed instance is a no-op. */
    fun release(backend: PlatformBackend) {
        val token = Token(backend)
        while (true) {
            val current = owned.value
            if (current.none { it.owner === backend }) return
            if (owned.compareAndSet(current, current - token)) return
        }
    }
}
