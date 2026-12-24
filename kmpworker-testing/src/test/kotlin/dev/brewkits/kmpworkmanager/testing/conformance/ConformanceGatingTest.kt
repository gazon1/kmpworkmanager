package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A backend that advertises a capability it does not implement.
 *
 * The suite has to fail on it: an advertised capability that is missing behind is exactly
 * the case a consumer would otherwise discover in production.
 */
private class LyingBackend : PlatformBackend {
    override val descriptor = BackendDescriptor(
        id = BackendId("conformance.liar"),
        displayName = "A backend that lies about its capabilities",
        spiMajor = dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
    )

    override val capabilities = BackendCapabilities(
        setOf(
            CapabilitySupport(BackendCapability.ONE_TIME, Guarantee.GUARANTEED),
            CapabilitySupport(BackendCapability.TASK_QUERY, Guarantee.GUARANTEED)
        )
    )

    override fun start(context: dev.brewkits.kmpworkmanager.backend.BackendContext) = Unit

    override suspend fun enqueue(
        request: dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
    ): BackendResult<dev.brewkits.kmpworkmanager.backend.ScheduleReceipt> =
        BackendResult.Success(dev.brewkits.kmpworkmanager.backend.ScheduleReceipt(request.id))

    // The capability is advertised, but the operation is not implemented.
    override suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>> =
        BackendResult.Unsupported(BackendCapability.TASK_QUERY)

    override suspend fun close() = Unit
}

/**
 * The suite, run against a backend that lies about its capabilities.
 *
 * The class is excluded from the test scan of this module (see the build script): it is a
 * fixture of the negative test, not a test class of its own - running it would fail on
 * purpose.
 */
class LyingBackendSuite : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = LyingBackend()
}

/**
 * The gating of the suite itself.
 */
class ConformanceGatingTest {

    @Test
    fun `a backend that advertises a capability it does not implement fails the suite`() {
        val suite = LyingBackendSuite()
        try {
            val failure = runCatching { suite.`the tasks of a backend can be queried`() }
            assertTrue(failure.isFailure, "the suite has to fail on a backend that lies")
        } finally {
            // The run of the negative fixture is not part of the report of the real backends.
            ConformanceState.forget(LyingBackendSuite::class.java.name)
        }
    }
}
