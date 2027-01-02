package dev.brewkits.kmpworkmanager

import android.content.Context
import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.NativeSchedulerBackend
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.NativeFacadeRuntime
import dev.brewkits.kmpworkmanager.backend.androidBackendCapabilities
import dev.brewkits.kmpworkmanager.backend.androidChainLimitation
import dev.brewkits.kmpworkmanager.backend.androidTaskLimitation
import dev.brewkits.kmpworkmanager.backend.KmpWorkManagerRuntime as BackendRuntime
import androidx.work.Configuration
import androidx.work.DelegatingWorkerFactory
import androidx.work.WorkManager
import dev.brewkits.kmpworkmanager.background.data.AlarmStore
import dev.brewkits.kmpworkmanager.background.data.DefaultAlarmReceiver
import dev.brewkits.kmpworkmanager.background.data.ExactAlarms
import dev.brewkits.kmpworkmanager.background.data.KmpWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.persistence.AndroidEventStore
import dev.brewkits.kmpworkmanager.persistence.AndroidExecutionHistoryStore
import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.persistence.ExecutionHistoryStore
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking

/**
 * Android service registry — the Koin-free replacement for the private `koinApplication`
 * that used to live here.
 *
 * Each service is a `by lazy` singleton, which reproduces Koin's `single { }` semantics
 * (created once, on first access, thread-safely) without a DI container. The two
 * persistence stores are deliberately **not** lazy — see [createEagerServices].
 */
internal class AndroidServiceRegistry(
    val context: Context,
    val workerFactory: WorkerFactory,
    private val config: KmpWorkManagerConfig
) {
    val androidWorkerFactory: AndroidWorkerFactory by lazy {
        workerFactory as? AndroidWorkerFactory
            ?: error("WorkerFactory must implement AndroidWorkerFactory on Android")
    }

    private val nativeScheduler by lazy { NativeTaskScheduler(context) }
    private val cleanupJob = SupervisorJob()
    val cleanupScope = CoroutineScope(Dispatchers.IO + cleanupJob)
    private val backend = NativeSchedulerBackend(
        descriptor = BackendDescriptor(BackendId("android"), "Android WorkManager / AlarmManager", BACKEND_SPI_MAJOR),
        capabilities = androidBackendCapabilities,
        schedulerProvider = { nativeScheduler },
        onClose = {
            cleanupJob.cancelAndJoin()
            // The execution reservations of the native path go with the backend: a closed
            // scheduler starts no new work, and nobody waits for an outcome any more.
            dev.brewkits.kmpworkmanager.background.data.NativeExecutionCoordinatorHolder.shutdown()
            KmpWorkManagerAndroid.release(this)
        },
        taskLimitation = ::androidTaskLimitation,
        chainLimitation = ::androidChainLimitation,
        observationLimitation = { id ->
            if (AlarmStore.getFutureAlarms(context).any { it.id == id }) {
                BackendResult.Unsupported(
                    BackendCapability.TASK_STATE_OBSERVATION, "AlarmManager does not expose worker state"
                )
            } else null
        }
    )
    val runtime = NativeFacadeRuntime(backend, workerFactory, config)
    val backgroundTaskScheduler: BackgroundTaskScheduler get() = runtime.legacyScheduler

    val eventStore: EventStore by lazy { AndroidEventStore(context) }

    val executionHistoryStore: ExecutionHistoryStore by lazy {
        AndroidExecutionHistoryStore(context)
    }

    /**
     * Instantiates the services that must exist before any worker runs, and publishes them
     * to the global runtime hooks that workers read from.
     *
     * LIFECYCLE: both stores register themselves through a global side channel —
     * [TaskEventManager.initialize] and [KmpWorkManagerRuntime.setHistoryStore] — which
     * workers consult via nullable reads. `ExecutionHistoryStore` already carried
     * `createdAtStart = true` in the Koin module for exactly this reason; `EventStore` did
     * not, so events went unpersisted (with only a warn log) unless the host app happened to
     * resolve it. Both are eager now, on both platforms.
     *
     * Both constructors are cheap — their directory resolution is itself `by lazy`, so no
     * file I/O happens on the main thread during init.
     *
     * These globals are the legacy compatibility bridge of the built-in Android path only:
     * WorkManager and AlarmManager create the workers themselves, outside any runtime, so they
     * have no runtime context to read an instance-scoped store from. An injected backend never
     * touches them; its runtime owns its event store, its telemetry hook and its configuration.
     * See `docs/runtime-ownership.md` for the full ownership table.
     */
    @Suppress("TooGenericExceptionCaught") // A backend may fail to start with any exception.
    fun createEagerServices() {
        try {
            TaskEventManager.initialize(eventStore)
            KmpWorkManagerRuntime.setHistoryStore(executionHistoryStore)
            runtime.start()
        } catch (cause: Throwable) {
            // A half-started registry must not leave its process-wide compatibility state
            // behind: the next initialize() would install a second, stale store, and the
            // workers would report into the wrong one. The state is dropped before the
            // runtime is closed, so a failing cleanup cannot keep the references of a dead
            // initialization alive.
            //
            // The whole eager initialization is covered, not only the startup of the
            // runtime: creating the stores may fail as well (the event store resolves the
            // application context), and the runtime is already prepared at that point. A
            // failure there must close it too, otherwise the prepared runtime keeps the
            // backend and its ownership alive forever.
            KmpWorkManagerAndroid.clearCompatibilityState()
            try {
                // Closes the backend exactly once and releases its ownership. The startup
                // failure stays the primary error; a failing cleanup is attached to it.
                runBlocking { runtime.close() }
            } catch (cleanup: Throwable) {
                cause.addSuppressed(cleanup)
            }
            throw cause
        }
    }
}

