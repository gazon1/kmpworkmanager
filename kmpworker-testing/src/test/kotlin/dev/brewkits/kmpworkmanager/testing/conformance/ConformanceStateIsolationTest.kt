package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.CapabilitySupport
import dev.brewkits.kmpworkmanager.backend.Guarantee
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The isolation of the conformance states.
 *
 * A conformance state belongs to one suite class: the run of one class never sees the results
 * of another one, the state of a class is released when the class ends, and a class that runs
 * again starts with an empty state.
 *
 * The tests drive the class rule of the suite the way JUnit does - the rule around the test
 * methods of the class, the `@AfterClass` hook inside of it - so they exercise the same path
 * a real suite class takes.
 */
class ConformanceStateIsolationTest {

    @Test
    fun `every suite class owns its own state`() {
        val first = ConformanceState.of("isolation.First")
        val second = ConformanceState.of("isolation.Second")
        try {
            first.record("group", "scenario", ConformanceStatus.PASSED, null)

            assertEquals(setOf("group"), first.results.keys)
            assertTrue(second.results.isEmpty(), "the second class must not see the results of the first one")
        } finally {
            ConformanceState.forget("isolation.First")
            ConformanceState.forget("isolation.Second")
        }
    }

    @Test
    fun `the end of a class does not verify the state of another class`() {
        // The other class advertises a capability it never exercised. Verifying its state
        // would fail - and it must not: that class has not ended yet.
        val other = ConformanceState.of("isolation.Other")
        other.capabilities = BackendCapabilities(
            setOf(CapabilitySupport(BackendCapability.TASK_QUERY, Guarantee.GUARANTEED))
        )
        try {
            runSuiteClass("isolation.Ending") {
                ConformanceState.of("isolation.Ending")
                    .record("group", "scenario", ConformanceStatus.PASSED, null)
                // This is what JUnit does at the end of a class: the report of the class is
                // printed and verified.
                BackendConformanceTest.printReport()
            }

            // The state of the other class was not verified - it still holds its own results.
            assertTrue(ConformanceState.of("isolation.Other").results.isEmpty())
        } finally {
            ConformanceState.forget("isolation.Other")
        }
    }

    @Test
    fun `the state of a class is released when the class ends`() {
        runSuiteClass("isolation.Released") {
            ConformanceState.of("isolation.Released")
                .record("group", "scenario", ConformanceStatus.PASSED, null)
            BackendConformanceTest.printReport()
        }

        assertTrue(
            ConformanceState.all().none { it.className == "isolation.Released" },
            "the state of a finished class must not be held any more"
        )
    }

    @Test
    fun `a class that runs again starts with an empty state`() {
        runSuiteClass("isolation.Twice") {
            ConformanceState.of("isolation.Twice")
                .record("group", "scenario", ConformanceStatus.PASSED, null)
            BackendConformanceTest.printReport()
        }

        runSuiteClass("isolation.Twice") {
            assertTrue(
                ConformanceState.of("isolation.Twice").results.isEmpty(),
                "the second run of a class must start with an empty state"
            )
        }
    }

    @Test
    fun `the results of a previous run do not leak into the next run`() {
        runSuiteClass("isolation.Leaking") {
            ConformanceState.of("isolation.Leaking")
                .record("group", "scenario", ConformanceStatus.PASSED, null)
            BackendConformanceTest.printReport()
        }

        val results = mutableListOf<Set<String>>()
        runSuiteClass("isolation.Leaking") {
            results += ConformanceState.of("isolation.Leaking").results.keys
        }

        assertEquals(listOf(emptySet()), results, "the second run must not inherit the results of the first one")
    }

    @Test
    fun `two suites that run at the same time do not influence each other`() {
        val barrier = CyclicBarrier(2)
        val observed = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Set<String>>>())
        val names = listOf("isolation.ParallelOne", "isolation.ParallelTwo")
        val threads = names.map { className ->
            Thread {
                runSuiteClass(className) {
                    barrier.await(10, TimeUnit.SECONDS)
                    val state = ConformanceState.of(className)
                    state.record("group", "scenario", ConformanceStatus.PASSED, null)
                    observed += className to state.results.keys
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(30_000) }

        assertEquals(2, observed.size)
        observed.forEach { (className, keys) ->
            assertEquals(setOf("group"), keys, "the run of $className must only hold its own result")
        }
    }

    @Test
    fun `a negative suite fails and is cleaned up without touching the other suites`() {
        val other = ConformanceState.of("isolation.NegativeNeighbour")
        other.record("group", "scenario", ConformanceStatus.PASSED, null)
        try {
            val failure = runCatching { LyingBackendSuite().`the tasks of a backend can be queried`() }
            assertTrue(failure.isFailure, "the suite has to fail on a backend that lies")

            ConformanceState.forget(LyingBackendSuite::class.java.name)

            assertTrue(
                ConformanceState.all().none { it.className == LyingBackendSuite::class.java.name },
                "the state of the negative fixture must be released"
            )
            assertEquals(
                setOf("group"),
                ConformanceState.of("isolation.NegativeNeighbour").results.keys,
                "the negative fixture must not change the state of another suite"
            )
        } finally {
            ConformanceState.forget("isolation.NegativeNeighbour")
        }
    }

    /** Runs a body the way JUnit runs a suite class: inside the class rule of the suite. */
    private fun runSuiteClass(className: String, body: () -> Unit) {
        val description = Description.createSuiteDescription(className)
        val statement = BackendConformanceTest.CONFORMANCE_CLASS_RULE.apply(
            object : Statement() {
                override fun evaluate() {
                    body()
                }
            },
            description
        )
        statement.evaluate()
    }
}
