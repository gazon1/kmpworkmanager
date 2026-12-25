package example.jvmdurable

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Consumes the published `dev.brewkits:kmpworkmanager-jvm-durable` artifact.
 *
 * The point of this sample is the boundary: a plain JVM project that owns its database, and
 * a backend that comes from Maven with the Core SPI transitively. The registration is written
 * to the database of the consumer, the consumer closes the backend, and a second backend over
 * the same database runs the work that was still pending.
 */
class DurableBackendConsumerTest {

    @Test
    fun `a pending registration survives the restart of the consumer`() = runBlocking {
        val file = newDatabaseFile("restart")
        val dataSource = SqliteDataSource(file)
        val ran = CompletableFuture<String?>()

        // The first backend arms the work in the future and is closed before it is due.
        val first = BackendRuntime.create(
            backend = DurableJvmBackend(dataSource),
            workerFactory = SampleWorkerFactory { ran.complete(it) }
        )
        val receipt = first.operations.enqueue(
            BackendTaskRequest(
                id = "sync-once",
                trigger = TaskTrigger.OneTime(initialDelayMs = 1_500L),
                workerKey = "SyncWorker",
                inputJson = "{\"page\":1}"
            )
        )
        assertIs<BackendResult.Success<*>>(receipt)
        first.close()

        // The second backend opens the same database and runs the pending work.
        val second = BackendRuntime.create(
            backend = DurableJvmBackend(dataSource),
            workerFactory = SampleWorkerFactory { ran.complete(it) }
        )
        try {
            val input = ran.get(30, TimeUnit.SECONDS)
            assertEquals("{\"page\":1}", input)
        } finally {
            second.close()
        }
    }

    @Test
    fun `the published backend declares the capabilities it implements`() = runBlocking {
        val file = newDatabaseFile("capabilities")
        val backend = DurableJvmBackend(SqliteDataSource(file))
        val runtime = BackendRuntime.create(backend = backend, workerFactory = SampleWorkerFactory())
        try {
            assertTrue(
                runtime.backendCapabilities.supports(
                    dev.brewkits.kmpworkmanager.backend.BackendCapability.PERSISTENT_SCHEDULE
                ),
                "the published backend does not declare the persistence it implements"
            )
        } finally {
            runtime.close()
        }
    }

    private fun newDatabaseFile(name: String): File {
        val directory = File(System.getProperty("java.io.tmpdir"), "jvm-durable-consumer")
        directory.mkdirs()
        return File(directory, name + "-" + System.nanoTime() + ".db")
    }
}
