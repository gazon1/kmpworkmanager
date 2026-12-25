package dev.brewkits.kmpworkmanager.koin

import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.koin.core.Koin
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The dependency the workers get from Koin. */
private class Repository(private val name: String) {
    fun load(input: String?): String = name + ":" + input
    fun upload(input: String?): String = "uploaded:" + name + ":" + input
}

/** A worker with a dependency - Koin injects it. */
private class SyncWorker(private val repository: Repository) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        WorkerResult.Success(repository.load(input))
}

/** A second worker, so that two keys can be told apart. */
private class UploadWorker(private val repository: Repository) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        WorkerResult.Success(repository.upload(input))
}

/** A backend that runs the worker of a request through the runtime execution host. */
private class FakeBackend : PlatformBackend {
    override val descriptor: BackendDescriptor = BackendDescriptor(BackendId("fake"), "Fake", 1)
    override val capabilities: BackendCapabilities = BackendCapabilities(emptySet())
    private var context: BackendContext? = null

    override fun start(context: BackendContext) {
        this.context = context
    }

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> =
        BackendResult.Success(ScheduleReceipt(request.id))

    /** Runs the worker of [workerKey] the way a real backend does. */
    suspend fun run(workerKey: String): WorkerResult {
        val host = requireNotNull(context) { "The backend was not started" }
        return host.executionHost.execute(BackendExecutionRequest(taskId = "task", workerKey = workerKey))
    }

    override suspend fun close() = Unit
}

class KoinWorkerFactoryTest {

    private fun koinWith(repositoryName: String = "repo"): Koin = koinApplication {
        modules(
            module {
                single { Repository(repositoryName) }
                factory<Worker>(named("sync")) { SyncWorker(get()) }
                factory<Worker>(named("upload")) { UploadWorker(get()) }
            }
        )
    }.koin

    @Test
    fun `a worker is resolved from Koin with its dependencies injected`() = runTest {
        val factory = koinWorkerFactory(koinWith())
        val worker = factory.createWorker("sync")
        assertTrue(worker is SyncWorker, "the worker was not resolved from the Koin definition")
        val result = worker.doWork("page-1", WorkerEnvironment())
        assertEquals("repo:page-1", (result as WorkerResult.Success).message)
    }

    @Test
    fun `two worker keys resolve their own definitions`() = runTest {
        val factory = koinWorkerFactory(koinWith())
        assertTrue(factory.createWorker("sync") is SyncWorker)
        assertTrue(factory.createWorker("upload") is UploadWorker)
    }

    @Test
    fun `a missing definition is not resolved`() = runTest {
        val factory = koinWorkerFactory(koinWith())
        // The contract of every WorkerFactory: a key this factory does not handle is null,
        // and the backend reports the standard failure.
        assertNull(factory.createWorker("missing"))
    }

    @Test
    fun `a missing definition produces the standard registration failure`() = runTest {
        val backend = FakeBackend()
        val runtime = BackendRuntime.create(backend, koinWorkerFactory(koinWith()))
        try {
            val result = backend.run("missing")
            assertEquals("Worker not registered: missing", (result as WorkerResult.Failure).message)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `two Koin instances resolve their own definitions`() = runTest {
        val first = koinWorkerFactory(koinWith("first"))
        val second = koinWorkerFactory(koinWith("second"))

        val firstWorker = first.createWorker("sync") as SyncWorker
        val secondWorker = second.createWorker("sync") as SyncWorker
        val firstResult = firstWorker.doWork("page", WorkerEnvironment()) as WorkerResult.Success
        val secondResult = secondWorker.doWork("page", WorkerEnvironment()) as WorkerResult.Success
        assertEquals("first:page", firstResult.message)
        assertEquals("second:page", secondResult.message)
    }

    @Test
    fun `concurrent resolutions of a factory definition do not share an instance`() = runTest {
        val factory = koinWorkerFactory(koinWith())
        val workers = coroutineScope {
            (1..8).map { async { factory.createWorker("sync") } }.awaitAll()
        }
        val distinct = workers.toSet().size
        assertEquals(workers.size, distinct, "a factory definition handed out a shared instance")
    }

    @Test
    fun `a single definition is shared on purpose`() = runTest {
        val koin = koinApplication {
            modules(module { single<Worker>(named("sync")) { SyncWorker(Repository("repo")) } })
        }.koin
        val factory = koinWorkerFactory(koin)
        assertSame(factory.createWorker("sync"), factory.createWorker("sync"))
    }

    @Test
    fun `closing the runtime leaves the application-owned Koin instance alone`() = runTest {
        val koin = koinWith()
        val backend = FakeBackend()
        val runtime = BackendRuntime.create(backend, koinWorkerFactory(koin))
        runtime.close()
        // The Koin instance belongs to the application: closing the runtime must not close it
        // or change what it resolves.
        assertTrue(
            koin.getOrNull<Worker>(Worker::class, named("sync")) != null,
            "closing the runtime mutated the Koin instance"
        )
    }

    @Test
    fun `a custom resolver decides how a key becomes a worker`() = runTest {
        val other = koinWith()
        val factory = koinWorkerFactory(other) { key ->
            if (key == "alias") other.getOrNull(Worker::class, named("sync")) else null
        }
        assertNotSame(factory.createWorker("alias"), null)
        assertNull(factory.createWorker("sync"))
    }
}
