package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The suite, run against the built-in JVM backend.
 *
 * The class is excluded from the test scan of this module (see the build script): the tests
 * below run single groups of it on purpose, and the whole suite is run by
 * `JvmBackendConformanceSuiteTest`.
 */
class TruthFixtureSuite : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = JvmBackend(scope = scope)
}

/**
 * The truth of the conformance report.
 *
 * A group can consist of more than one scenario, and every scenario counts: a failure is never
 * overwritten by a success, a skip never becomes a pass, and a capability the backend
 * advertises is only verified when every mandatory scenario of its group ran.
 */
class ConformanceReportTruthTest {

    @Test
    fun `every scenario of a group is counted`() {
        val state = state("truth.EveryScenario")
        try {
            state.record("group", "first", ConformanceStatus.PASSED, null)
            state.record("group", "second", ConformanceStatus.PASSED, null)

            assertEquals(2, state.scenariosOf("group").size)
            assertEquals(1, state.report().results.count { it.group == "group" })
            assertEquals(ConformanceStatus.PASSED, state.results["group"]?.status)
            assertEquals("2 scenarios passed", state.results["group"]?.reason)
        } finally {
            ConformanceState.forget("truth.EveryScenario")
        }
    }

    @Test
    fun `a failed scenario is not overwritten by a passed one`() {
        val state = state("truth.FailedFirst")
        try {
            state.record("group", "first", ConformanceStatus.FAILED, "the worker kept running")
            state.record("group", "second", ConformanceStatus.PASSED, null)

            assertEquals(ConformanceStatus.FAILED, state.results["group"]?.status)
            assertTrue(
                state.results["group"]?.reason?.contains("the worker kept running") == true,
                "the reason of the failed scenario has to survive"
            )
        } finally {
            ConformanceState.forget("truth.FailedFirst")
        }
    }

    @Test
    fun `a passed scenario does not overwrite a failed one`() {
        val state = state("truth.FailedLast")
        try {
            state.record("group", "first", ConformanceStatus.PASSED, null)
            state.record("group", "second", ConformanceStatus.FAILED, "the worker kept running")

            assertEquals(ConformanceStatus.FAILED, state.results["group"]?.status)
            assertTrue(state.results["group"]?.reason?.contains("the worker kept running") == true)
        } finally {
            ConformanceState.forget("truth.FailedLast")
        }
    }

    @Test
    fun `a skipped scenario keeps its reason and is never a pass`() {
        val state = state("truth.Skipped")
        try {
            state.record("group", "first", ConformanceStatus.SKIPPED, "capability TASK_QUERY is not advertised")
            state.record("group", "second", ConformanceStatus.PASSED, null)

            val result = state.report().results.first { it.group == "group" }
            assertEquals(ConformanceStatus.SKIPPED, result.status)
            assertTrue(
                result.reason?.contains("capability TASK_QUERY is not advertised") == true,
                "the reason of the skipped scenario has to survive"
            )
        } finally {
            ConformanceState.forget("truth.Skipped")
        }
    }

    @Test
    fun `a group whose capability is absent stays skipped`() {
        val state = state("truth.AbsentCapability")
        try {
            state.record(CANCELLATION, "first", ConformanceStatus.SKIPPED, "the capability is not advertised")
            state.record(CANCELLATION, "second", ConformanceStatus.SKIPPED, "the capability is not advertised")

            val result = state.report().results.first { it.group == CANCELLATION }
            assertEquals(ConformanceStatus.SKIPPED, result.status)
            assertTrue(result.reason?.contains("the capability is not advertised") == true)
        } finally {
            ConformanceState.forget("truth.AbsentCapability")
        }
    }

    @Test
    fun `an advertised capability whose scenario was skipped cannot pass`() {
        val state = state("truth.AdvertisedSkipped")
        state.capabilities = BackendCapabilities(
            setOf(CapabilitySupport(BackendCapability.TASK_CANCELLATION, Guarantee.GUARANTEED))
        )
        try {
            state.record(CANCELLATION, "first", ConformanceStatus.SKIPPED, "the capability is not advertised")
            state.record(CANCELLATION, "second", ConformanceStatus.PASSED, null)

            val failure = runCatching { state.printAndVerify() }
            assertTrue(failure.isFailure, "an advertised capability whose scenario was skipped cannot pass")
            assertTrue(failure.exceptionOrNull()?.message?.contains(CANCELLATION) == true)
        } finally {
            ConformanceState.forget("truth.AdvertisedSkipped")
        }
    }

    @Test
    fun `an advertised capability whose mandatory scenario did not run cannot pass`() {
        val state = state("truth.AdvertisedIncomplete")
        state.capabilities = BackendCapabilities(
            setOf(CapabilitySupport(BackendCapability.TASK_CANCELLATION, Guarantee.GUARANTEED))
        )
        try {
            // Only one of the two scenarios of the cancellation group ran.
            state.record(CANCELLATION, "first", ConformanceStatus.PASSED, null)

            val failure = runCatching { state.printAndVerify() }
            assertTrue(failure.isFailure, "an advertised capability whose scenario did not run cannot pass")
            assertTrue(
                failure.exceptionOrNull()?.message?.contains("ran only 1 of its 2 scenarios") == true,
                "the report has to name the missing scenario: ${failure.exceptionOrNull()?.message}"
            )
        } finally {
            ConformanceState.forget("truth.AdvertisedIncomplete")
        }
    }

    @Test
    fun `the cancellation group of the suite counts both of its scenarios`() {
        val suite = TruthFixtureSuite()
        suite.`a task that is cancelled before it runs never runs`()
        suite.`a task that is cancelled while it runs stops the worker`()
        val name = TruthFixtureSuite::class.java.name
        try {
            val state = ConformanceState.of(name)
            assertEquals(2, state.scenariosOf(CANCELLATION).size)
            assertEquals(ConformanceStatus.PASSED, state.results[CANCELLATION]?.status)
            assertEquals("2 scenarios passed", state.results[CANCELLATION]?.reason)
        } finally {
            ConformanceState.forget(name)
        }
    }

    @Test
    fun `the cancellation group of the suite fails when one of its scenarios fails`() {
        val suite = TruthFixtureSuite()
        // The first scenario of the group runs, the second one does not.
        suite.`a task that is cancelled before it runs never runs`()
        val name = TruthFixtureSuite::class.java.name
        try {
            val state = ConformanceState.of(name)
            assertEquals(1, state.scenariosOf(CANCELLATION).size)
            state.capabilities = BackendCapabilities(
                setOf(CapabilitySupport(BackendCapability.TASK_CANCELLATION, Guarantee.GUARANTEED))
            )
            val failure = runCatching { state.printAndVerify() }
            assertTrue(failure.isFailure, "a group whose scenarios did not all run cannot be a pass")
        } finally {
            ConformanceState.forget(name)
        }
    }

    /** A state of a run that is not bound to a suite class. */
    private fun state(className: String): ConformanceState = ConformanceState.of(className)

    private companion object {
        /** The group of the cancellation capability. */
        val CANCELLATION: String = ConformanceCatalog.groupIdOf(BackendCapability.TASK_CANCELLATION)!!
    }
}
