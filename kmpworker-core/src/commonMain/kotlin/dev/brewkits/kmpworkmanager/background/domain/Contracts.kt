package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.serialization.Serializable

/**
 * Defines when a task becomes eligible to execute. Support and timing guarantees
 * depend on the backend's advertised capabilities.
 */
sealed interface TaskTrigger {

    /**
     * Requests execution at the specified epoch time when the backend supports exact-time scheduling.
     */
    data class Exact(val atEpochMillis: Long) : TaskTrigger

    /**
     * Triggers within a time window.
     */
    data class Windowed(val earliest: Long, val latest: Long) : TaskTrigger {
        init {
            require(latest >= earliest) {
                "latest ($latest) must be >= earliest ($earliest). An inverted window is " +
                    "unschedulable: callers that default a task's deadlineMs to `latest` would " +
                    "produce a deadline earlier than the task's own earliest allowed start, so " +
                    "the task would always be skipped as deadline-exceeded before it could ever run."
            }
        }
    }

    /**
     * Triggers periodically at regular intervals.
     *
     * @param intervalMs The interval between task executions, in milliseconds.
     * @param flexMs The optional flex window for the execution, in milliseconds.
     * @param initialDelayMs The delay before the very first execution, in milliseconds.
     * @param runImmediately Whether to run the task immediately on first schedule.
     *   When `false` and [initialDelayMs] is 0, the first execution is deferred by one full
     *   [intervalMs]. This eliminates the common workaround of setting
     *   `initialDelayMs = intervalMs` just to prevent an immediate first run.
     *   When false, [initialDelayMs] must be zero to avoid ambiguous delays.
     */
    data class Periodic(
        val intervalMs: Long,
        val flexMs: Long? = null,
        val initialDelayMs: Long = 0,
        val runImmediately: Boolean = true
    ) : TaskTrigger {
        companion object {
            // SPI v1 minimum periodic interval.
            const val MIN_INTERVAL_MS = 15 * 60 * 1000L
        }

        init {
            require(intervalMs >= MIN_INTERVAL_MS) {
                "intervalMs must be >= ${MIN_INTERVAL_MS}ms (15 minutes). " +
                "Shorter intervals are outside the SPI v1 contract."
            }
            require(runImmediately || initialDelayMs == 0L) {
                "Ambiguous: runImmediately=false has no effect when initialDelayMs=${initialDelayMs}ms " +
                    "is already set. Use one or the other."
            }
        }
    }

    /**
     * Triggers once after an optional initial delay.
     */
    data class OneTime(val initialDelayMs: Long = 0) : TaskTrigger

    /**
     * Triggers when a content URI changes. Requires the CONTENT_URI capability.
     */
    data class ContentUri(
        val uriString: String,
        val triggerForDescendants: Boolean = false
    ) : TaskTrigger
}

/**
 * System-level constraints for task execution.
 */
@Serializable
enum class SystemConstraint {
    ALLOW_LOW_STORAGE,
    ALLOW_LOW_BATTERY,
    REQUIRE_BATTERY_NOT_LOW,
    DEVICE_IDLE
}

/**
 * Defines the constraints under which a background task can run.
 *
 * @property maxRetries Hard ceiling on retry attempts for a failing task. `maxRetries = N`
 *   allows at most `N + 1` total runs (1 initial + N retries); the scheduler stops
 *   rescheduling once the run-attempt count reaches `N`. Caps both the legacy
 *   `WorkerResult.Failure(shouldRetry = true)` path and a `WorkerResult.Retry` that carries no
 *   explicit `attemptCap` (a per-result `attemptCap` always takes precedence).
 *   - **Applies to one-time and chained tasks only.** Periodic tasks ignore it: a periodic
 *     task runs indefinitely by design, so a total-run ceiling is meaningless.
 *   - `-1` (default) uses the backend's default retry policy.
 *   - Explicit non-negative values specify the retry ceiling.
 * Constraint support is determined by the backend's capabilities.
 */
@Serializable
data class Constraints(
    val requiresNetwork: Boolean = false,
    val requiresUnmeteredNetwork: Boolean = false,
    val requiresCharging: Boolean = false,
    val allowWhileIdle: Boolean = false,
    val qos: Qos = Qos.Background,
    val isHeavyTask: Boolean = false,
    val backoffPolicy: BackoffPolicy = BackoffPolicy.EXPONENTIAL,
    val backoffDelayMs: Long = 30_000,
    val maxRetries: Int = -1,
    val systemConstraints: Set<SystemConstraint> = emptySet(),
    val extras: Map<String, String> = emptyMap()
)

/**
 * Backoff policy for task retry behavior.
 */
enum class BackoffPolicy {
    LINEAR,
    EXPONENTIAL
}

/**
 * Quality of Service (QoS) enumeration for task priority.
 */
enum class Qos {
    Utility,
    Background,
    UserInitiated,
    UserInteractive
}

/**
 * Policy for handling a new task when one with the same ID already exists.
 *
 * - [KEEP]: Retain the existing task and its persisted input. The new request is discarded.
 * - [REPLACE]: The existing task is cancelled and replaced with the new request.
 *   For periodic tasks, this **resets the interval timer** (the next run is scheduled
 *   from `now + initialDelay`, not from the original anchor time).
 * - [UPDATE]: The existing periodic task's constraints and input are updated **without**
 *   resetting the interval timer. The next execution time is preserved. Ignored for
 *   one-time tasks (treated as [REPLACE]).
 * - [QUEUE_ONE_FOLLOW_UP]: The request does not replace anything. If no work of that identity
 *   is active, the request is enqueued normally. If an execution of that identity is running,
 *   exactly **one** follow-up execution is retained: it starts after the running execution has
 *   physically exited and never runs next to it. Every further request that arrives while
 *   that follow-up is pending is coalesced into it - the backlog never grows beyond one.
 *   A request that arrives while the work is still *pending* (armed, not started) is coalesced
 *   into the pending execution: the payload of the first registration wins. The recurring
 *   schedule is never reset by a follow-up.
 */
enum class ExistingPolicy {
    KEEP,
    REPLACE,
    UPDATE,

    /**
     * Keeps the work that is already running and retains exactly one follow-up execution.
     *
     * The policy exists for event-driven work: "something happened, run once more when the
     * current run is over". Repeated events during one run do not pile up - they all end up
     * in the same single follow-up.
     *
     * The follow-up carries the payload of the request that **created** it. A request that
     * arrives while a follow-up is already pending is coalesced into that follow-up and does
     * not change its payload. This rule is deterministic and identical on every backend.
     */
    QUEUE_ONE_FOLLOW_UP
}
