package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ProgressListener
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlin.jvm.JvmInline

/** Major version of the backend contract understood by this Core release. */
const val BACKEND_SPI_MAJOR: Int = 1

@JvmInline
value class BackendId(val value: String) {
    init {
        require(value.isNotBlank()) { "Backend id must not be blank" }
    }
}

data class BackendDescriptor(
    val id: BackendId,
    val displayName: String,
    val spiMajor: Int,
    val implementationVersion: String? = null
)

enum class BackendCapability {
    ONE_TIME, PERIODIC, EXACT_TIME, WINDOWED, CONTENT_URI, PERIODIC_FLEX,
    DEVICE_IDLE, ALLOW_WHILE_IDLE, BATTERY_CONSTRAINTS, STORAGE_CONSTRAINTS,
    NETWORK_CONSTRAINTS, UNMETERED_NETWORK_CONSTRAINT, CHARGING_CONSTRAINT,
    TASK_TAGS, TASK_DEADLINE, TASK_CANCELLATION, ALL_TASK_CANCELLATION,
    TAG_CANCELLATION, WORKER_TYPE_CANCELLATION,
    TASK_STATE_OBSERVATION, TASK_QUERY, EXECUTION_HISTORY,
    TASK_CHAINS, CHAIN_PROGRESS,
    /** A wall-clock recurrence - daily at 03:00, every Monday at 09:00. */
    CALENDAR_RECURRENCE,
    PERSISTENT_SCHEDULE, PROCESS_DEATH_RECOVERY, BOOT_RECOVERY,
    IMMEDIATE_EXECUTION
}

/** Applies to the documented operation and preconditions, never an unconditional OS promise. */
enum class Guarantee { BEST_EFFORT, GUARANTEED }

data class CapabilitySupport(
    val capability: BackendCapability,
    val guarantee: Guarantee,
    val note: String? = null
)

/** A fixed declaration for the lifetime of a runtime. Absence means unsupported. */
class BackendCapabilities(supported: Set<CapabilitySupport>) {
    private val byCapability = supported.associateBy { it.capability }

    init {
        require(byCapability.size == supported.size) { "Duplicate backend capability declarations" }
    }

    val supported: Set<CapabilitySupport> get() = byCapability.values.toSet()
    fun supportFor(capability: BackendCapability): CapabilitySupport? = byCapability[capability]
    fun supports(capability: BackendCapability): Boolean = capability in byCapability

    override fun equals(other: Any?): Boolean = other is BackendCapabilities && byCapability == other.byCapability
    override fun hashCode(): Int = byCapability.hashCode()
    override fun toString(): String = supported.toString()
}

sealed interface BackendResult<out T> {
    data class Success<T>(val value: T) : BackendResult<T>
    data class Rejected(val reason: RejectionReason, val message: String? = null) : BackendResult<Nothing>
    data class Unsupported(val capability: BackendCapability, val message: String? = null) : BackendResult<Nothing>
    data class Failure(val cause: Throwable, val retryable: Boolean = false) : BackendResult<Nothing>
}

enum class RejectionReason {
    INVALID_REQUEST, OS_POLICY, QUOTA, STORAGE_UNAVAILABLE, BACKEND_NOT_READY, DEADLINE_ALREADY_PASSED,

    /**
     * The work item is running right now, so the request could not be applied to it.
     *
     * A cancellation or a replacement of a work item that is already claimed is **not** a
     * success and **not** a failure of the storage: the work is executing, and the backend
     * refuses to pretend that it stopped. A backend that can cancel a running worker reports
     * the cooperative cancellation separately.
     */
    WORK_ITEM_CURRENTLY_EXECUTING
}

/** The receipt acknowledges registration (including KEEP). It does not promise execution. */
data class ScheduleReceipt(val taskId: String)

data class BackendTaskRequest(
    val id: String,
    val trigger: TaskTrigger,
    val workerKey: String,
    val inputJson: String? = null,
    val constraints: Constraints = Constraints(),
    val tags: Set<String> = emptySet(),
    val deadlineEpochMillis: Long? = null,
    val policy: ExistingPolicy = ExistingPolicy.REPLACE,
    /**
     * Whether this work may be started again from the beginning after an interrupted execution.
     *
     * The default matches [TaskRequest.isIdempotent]: work that cannot be repeated safely - a
     * payment, a sent message - declares `false`, and a backend that recovers work after a
     * process death reports it as interrupted instead of replaying it blindly.
     */
    val isIdempotent: Boolean = true
)

/** Sequential steps, each containing one or more workers that can run in parallel. */
data class BackendChainRequest(
    val id: String,
    val steps: List<List<TaskRequest>>,
    val policy: ExistingPolicy = ExistingPolicy.REPLACE
)

/** Filters are ANDed across axes, ORed within an axis. Empty axes impose no filter. */
data class BackendTaskQuery(
    val tags: Set<String> = emptySet(),
    val workerKeys: Set<String> = emptySet(),
    val states: Set<TaskState.Kind> = emptySet()
)

/** A zero-based attempt number. The backend owns retry policy and scheduling. */
data class BackendExecutionRequest(
    val taskId: String,
    val workerKey: String,
    val inputJson: String? = null,
    val attempt: Int = 0,
    val progressListener: ProgressListener? = null
)
