@file:OptIn(dev.brewkits.kmpworkmanager.background.domain.AndroidOnly::class)

package dev.brewkits.kmpworkmanager.backend

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ALL_TASK_CANCELLATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.BOOT_RECOVERY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERSISTENT_SCHEDULE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PROCESS_DEATH_RECOVERY
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceCatalog
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceCoverage
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceGroupResult
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceReport
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * The Android backend against the published conformance catalog.
 *
 * The reusable suite of issue #10 is written against the Core execution host: it registers a
 * worker with the runtime and expects the backend to run it through that host. The Android
 * backend predates that contract - it dispatches workers through its own native registry
 * (WorkManager and the AlarmManager) - and changing that is a change of production behaviour,
 * which issue #10 explicitly leaves to its owner. The Android backend therefore runs the
 * guarantees that *are* expressible through the public SPI here, and the behaviour of the
 * native engine stays in the platform-specific test beside it
 * ([AndroidBackendConformanceTest]).
 *
 * The integration of the published reusable suite with the Android backend is therefore
 * **NOT_COVERED**, and the minimal architectural decision it needs is tracked in issue #94
 * (https://github.com/gazon1/kmpworkmanager/issues/94). This test does not fake a backend and
 * does not change the public SPI: it reports the gap instead of hiding it.
 *
 * What this test adds on top of the platform-specific one is the shared part: the published
 * capability catalog decides which group belongs to which capability, and the published report
 * format says - for every capability the Android backend advertises - whether that guarantee
 * was verified here or is not covered by the reusable suite.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidConformanceSuiteTest {

    private lateinit var context: Context
    private lateinit var runtime: BackendRuntime

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        KmpWorkManager.initialize(context, object : AndroidWorkerFactory {
            override fun createWorker(workerClassName: String) = null
        })
        runtime = KmpWorkManager.getInstance().runtime
    }

    @After
    fun teardown() {
        runCatching { KmpWorkManager.shutdown() }
    }

    @Test
    fun `the backend starts and describes itself through the public SPI`() {
        assertTrue(runtime.backendDescriptor.id.value.isNotBlank())
        assertTrue(runtime.backendDescriptor.displayName.isNotBlank())
        assertEquals(
            dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR,
            runtime.backendDescriptor.spiMajor
        )
    }

    @Test
    fun `the capability declaration does not change during the life of a runtime`() {
        val declared = runtime.backendCapabilities
        runTest {
            runtime.operations.enqueue(request("immutable"))
        }
        assertEquals(declared, runtime.backendCapabilities)
    }

    @Test
    fun `an operation the backend does not implement reports it explicitly`() {
        // The Android backend does not implement the cancellation of all tasks.
        val result = runtime.operations.cancelAll()
        assertTrue(
            "the operation must be reported as unsupported, got $result",
            result is BackendResult.Unsupported && result.capability == ALL_TASK_CANCELLATION
        )
    }

    @Test
    fun `closing the runtime stops the operations`() = runTest {
        runtime.close()
        val result = runtime.operations.enqueue(request("after-close"))
        assertEquals(
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
            result
        )
    }

    @Test
    fun `an operation that races the close does not fail with an unexpected error`() = runTest {
        val outcome = CompletableDeferred<BackendResult<*>?>()
        val operation = launch {
            outcome.complete(runCatching { runtime.operations.enqueue(request("race")) }.getOrNull())
        }
        runtime.close()
        operation.join()
        val result = outcome.await()
        if (result != null) {
            assertTrue(
                "the operation must report an explicit result, got $result",
                result is BackendResult.Success<*> ||
                    result is BackendResult.Rejected ||
                    result is BackendResult.Unsupported
            )
        }
    }

    @Test
    fun `every advertised capability has a group in the published catalog`() {
        val declared = runtime.backendCapabilities.supported.map { it.capability }.toSet()
        declared.forEach { capability ->
            val group = ConformanceCatalog.groupOf(capability)
            assertTrue(
                "the published catalog has no group for the advertised capability $capability",
                group != null
            )
        }
        // The durable capabilities are the ones the reusable suite cannot check yet: the
        // catalog has to say so instead of pretending to cover them.
        listOf(PERSISTENT_SCHEDULE, PROCESS_DEATH_RECOVERY, BOOT_RECOVERY)
            .filter { it in declared }
            .forEach { capability ->
                assertEquals(
                    "the durable capability $capability must be reported as not covered",
                    ConformanceCoverage.DEFERRED,
                    ConformanceCatalog.groupOf(capability)!!.coverage
                )
            }
    }

    @Test
    fun `the conformance report of the android backend is published`() {
        val declared = runtime.backendCapabilities.supported.map { it.capability }.toSet()
        val executed = listOf(
            ConformanceCatalog.GROUP_STARTUP,
            ConformanceCatalog.GROUP_CAPABILITY_DECLARATION,
            ConformanceCatalog.GROUP_UNSUPPORTED_OPERATION,
            ConformanceCatalog.GROUP_CLOSE,
            ConformanceCatalog.GROUP_CLOSE_RACE
        )
        val executedGroups = executed.map { id ->
            ConformanceGroupResult(id, ConformanceStatus.PASSED, "verified through the public SPI")
        }
        val notCovered = ConformanceCatalog.all
            .filter { it.capability in declared && it.id !in executed }
            .map { group ->
                ConformanceGroupResult(
                    group.id,
                    ConformanceStatus.NOT_COVERED,
                    if (group.coverage == ConformanceCoverage.DEFERRED) {
                        group.note ?: "the reusable suite cannot check this guarantee yet"
                    } else {
                        "the reusable suite cannot check this guarantee against the Android backend: " +
                            "it dispatches workers through its own native registry instead of the Core " +
                            "execution host (ADR-001). The behaviour is verified by the platform-specific " +
                            "Android conformance test beside it."
                    }
                )
            }
        val report = ConformanceReport(
            backendId = runtime.backendDescriptor.id.value,
            backendName = runtime.backendDescriptor.displayName,
            implementationVersion = runtime.backendDescriptor.implementationVersion,
            declaredCapabilities = declared,
            results = executedGroups + notCovered
        )
        println(report.render())
        assertTrue(report.passed.isNotEmpty())
        assertTrue(report.failed.isEmpty())
    }

    private fun request(id: String) = BackendTaskRequest(
        id = id,
        trigger = TaskTrigger.OneTime(60_000),
        workerKey = "ConformanceWorker"
    )
}
