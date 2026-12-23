package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Lifecycle integration for existing platform engines with their own execution and event hooks.
 * New backends should use [BackendRuntime.create].
 */
@InternalKmpWorkManagerApi
interface BackendRuntimeIntegration : BackendRuntime {
    /**
     * Starts the backend.
     *
     * A failed start is rolled back by the runtime: it stops admitting work, cancels its own
     * job and closes the backend exactly once. The caller must still close the runtime, which
     * awaits that rollback, reports a failing cleanup and releases the backend ownership only
     * when the cleanup succeeded.
     */
    fun start()
    fun stopAccepting()
    suspend fun <T> dispatch(action: suspend () -> T): T
    fun <T> dispatchSync(action: () -> T): T
    fun observe(source: Flow<TaskState>): Flow<TaskState>

    @InternalKmpWorkManagerApi
    companion object {
        // TooGenericExceptionCaught: the construction of the runtime may fail with any
        // exception, and the ownership must be released in that case.
        @Suppress("TooGenericExceptionCaught")
        fun prepare(
            backend: PlatformBackend,
            workerFactory: WorkerFactory,
            configuration: BackendConfiguration,
            logger: BackendLogger,
            completionEvents: SharedFlow<TaskCompletionEvent>,
            progressEvents: SharedFlow<TaskProgressEvent>
        ): BackendRuntimeIntegration {
            // One backend instance per runtime, exactly like [BackendRuntime.create].
            // The ownership is claimed before the runtime exists: a rejected runtime must
            // not leave a child job behind in the caller-owned scope.
            BackendOwnership.acquire(backend)
            return try {
                RuntimeImpl(
                    backend, workerFactory, configuration, logger,
                    externalCompletions = completionEvents, externalProgress = progressEvents
                )
            } catch (cause: Throwable) {
                // The runtime could not be created, so nobody owns the backend any more.
                BackendOwnership.release(backend)
                throw cause
            }
        }
    }
}
