package dev.brewkits.kmpworkmanager.spike.room

import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy

data class WorkRegistration(
    val id: String,
    val workerKey: String,
    val payloadJson: String = "{}",
    val payloadVersion: Int = 1,
    val triggerKind: String = "ONE_TIME",
    val triggerMs: Long = 0L,
    val initialDueAtMs: Long,
    val isIdempotent: Boolean = true,
    val maxRetries: Int = 0,
    val policy: ExistingPolicy = ExistingPolicy.REPLACE,
)

enum class RegistrationOutcome { CREATED, KEPT, REPLACED, UPDATED }

data class RegistrationReceipt(
    val taskId: String,
    val outcome: RegistrationOutcome,
)

enum class TaskStatus { PENDING, CLAIMED }

data class SchedulerRow(
    val workId: String,
    val workerKey: String,
    val payloadJson: String,
    val payloadVersion: Int,
    val triggerKind: String,
    val triggerMs: Long,
    val isIdempotent: Boolean,
    val maxRetries: Int,
    val attempt: Int,
    val dueAtMs: Long,
    val status: TaskStatus,
    val claimOwner: String?,
    val leaseExpiresAtMs: Long?,
    val version: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastError: String?,
)

enum class MetaState { ENQUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED, INTERRUPTED }

data class WorkMetadata(
    val workId: String,
    val workerKey: String,
    val state: MetaState,
    val attempt: Int,
    val maxRetries: Int,
    val nextAttemptAtMs: Long?,
    val isIdempotent: Boolean,
    val payloadVersion: Int,
    val updatedAtMs: Long,
    val terminalReason: String?,
)

/** A claimed task returned after the Room transaction has committed; no connection is held. */
data class ClaimedWork(
    val workId: String,
    val workerKey: String,
    val payloadJson: String,
    val payloadVersion: Int,
    val triggerKind: String,
    val triggerMs: Long,
    val attempt: Int,
    val maxRetries: Int,
    val isIdempotent: Boolean,
    val owner: String,
    val version: Long,
    val leaseExpiresAtMs: Long,
    val claimedAtMs: Long,
)

data class RecoveryReport(
    val expiredFound: Int,
    val replayed: Int,
    val interrupted: Int,
    val skipped: Int,
)

data class SchedulerSchemaState(
    val version: Int,
    val schedulerTables: List<String>,
    val schedulerIndexes: List<String>,
)
