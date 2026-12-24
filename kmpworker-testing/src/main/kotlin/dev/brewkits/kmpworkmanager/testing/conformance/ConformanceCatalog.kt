package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapability

/** How completely a capability group is covered by the suite. */
enum class ConformanceCoverage {
    /** The suite exercises the capability and a missing implementation fails the run. */
    COVERED,

    /**
     * The suite exercises the capability, but a backend may refuse the request depending on
     * the trigger - the refusal is accepted, the silent success is not.
     */
    TOLERANT,

    /**
     * The capability is advertised by a backend, but the public SPI cannot express the
     * guarantee yet. The suite reports it instead of pretending to test it.
     */
    DEFERRED
}

/** One group of the conformance suite and the capability it belongs to. */
data class ConformanceGroup(
    val id: String,
    val capability: BackendCapability,
    val coverage: ConformanceCoverage,
    val note: String? = null,
    /**
     * The coverage in the durable profile, when it differs from the in-process one.
     *
     * A durable backend can be checked against a guarantee an in-process backend cannot be
     * checked against - the persistence of a registration, for example - and the other way
     * round: a guarantee that only an in-process backend can express is not checked in the
     * durable profile.
     */
    val durableCoverage: ConformanceCoverage? = null,
    /** The note in the durable profile, when it differs from the in-process one. */
    val durableNote: String? = null
)

/**
 * The mapping from a capability to the group that exercises it.
 *
 * The mapping is the single source of truth of the gating: a group runs when the backend
 * advertises the capability it belongs to, and is skipped with a reason when it does not.
 * Every capability of the SPI is listed - a capability that is missing here would be a
 * capability the suite silently ignores, which is exactly what the suite must not do.
 */
object ConformanceCatalog {

    /** The groups that are not bound to a single capability. */
    const val GROUP_STARTUP: String = "startup"
    const val GROUP_STARTUP_FAILURE: String = "startup-failure"
    const val GROUP_CAPABILITY_DECLARATION: String = "capability-declaration"
    const val GROUP_UNSUPPORTED_OPERATION: String = "unsupported-operation"
    const val GROUP_CLOSE: String = "close"
    const val GROUP_SCOPE_OWNERSHIP: String = "scope-ownership"
    const val GROUP_CLOSE_RACE: String = "close-race"
    const val GROUP_LATE_CALLBACKS: String = "late-callbacks"
    const val GROUP_RUNTIME_ISOLATION: String = "runtime-isolation"
    const val GROUP_DUPLICATE_ENQUEUE: String = "duplicate-enqueue"
    const val GROUP_WORKER_FAILURE: String = "worker-failure"
    const val GROUP_WORKER_RETRY: String = "worker-retry"
    const val GROUP_WORKER_PROGRESS: String = "worker-progress"

