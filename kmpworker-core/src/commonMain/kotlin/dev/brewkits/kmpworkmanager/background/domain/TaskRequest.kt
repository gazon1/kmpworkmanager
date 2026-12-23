package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.serialization.Serializable

/**
 * A TaskRequest represents a single unit of work to be scheduled.
 *
 * @property workerClassName The class name of the worker to execute.
 * @property inputJson Optional JSON string passed to the worker's `doWork()` call.
 * @property constraints Optional per-step constraints. If null, the chain-level constraints apply.
 * @property priority Execution priority relative to other tasks in the queue.
 * @property isIdempotent Whether this task can be safely retried from the beginning after a crash.
 *   Set to `false` for tasks with irreversible side-effects (e.g. payment, email send).
 *   Backends supporting recovery must account for this when deciding whether to restart work.
 * @property tags A set of user-defined labels for group cancellation.
 *   Use the TAG_CANCELLATION operation to cancel all tasks carrying a given tag
 *   regardless of worker class. Tags are independent of `workerClassName` — you can mix
 *   workers of different types under the same business-context tag.
 *   ```kotlin
 *   // Enqueue tasks tagged with a user session
 *   TaskRequest("SyncWorker", tags = setOf("user-123", "background-sync"))
 *   TaskRequest("UploadWorker", tags = setOf("user-123"))
 *
 *   // Cancel everything for that user in one call:
 *   runtime.operations.cancelByTag("user-123")
 *   ```
 * @property deadlineMs Optional Unix epoch millisecond deadline. If the task has not started
 *   by this time, it is silently skipped with status `SKIPPED` instead of executing.
 *   Useful for time-sensitive operations (push notification sync, pre-flight checks) that
 *   produce stale data if they run too late.
 *   - `null` (default) — no deadline constraint.
 *   - Affects both standalone tasks and chain steps.
 * @property mergeOutputFromPreviousStep When `true`, the `JsonObject` output from the
 *   immediately preceding step's `WorkerResult.Success.data` is merged into this task's
 *   `inputJson` before `doWork()` is called. Merged fields from the previous step
 *   **overwrite** same-key fields in the original `inputJson`.
 *   For example, when the backend supports chains and output merging:
 *   ```kotlin
 *   BackendChainRequest("pipeline", listOf(
 *       listOf(TaskRequest("DownloadWorker")),
 *       listOf(TaskRequest("ValidateWorker", mergeOutputFromPreviousStep = true)),
 *       listOf(TaskRequest("UploadWorker", mergeOutputFromPreviousStep = true))
 *   ))
 *   ```
 *   Default: `false` — opt-in to preserve backward compatibility.
 */
@Serializable
data class TaskRequest(
    val workerClassName: String,
    val inputJson: String? = null,
    val constraints: Constraints? = null,
    val priority: TaskPriority = TaskPriority.NORMAL,
    val isIdempotent: Boolean = true,
    val tags: Set<String> = emptySet(),
    val deadlineMs: Long? = null,
    val mergeOutputFromPreviousStep: Boolean = false
) {
    init {
        tags.forEach { validateTaskTag(it) }
    }
}

/**
 * Rejects tags outside the SPI v1 tag format.
 *
 * Validation lives at the API boundary on purpose: a tag that survives scheduling but
 * cannot be matched later would make group cancellation silently
 * fail to cancel — the worst possible failure mode for a cancellation API. Failing at
 * enqueue time turns that into an immediate, obvious programming error.
 *
 * Rules, and why each exists:
 * - **Non-blank** — a blank tag matches nothing and is always a bug.
 * - **No commas** — tags must round-trip through comma-separated storage.
 * - **Max 100 chars** — bounds the size of tag metadata.
 *
 * @throws IllegalArgumentException if [tag] violates any rule.
 */
internal fun validateTaskTag(tag: String) {
    require(tag.isNotBlank()) { "Task tag must not be blank." }
    require(',' !in tag) {
        "Task tag must not contain a comma (got: '$tag'). An embedded comma would split the tag during serialization."
    }
    require(tag.length <= MAX_TASK_TAG_LENGTH) {
        "Task tag must be at most $MAX_TASK_TAG_LENGTH characters (got ${tag.length}: '${tag.take(30)}…')."
    }
}

/** Maximum length of a single task tag. See [validateTaskTag]. */
internal const val MAX_TASK_TAG_LENGTH = 100
