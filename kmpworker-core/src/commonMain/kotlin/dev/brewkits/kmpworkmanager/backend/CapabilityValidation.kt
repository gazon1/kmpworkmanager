package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ALLOW_WHILE_IDLE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.BATTERY_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CHARGING_CONSTRAINT
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CONTENT_URI
import dev.brewkits.kmpworkmanager.backend.BackendCapability.DEVICE_IDLE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.EXACT_TIME
import dev.brewkits.kmpworkmanager.backend.BackendCapability.NETWORK_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ONE_TIME
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERIODIC
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERIODIC_FLEX
import dev.brewkits.kmpworkmanager.backend.BackendCapability.STORAGE_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_CHAINS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_DEADLINE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_TAGS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.UNMETERED_NETWORK_CONSTRAINT
import dev.brewkits.kmpworkmanager.backend.BackendCapability.WINDOWED

@InternalKmpWorkManagerApi
fun BackendTaskRequest.requiredCapabilities(): Set<BackendCapability> = buildSet {
    add(when (trigger) {
        is TaskTrigger.OneTime -> ONE_TIME
        is TaskTrigger.Periodic -> PERIODIC
        is TaskTrigger.Exact -> EXACT_TIME
        is TaskTrigger.Windowed -> WINDOWED
        is TaskTrigger.ContentUri -> CONTENT_URI
    })
    if (trigger is TaskTrigger.Periodic && trigger.flexMs != null) add(PERIODIC_FLEX)
    addAll(constraints.requiredCapabilities())
    if (tags.isNotEmpty()) add(TASK_TAGS)
    if (deadlineEpochMillis != null) add(TASK_DEADLINE)
}

@InternalKmpWorkManagerApi
fun Constraints.requiredCapabilities(): Set<BackendCapability> = buildSet {
    if (requiresNetwork) add(NETWORK_CONSTRAINTS)
    if (requiresUnmeteredNetwork) add(UNMETERED_NETWORK_CONSTRAINT)
    if (requiresCharging) add(CHARGING_CONSTRAINT)
    if (allowWhileIdle) add(ALLOW_WHILE_IDLE)
    if (SystemConstraint.DEVICE_IDLE in systemConstraints) add(DEVICE_IDLE)
    if (SystemConstraint.ALLOW_LOW_BATTERY in systemConstraints ||
        SystemConstraint.REQUIRE_BATTERY_NOT_LOW in systemConstraints
    ) {
        add(BATTERY_CONSTRAINTS)
    }
    if (SystemConstraint.ALLOW_LOW_STORAGE in systemConstraints) add(STORAGE_CONSTRAINTS)
}

@InternalKmpWorkManagerApi
fun BackendChainRequest.requiredCapabilities(): Set<BackendCapability> = buildSet {
    add(TASK_CHAINS)
    for (task in steps.flatten()) {
        addAll(task.constraints?.requiredCapabilities().orEmpty())
        if (task.tags.isNotEmpty()) add(TASK_TAGS)
        if (task.deadlineMs != null) add(TASK_DEADLINE)
    }
}

@InternalKmpWorkManagerApi
fun validateChainRequest(request: BackendChainRequest): BackendResult.Rejected? {
    if (request.id.isBlank() || request.steps.isEmpty() || request.steps.any { it.isEmpty() }) {
        return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Chain must have an id and non-empty steps")
    }
    if (request.steps.flatten().any { it.workerClassName.isBlank() }) {
        return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Chain worker keys must not be blank")
    }
    return null
}