/**
 * Internal holder for the Android registry.
 *
 * **History:** this used to be `KmpWorkManagerKoin`, a private `KoinApplication` introduced
 * in 2.2.2 to stop the library's global `startKoin` from colliding with the host app's Koin
 * ("A KoinApplication has already been started"). Isolation solved the crash but still put
 * `koin-core` in every consumer's POM — see discussion #66. The container was only ever used
 * as a service locator over a handful of singletons, so it is now a plain registry and Koin
 * is gone entirely.
 */
internal object KmpWorkManagerAndroid {
    @Volatile
    private var registry: AndroidServiceRegistry? = null
    private val initLock = Any()

    // TooGenericExceptionCaught: an initialization attempt may fail with any exception.
    // ThrowsCount: the third throw is the rethrow of the startup failure.
    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    fun initialize(
        context: Context,
        workerFactory: WorkerFactory,
        config: KmpWorkManagerConfig = KmpWorkManagerConfig(),
        throwOnDuplicate: Boolean = false
    ) {
        // Double-checked locking pattern for thread safety
        if (registry != null) {
            if (throwOnDuplicate) {
                throw IllegalStateException("KmpWorkManager already initialized")
            }
            Logger.w("KmpWorkManager", "Already initialized - ignoring duplicate call")
            return
        }

        synchronized(initLock) {
            // Check again inside lock (double-checked locking)
            if (registry != null) {
                if (throwOnDuplicate) {
                    throw IllegalStateException("KmpWorkManager already initialized")
                }
                Logger.w("KmpWorkManager", "Already initialized - ignoring duplicate call")
                return
            }

            // Initialize logger with config
            Logger.setMinLevel(config.logLevel)
            config.customLogger?.let { Logger.setCustomLogger(it) }

            val created = try {
                // Propagate runtime-accessible config (telemetry, battery guard, etc.)
                KmpWorkManagerRuntime.configure(config)

                // Propagate optional foreground notification title to KmpWorker
                dev.brewkits.kmpworkmanager.background.data.BaseKmpWorker.configNotificationTitle =
                    config.androidForegroundNotificationTitle

                registerWorkerFactoryWithWorkManager(context, workerFactory)

                val created = AndroidServiceRegistry(context = context, workerFactory = workerFactory, config = config)
                created.createEagerServices()
                created
            } catch (cause: Throwable) {
                // A failed attempt must not leave its process-wide compatibility state
                // behind: the next initialize() would otherwise inherit the telemetry hook
                // and the battery threshold of an attempt that never came up. The startup
                // failure stays the primary error; a failing cleanup is attached to it.
                try {
                    clearCompatibilityState()
                } catch (cleanup: Throwable) {
                    cause.addSuppressed(cleanup)
                }
                throw cause
            }
            registry = created

            // Cleanup stale overflow temp files from previous sessions.
            // If the app was force-killed between spilling the file and the worker's finally block,
            // the file is left orphaned in cacheDir. Clean up files older than 24 h at init time
            // when no workers are running yet, so there's no risk of racing with an active worker.
            cleanupStaleOverflowFiles(created, context)

            // Reconcile the persisted exact alarms with AlarmManager.
            //
            // AlarmManager forgets its alarms at a reboot AND at a force stop of the app,
            // and the app only learns about a force stop when it is started again — which
            // is exactly here. The metadata of the alarms survives in the AlarmStore, so
            // this is where the alarms that are still to come are armed again.
            //
            // The reconciliation runs on the IO dispatcher: it reads the store and talks to
            // AlarmManager, and `initialize()` is documented to be called from
            // `Application.onCreate()` on the main thread. The ORDERING guarantee is:
            // the initialization itself is complete before the reconciliation starts, and
            // the reconciliation is idempotent — a later trigger (the boot receiver, the
            // permission-changed receiver) that runs before it finishes finds the same
            // state and arms nothing twice.
            reconcilePersistedExactAlarms(created, context)

            Logger.i("KmpWorkManager", "✅ Initialized (no DI framework required)")
        }
    }

