package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import kotlinx.coroutines.CoroutineScope

/**
 * The profile a conformance run happens in.
 *
 * The profile decides which guarantees the suite is able to check in this run: the guarantees
 * of a backend that keeps its state in the memory of the running process and the guarantees of
 * a backend that keeps its state in a storage that outlives the process are not the same set.
 */
enum class ConformanceProfile {
    /** A backend that keeps its registrations in the memory of the running process. */
    IN_PROCESS,

    /** A backend that keeps its registrations in a storage that outlives the process. */
    DURABLE
}

/**
 * The durable seam a conformance run needs.
 *
 * A backend author implements this interface to run the durable groups of the suite: the suite
 * closes the backend, opens a second one against the *same* storage and checks that the pending
 * work survived the restart. The suite never touches the storage itself - it only knows how to
 * open the backend again.
 *
 * ```kotlin
 * class MyDurableProfile(private val dataSource: DataSource) : DurableConformanceProfile {
 *     override fun open(scope: CoroutineScope): PlatformBackend = MyBackend(dataSource)
 *     override fun reopen(scope: CoroutineScope): PlatformBackend = MyBackend(dataSource)
 * }
 * ```
 */
interface DurableConformanceProfile {
    /** Opens the backend of the run. */
    fun open(scope: CoroutineScope): PlatformBackend

    /** Opens a second backend against the storage the first one used. */
    fun reopen(scope: CoroutineScope): PlatformBackend

    /**
     * How long a work item waits before it becomes due.
     *
     * A durable backend works on the wall clock, so the delay is a real one: long enough that
     * the work item is still pending when the backend is closed, short enough to keep the suite
     * quick.
     */
    val dueDelayMs: Long get() = 1_000L
}
