package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.RoomDatabase
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.durable.room.testing.newTestDatabasePath
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceOptions
import dev.brewkits.kmpworkmanager.testing.conformance.DurableConformanceProfile
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * The shared backend conformance suite against the Room durable backend on the **Android**
 * runtime (Robolectric + AndroidSQLiteDriver). It proves the same behavioral scenarios as the
 * JVM Desktop run on a real Room Android runtime.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidRoomDurableConformanceTest : BackendConformanceTest() {

    private val databases = ConcurrentHashMap<String, RoomDatabase>()
    private val durablePath by lazy { newTestDatabasePath("android-conformance-durable") }

    @After
    fun tearDown() {
        databases.values.forEach { runCatching { it.close() } }
        databases.clear()
    }

    private fun backendFor(path: String): PlatformBackend {
        val db = databases.getOrPut(path) { reopenTestDatabase(path, AndroidSQLiteDriver()) }
        return RoomDurableBackend(db, androidConformanceConfig())
    }

    override fun options(): ConformanceOptions = ConformanceOptions(
        expectedCapabilities = roomDurableBackendCapabilities.supported.map { it.capability }.toSet()
    )

    override fun createBackend(scope: CoroutineScope): PlatformBackend =
        backendFor(newTestDatabasePath("android-conformance"))

    override fun durableProfile(): DurableConformanceProfile = object : DurableConformanceProfile {
        override fun open(scope: CoroutineScope): PlatformBackend = backendFor(durablePath)
        override fun reopen(scope: CoroutineScope): PlatformBackend {
            databases.remove(durablePath)?.let { runCatching { it.close() } }
            return backendFor(durablePath)
        }
        override val dueDelayMs: Long get() = 1_500L
    }

    private fun androidConformanceConfig(): RoomDurableConfig = RoomDurableConfig(
        pollingIntervalMs = 50L,
        heartbeatIntervalMs = 200L,
        missedHeartbeatsLimit = 4,
        shutdownMaxWaitMs = 5_000L,
        defaultMaxRetries = 2
    )
}
