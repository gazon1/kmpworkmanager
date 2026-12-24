package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The outcome of one scenario of a conformance group.
 *
 * A group can consist of more than one scenario - the cancellation group has two - and the
 * outcome of the group is the outcome of its worst scenario: a group that passed one scenario
 * and failed another has not passed.
 */
internal data class ConformanceScenarioResult(
    /** The group the scenario belongs to. */
    val group: String,

    /** The name of the scenario. */
    val scenario: String,

    /** How the scenario ended. */
    val status: ConformanceStatus,

    /** Why the scenario ended that way. */
    val reason: String?
)

/**
 * What one conformance run observed.
 *
 * The state belongs to a test class, not to a single test: JUnit creates a new instance per
 * test method, and the report has to outlive them all. Every class owns its own state - the
 * run of one class never sees the results of another one - and the state is released when the
 * class ends, so a class that runs again starts with an empty state.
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

    /**
     * The profile of the run.
     *
     * The profile decides which guarantees the suite is able to check in this run - the
     * coverage of a group depends on it.
     */
    var profile: ConformanceProfile = ConformanceProfile.IN_PROCESS

    /**
     * The aggregated outcome of every group that ran.
     *
     * A group with more than one scenario has one entry here - the worst outcome of its
     * scenarios. The scenarios themselves are kept apart, in [scenariosOf].
     */
    val results: MutableMap<String, ConformanceGroupResult> = ConcurrentHashMap()

    private val scenarios: MutableList<ConformanceScenarioResult> = mutableListOf()

    private val reported = AtomicBoolean(false)

    /**
     * Records the outcome of one scenario of a group.
     *
     * The group is aggregated again: a failed scenario is never overwritten by a passed one,
     * and a skipped scenario never becomes a passed one.
     *
     * Adding the scenario, aggregating the group and writing the result of the group are one
     * atomic operation: they all happen under the same lock. A thread that aggregated a
     * snapshot of the group would otherwise be able to write that stale aggregate over the
     * failure another thread recorded in the meantime - the report would then show a group as
     * passed although one of its scenarios failed.
     */
    internal fun record(group: String, scenario: String, status: ConformanceStatus, reason: String?) {
        synchronized(scenarios) {
            scenarios.add(ConformanceScenarioResult(group, scenario, status, reason))
            results[group] = ConformanceGroups.aggregate(group, scenarios.filter { it.group == group })
        }
    }

    /** The scenarios of a group, in the order they ran. */
    internal fun scenariosOf(group: String): List<ConformanceScenarioResult> =
        synchronized(scenarios) { scenarios.filter { it.group == group } }

    /**
     * Prints the report of this run and fails it when the backend advertises a capability the
     * suite did not exercise.
     */
    fun printAndVerify() {
        if (!reported.compareAndSet(false, true)) return
        val report = report()
        println(report.render())
        val problems = problems(report.declaredCapabilities)
        if (problems.isNotEmpty()) {
            throw AssertionError(
                "The backend '$backendId' does not satisfy the conformance suite:\n" +
                    problems.joinToString("\n") { " - $it" }
            )
        }
    }

    /** The report of this run. */
    internal fun report(): ConformanceReport {
        val declared = declaredCapabilities()
        return ConformanceReport(
            backendId = backendId,
            backendName = backendName,
            implementationVersion = implementationVersion,
            declaredCapabilities = declared,
            profile = profile,
            results = results.values.toList() + deferredResults(declared)
        )
    }

    /** The capabilities the backend declared. */
    private fun declaredCapabilities(): Set<BackendCapability> =
        capabilities?.supported?.map { it.capability }?.toSet().orEmpty()

    /** The guarantees the backend advertises that this suite cannot check yet. */
    private fun deferredResults(
        declared: Set<BackendCapability>
    ): List<ConformanceGroupResult> =
        declared.mapNotNull { capability ->
            val group = ConformanceCatalog.groupOf(capability) ?: return@mapNotNull null
            if (ConformanceCatalog.coverageOf(group, profile) != ConformanceCoverage.DEFERRED) {
                return@mapNotNull null
            }
            ConformanceGroupResult(group.id, ConformanceStatus.NOT_COVERED, ConformanceCatalog.noteOf(group, profile))
        }

    /** Whether every capability the backend advertises was exercised by this run. */
    internal fun isComplete(): Boolean = declaredCapabilities().all { capability ->
        val group = ConformanceCatalog.groupOf(capability) ?: return@all false
        if (ConformanceCatalog.coverageOf(group, profile) == ConformanceCoverage.DEFERRED) return@all true
        scenariosOf(group.id).size >= ConformanceScenarios.expectedCountOf(group.id)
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
            if (ConformanceCatalog.coverageOf(group, profile) == ConformanceCoverage.DEFERRED) return@forEach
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
            // A group with more than one scenario is only verified when every scenario of it ran.
            val expectedScenarios = ConformanceScenarios.expectedCountOf(group.id)
            val ranScenarios = scenariosOf(group.id).size
            if (result != null && ranScenarios < expectedScenarios) {
                problems += "the backend advertises $capability, but the group '${group.id}' ran only " +
                    "$ranScenarios of its $expectedScenarios scenarios"
            }
        }
        return problems
    }

    companion object {
        private val states = ConcurrentHashMap<String, ConformanceState>()

        /** The class whose run is in progress on this thread. */
        private val currentClass = ThreadLocal<String?>()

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

        /**
         * Starts the run of a test class.
         *
         * The state of the class is fresh: a class that ran before in the same JVM starts with
         * an empty state and cannot inherit the results of the previous run.
         */
        internal fun begin(className: String): ConformanceState {
            val state = ConformanceState(className)
            states[className] = state
            currentClass.set(className)
            return state
        }

        /**
         * Ends the run of a test class.
         *
         * The report of that class is printed and verified, and the state is released: the
         * class does not hold it any more, and the run of another class is not affected.
         */
        internal fun finish(className: String) {
            val state = states[className]
            try {
                if (state != null) {
                    try {
                        state.printAndVerify()
                    } finally {
                        states.remove(className)
                    }
                }
            } finally {
                if (currentClass.get() == className) currentClass.remove()
            }
        }

        /**
         * Ends the run of the class that is running on this thread.
         *
         * Without a class in progress - a manual call outside a suite run - the runs that are
         * complete are verified. An unfinished run belongs to its own class, and that class
         * verifies it when it ends. A run that is verified here keeps its state: the class it
         * belongs to releases it when it ends.
         */
        internal fun finishCurrentRun() {
            val className = currentClass.get()
            if (className != null) {
                finish(className)
                return
            }
            states.values.filter { it.isComplete() }.forEach { it.printAndVerify() }
        }
    }
}
