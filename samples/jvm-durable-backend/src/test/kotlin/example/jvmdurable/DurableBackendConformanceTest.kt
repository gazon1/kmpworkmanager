package example.jvmdurable

import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.jvm.durable.DurableBackendConfig
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import dev.brewkits.kmpworkmanager.jvm.durable.durableJvmBackendCapabilities
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceOptions
import dev.brewkits.kmpworkmanager.testing.conformance.DurableConformanceProfile
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope

/**
 * The published conformance suite, run against the published durable backend.
 *
 * This is the consumer-level proof of issue #45: the suite is not a test of this repository,
 * it is the published artifact `dev.brewkits:kmpworkmanager-testing`, and it runs against the
 * published artifact `dev.brewkits:kmpworkmanager-jvm-durable`.
 */
class DurableBackendConformanceTest : BackendConformanceTest() {

    /** The number of the backends this class created: every one of them owns a database. */
    private val backends = AtomicInteger()

    /** The storage of the durable group: it is opened twice, by the same profile. */
    private val durableStorage by lazy { SqliteDataSource(newDatabaseFile("consumer-durable")) }

    /** The durable seam of this run: the same storage, opened again. */
    private val durable by lazy {
        object : DurableConformanceProfile {
            override fun open(scope: CoroutineScope): PlatformBackend = backend(durableStorage)

            override fun reopen(scope: CoroutineScope): PlatformBackend = backend(durableStorage)

            override val dueDelayMs: Long get() = 1_500L
        }
    }

    override fun options(): ConformanceOptions = ConformanceOptions(
        expectedCapabilities = durableJvmBackendCapabilities.supported.map { it.capability }.toSet()
    )

    override fun createBackend(scope: CoroutineScope): PlatformBackend =
        backend(SqliteDataSource(newDatabaseFile("consumer-${backends.incrementAndGet()}")))

    override fun durableProfile(): DurableConformanceProfile = durable

    private fun backend(dataSource: SqliteDataSource): PlatformBackend = DurableJvmBackend(
        dataSource,
        DurableBackendConfig(
            threads = 1,
            pollingInterval = java.time.Duration.ofMillis(50),
            heartbeatInterval = java.time.Duration.ofMillis(200),
            missedHeartbeatsLimit = 4,
            shutdownMaxWait = java.time.Duration.ofSeconds(5)
        )
    )

    private fun newDatabaseFile(name: String): File {
        val directory = File(System.getProperty("java.io.tmpdir"), "jvm-durable-consumer")
        directory.mkdirs()
        return File(directory, name + "-" + System.nanoTime() + ".db")
    }
}