    private val groups: List<ConformanceGroup> = listOf(
        ConformanceGroup("one-time", BackendCapability.ONE_TIME, ConformanceCoverage.COVERED),
        ConformanceGroup("periodic", BackendCapability.PERIODIC, ConformanceCoverage.COVERED),
        ConformanceGroup("exact-time", BackendCapability.EXACT_TIME, ConformanceCoverage.COVERED),
        ConformanceGroup("windowed", BackendCapability.WINDOWED, ConformanceCoverage.COVERED),
        ConformanceGroup("content-uri", BackendCapability.CONTENT_URI, ConformanceCoverage.COVERED),
        ConformanceGroup("periodic-flex", BackendCapability.PERIODIC_FLEX, ConformanceCoverage.COVERED),
        ConformanceGroup(
            "immediate-execution", BackendCapability.IMMEDIATE_EXECUTION, ConformanceCoverage.COVERED
        ),
        ConformanceGroup(
            "execution-outcome-observation",
            BackendCapability.EXECUTION_OUTCOME_OBSERVATION,
            ConformanceCoverage.DEFERRED,
            "covered by BackendContractSuite with controlled workers"
        ),
        ConformanceGroup(
            "follow-up-scheduling", BackendCapability.FOLLOW_UP_SCHEDULING, ConformanceCoverage.DEFERRED,
            "covered by the Android and JVM follow-up policy tests"
        ),
        ConformanceGroup("device-idle-constraint", BackendCapability.DEVICE_IDLE, ConformanceCoverage.TOLERANT),
        ConformanceGroup(
            "allow-while-idle-constraint", BackendCapability.ALLOW_WHILE_IDLE, ConformanceCoverage.TOLERANT
        ),
        ConformanceGroup("battery-constraint", BackendCapability.BATTERY_CONSTRAINTS, ConformanceCoverage.COVERED),
        ConformanceGroup("storage-constraint", BackendCapability.STORAGE_CONSTRAINTS, ConformanceCoverage.COVERED),
        ConformanceGroup("network-constraint", BackendCapability.NETWORK_CONSTRAINTS, ConformanceCoverage.COVERED),
        ConformanceGroup(
            "unmetered-network-constraint",
            BackendCapability.UNMETERED_NETWORK_CONSTRAINT,
            ConformanceCoverage.COVERED
        ),
        ConformanceGroup("charging-constraint", BackendCapability.CHARGING_CONSTRAINT, ConformanceCoverage.COVERED),
        ConformanceGroup("tags", BackendCapability.TASK_TAGS, ConformanceCoverage.COVERED),
        ConformanceGroup("deadline", BackendCapability.TASK_DEADLINE, ConformanceCoverage.COVERED),
        ConformanceGroup("cancellation", BackendCapability.TASK_CANCELLATION, ConformanceCoverage.COVERED),
        ConformanceGroup("cancel-all", BackendCapability.ALL_TASK_CANCELLATION, ConformanceCoverage.COVERED),
        ConformanceGroup("cancel-by-tag", BackendCapability.TAG_CANCELLATION, ConformanceCoverage.COVERED),
        ConformanceGroup(
            "cancel-by-worker-key", BackendCapability.WORKER_TYPE_CANCELLATION, ConformanceCoverage.COVERED
        ),
        ConformanceGroup(
            "state-observation", BackendCapability.TASK_STATE_OBSERVATION, ConformanceCoverage.COVERED
        ),
        ConformanceGroup("query", BackendCapability.TASK_QUERY, ConformanceCoverage.COVERED),
        ConformanceGroup("execution-history", BackendCapability.EXECUTION_HISTORY, ConformanceCoverage.COVERED),
        ConformanceGroup("chains", BackendCapability.TASK_CHAINS, ConformanceCoverage.COVERED),
        ConformanceGroup("chain-progress", BackendCapability.CHAIN_PROGRESS, ConformanceCoverage.COVERED),
        ConformanceGroup(
            "calendar-recurrence",
            BackendCapability.CALENDAR_RECURRENCE,
            ConformanceCoverage.DEFERRED,
            "SPI v1 has no recurrence trigger: the recurrence rule is a Core contract that " +
                "the backends expose outside the enqueue contract of the SPI"
        ),
        ConformanceGroup(
            id = "persistent-schedule",
            capability = BackendCapability.PERSISTENT_SCHEDULE,
            coverage = ConformanceCoverage.DEFERRED,
            note = "a durable schedule needs a closed and reopened backend; this run is not a " +
                "durable run",
            // In the durable profile the suite closes the backend and opens a second one against
            // the same storage - the guarantee is checked, not reported.
            durableCoverage = ConformanceCoverage.COVERED
        ),
        ConformanceGroup(
            id = "process-death-recovery",
            capability = BackendCapability.PROCESS_DEATH_RECOVERY,
            coverage = ConformanceCoverage.DEFERRED,
            note = "process death cannot be simulated by closing a runtime: it needs a child process",
            // Even in the durable profile the suite does not kill a process: the crash suite of
            // the durable backend covers that guarantee, and the report says so instead of
            // pretending that the group ran.
            durableCoverage = ConformanceCoverage.DEFERRED,
            durableNote = "process death needs a child process: the crash suite of the durable " +
                "backend proves that guarantee, this suite only closes a runtime"
        ),
        ConformanceGroup(
            "boot-recovery",
            BackendCapability.BOOT_RECOVERY,
            ConformanceCoverage.DEFERRED,
            "boot recovery needs a host that starts the process after boot"
        )
    )

    private val byCapability: Map<BackendCapability, ConformanceGroup> = groups.associateBy { it.capability }

    /** Every group of the suite. */
    val all: List<ConformanceGroup> get() = groups

    /** The group that exercises [capability]. */
    fun groupOf(capability: BackendCapability): ConformanceGroup? = byCapability[capability]

    /** The identifier of the group that exercises [capability]. */
    fun groupIdOf(capability: BackendCapability): String? = byCapability[capability]?.id

    /** The coverage of a group in the given profile. */
    fun coverageOf(group: ConformanceGroup, profile: ConformanceProfile): ConformanceCoverage =
        if (profile == ConformanceProfile.DURABLE) group.durableCoverage ?: group.coverage else group.coverage

    /** The coverage of the group of a capability in the given profile. */
    fun coverageOf(capability: BackendCapability, profile: ConformanceProfile): ConformanceCoverage? =
        groupOf(capability)?.let { coverageOf(it, profile) }

    /** The note of a group in the given profile. */
    fun noteOf(group: ConformanceGroup, profile: ConformanceProfile): String? =
        if (profile == ConformanceProfile.DURABLE) group.durableNote ?: group.note else group.note

    /** The note of the group of a capability in the given profile. */
    fun noteOf(capability: BackendCapability, profile: ConformanceProfile): String? =
        groupOf(capability)?.let { noteOf(it, profile) }
}
