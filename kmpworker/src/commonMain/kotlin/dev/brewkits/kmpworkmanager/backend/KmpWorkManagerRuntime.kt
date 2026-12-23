@file:OptIn(dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi::class)

package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.KmpWorkManagerConfig
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressBus
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.utils.LoggerPlatform
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow

/** Compatibility runtime with the application-facing scheduler accessor. */
interface KmpWorkManagerRuntime : BackendRuntime {
    val scheduler: BackgroundTaskScheduler
    override val operations: BackendOperations
    override val backendDescriptor: BackendDescriptor
    override val backendCapabilities: BackendCapabilities
    override val completionEvents: SharedFlow<TaskCompletionEvent>
    override val progressEvents: SharedFlow<TaskProgressEvent>
    override suspend fun syncEvents(eventStore: EventStore): Int
    override suspend fun close()

    companion object {
        /**
         * Creates an independent runtime for a caller-supplied backend.
         *
         * The runtime owns the backend instance, the worker factory, the event streams and the
         * telemetry hook taken from [config]. Nothing is shared with another runtime: two
         * runtimes can run side by side with the same task ids and worker keys.
         *
         * The caller owns the returned runtime and must close it.
         */
        suspend fun create(
            backend: PlatformBackend,
            workerFactory: WorkerFactory,
            config: KmpWorkManagerConfig = KmpWorkManagerConfig(),
            eventStore: EventStore? = null
        ): KmpWorkManagerRuntime = FacadeRuntime(
            BackendRuntime.create(
                backend, workerFactory, config.backendConfiguration(), config.backendLogger(), eventStore,
                telemetry = config.telemetryHook
            )
        )
    }
}

private fun KmpWorkManagerConfig.backendConfiguration() = BackendConfiguration(minBatteryLevelPercent)

private fun KmpWorkManagerConfig.backendLogger() = BackendLogger { level, tag, message, cause ->
    if (level.ordinal >= logLevel.ordinal) {
        customLogger?.log(level, tag, message, cause)
            ?: LoggerPlatform.log(level, tag, message, cause)
    }
}

/** Adapts the checked Core operations to the historical scheduler interface. */
internal open class FacadeRuntime(
    core: BackendRuntime,
    nativeAdapter: NativeSchedulerBackend? = null
) : KmpWorkManagerRuntime, BackendRuntime by core {
    override val scheduler: BackgroundTaskScheduler = BackendSchedulerFacade(this, nativeAdapter, false)
}

/** Native initialization remains synchronous and retains the legacy scheduler's operation mapping. */
internal class NativeFacadeRuntime private constructor(
    private val core: BackendRuntimeIntegration,
    private val nativeAdapter: NativeSchedulerBackend
) : FacadeRuntime(core, nativeAdapter) {
    constructor(
        backend: NativeSchedulerBackend,
        workerFactory: WorkerFactory,
        config: KmpWorkManagerConfig
    ) : this(
        BackendRuntimeIntegration.prepare(
            backend, workerFactory, config.backendConfiguration(), config.backendLogger(),
            TaskEventBus.events, TaskProgressBus.events
        ),
        backend
    )

    val legacyScheduler: BackgroundTaskScheduler = BackendSchedulerFacade(this, nativeAdapter, true)

    fun start() = core.start()
    fun stopAccepting() = core.stopAccepting()

    suspend fun <T> legacyAsync(action: suspend NativeSchedulerBackend.() -> T): T =
        core.dispatch { nativeAdapter.action() }

    fun <T> legacySync(action: NativeSchedulerBackend.() -> T): T =
        core.dispatchSync { nativeAdapter.action() }

    fun observeLegacy(id: String): Flow<TaskState> =
        legacySync { core.observe(nativeScheduler.observeTaskState(id)) }
}