    /**
     * Registers the worker factory with WorkManager, so KmpWorker / KmpHeavyWorker receive
     * the AndroidWorkerFactory via constructor injection instead of a Service Locator lookup.
     *
     * Only attempted when WorkManager has not yet been initialized by the host app.
     */
    private fun registerWorkerFactoryWithWorkManager(context: Context, workerFactory: WorkerFactory) {
        val androidWorkerFactory = workerFactory as? AndroidWorkerFactory ?: return
        if (!WorkManager.isInitialized()) {
            val delegating = DelegatingWorkerFactory()
            delegating.addFactory(KmpWorkerFactory(androidWorkerFactory))
            WorkManager.initialize(
                context,
                Configuration.Builder()
                    .setWorkerFactory(delegating)
                    .build()
            )
            Logger.i("KmpWorkManager", "✅ WorkManager initialized with KmpWorkerFactory")
        } else {
            Logger.w(
                "KmpWorkManager",
                "WorkManager already initialized by host app — KmpWorkerFactory not registered. " +
                    "Add KmpWorkerFactory to your DelegatingWorkerFactory to eliminate the " +
                    "Service Locator fallback. See KmpWorkerFactory KDoc for setup instructions."
            )
        }
    }

    /**
     * Dispatched onto `Dispatchers.IO` (mirrors `NativeTaskScheduler.cleanupZombieInputFiles`'s
     * established pattern for the same kind of fire-and-forget cacheDir sweep) rather than
     * running inline: `initialize()` is documented to be called from
     * `Application.onCreate()` (main thread) and was previously doing this directory-listing
     * + per-file-delete I/O synchronously while holding `initLock` — blocking the main thread
     * at cold-start and blocking any concurrent `initialize()`/`shutdown()` call on another
     * thread for the same duration.
     */
    private fun cleanupStaleOverflowFiles(registry: AndroidServiceRegistry, context: Context) {
        registry.cleanupScope.launch {
            try {
                val maxAgeMs = 24 * 60 * 60 * 1000L
                val now = System.currentTimeMillis()
                val deleted = context.cacheDir
                    .listFiles { file -> file.name.startsWith("kmp_input_") && file.name.endsWith(".json") }
                    ?.count { file ->
                        val stale = now - file.lastModified() > maxAgeMs
                        if (stale) file.delete() else false
                    } ?: 0
                if (deleted > 0) {
                    Logger.d("KmpWorkManager", "Cleaned up $deleted stale overflow file(s) from cacheDir")
                }
            } catch (e: Exception) {
                Logger.w("KmpWorkManager", "Error cleaning up stale overflow files", e)
            }
        }
    }

