package dev.brewkits.kmpworkmanager

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * The process-wide compatibility bridge of the built-in Android path must not outlive the
 * initialization attempt that installed it.
 *
 * A failed initialization must leave no telemetry hook, no battery threshold and no store
 * behind, and a shutdown must release them as well. Otherwise the next initialization
 * inherits the configuration of a dead attempt, and the OS-created workers report into a
 * store nobody owns any more.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidCompatibilityCleanupTest {

    /**
     * A plain factory: it keeps WorkManager out of the picture, so the initialization
     * failure is the one this test triggers and nothing else.
     */
    private class PlainWorkerFactory : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = null
    }

    /**
     * A context without an application context: the eager services cannot be created, so the
     * initialization fails after the compatibility configuration was installed.
     */
    private class BrokenContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = throw IllegalStateException("no application context")
    }

    private class RecordingTelemetry : TelemetryHook

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = reset()

    @After
    fun tearDown() = reset()

    private fun reset() {
        KmpWorkManager.shutdown()
        TaskEventManager.resetForTest()
        KmpWorkManagerRuntime.reset()
    }

    @Test
    fun `a failed initialization leaves no compatibility state behind`() {
        val telemetry = RecordingTelemetry()
        val config = KmpWorkManagerConfig(
            logLevel = Logger.Level.ERROR,
            telemetryHook = telemetry,
            minBatteryLevelPercent = 42
        )

        val failure = assertFailsWith<IllegalStateException> {
            KmpWorkManager.initialize(
                context = BrokenContext(context),
                workerFactory = PlainWorkerFactory(),
                config = config
            )
        }
        assertEquals("no application context", failure.message)

        assertNull(
            KmpWorkManagerRuntime.telemetryHook,
            "A failed initialization must not keep the telemetry hook of the failed attempt"
        )
        assertEquals(
            5,
            KmpWorkManagerRuntime.minBatteryLevelPercent,
            "A failed initialization must not keep the battery threshold of the failed attempt"
        )
        assertNull(KmpWorkManagerRuntime.executionHistoryStore, "The history store must be released")
        assertNull(TaskEventManager.currentStoreForTest(), "The event store must be released")
        assertFalse(KmpWorkManager.isInitialized(), "A failed initialization must not publish a registry")
    }

    @Test
    fun `a repeated initialization does not inherit the configuration of the failed attempt`() {
        val failed = RecordingTelemetry()
        assertFailsWith<IllegalStateException> {
            KmpWorkManager.initialize(
                context = BrokenContext(context),
                workerFactory = PlainWorkerFactory(),
                config = KmpWorkManagerConfig(
                    logLevel = Logger.Level.ERROR,
                    telemetryHook = failed,
                    minBatteryLevelPercent = 42
                )
            )
        }

        val telemetry = RecordingTelemetry()
        KmpWorkManager.initialize(
            context = context,
            workerFactory = PlainWorkerFactory(),
            config = KmpWorkManagerConfig(
                logLevel = Logger.Level.ERROR,
                telemetryHook = telemetry,
                minBatteryLevelPercent = 7
            )
        )

        assertSame(telemetry, KmpWorkManagerRuntime.telemetryHook, "The new attempt owns the telemetry hook")
        assertEquals(7, KmpWorkManagerRuntime.minBatteryLevelPercent, "The new attempt owns the battery threshold")
    }

    @Test
    fun `a shutdown releases the telemetry hook and the battery configuration`() {
        val telemetry = RecordingTelemetry()
        KmpWorkManager.initialize(
            context = context,
            workerFactory = PlainWorkerFactory(),
            config = KmpWorkManagerConfig(
                logLevel = Logger.Level.ERROR,
                telemetryHook = telemetry,
                minBatteryLevelPercent = 42
            )
        )
        assertSame(telemetry, KmpWorkManagerRuntime.telemetryHook)
        assertEquals(42, KmpWorkManagerRuntime.minBatteryLevelPercent)
        assertNotNull(KmpWorkManagerRuntime.executionHistoryStore)

        KmpWorkManager.shutdown()

        assertNull(KmpWorkManagerRuntime.telemetryHook, "A shutdown must release the telemetry hook")
        assertEquals(5, KmpWorkManagerRuntime.minBatteryLevelPercent, "A shutdown must release the battery threshold")
        assertNull(KmpWorkManagerRuntime.executionHistoryStore, "A shutdown must release the history store")
        assertNull(TaskEventManager.currentStoreForTest(), "A shutdown must release the event store")
        assertFalse(KmpWorkManager.isInitialized())
    }

    @Test
    fun `a failure before the runtime starts still closes the runtime and the backend`() {
        // The registry is created directly: the facade does not publish a registry whose
        // initialization failed, so the prepared runtime would not be observable there.
        val registry = AndroidServiceRegistry(
            context = BrokenContext(context),
            workerFactory = PlainWorkerFactory(),
            config = KmpWorkManagerConfig(logLevel = Logger.Level.ERROR)
        )
        try {
            val failure = assertFailsWith<IllegalStateException> { registry.createEagerServices() }
            assertEquals("no application context", failure.message)

            assertNull(
                KmpWorkManagerRuntime.executionHistoryStore,
                "The failure happened before the history store was installed, so it happened " +
                    "before the runtime was started"
            )

            assertFalse(
                registry.cleanupScope.isActive,
                "The backend of a runtime that never started must be closed as well"
            )

            val result = runBlocking {
                registry.runtime.operations.enqueue(
                    BackendTaskRequest("task", TaskTrigger.OneTime(), "Worker")
                )
            }
            assertIs<BackendResult.Rejected>(result)
            assertEquals(RejectionReason.BACKEND_NOT_READY, result.reason)
        } finally {
            // The rollback already closed the runtime; a second close must be a no-op.
            runBlocking { registry.runtime.close() }
        }
    }
}
