package dev.brewkits.kmpworkmanager.utils

import kotlinx.coroutines.CoroutineDispatcher

/**
 * Platform-agnostic dispatchers for background work.
 */
expect object AppDispatchers {
    /**
     * Dispatcher for I/O-bound tasks (File, Network).
     *
     * - Android: Maps to Dispatchers.IO
     * - JVM: Maps to Dispatchers.IO
     */
    val IO: CoroutineDispatcher
}
