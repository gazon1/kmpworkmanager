package dev.brewkits.kmpworkmanager.jvm.durable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The versioned, engine-independent payload of one durable work item.
 *
 * ## What this is
 *
 * The bytes that reach the database are **versioned JSON** produced by [DurablePayloadCodec].
 * Nothing else is ever persisted: no Java object graph, no Kotlin object graph, no lambda, no
 * worker instance, no factory, no coroutine and no scope. A payload that was written by an older
 * release of this library can be read by a newer one as long as the schema version matches, and
 * a payload of an unknown version is reported instead of being guessed.
 *
 * ## What this is not
 *
 * It is not a db-scheduler payload. The scheduler engine has its own row format, its own task
 * names and its own bookkeeping; the adapter translates between the two and keeps the engine
 * specifics on its side of the fence. The identity of a work item here is the **work id** - not
 * a scheduler task name, not a row id.
 */
@Serializable
data class DurableWorkPayload(
    /** The version of this payload format. See [DurablePayloadCodec.CURRENT_SCHEMA_VERSION]. */
    val schemaVersion: Int = DurablePayloadCodec.CURRENT_SCHEMA_VERSION,
    /** The stable work id. One id is one registration, whatever the trigger kind is. */
    val workId: String,
    /** The worker key the runtime resolves the worker by. */
    val workerKey: String,
    /** The opaque worker input, exactly as the caller provided it. */
    val inputJson: String? = null,
    /**
     * Whether the work may be started again from the beginning after an interrupted execution.
     *
     * Non-idempotent work is never replayed blindly after a process death: the recovery reports
     * it as interrupted instead of running it again.
     */
    val isIdempotent: Boolean = true,
    /** The trigger the work was registered with. */
    val trigger: DurableTrigger,
    /** The retry policy of the work. The scheduler's own retry policy is neutralised. */
    val retryPolicy: DurableRetryPolicy = DurableRetryPolicy(),
    /** The tags of the work item. They are also indexed in the metadata table. */
    val tags: List<String> = emptyList(),
    /** The deadline of the work, in epoch millis. Work that is past it is skipped, not failed. */
    val deadlineEpochMillis: Long? = null,
    /** The existing-work policy the registration was created with. */
    val policy: String = "REPLACE",
    /** The 0-based attempt counter. It survives a restart. */
    val attempt: Int = 0,
    /** When the next attempt may start, in epoch millis. It survives a restart. */
    val nextAttemptAtEpochMillis: Long? = null,
    /** The chain steps, when the work item is a chain. Empty for a single task. */
    val chainSteps: List<List<DurableChainStep>> = emptyList(),
    /**
     * The index of the first chain step that has not completed yet.
     *
     * The chain checkpoint: a chain that is recovered after a process death continues at this
     * step instead of running the whole chain again.
     */
    val completedStepIndex: Int = 0,
    /** The policy that decides what happens to occurrences that were missed. */
    val missedRunPolicy: DurableMissedRunPolicy = DurableMissedRunPolicy(),
    /**
     * The anchor of a periodic registration, in epoch millis.
     *
     * The anchor is the point in time the cadence is derived from. It is restored on startup, so
     * that a restart does not move the periodic schedule to the moment of the restart.
     */
    val anchorEpochMillis: Long? = null,
    /** When the registration was created, in epoch millis. */
    val createdAtEpochMillis: Long = 0L,
    /** When the registration was last changed, in epoch millis. */
    val updatedAtEpochMillis: Long = 0L
) {
    /** True when the registration repeats itself instead of running once. */
    fun isPeriodic(): Boolean = trigger is DurableTrigger.Periodic

    /** The repetition of this registration in millis, or null for a one-time item. */
    fun intervalMillis(): Long? = (trigger as? DurableTrigger.Periodic)?.intervalMs
}

/** The trigger of a durable registration. */
@Serializable
sealed interface DurableTrigger {
    /**
     * Runs once, [delayMs] after the registration was armed.
     *
     * The serial name is a stable token and not the name of the Kotlin class: a payload that
     * was written by an older release has to stay readable after the class was moved to
     * another package.
     */
    @Serializable
    @SerialName("one-time")
    data class OneTime(val delayMs: Long) : DurableTrigger

    /** Runs at a fixed instant. */
    @Serializable
    @SerialName("exact")
    data class Exact(val atEpochMillis: Long) : DurableTrigger

    /**
     * Runs every [intervalMs], with the fixed-delay semantics of the in-process backend: the
     * next run is one interval after the **completion** of the previous one.
     */
    @Serializable
    @SerialName("periodic")
    data class Periodic(
        val intervalMs: Long,
        val flexMs: Long? = null,
        val initialDelayMs: Long = 0,
        val runImmediately: Boolean = true
    ) : DurableTrigger
}

/**
 * The retry policy of a durable registration.
 *
 * The policy is owned by KMP WorkManager: the scheduler engine's own retry mechanism is
 * neutralised, so that the attempt counter, the backoff and the terminal decision are the ones
 * the library documents.
 */
@Serializable
data class DurableRetryPolicy(
    /** The retry ceiling. `-1` means "the backend default". */
    val maxRetries: Int = -1,
    /** The backoff policy: `LINEAR` or `EXPONENTIAL`. */
    val backoffPolicy: String = "EXPONENTIAL",
    /** The base delay of the backoff, in millis. */
    val backoffDelayMs: Long = 30_000L
)

/** One step of a durable chain. */
@Serializable
data class DurableChainStep(
    val workerKey: String,
    val inputJson: String? = null,
    val deadlineEpochMillis: Long? = null,
    val mergeOutputFromPreviousStep: Boolean = false,
    /** Whether this step may be started again from the beginning after an interruption. */
    val isIdempotent: Boolean = true,
    /** The retry policy of this step. */
    val retryPolicy: DurableRetryPolicy = DurableRetryPolicy()
)

/**
 * The policy that decides what happens to the occurrences a periodic registration missed.
 *
 * See [MissedRunPolicy] for the exact rules. The default is [MissedRunPolicy.Kind.SKIP]: a
 * missed occurrence is skipped, not replayed.
 */
@Serializable
data class DurableMissedRunPolicy(
    /** What happens to the missed occurrences. */
    val kind: String = MissedRunPolicy.Kind.SKIP.name,
    /** The upper bound of replayed occurrences. Only used by `REPLAY_ALL`. */
    val maxOccurrences: Int = 1,
    /** The upper bound of the age of a replayed occurrence, in millis. */
    val maxAgeMillis: Long? = null
)
