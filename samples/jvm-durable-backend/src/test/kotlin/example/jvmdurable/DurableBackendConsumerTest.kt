package example.jvmdurable

import dev.brewkits.kmpworkmanager.backend.BackendCapability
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
 * Consumes the published `dev.brewkits:kmpworkmanager-jvm-durable` artifact in its default
 * Room-backed route.
 *
 * The point of this sample is the boundary: a plain JVM project that owns its RoomDatabase,
 * and a backend that comes from Maven with the Core SPI transitively. The registration is
 * committed to the consumer's database, the consumer closes the backend and the database, and
 * a second backend over the reopened database runs the work that was still pending.
 */
class DurableBackendConsumerTest {

    @Test
    fun `a pending registration survives the restart of the consumer`() = runBlocking {
        val file = newDatabaseFile("restart")
        val ran = CompletableFuture<String?>()

        // The first backend arms the work in the future and is closed before it is due.
        val firstDb = openSampleDatabase(file.absolutePath)
        val first = BackendRuntime.create(
            backend = DurableJvmBackend(firstDb),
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
        firstDb.close()

        // The second backend opens the same database file and runs the pending work.
        val secondDb = openSampleDatabase(file.absolutePath)
        val second = BackendRuntime.create(
            backend = DurableJvmBackend(secondDb),
            workerFactory = SampleWorkerFactory { ran.complete(it) }
        )
        try {
            val input = ran.get(30, TimeUnit.SECONDS)
            assertEquals("{\"page\":1}", input)
        } finally {
            second.close()
            secondDb.close()
        }
    }

    @Test
    fun `the published backend declares the capabilities it implements`() = runBlocking {
        val file = newDatabaseFile("capabilities")
        val db = openSampleDatabase(file.absolutePath)
        val backend = DurableJvmBackend(db)
        val runtime = BackendRuntime.create(backend = backend, workerFactory = SampleWorkerFactory())
        try {
            assertTrue(
                runtime.backendCapabilities.supports(BackendCapability.PERSISTENT_SCHEDULE),
                "the published backend does not declare the persistence it implements"
            )
            assertTrue(
                runtime.backendCapabilities.supports(BackendCapability.FOLLOW_UP_SCHEDULING),
                "the Room backend implements the one-follow-up contract"
            )
        } finally {
            runtime.close()
            db.close()
        }
    }

    private fun newDatabaseFile(name: String): File {
        val directory = File(System.getProperty("java.io.tmpdir"), "jvm-durable-consumer")
        directory.mkdirs()
        return File(directory, name + "-" + System.nanoTime() + ".db")
    }
}
