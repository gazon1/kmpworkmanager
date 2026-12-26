package dev.brewkits.kmpworkmanager.durable.room

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The versioned, engine-independent payload of one durable work item.
 *
 * The wire format is the exact format the db-scheduler-backed JVM durable backend has shipped
 * since v4.0.0: moving a database from the legacy store to the Room engine therefore decodes
 * every persisted registration without a rewrite, and the migration test proves it.
 */
@Serializable
data class DurableWorkPayload(
    val schemaVersion: Int = DurablePayloadCodec.CURRENT_SCHEMA_VERSION,
    val workId: String,
    val workerKey: String,
    val inputJson: String? = null,
    val isIdempotent: Boolean = true,
    val trigger: DurableTrigger,
    val retryPolicy: DurableRetryPolicy = DurableRetryPolicy(),
    val tags: List<String> = emptyList(),
    val deadlineEpochMillis: Long? = null,
    val policy: String = "REPLACE",
    val attempt: Int = 0,
    val nextAttemptAtEpochMillis: Long? = null,
    val chainSteps: List<List<DurableChainStep>> = emptyList(),
    val completedStepIndex: Int = 0,
    val missedRunPolicy: DurableMissedRunPolicy = DurableMissedRunPolicy(),
    val anchorEpochMillis: Long? = null,
    val createdAtEpochMillis: Long = 0L,
    val updatedAtEpochMillis: Long = 0L
) {
    fun isPeriodic(): Boolean = trigger is DurableTrigger.Periodic

    fun intervalMillis(): Long? = (trigger as? DurableTrigger.Periodic)?.intervalMs
}

@Serializable
sealed interface DurableTrigger {
    @Serializable
    @SerialName("one-time")
    data class OneTime(val delayMs: Long) : DurableTrigger

    @Serializable
    @SerialName("exact")
    data class Exact(val atEpochMillis: Long) : DurableTrigger

    @Serializable
    @SerialName("periodic")
    data class Periodic(
        val intervalMs: Long,
        val flexMs: Long? = null,
        val initialDelayMs: Long = 0,
        val runImmediately: Boolean = true
    ) : DurableTrigger
}

@Serializable
data class DurableRetryPolicy(
    val maxRetries: Int = -1,
    val backoffPolicy: String = "EXPONENTIAL",
    val backoffDelayMs: Long = 30_000L
)

@Serializable
data class DurableChainStep(
    val workerKey: String,
    val inputJson: String? = null,
    val deadlineEpochMillis: Long? = null,
    val mergeOutputFromPreviousStep: Boolean = false,
    val isIdempotent: Boolean = true,
    val retryPolicy: DurableRetryPolicy = DurableRetryPolicy()
)

@Serializable
data class DurableMissedRunPolicy(
    val kind: String = MissedRunPolicy.Kind.SKIP.name,
    val maxOccurrences: Int = 1,
    val maxAgeMillis: Long? = null
)
