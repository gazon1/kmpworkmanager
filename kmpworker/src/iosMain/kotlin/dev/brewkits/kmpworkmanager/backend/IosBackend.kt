package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.backend.BackendCapability.BATTERY_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CHAIN_PROGRESS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CHARGING_CONSTRAINT
import dev.brewkits.kmpworkmanager.backend.BackendCapability.EXECUTION_HISTORY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.NETWORK_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ONE_TIME
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERIODIC
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERSISTENT_SCHEDULE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PROCESS_DEATH_RECOVERY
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
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger

internal val iosBackendCapabilities = BackendCapabilities(setOf(
    CapabilitySupport(ONE_TIME, Guarantee.BEST_EFFORT, "Opportunistic BGTaskScheduler wakeup"),
    CapabilitySupport(PERIODIC, Guarantee.BEST_EFFORT, "Persisted anchor and opportunistic resubmission"),
    CapabilitySupport(WINDOWED, Guarantee.BEST_EFFORT, "Earliest wakeup and skip stale work at dispatch"),
    CapabilitySupport(
        NETWORK_CONSTRAINTS, Guarantee.BEST_EFFORT,
        "Heavy standalone BGProcessingTask requests; dynamic batch uses aggregate constraints"
    ),
    CapabilitySupport(
        UNMETERED_NETWORK_CONSTRAINT, Guarantee.BEST_EFFORT,
        "Dispatch-time cellular check; periodic dedicated identifiers may lack a guard"
    ),
    CapabilitySupport(
        CHARGING_CONSTRAINT, Guarantee.BEST_EFFORT,
        "Heavy standalone requests and standalone guard if host enables battery monitoring"
    ),
    CapabilitySupport(
        BATTERY_CONSTRAINTS, Guarantee.BEST_EFFORT,
        "Low Power Mode check for non-periodic tasks and chains"
    ),
    CapabilitySupport(TASK_TAGS, Guarantee.GUARANTEED, "Persisted metadata for standalone and chain steps"),
    CapabilitySupport(
        TASK_DEADLINE, Guarantee.BEST_EFFORT,
        "Dynamic one-time tasks and chain dispatch-time deadline"
    ),
    CapabilitySupport(
        TASK_CANCELLATION, Guarantee.BEST_EFFORT,
        "Pending standalone tasks and notifications; running standalone work may finish"
    ),
    CapabilitySupport(
        TAG_CANCELLATION, Guarantee.BEST_EFFORT,
        "Standalone metadata and chain definitions, including running chains"
    ),
    CapabilitySupport(
        WORKER_TYPE_CANCELLATION, Guarantee.BEST_EFFORT,
        "Standalone metadata and chain definitions, including running chains"
    ),
    CapabilitySupport(
        TASK_STATE_OBSERVATION, Guarantee.BEST_EFFORT,
        "Persisted metadata/history and inferred Running; polling, not OS-native"
    ),
    CapabilitySupport(
        TASK_QUERY, Guarantee.BEST_EFFORT,
        "Persisted metadata/history with inferred state and bounded retention"
    ),
    CapabilitySupport(
        EXECUTION_HISTORY, Guarantee.BEST_EFFORT,
        "Locally persisted execution history, subject to retention and I/O"
    ),
    CapabilitySupport(
        TASK_CHAINS, Guarantee.BEST_EFFORT,
        "Persisted queue and custom chain executor; wakeup is opportunistic"
    ),
    CapabilitySupport(
        CHAIN_PROGRESS, Guarantee.BEST_EFFORT,
        "Flush of library-owned buffered chain progress"
    ),
    CapabilitySupport(PERSISTENT_SCHEDULE, Guarantee.BEST_EFFORT, "File-backed metadata and queues"),
    CapabilitySupport(
        PROCESS_DEATH_RECOVERY, Guarantee.BEST_EFFORT,
        "Persisted queue recovered when the OS relaunches the app"
    )
))

internal fun iosTaskLimitation(
    request: BackendTaskRequest, dedicatedIdentifier: Boolean = false
): BackendResult.Unsupported? {
    if (dedicatedIdentifier && request.deadlineEpochMillis != null) {
        return BackendResult.Unsupported(
            TASK_DEADLINE, "Dedicated BGTask identifiers only enforce the Windowed trigger's latest time"
        )
    }
    val required = request.constraints.requiredCapabilities()
    val unsupported = when {
        request.trigger is TaskTrigger.Periodic -> required.firstOrNull {
            it == BATTERY_CONSTRAINTS || it == UNMETERED_NETWORK_CONSTRAINT ||
                (it == CHARGING_CONSTRAINT && !request.constraints.isHeavyTask) ||
                (it == NETWORK_CONSTRAINTS && !request.constraints.isHeavyTask)
        }
        !request.constraints.isHeavyTask && NETWORK_CONSTRAINTS in required -> NETWORK_CONSTRAINTS
        else -> null
    }
    return unsupported?.let { BackendResult.Unsupported(it, "Constraint is unavailable on this iOS scheduling path") }
}

internal fun iosChainLimitation(request: BackendChainRequest): BackendResult.Unsupported? =
    request.requiredCapabilities().firstOrNull { it == CHARGING_CONSTRAINT || it == NETWORK_CONSTRAINTS }
        ?.let { BackendResult.Unsupported(it, "iOS chain steps have no network connectivity or charging guard") }
