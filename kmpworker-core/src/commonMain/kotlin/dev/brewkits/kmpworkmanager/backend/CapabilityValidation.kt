package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ALLOW_WHILE_IDLE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.BATTERY_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CHARGING_CONSTRAINT
import dev.brewkits.kmpworkmanager.backend.BackendCapability.CONTENT_URI
import dev.brewkits.kmpworkmanager.backend.BackendCapability.DEVICE_IDLE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.EXACT_TIME
import dev.brewkits.kmpworkmanager.backend.BackendCapability.FOLLOW_UP_SCHEDULING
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
    // The one-follow-up policy needs a backend that can hold a follow-up slot per identity.
    // A backend that cannot refuses the policy explicitly instead of quietly downgrading it
    // to KEEP, which would silently drop the request the caller made.
    if (policy == ExistingPolicy.QUEUE_ONE_FOLLOW_UP) add(FOLLOW_UP_SCHEDULING)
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
fun validateChainPolicy(policy: ExistingPolicy): BackendResult.Rejected? =
    if (policy == ExistingPolicy.QUEUE_ONE_FOLLOW_UP) {
        BackendResult.Rejected(
            RejectionReason.INVALID_REQUEST,
            "QUEUE_ONE_FOLLOW_UP applies only to standalone tasks"
        )
    } else null

@InternalKmpWorkManagerApi
fun validateChainRequest(request: BackendChainRequest): BackendResult.Rejected? {
    validateChainPolicy(request.policy)?.let { return it }
    if (request.id.isBlank() || request.steps.isEmpty() || request.steps.any { it.isEmpty() }) {
        return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Chain must have an id and non-empty steps")
    }
    if (request.steps.flatten().any { it.workerClassName.isBlank() }) {
        return BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "Chain worker keys must not be blank")
    }
    return null
}

/**
 * Capability-free contradictions of a request: combinations that no backend can honour
 * because the request itself is self-contradictory.
 *
 * These are rejected before the backend is called, so an unsupported combination is never
 * silently downgraded to a partially honoured request:
 * - a deadline on periodic work: a periodic task runs indefinitely by design, so a
 *   one-shot deadline has no meaning and would be dropped by every backend;
 * - a deadline that already passed: the task can never start, so the runtime rejects it
 *   explicitly instead of letting the backend accept work that is guaranteed to be skipped.
 *
 * Backend-specific combination limits (for example an exact alarm that cannot carry
 * WorkManager constraints) stay with the backend: it returns
 * [BackendResult.Unsupported] and the runtime preserves that result.
 */
@InternalKmpWorkManagerApi
fun BackendTaskRequest.unsupportedCombination(): BackendResult.Unsupported? = when {
    trigger is TaskTrigger.Periodic && deadlineEpochMillis != null ->
        BackendResult.Unsupported(
            TASK_DEADLINE,
            "Periodic work does not support a deadline: the task repeats indefinitely"
        )
    else -> null
}

/** Rejects a request whose deadline already passed: it can never start. */
@InternalKmpWorkManagerApi
fun BackendTaskRequest.expiredDeadline(): BackendResult.Rejected? {
    val deadline = deadlineEpochMillis ?: return null
    return if (deadline <= currentTimeMillis()) {
        BackendResult.Rejected(
            RejectionReason.DEADLINE_ALREADY_PASSED,
            "Deadline $deadline is in the past"
        )
    } else {
        null
    }
}
