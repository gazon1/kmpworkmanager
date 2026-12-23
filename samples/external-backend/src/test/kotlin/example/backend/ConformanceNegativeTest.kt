package example.backend

import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceState
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A backend that advertises `TASK_QUERY` but does not implement it.
 *
 * This is the negative fixture of the consumer: it proves that the published suite does not
 * turn a missing implementation into a skip. A backend that lies about its capabilities has
 * to fail the suite - that is the whole point of the capability gating.
 */
private class LyingBackend : PlatformBackend {
    override val descriptor = BackendDescriptor(
        id = BackendId("example.liar"),
        displayName = "A backend that lies about its capabilities",
        spiMajor = BACKEND_SPI_MAJOR
    )

    override val capabilities = BackendCapabilities(
        setOf(
            CapabilitySupport(BackendCapability.ONE_TIME, Guarantee.GUARANTEED),
            CapabilitySupport(BackendCapability.TASK_QUERY, Guarantee.GUARANTEED)
        )
    )

    override fun start(context: dev.brewkits.kmpworkmanager.backend.BackendContext) = Unit

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> =
        BackendResult.Success(ScheduleReceipt(request.id))

    // The capability is advertised, the operation is not implemented.
    override suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>> =
        BackendResult.Unsupported(BackendCapability.TASK_QUERY)

    override suspend fun close() = Unit
}

/**
 * The suite, run against the lying backend.
 *
 * The class is excluded from the test scan of this project (see the build script): it is the
 * fixture of the negative test below, and running it on its own would fail on purpose.
 */
class LyingBackendSuite : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = LyingBackend()
}

/** The consumer's own proof that the published suite rejects a false capability declaration. */
class ConformanceNegativeTest {

    @Test
    fun `a backend that advertises a capability it does not implement fails the suite`() {
        val suite = LyingBackendSuite()
        val failure = try {
            runCatching { suite.`the tasks of a backend can be queried`() }
        } finally {
            // The failing group of the negative fixture must not be reported as a failure of
            // the real backend of this project.
            ConformanceState.forget(LyingBackendSuite::class.java.name)
        }
        assertTrue(failure.isFailure, "the suite has to fail on a backend that lies about its capabilities")
    }
}
