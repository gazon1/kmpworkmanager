package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.task.schedule.FixedDelay
import com.github.kagkarlsson.scheduler.task.schedule.Schedule
import com.github.kagkarlsson.scheduler.task.helper.ScheduleAndData
import kotlinx.serialization.Serializable

/**
 * Engine-independent durable payload for one unit of work.
 *
 * The envelope is the *library* contract, not a db-scheduler contract: it carries the stable work
 * id, the worker key, the opaque worker input and the trigger description. It is persisted as
 * versioned JSON (see [EnvelopeCodec]) so that no Java object graph, Kotlin object graph or lambda
 * ever reaches the database.
 *
 * [ScheduleAndData] is implemented because db-scheduler needs a per-instance schedule for
 * recurring work items. That interface extends `java.io.Serializable`, but the spike never uses
 * Java serialization: the bytes in `task_data` are produced by [EnvelopeSerializer] (JSON) and
 * `EnvelopeSerializationTest` asserts the raw column content is UTF-8 JSON.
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
) : ScheduleAndData {

    override fun getSchedule(): Schedule =
        FixedDelay.ofMillis(intervalMillis ?: DEFAULT_INTERVAL_MILLIS)

    override fun getData(): Any = this

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
        const val DEFAULT_INTERVAL_MILLIS: Long = 15 * 60 * 1000L

        const val TRIGGER_ONE_TIME: String = "ONE_TIME"
        const val TRIGGER_PERIODIC: String = "PERIODIC"
    }
}

