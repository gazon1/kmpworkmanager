package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Issue #33: backend close failure semantics and close/operation races.
 *
 * The backend close is at-most-once. A failing close is reported to every caller instead of
 * being silently swallowed, and no operation is admitted once close has started.
 */
@OptIn(dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi::class)
class CloseSemanticsTest {

    private open class TestBackend(
        private val closeFailure: Throwable? = null
    ) : PlatformBackend {
        override val descriptor = BackendDescriptor(BackendId("close-test"), "Close test", BACKEND_SPI_MAJOR)
        override val capabilities = BackendCapabilities(
            setOf(CapabilitySupport(BackendCapability.ONE_TIME, Guarantee.BEST_EFFORT))
        )
        var closes = 0
        var enqueues = 0
        var starts = 0
        lateinit var context: BackendContext

        override fun start(context: BackendContext) {
            starts++
            this.context = context
        }

        override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
            enqueues++
            return BackendResult.Success(ScheduleReceipt(request.id))
        }

        override suspend fun close() {
            closes++
            closeFailure?.let { throw it }
        }
    }

    private val emptyFactory = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = null
    }

    private fun request() = BackendTaskRequest("task", TaskTrigger.OneTime(), "worker")

    @Test
    fun backendCloseFailureIsReportedToTheCaller() = runTest {
        val failure = IllegalStateException("close failed")
        val backend = TestBackend(closeFailure = failure)
        val runtime = BackendRuntime.create(backend, emptyFactory)

        assertCloseFailure(failure, assertFailsWith<IllegalStateException> { runtime.close() })
        assertEquals(1, backend.closes, "The backend close is attempted exactly once")
    }

    @Test
    fun repeatedCloseRethrowsTheSameFailureInsteadOfReportingSuccess() = runTest {
        val failure = IllegalStateException("close failed")
        val backend = TestBackend(closeFailure = failure)
        val runtime = BackendRuntime.create(backend, emptyFactory)

        assertFailsWith<IllegalStateException> { runtime.close() }
        // A second close must not silently report success: the leak is still there.
        assertCloseFailure(failure, assertFailsWith<IllegalStateException> { runtime.close() })
        assertEquals(1, backend.closes, "The backend close is at-most-once, even after a failure")
    }

    @Test
    fun concurrentCloseCallersObserveTheSameOutcome() = runTest {
        val failure = IllegalStateException("close failed")
        val backend = TestBackend(closeFailure = failure)
        val runtime = BackendRuntime.create(backend, emptyFactory)

        val failures = mutableListOf<Throwable>()
        coroutineScope {
            repeat(5) {
                launch {
                    runCatching { runtime.close() }.exceptionOrNull()?.let { failures += it }
                }
            }
        }
        assertEquals(5, failures.size)
        assertTrue(failures.all { it is IllegalStateException && it.message == failure.message })
        assertEquals(1, backend.closes)
    }

    @Test
    fun successfulCloseIsIdempotent() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        runtime.close()
        runtime.close()
        assertEquals(1, backend.closes)
    }

    @Test
    fun noNewOperationIsAdmittedAfterCloseStarts() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        runtime.close()

        assertEquals(
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
            runtime.operations.enqueue(request())
        )
        assertEquals(0, backend.enqueues)
    }

    @Test
    fun lateExecutionCallbackAfterCloseDoesNotExecuteTheWorker() = runTest {
        val backend = TestBackend()
        var created = 0
        val factory = object : WorkerFactory {
            override fun createWorker(workerClassName: String): Worker? {
                created++
                return null
            }
        }
        val runtime = BackendRuntime.create(backend, factory)
        runtime.close()

        val result = backend.context.executionHost.execute(BackendExecutionRequest("task", "worker"))
        assertIs<WorkerResult.Failure>(result)
        assertEquals(0, created, "A late callback must not resolve a worker")
    }

    @Test
    fun anOperationInFlightIsCancelledWhenCloseStarts() = runTest {
        val entered = CompletableDeferred<Unit>()
        val backend = object : TestBackend() {
            override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
                return BackendResult.Success(ScheduleReceipt(request.id))
            }
        }
        val runtime = BackendRuntime.create(backend, emptyFactory)
        val operation = async { runtime.operations.enqueue(request()) }
        entered.await()

        runtime.close()
        operation.join()
        assertTrue(operation.isCancelled, "The in-flight operation is cancelled by the close")
    }

    @Test
    fun partialStartupFailureStillClosesTheBackendAndKeepsTheStartupFailure() = runTest {
        val startupFailure = IllegalStateException("start failed")
        val closeFailure = IllegalStateException("close failed")
        val backend = object : TestBackend() {
            override fun start(context: BackendContext) {
                super.start(context)
                throw startupFailure
            }

            override suspend fun close() {
                closes++
                throw closeFailure
            }
        }
        val thrown = assertFailsWith<IllegalStateException> { BackendRuntime.create(backend, emptyFactory) }
        assertTrue(startupFailure::class == thrown::class && startupFailure.message == thrown.message)
        val suppressed = thrown.suppressedExceptions.single()
        assertTrue(suppressed is IllegalStateException && suppressed.message == closeFailure.message)
        assertEquals(1, backend.closes)
    }

    @Test
    fun aFailedStartOnTheIntegrationPathRollsBackTheBackend() = runTest {
        val startupFailure = IllegalStateException("start failed")
        val backend = object : TestBackend() {
            var failNextStart = true

            override fun start(context: BackendContext) {
                super.start(context)
                if (failNextStart) {
                    failNextStart = false
                    throw startupFailure
                }
            }
        }
        val runtime = prepare(backend)

        assertFailsWith<IllegalStateException> { runtime.start() }

        // The failed start is rolled back: the backend is closed once and the ownership is
        // released, so the instance can be claimed by another runtime.
        runtime.close()
        assertEquals(1, backend.closes)
        val second = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(2, backend.starts)
        } finally {
            second.close()
        }
    }

    @Test
    fun aFailedStartWithAFailingCleanupKeepsTheStartupFailurePrimary() = runTest {
        val startupFailure = IllegalStateException("start failed")
        val closeFailure = IllegalStateException("close failed")
        val backend = object : TestBackend() {
            override fun start(context: BackendContext) {
                super.start(context)
                throw startupFailure
            }

            override suspend fun close() {
                closes++
                throw closeFailure
            }
        }
        val runtime = prepare(backend)

        // The startup failure stays the primary error.
        val thrown = assertFailsWith<IllegalStateException> { runtime.start() }
        assertCloseFailure(startupFailure, thrown)

        // The failing cleanup is reported by the close, and the ownership is kept.
        assertCloseFailure(closeFailure, assertFailsWith<IllegalStateException> { runtime.close() })
        assertEquals(1, backend.closes, "The backend close is at-most-once")
        assertFailsWith<IllegalStateException> {
            BackendRuntime.create(backend, emptyFactory)
        }
    }

    @Test
    fun aFailedStartDoesNotCloseTheBackendTwice() = runTest {
        val backend = object : TestBackend() {
            override fun start(context: BackendContext) {
                super.start(context)
                error("start failed")
            }
        }
        val runtime = prepare(backend)
        assertFailsWith<IllegalStateException> { runtime.start() }

        runtime.close()
        runtime.close()
        assertEquals(1, backend.closes, "The backend close is at-most-once, also after a failed start")
    }

    @Test
    fun aFailedStartStopsTheAdmissionOfNewWork() = runTest {
        val backend = object : TestBackend() {
            override fun start(context: BackendContext) {
                super.start(context)
                error("start failed")
            }
        }
        val runtime = prepare(backend)
        assertFailsWith<IllegalStateException> { runtime.start() }

        assertEquals(
            BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
            runtime.operations.enqueue(request())
        )
        assertEquals(0, backend.enqueues)
    }

    @Test
    fun aFailedStartReleasesTheOwnershipExactlyOnce() = runTest {
        val backend = object : TestBackend() {
            var failNextStart = true

            override fun start(context: BackendContext) {
                super.start(context)
                if (failNextStart) {
                    failNextStart = false
                    error("start failed")
                }
            }
        }
        val runtime = prepare(backend)
        assertFailsWith<IllegalStateException> { runtime.start() }

        // The rollback of the failed start released the ownership.
        runtime.close()
        val second = BackendRuntime.create(backend, emptyFactory)
        try {
            // The closed runtime must not take the claim of the new owner away.
            runtime.close()
            assertFailsWith<IllegalStateException> {
                BackendRuntime.create(backend, emptyFactory)
            }
        } finally {
            second.close()
        }
    }

    private fun prepare(backend: PlatformBackend): BackendRuntimeIntegration =
        BackendRuntimeIntegration.prepare(
            backend,
            emptyFactory,
            BackendConfiguration(),
            BackendLogger { _, _, _, _ -> },
            MutableSharedFlow(),
            MutableSharedFlow()
        )

    /**
     * Coroutine stacktrace recovery copies an exception when it crosses a suspension boundary,
     * so the reported failure is compared by type and message instead of by identity.
     */
    private fun assertCloseFailure(expected: Throwable, actual: Throwable) {
        assertTrue(actual::class == expected::class, "Expected ${expected::class} but was ${actual::class}")
        assertEquals(expected.message, actual.message)
    }
}
