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
        fun prepare(
            backend: PlatformBackend,
            workerFactory: WorkerFactory,
            configuration: BackendConfiguration,
            logger: BackendLogger,
            completionEvents: SharedFlow<TaskCompletionEvent>,
            progressEvents: SharedFlow<TaskProgressEvent>
        ): BackendRuntimeIntegration {
            val runtime = RuntimeImpl(
                backend, workerFactory, configuration, logger,
                externalCompletions = completionEvents, externalProgress = progressEvents
            )
            // One backend instance per runtime, exactly like [BackendRuntime.create].
            BackendOwnership.acquire(backend)
            return runtime
        }
    }
}
