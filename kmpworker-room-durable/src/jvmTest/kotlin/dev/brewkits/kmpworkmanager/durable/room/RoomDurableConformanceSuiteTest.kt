package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.durable.room.testing.newTestDatabasePath
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabase
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceOptions
import dev.brewkits.kmpworkmanager.testing.conformance.DurableConformanceProfile
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import java.util.concurrent.ConcurrentHashMap

/**
 * The shared backend conformance suite run against the Room durable backend.
 *
 * The suite is the same one the in-process and db-scheduler backends are proven against. The
 * durable profile closes the backend and opens a second backend against the same database path.
 */
class RoomDurableConformanceSuiteTest : BackendConformanceTest() {

    private val databases = ConcurrentHashMap<String, RoomDatabase>()
    private val durablePath by lazy { newTestDatabasePath("conformance-durable") }

    @After
    fun tearDown() {
        databases.values.forEach { runCatching { it.close() } }
        databases.clear()
    }

    private fun backendFor(path: String): PlatformBackend {
        val db = databases.getOrPut(path) { reopenTestDatabase(path, BundledSQLiteDriver()) }
        return RoomDurableBackend(db, conformanceConfig())
    }

    override fun options(): ConformanceOptions = ConformanceOptions(
        expectedCapabilities = roomDurableBackendCapabilities.supported.map { it.capability }.toSet()
    )

    override fun createBackend(scope: CoroutineScope): PlatformBackend =
        backendFor(newTestDatabasePath("conformance"))

    override fun durableProfile(): DurableConformanceProfile = object : DurableConformanceProfile {
        override fun open(scope: CoroutineScope): PlatformBackend = backendFor(durablePath)
        override fun reopen(scope: CoroutineScope): PlatformBackend {
            // A real reopen: a fresh RoomDatabase over the same file.
            databases.remove(durablePath)?.let { runCatching { it.close() } }
            return backendFor(durablePath)
        }
        override val dueDelayMs: Long get() = 1_500L
    }

    private fun conformanceConfig(): RoomDurableConfig = RoomDurableConfig(
        pollingIntervalMs = 50L,
        heartbeatIntervalMs = 200L,
        missedHeartbeatsLimit = 4,
        shutdownMaxWaitMs = 5_000L,
        defaultMaxRetries = 2
    )
}