    /**
     * Arms the persisted exact alarms that AlarmManager has forgotten.
     *
     * See [ExactAlarms.reconcile] for what the reconciliation does — in particular for the
     * policy of an overdue alarm and for the fact that a missing permission never deletes
     * a valid record.
     */
    private fun reconcilePersistedExactAlarms(registry: AndroidServiceRegistry, context: Context) {
        registry.cleanupScope.launch {
            try {
                ExactAlarms.reconcile(context, DefaultAlarmReceiver::class.java)
            } catch (e: Exception) {
                // A failure to restore the alarms must not take the app down: the tasks
                // stay persisted and the next trigger (a start, a boot, the permission
                // grant) tries again.
                Logger.w("KmpWorkManager", "Failed to reconcile the persisted exact alarms", e)
            }
        }
    }

    /**
     * Shutdown KmpWorkManager and release resources (thread-safe)
     * Useful for testing or when reinitializing with different configuration
     */
    fun shutdown() {
        val current = synchronized(initLock) {
            registry?.also {
                it.runtime.stopAccepting()
                release(it)
            }
        } ?: return
        runBlocking { current.runtime.close() }
    }

    internal fun release(owner: AndroidServiceRegistry) = synchronized(initLock) {
        if (registry === owner) {
            registry = null
            // The compatibility state belongs to the registry that is going away: its
            // telemetry hook and its battery threshold must not outlive it either.
            clearCompatibilityState()
            Logger.i("KmpWorkManager", "✅ Shutdown complete - resources released")
        }
    }

    /**
     * Drops the process-wide compatibility state of the built-in Android path.
     *
     * The state belongs to a single initialization attempt: the telemetry hook and the
     * battery threshold come from its config, the event and the history store from its
     * registry. A failed attempt and a shutdown must both leave the bridge empty, so that
     * the next attempt starts from a clean slate and no worker reports into a store that
     * nobody owns any more.
     *
     * Only the owner of the state may call this: the registry check in [release] and the
     * initialization lock in [initialize] guard it. An injected runtime never touches this
     * state: it owns its own telemetry hook, event store and configuration.
     */
    internal fun clearCompatibilityState() {
        TaskEventManager.releaseStore()
        KmpWorkManagerRuntime.reset()
    }

    /**
     * @throws IllegalStateException if [initialize] has not been called. The message is the
     * one workers surface when WorkManager instantiates them before app init has run, so
     * keep it actionable.
     */
    fun requireRegistry(): AndroidServiceRegistry = registry ?: throw IllegalStateException(
        """
        KmpWorkManager not initialized!

        Call KmpWorkManager.initialize() in your Application.onCreate():

        KmpWorkManager.initialize(
            context = this,
            workerFactory = MyWorkerFactory()
        )
        """.trimIndent()
    )

    fun isInitialized(): Boolean = registry != null
}

