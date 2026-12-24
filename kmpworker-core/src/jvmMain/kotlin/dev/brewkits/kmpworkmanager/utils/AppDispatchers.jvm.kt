package dev.brewkits.kmpworkmanager.utils

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * JVM implementation of [AppDispatchers].
 *
 * The JVM runtime is the only platform Core currently compiles for, so the JVM dispatcher
 * is also the one an Android host resolves through this module. A future native backend
 * adds its own `actual` next to this one — the contract stays in `commonMain`.
 */
actual object AppDispatchers {
    actual val IO: CoroutineDispatcher = Dispatchers.IO
}
