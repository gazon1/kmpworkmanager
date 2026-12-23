package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.serialization.Serializable

/**
 * A persisted record of a task or chain-step execution. Backends decide record
 * granularity and retention; use the chain identifier to group related records.
 */
@Serializable
data class ExecutionRecord(
    /** Unique ID for this record (UUID). */
    val id: String,
    /** Identifier of the associated chain. */
    val chainId: String,
    /** Execution outcome. */
    val status: ExecutionStatus,
    /** Unix epoch ms when execution started. */
    val startedAtMs: Long,
    /** Unix epoch ms when execution ended. */
    val endedAtMs: Long,
    /** `endedAtMs - startedAtMs` in milliseconds. */
    val durationMs: Long,
    /** Total number of steps defined in the chain. */
    val totalSteps: Int,
    /** Number of steps that completed successfully before this record was written. */
    val completedSteps: Int,
    /** 0-based index of the step that caused failure, or null on success/skip. */
    val failedStep: Int? = null,
    /** Error message from the failing step, or null on success. */
    val errorMessage: String? = null,
    /** Chain retry count at the time this record was written. */
    val retryCount: Int = 0,
    /** Backend platform identifier. */
    val platform: String,
    /** All worker class names in the chain, in step order (flattened). */
    val workerClassNames: List<String> = emptyList()
)

/**
 * Outcome of a chain execution.
 *
 * - **SUCCESS** — all steps completed successfully.
 * - **FAILURE** — a step failed; chain is re-queued for retry.
 * - **ABANDONED** — a step failed and max retries were exhausted, or the chain contained
 *   non-idempotent tasks after a corrupt-progress self-heal.
 * - **SKIPPED** — chain was discarded before execution (REPLACE policy or deadline exceeded).
 * - **TIMEOUT** — chain timed out within its execution window; re-queued for continuation.
 */
@Serializable
enum class ExecutionStatus {
    SUCCESS, FAILURE, ABANDONED, SKIPPED, TIMEOUT
}
