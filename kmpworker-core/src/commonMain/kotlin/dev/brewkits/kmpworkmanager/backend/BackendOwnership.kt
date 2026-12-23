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
 *
 * The owners are kept in a list that is compared by reference (`===`) instead of a hash set:
 * a backend may implement a mutable `hashCode()`, and a hash-based lookup would then lose the
 * owner once the backend changed its hash code — the runtime would stay registered as busy for
 * ever. A list of the few live backends keeps the lookup independent of any hash code.
 */
internal object BackendOwnership {

    /** The live owners. Compared by identity, never by `equals` or `hashCode`. */
    private val owners = atomic(emptyList<PlatformBackend>())

    /**
 * Claims [backend] for a runtime that is about to start it.
     *
     * @throws IllegalStateException when the instance is already owned by a live runtime.
     */
    fun acquire(backend: PlatformBackend) {
        while (true) {
            val current = owners.value
            if (current.any { it === backend }) {
                throw IllegalStateException(
                    "Backend instance '${backend.descriptor.id.value}' is already owned by another " +
                        "runtime. Create one backend instance per runtime; a backend cannot be " +
                        "shared between runtimes."
                )
            }
            if (owners.compareAndSet(current, current + backend)) return
        }
    }

    /** Releases a claimed backend. Releasing an unclaimed instance is a no-op. */
    fun release(backend: PlatformBackend) {
        while (true) {
            val current = owners.value
            if (current.none { it === backend }) return
            if (owners.compareAndSet(current, current.filterNot { it === backend })) return
        }
    }
}
