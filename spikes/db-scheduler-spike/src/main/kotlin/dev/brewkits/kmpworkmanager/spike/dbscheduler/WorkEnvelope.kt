package dev.brewkits.kmpworkmanager.spike.dbscheduler

import kotlinx.serialization.Serializable

/**
 * Engine-independent durable payload for one unit of work.
 *
 * The envelope is the *library* contract, not a db-scheduler contract: it carries the stable work
 * id, the worker key, the opaque worker input and the trigger description. It is persisted as
 * versioned JSON (see [EnvelopeCodec]) so that no Java object graph, Kotlin object graph or lambda
 * ever reaches the database.
 *
 * The payload is deliberately **not** `java.io.Serializable`: the only bytes that ever reach the
 * database are produced by [EnvelopeSerializer] (UTF-8 JSON), and `EnvelopeSerializationTest`
 * asserts the raw column content. The repetition of a periodic item travels *inside* the payload
 * ([intervalMillis]), so it survives a restart just like the rest of the registration - the same
 * idea as db-scheduler's "persistent schedule", but without coupling the payload to an engine
 * interface.
 */
@Serializable
data class WorkEnvelope(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val workId: String,
    val workerKey: String,
    val inputJson: String? = null,
    val triggerKind: String,
    val dueAtEpochMillis: Long? = null,
    val intervalMillis: Long? = null,
    val attempt: Int = 0,
) {

    /** True when the registration repeats itself instead of running once. */
    fun isPeriodic(): Boolean = triggerKind == TRIGGER_PERIODIC

    /** True when the registration runs exactly once and is removed afterwards. */
    fun isOneTime(): Boolean = triggerKind == TRIGGER_ONE_TIME

    /** The repetition of this registration; null for a one-time item. */
    fun repetitionMillis(): Long? =
        if (isPeriodic()) intervalMillis ?: DEFAULT_INTERVAL_MILLIS else null

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
        const val DEFAULT_INTERVAL_MILLIS: Long = 15 * 60 * 1000L

        const val TRIGGER_ONE_TIME: String = "ONE_TIME"
        const val TRIGGER_PERIODIC: String = "PERIODIC"
    }
}

