package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.PlatformBackend

/**
 * A backend that remembers what the runtime did with it.
 *
 * The suite wraps the backend of the consumer in this decorator, so it can check the parts
 * of the lifecycle that are not visible from the outside: that the backend was started
 * exactly once and closed exactly once, and that a callback that arrives after the close
 * is answered instead of crashing the caller.
 */
class RecordingBackend(private val delegate: PlatformBackend) : PlatformBackend by delegate {
    private val lock = Any()
    private var starts = 0
    private var closes = 0
    private var host: BackendExecutionHost? = null

    /** How often the runtime started this backend. */
    val startCount: Int get() = synchronized(lock) { starts }

    /** How often the runtime closed this backend. */
    val closeCount: Int get() = synchronized(lock) { closes }

    /** The execution host the runtime handed to the backend, if it got that far. */
    val executionHost: BackendExecutionHost? get() = synchronized(lock) { host }

    override fun start(context: BackendContext) {
        synchronized(lock) {
            starts += 1
            host = context.executionHost
        }
        delegate.start(context)
    }

    override suspend fun close() {
        synchronized(lock) { closes += 1 }
        delegate.close()
    }
}

/**
 * A backend that fails while it starts, after the wrapped backend was started.
 *
 * It models the partial startup the runtime has to clean up: the backend was started, the
 * start failed, and the runtime still has to release everything the backend owns.
 */
class FailingStartBackend(private val delegate: PlatformBackend) : PlatformBackend by delegate {
    private val lock = Any()
    private var closes = 0

    /** How often the backend was closed after the failed start. */
    val closeCount: Int get() = synchronized(lock) { closes }

    override fun start(context: BackendContext) {
        delegate.start(context)
        error("the conformance backend fails while it starts")
    }

    override suspend fun close() {
        synchronized(lock) { closes += 1 }
        delegate.close()
    }
}
