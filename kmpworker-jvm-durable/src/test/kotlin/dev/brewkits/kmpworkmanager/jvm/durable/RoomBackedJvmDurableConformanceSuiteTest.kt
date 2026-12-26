package dev.brewkits.kmpworkmanager.jvm.durable

import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.durable.room.testing.newTestDatabasePath
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceOptions
import dev.brewkits.kmpworkmanager.testing.conformance.DurableConformanceProfile
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * The published durable JVM facade, in its switched default route (Room, issue #90), run
 * through the shared backend conformance suite.
 */
class RoomBackedJvmDurableConformanceSuiteTest : BackendConformanceTest() {

    private val databases = ConcurrentHashMap<String, RoomDatabase>()
    private val durablePath by lazy { newTestDatabasePath("jvm-room-durable-conformance") }

    @After
    fun tearDown() {
        databases.values.forEach { runCatching { it.close() } }
        databases.clear()
    }

    private fun backendFor(path: String): PlatformBackend {
        val db = databases.getOrPut(path) { reopenTestDatabase(path, BundledSQLiteDriver()) }
        return DurableJvmBackend(db, conformanceConfig())
    }

    private fun conformanceConfig(): DurableBackendConfig = DurableBackendConfig(
        pollingInterval = Duration.ofMillis(50),
        heartbeatInterval = Duration.ofMillis(200),
        missedHeartbeatsLimit = 4,
        shutdownMaxWait = Duration.ofSeconds(5),
        defaultMaxRetries = 2
    )

    override fun options(): ConformanceOptions = ConformanceOptions(
        expectedCapabilities = durableJvmBackendCapabilities.supported.map { it.capability }.toSet()
    )

    override fun createBackend(scope: CoroutineScope): PlatformBackend =
        backendFor(newTestDatabasePath("jvm-room-durable-conformance"))

    override fun durableProfile(): DurableConformanceProfile = object : DurableConformanceProfile {
        override fun open(scope: CoroutineScope): PlatformBackend = backendFor(durablePath)
        override fun reopen(scope: CoroutineScope): PlatformBackend {
            databases.remove(durablePath)?.let { runCatching { it.close() } }
            return backendFor(durablePath)
        }
        override val dueDelayMs: Long get() = 1_500L
    }
}
