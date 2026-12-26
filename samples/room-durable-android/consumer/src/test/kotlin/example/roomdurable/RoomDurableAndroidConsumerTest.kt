package example.roomdurable

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.durable.room.RoomDurableBackend
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Consumes the published `kmpworkmanager-room-durable` Android artifact on the Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RoomDurableAndroidConsumerTest {

    private class SyncWorker : Worker {
        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
            WorkerResult.Success("done:$input")
    }

    private class Factory : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == "SyncWorker") SyncWorker() else null
    }

    private fun databaseFile(name: String): File {
        val directory = File(System.getProperty("java.io.tmpdir"), "room-durable-android-consumer")
        directory.mkdirs()
        val file = File(directory, name + "-" + System.nanoTime() + ".db")
        file.delete()
        return file
    }

    private fun open(file: File): ConsumerDatabase =
        Room.databaseBuilder<ConsumerDatabase>(name = file.absolutePath)
            .setDriver(AndroidSQLiteDriver())
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()

    @Test
    fun pendingRegistrationSurvivesConsumerRestart() = runBlocking {
        val file = databaseFile("restart")
        val firstDb = open(file)
        val first = BackendRuntime.create(
            backend = RoomDurableBackend(firstDb),
            workerFactory = Factory()
        )
        val receipt = first.operations.enqueue(
            BackendTaskRequest(
                id = "android-sync",
                trigger = TaskTrigger.OneTime(initialDelayMs = 800L),
                workerKey = "SyncWorker",
                inputJson = "payload"
            )
        )
        assertIs<BackendResult.Success<*>>(receipt)
        first.close()
        firstDb.close()

        val secondDb = open(file)
        val second = BackendRuntime.create(
            backend = RoomDurableBackend(secondDb),
            workerFactory = Factory()
        )
        try {
            val event = withTimeout(20_000L) {
                second.completionEvents.first { it.message == "done:payload" }
            }
            assertTrue(event.success)
            assertEquals("done:payload", event.message)
        } finally {
            second.close()
            secondDb.close()
        }
    }

    @Test
    fun publishedArtifactDeclaresCapabilities() = runBlocking {
        val db = open(databaseFile("capabilities"))
        val runtime = BackendRuntime.create(
            backend = RoomDurableBackend(db),
            workerFactory = Factory()
        )
        try {
            assertTrue(runtime.backendCapabilities.supports(BackendCapability.PERSISTENT_SCHEDULE))
            assertTrue(runtime.backendCapabilities.supports(BackendCapability.FOLLOW_UP_SCHEDULING))
        } finally {
            runtime.close()
            db.close()
        }
    }
}
