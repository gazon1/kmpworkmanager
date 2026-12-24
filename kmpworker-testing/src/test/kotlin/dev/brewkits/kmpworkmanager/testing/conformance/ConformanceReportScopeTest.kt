package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The scope of the conformance report.
 *
 * The report of a class is the report of that class: the run of another class - a run that is
 * not finished yet - is not verified while this class ends. This test uses nothing but the
 * published API of the suite, so it describes the behaviour and not the mechanism.
 */
class ConformanceReportScopeTest {

    @Test
    fun `the report of a class does not verify the unfinished run of another class`() {
        // Another class advertises a capability it did not exercise yet: its run is not
        // finished, so it must not be verified while this class ends.
        val other = ConformanceState.of("scope.Unfinished")
        other.capabilities = BackendCapabilities(
            setOf(CapabilitySupport(BackendCapability.TASK_QUERY, Guarantee.GUARANTEED))
        )
        try {
            BackendConformanceTest.printReport()

            assertTrue(
                ConformanceState.of("scope.Unfinished").results.isEmpty(),
                "the unfinished run must not be reported as a failure of another class"
            )
        } finally {
            ConformanceState.forget("scope.Unfinished")
        }
    }
}
