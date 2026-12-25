package dev.brewkits.kmpworkmanager.koin

import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import org.koin.core.Koin
import org.koin.core.qualifier.named

/**
 * A [WorkerFactory] that resolves workers from a Koin instance.
 *
 * **How a worker is found.** The key of a request - the string the caller passes as the
 * worker key (the `workerClassName` of the older API) - is the *named key* of the Koin
 * definition. The definition is a `Worker`:
 *
 * ```kotlin
 * val koin = koinApplication {
 *     modules(module {
 *         factory<Worker>(named("sync")) { SyncWorker(get()) }
 *         factory<Worker>(named("upload")) { UploadWorker(get(), get()) }
 *     })
 * }.koin
 *
 * val runtime = BackendRuntime.create(
 *     backend = backend,
 *     workerFactory = koinWorkerFactory(koin),
 * )
 * ```
 *
 * The key is a string the application chooses; it is not a class name that a minifier may
 * rewrite. That is deliberate: a worker definition that survives shrinking is a worker
 * definition that still resolves in a release build.
 *
 * **Scope and lifecycle.** The factory does not decide how long a worker lives - Koin does.
 * A `factory { }` definition produces a new worker for every execution, which is the safe
 * default: two concurrent executions never share a worker instance. A `single { }`
 * definition hands the same instance to every execution, which is an explicit choice by the
 * application and the only way to share a worker on purpose. The factory never closes a
 * worker and never closes the Koin instance: the worker lifecycle belongs to the runtime
 * that created it, the Koin instance belongs to the application.
 *
 * **Missing definitions.** A key without a definition resolves to `null`, exactly like any
 * other [WorkerFactory] that does not handle the key. The backend then reports the standard
 * failure - "Worker not registered: &lt;key&gt;" - instead of a container-specific error.
 *
 * **Instance isolation.** The Koin instance is passed in; the factory never looks at a
 * process-global container. Two applications - or two runtimes in one process - can use two
 * Koin instances and resolve their own definitions.
 */
public class KoinWorkerFactory(
    private val koin: Koin,
    private val resolver: (workerKey: String) -> Worker? = { workerKey ->
        koin.getOrNull(Worker::class, named(workerKey))
    }
) : WorkerFactory {

    /** The Koin instance this factory resolves from. */
    public val koinInstance: Koin get() = koin

    override fun createWorker(workerClassName: String): Worker? = resolver(workerClassName)
}

/**
 * A [WorkerFactory] that resolves workers from [koin].
 *
 * The short form of [KoinWorkerFactory]:
 *
 * ```kotlin
 * val runtime = BackendRuntime.create(backend, koinWorkerFactory(koin))
 * ```
 *
 * @param koin the Koin instance the workers come from. It is never closed by the factory.
 * @param resolver how a worker key becomes a worker. The default resolves the named Koin
 *   definition of type [Worker]; pass your own to resolve by another rule (a qualifier, a
 *   type, a map of keys).
 */
public fun koinWorkerFactory(
    koin: Koin,
    resolver: (workerKey: String) -> Worker? = { workerKey ->
        koin.getOrNull(Worker::class, named(workerKey))
    }
): WorkerFactory = KoinWorkerFactory(koin, resolver)