/**
 * Public API for KmpWorkManager initialization.
 *
 * **Usage — no DI framework required:**
 * ```kotlin
 * class MyApplication : Application() {
 *     override fun onCreate() {
 *         super.onCreate()
 *
 *         KmpWorkManager.initialize(
 *             context = this,
 *             workerFactory = MyWorkerFactory(),
 *             config = KmpWorkManagerConfig(
 *                 logLevel = Logger.Level.INFO  // Production-friendly
 *             )
 *         )
 *     }
 * }
 * ```
 *
 * **If you use Koin, Hilt or anything else,** wrap this in your own module — the library no
 * longer ships one:
 * ```kotlin
 * // Koin
 * val appModule = module {
 *     single { KmpWorkManager.getInstance().backgroundTaskScheduler }
 * }
 *
 * // Hilt
 * @Provides @Singleton
 * fun scheduler(): BackgroundTaskScheduler =
 *     KmpWorkManager.getInstance().backgroundTaskScheduler
 * ```
 */
object KmpWorkManager {
    /** Creates an independent runtime using a caller-supplied backend. */
    suspend fun create(
        backend: PlatformBackend,
        workerFactory: WorkerFactory,
        config: KmpWorkManagerConfig = KmpWorkManagerConfig(),
        eventStore: EventStore? = null
    ): BackendRuntime = BackendRuntime.create(backend, workerFactory, config, eventStore)

    /**
     * Initialize KmpWorkManager.
     *
     * @param context Android application context
     * @param workerFactory Worker factory implementation
     * @param config Configuration for logging and other settings
     */
    fun initialize(
        context: Context,
        workerFactory: WorkerFactory,
        config: KmpWorkManagerConfig = KmpWorkManagerConfig()
    ) {
        KmpWorkManagerAndroid.initialize(context, workerFactory, config)
    }

    /**
     * Check if KmpWorkManager is initialized
     */
    fun isInitialized(): Boolean = KmpWorkManagerAndroid.isInitialized()

    /**
     * Get KmpWorkManager instance
     *
     * @return KmpWorkManagerInstance with access to backgroundTaskScheduler
     * @throws IllegalStateException if not initialized
     */
    fun getInstance(): KmpWorkManagerInstance {
        return KmpWorkManagerInstance(KmpWorkManagerAndroid.requireRegistry())
    }

    /**
     * Shutdown KmpWorkManager and release all resources
     *
     * **Use Cases:**
     * - Test cleanup between test runs
     * - App logout/user switch scenarios
     * - When reinitializing with different configuration
     *
     * **Example:**
     * ```kotlin
     * // Cleanup in tests
     * @After
     * fun tearDown() {
     *     KmpWorkManager.shutdown()
     * }
     * ```
     */
    fun shutdown() {
        KmpWorkManagerAndroid.shutdown()
    }
}

/**
 * KmpWorkManager instance providing access to scheduler and other services
 */
class KmpWorkManagerInstance internal constructor(private val registry: AndroidServiceRegistry) {
    /** Strict backend operations, capabilities and instance lifecycle. */
    val runtime: BackendRuntime get() = registry.runtime

    /**
     * Background task scheduler for enqueuing and managing tasks
     */
    val backgroundTaskScheduler: BackgroundTaskScheduler
        get() = registry.backgroundTaskScheduler

    /**
     * Persistent store for task completion events.
     */
    val eventStore: EventStore
        get() = registry.eventStore

    /**
     * The factory passed to [KmpWorkManager.initialize].
     *
     * Exposed for hosts that run workers outside WorkManager — a custom
     * `BroadcastReceiver` for exact alarms, for example — and therefore need to resolve a
     * worker by class name themselves.
     */
    val workerFactory: WorkerFactory
        get() = registry.workerFactory

    /**
     * Returns the most recent task execution records, newest first.
     *
     * Records persist locally across app launches. Call this when the app foregrounds
     * and upload to your analytics backend, then call [clearExecutionHistory] to free
     * disk space.
     *
     * @param limit Maximum number of records to return. Defaults to 100.
     */
    suspend fun getExecutionHistory(limit: Int = 100): List<ExecutionRecord> =
        backgroundTaskScheduler.getExecutionHistory(limit)

    /**
     * Deletes all locally stored execution history records.
     * Call after a successful server upload to free disk space.
     */
    suspend fun clearExecutionHistory() = backgroundTaskScheduler.clearExecutionHistory()
}
