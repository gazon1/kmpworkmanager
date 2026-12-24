package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    @Test
    fun `concurrent scenarios of one group never lose the failure`() {
        // The scenarios of a group are recorded from the test threads of a suite. A group that
        // is recorded concurrently must end up with the outcome of its worst scenario: the
        // aggregate of a group is written from the scenarios that are known at that moment, so
        // a thread that aggregated a stale snapshot must not be able to write it over the
        // failure another thread recorded in the meantime.
        val threads = THREADS
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(ROUNDS) { round ->
                val state = state("truth.Concurrent.$round")
                try {
                    val barrier = CyclicBarrier(threads)
                    val recordings = (0 until threads).map { index ->
                        pool.submit {
                            // Every thread starts at the same moment, so the recordings of the
                            // group really overlap.
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            state.record(
                                "group",
                                "scenario-$index",
                                if (index == 0) ConformanceStatus.FAILED else ConformanceStatus.PASSED,
                                if (index == 0) "the worker kept running" else null
                            )
                        }
                    }
                    recordings.forEach { it.get(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS) }

                    val scenarios = state.scenariosOf("group")
                    assertEquals(
                        threads,
                        scenarios.size,
                        "every recorded scenario of the group must be kept"
                    )
                    assertEquals(
                        ConformanceStatus.FAILED,
                        state.results["group"]?.status,
                        "the failure of the group must not be overwritten by an older aggregate"
                    )
                    assertEquals(
                        ConformanceGroups.aggregate("group", scenarios),
                        state.results["group"],
                        "the result of the group must be the aggregate of all of its scenarios"
                    )
                } finally {
                    ConformanceState.forget("truth.Concurrent.$round")
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent scenarios of different groups keep every result`() {
        // The groups of a run are recorded independently of each other, so a recording of one
        // group must not swallow the result of another one.
        val threads = THREADS
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(ROUNDS) { round ->
                val state = state("truth.ConcurrentGroups.$round")
                try {
                    val barrier = CyclicBarrier(threads)
                    val recordings = (0 until threads).map { index ->
                        pool.submit {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            state.record(
                                "group-$index",
                                "scenario-$index",
                                if (index % 2 == 0) ConformanceStatus.PASSED else ConformanceStatus.FAILED,
                                null
                            )
                        }
                    }
                    recordings.forEach { it.get(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS) }

                    assertEquals(threads, state.results.size, "the result of every group must be kept")
                    (0 until threads).forEach { index ->
                        val group = "group-$index"
                        assertEquals(1, state.scenariosOf(group).size, "the scenario of $group must be kept")
                        assertEquals(
                            if (index % 2 == 0) ConformanceStatus.PASSED else ConformanceStatus.FAILED,
                            state.results[group]?.status,
                            "the result of $group must be the outcome of its own scenario"
                        )
                    }
                } finally {
                    ConformanceState.forget("truth.ConcurrentGroups.$round")
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** A state of a run that is not bound to a suite class. */
    private fun state(className: String): ConformanceState = ConformanceState.of(className)

    private companion object {
        /** The group of the cancellation capability. */
        val CANCELLATION: String = ConformanceCatalog.groupIdOf(BackendCapability.TASK_CANCELLATION)!!

        /** The threads that record the scenarios of one group at the same time. */
        const val THREADS: Int = 8

        /** The rounds of concurrent recording. One round is not enough to expose a race. */
        const val ROUNDS: Int = 200

        /** The timeout of the synchronisation of the recording threads. */
        const val TIMEOUT_SECONDS: Long = 30
    }
}
