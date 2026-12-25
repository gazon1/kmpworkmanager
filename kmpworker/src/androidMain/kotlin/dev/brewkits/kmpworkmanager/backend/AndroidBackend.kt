package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ALLOW_WHILE_IDLE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.BATTERY_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.BOOT_RECOVERY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CHARGING_CONSTRAINT
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CONTENT_URI
import dev.brewkits.kmpworkmanager.backend.BackendCapability.EXACT_TIME
import dev.brewkits.kmpworkmanager.backend.BackendCapability.EXECUTION_OUTCOME_OBSERVATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.FOLLOW_UP_SCHEDULING
import dev.brewkits.kmpworkmanager.backend.BackendCapability.IMMEDIATE_EXECUTION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.EXECUTION_HISTORY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.NETWORK_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ONE_TIME
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERIODIC
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERIODIC_FLEX
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERSISTENT_SCHEDULE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PROCESS_DEATH_RECOVERY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.STORAGE_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TAG_CANCELLATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_CANCELLATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_CHAINS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_DEADLINE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_QUERY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_STATE_OBSERVATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_TAGS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.UNMETERED_NETWORK_CONSTRAINT
import dev.brewkits.kmpworkmanager.backend.BackendCapability.WINDOWED
import dev.brewkits.kmpworkmanager.backend.BackendCapability.WORKER_TYPE_CANCELLATION

internal const val EXACT_FOLLOW_UP_UNSUPPORTED = "QUEUE_ONE_FOLLOW_UP is not supported for exact alarms"

internal val androidBackendCapabilities = BackendCapabilities(setOf(
    CapabilitySupport(ONE_TIME, Guarantee.BEST_EFFORT, "WorkManager controls execution timing"),
    CapabilitySupport(PERIODIC, Guarantee.BEST_EFFORT, "WorkManager controls execution timing"),
    CapabilitySupport(
        EXACT_TIME, Guarantee.BEST_EFFORT,
        "AlarmManager exact alarm permission and OS policy apply"
    ),
    CapabilitySupport(WINDOWED, Guarantee.BEST_EFFORT, "Earliest delay and execution-time deadline"),
    CapabilitySupport(CONTENT_URI, Guarantee.BEST_EFFORT, "WorkManager content URI trigger"),
    CapabilitySupport(PERIODIC_FLEX, Guarantee.BEST_EFFORT, "WorkManager clamps flex to OS limits"),
    CapabilitySupport(ALLOW_WHILE_IDLE, Guarantee.BEST_EFFORT, "AlarmManager exact alarms only"),
    CapabilitySupport(BATTERY_CONSTRAINTS, Guarantee.GUARANTEED, "WorkManager requests only"),
    CapabilitySupport(
        STORAGE_CONSTRAINTS, Guarantee.GUARANTEED,
        "WorkManager allows low storage when requested"
    ),
    CapabilitySupport(NETWORK_CONSTRAINTS, Guarantee.GUARANTEED, "WorkManager requests only"),
    CapabilitySupport(UNMETERED_NETWORK_CONSTRAINT, Guarantee.GUARANTEED, "WorkManager requests only"),
    CapabilitySupport(CHARGING_CONSTRAINT, Guarantee.GUARANTEED, "WorkManager requests only"),
    CapabilitySupport(TASK_TAGS, Guarantee.GUARANTEED, "WorkManager requests only"),
    CapabilitySupport(
        TASK_DEADLINE, Guarantee.BEST_EFFORT,
        "One-time WorkManager tasks and chain steps only"
    ),
    CapabilitySupport(TASK_CANCELLATION, Guarantee.BEST_EFFORT, "WorkManager and pending exact alarms"),
    CapabilitySupport(TAG_CANCELLATION, Guarantee.BEST_EFFORT, "WorkManager tasks only"),
    CapabilitySupport(WORKER_TYPE_CANCELLATION, Guarantee.BEST_EFFORT, "WorkManager tasks only"),
    CapabilitySupport(
        TASK_STATE_OBSERVATION, Guarantee.GUARANTEED,
        "Native WorkManager state within its retention; excludes exact alarms"
    ),
    CapabilitySupport(
        TASK_QUERY, Guarantee.GUARANTEED,
        "Native WorkManager records within its retention; excludes exact alarms"
    ),
    CapabilitySupport(
        EXECUTION_HISTORY, Guarantee.BEST_EFFORT,
        "Local history recorded by library workers, subject to retention and I/O"
    ),
    CapabilitySupport(TASK_CHAINS, Guarantee.BEST_EFFORT, "WorkManager continuations"),
    CapabilitySupport(PERSISTENT_SCHEDULE, Guarantee.BEST_EFFORT, "WorkManager database and AlarmStore"),
    CapabilitySupport(
        PROCESS_DEATH_RECOVERY, Guarantee.BEST_EFFORT,
        "WorkManager/AlarmManager under OS policy"
    ),
    CapabilitySupport(
        BOOT_RECOVERY, Guarantee.BEST_EFFORT,
        "WorkManager and AlarmBootReceiver with required manifest/permissions"
    ),
    CapabilitySupport(
        IMMEDIATE_EXECUTION, Guarantee.BEST_EFFORT,
        "A registered task can be started now; the library keeps the exclusion slot itself"
    ),
    CapabilitySupport(
        EXECUTION_OUTCOME_OBSERVATION, Guarantee.BEST_EFFORT,
        "The outcome of an execution of this process, or of one WorkManager still knows"
    ),
    CapabilitySupport(
        FOLLOW_UP_SCHEDULING, Guarantee.GUARANTEED,
        "Standalone WorkManager tasks can retain one follow-up per identity, started only after " +
            "the running execution has physically exited"
    )
))

internal fun androidTaskLimitation(request: BackendTaskRequest): BackendResult.Unsupported? {
    if (request.trigger !is TaskTrigger.Exact) {
        return if (request.constraints.allowWhileIdle) {
            BackendResult.Unsupported(ALLOW_WHILE_IDLE, "Only exact alarms support allowWhileIdle")
        } else null
    }
    if (request.policy == ExistingPolicy.QUEUE_ONE_FOLLOW_UP) {
        return BackendResult.Unsupported(FOLLOW_UP_SCHEDULING, EXACT_FOLLOW_UP_UNSUPPORTED)
    }
    val unsupported = (request.requiredCapabilities() - setOf(EXACT_TIME, ALLOW_WHILE_IDLE)).firstOrNull()
        ?: return null
    return BackendResult.Unsupported(unsupported, "Exact alarms bypass WorkManager constraints, tags and deadlines")
}

internal fun androidChainLimitation(request: BackendChainRequest): BackendResult.Unsupported? =
    if (ALLOW_WHILE_IDLE in request.requiredCapabilities()) {
        BackendResult.Unsupported(ALLOW_WHILE_IDLE, "Only exact alarms support allowWhileIdle")
    } else null
