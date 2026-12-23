package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What one conformance run observed.
 *
 * The state belongs to a test class, not to a single test: JUnit creates a new instance per
 * test method, and the report has to outlive them all.
 */
class ConformanceState internal constructor(val className: String) {
    /** The id of the backend the class runs against. */
    var backendId: String = ""

    /** The display name of the backend the class runs against. */
    var backendName: String = ""

    /** The implementation version of the backend, if it declares one. */
    var implementationVersion: String? = null

    /** The capabilities the backend declared. */
    var capabilities: BackendCapabilities? = null

    /** The options of the run. */
    var options: ConformanceOptions? = null

    /** The outcome of every group that ran. */
    val results: MutableMap<String, ConformanceGroupResult> = ConcurrentHashMap()

    private val reported = AtomicBoolean(false)

    /**
     * Prints the report of this run and fails it when the backend advertises a capability the
     * suite did not exercise.
     */
    fun printAndVerify() {
        if (!reported.compareAndSet(false, true)) return
        val declared = capabilities?.supported?.map { it.capability }?.toSet().orEmpty()
        val report = ConformanceReport(
            backendId = backendId,
            backendName = backendName,
            implementationVersion = implementationVersion,
            declaredCapabilities = declared,
            results = results.values.toList() + deferredResults(declared)
        )
        println(report.render())
        val problems = problems(declared)
        if (problems.isNotEmpty()) {
            throw AssertionError(
                "The backend '$backendId' does not satisfy the conformance suite:\n" +
                    problems.joinToString("\n") { " - $it" }
            )
        }
    }

    /** The guarantees the backend advertises that this suite cannot check yet. */
    private fun deferredResults(
        declared: Set<BackendCapability>
    ): List<ConformanceGroupResult> =
        declared.mapNotNull { capability ->
            val group = ConformanceCatalog.groupOf(capability) ?: return@mapNotNull null
            if (group.coverage != ConformanceCoverage.DEFERRED) return@mapNotNull null
            ConformanceGroupResult(group.id, ConformanceStatus.NOT_COVERED, group.note)
        }

    /** Everything that keeps the run from being a pass. */
    private fun problems(declared: Set<BackendCapability>): List<String> {
        val problems = mutableListOf<String>()
        val expected = options?.expectedCapabilities
        if (expected != null && expected != declared) {
            problems += "the backend declares ${declared.sortedBy { it.name }} but the consumer expects " +
                "${expected.sortedBy { it.name }}"
        }
        declared.forEach { capability ->
            val group = ConformanceCatalog.groupOf(capability)
            if (group == null) {
                problems += "the suite does not know the capability $capability"
                return@forEach
            }
            if (group.coverage == ConformanceCoverage.DEFERRED) return@forEach
            val result = results[group.id]
            when {
                result == null ->
                    problems += "the backend advertises $capability, but the group '${group.id}' never ran"
                result.status == ConformanceStatus.SKIPPED ->
                    problems += "the backend advertises $capability, but the group '${group.id}' was skipped: " +
                        (result.reason ?: "no reason given")
                result.status == ConformanceStatus.FAILED ->
                    problems += "the group '${group.id}' of the advertised capability $capability failed: " +
                        (result.reason ?: "no reason given")
            }
        }
        return problems
    }

    companion object {
        private val states = ConcurrentHashMap<String, ConformanceState>()

        /** The state of the test class with the given name. */
        fun of(className: String): ConformanceState = states.computeIfAbsent(className) { ConformanceState(it) }

        /** Every state of this JVM. */
        fun all(): List<ConformanceState> = states.values.toList()

        /**
         * Forgets the state of a test class.
         *
         * A consumer that checks the *negative* case - a backend that advertises a capability
         * it does not implement - runs one group of the suite on purpose and then removes the
         * state of that run, so the failing group is not reported as a failure of the real
         * backends of the same build.
         */
        fun forget(className: String) {
            states.remove(className)
        }
    }
}
