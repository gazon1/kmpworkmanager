package example.jvmdurable

import androidx.room3.RoomDatabase
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.jvm.durable.DurableBackendConfig
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import dev.brewkits.kmpworkmanager.jvm.durable.durableJvmBackendCapabilities
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceOptions
import dev.brewkits.kmpworkmanager.testing.conformance.DurableConformanceProfile
import java.io.File
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import org.junit.After

/**
 * The published conformance suite, run against the published durable backend in its default
 * Room-backed route.
 *
 * This is the consumer-level proof of issues #45 and #87-#90: the suite is the published
 * artifact `dev.brewkits:kmpworkmanager-testing` and it runs against the published artifact
 * `dev.brewkits:kmpworkmanager-jvm-durable` over a RoomDatabase the consumer owns.
 */
class DurableBackendConformanceTest : BackendConformanceTest() {

    private val databases = ConcurrentHashMap<String, RoomDatabase>()
    private val durablePath by lazy { newDatabasePath("consumer-durable") }

    @After
    fun tearDown() {
        databases.values.forEach { runCatching { it.close() } }
        databases.clear()
    }

    private fun backend(path: String): PlatformBackend {
        val db = databases.getOrPut(path) { openSampleDatabase(path) }
        return DurableJvmBackend(
            db,
            DurableBackendConfig(
                pollingInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(200),
                missedHeartbeatsLimit = 4,
                shutdownMaxWait = Duration.ofSeconds(5)
            )
        )
    }

    private val durable by lazy {
        object : DurableConformanceProfile {
            override fun open(scope: CoroutineScope): PlatformBackend = backend(durablePath)

            override fun reopen(scope: CoroutineScope): PlatformBackend {
                databases.remove(durablePath)?.let { runCatching { it.close() } }
                return backend(durablePath)
            }

            override val dueDelayMs: Long get() = 1_500L
        }
    }

    override fun options(): ConformanceOptions = ConformanceOptions(
        expectedCapabilities = durableJvmBackendCapabilities.supported.map { it.capability }.toSet()
    )

    override fun createBackend(scope: CoroutineScope): PlatformBackend =
        backend(newDatabasePath("consumer"))

    override fun durableProfile(): DurableConformanceProfile = durable

    private fun newDatabasePath(name: String): String {
        val directory = File(System.getProperty("java.io.tmpdir"), "jvm-durable-consumer")
        directory.mkdirs()
        val file = File(directory, name + "-" + System.nanoTime() + ".db")
        file.delete()
        return file.absolutePath
    }
}
