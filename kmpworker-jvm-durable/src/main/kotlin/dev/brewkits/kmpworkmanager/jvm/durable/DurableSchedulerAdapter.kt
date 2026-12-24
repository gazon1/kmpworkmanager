
package dev.brewkits.kmpworkmanager.jvm.durable

import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException
import com.github.kagkarlsson.scheduler.jdbc.AutodetectJdbcCustomization
import com.github.kagkarlsson.scheduler.serializer.Serializer
import com.github.kagkarlsson.scheduler.task.CompletionHandler
import com.github.kagkarlsson.scheduler.task.TaskInstanceId
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * The db-scheduler adapter: the only place in the library that knows what a scheduler is.
 *
 * Everything the engine owns - its table, its columns, its task names, its exceptions - stays
 * inside this class. The rest of the durable backend works with work ids, payloads and epoch
 * millis, and would survive a replacement of the engine (see issue #41).
 *
 * ## The task name
 *
 * Every work item is registered under **one** task name, `kmp-work`. The engine's primary key is
 * `(task_name, task_instance)`, so with a single task name the engine's key *is* the library's
 * contract: one work id, one row - whatever the trigger kind is. A row under a different task
 * name was written by somebody else: it is preserved, reported and never adopted.
 */
internal class DurableSchedulerAdapter(
    private val dataSource: DataSource,
    private val store: DurableStore,
    private val config: DurableBackendConfig,
    /**
     * The handler that runs the work of a claimed registration.
     *
     * The second argument is the instant the registration was **due** - not the instant it was
     * claimed. The difference is the whole missed-run story: a registration that was due an
     * hour ago and is claimed now has missed occurrences, and the policy needs to know how
     * many.
     */
    private val handler: suspend (DurableWorkPayload, Long, Long) -> DurableExecution,
    /**
     * The policy decision for an execution whose process died.
     *
     * The engine detects the death through the heartbeat/lease, not through a proof that the
     * worker had no side effect - see [DeadDecision].
     */
    private val deadHandler: (DurableWorkPayload, Long) -> DurableExecution,
    private val finishClaim: (DurableWorkPayload, Long, () -> Unit) -> Unit
) {

    companion object {
        /** The one and only scheduler task name owned by this adapter. */
        const val WORK_TASK: String = "kmp-work"

        /** How often a payload-only update is retried when the scheduler changed the row meanwhile. */
        const val MAX_UPDATE_ATTEMPTS: Int = 3
    }

    /**
     * What the backend decides about an execution that died with its process.
     *
     * The engine's heartbeat timeout is a **failure-detection heuristic**: it says that the
     * process that owned the execution stopped reporting, not that the external side effect
     * of the worker did not happen. The decision therefore depends on the idempotency
     * assertion of the work item.
     */
    internal sealed interface DeadDecision {
        /**
         * The work may run again: the registration is rescheduled at the given instant.
         *
         * This is the at-least-once path of the idempotent work.
         */
        data class Revive(val atEpochMillis: Long) : DeadDecision

        /**
         * The work is not run again: the registration is removed.
         *
         * This is the path of the non-idempotent work, whose outcome is unknown: the item
         * stays visible as interrupted work until the application decides what to do with it.
         */
        data object Cancel : DeadDecision
    }

    /** The outcome of a write against the engine. */
    sealed interface WriteResult {
        /** The write happened. */
        data class Written(val created: Boolean, val changed: Boolean = true) : WriteResult

        /** Nothing was registered under the work id. */
        data object NotFound : WriteResult

        /** The work item is running right now and must not be overwritten. */
        data object CurrentlyExecuting : WriteResult

        /** The row changed while the adapter was reading it. */
        data object ConcurrentModification : WriteResult

        /**
         * The update would have changed the trigger kind of the registration.
         *
         * The trigger owns the schedule of a registration, and an update keeps the schedule:
         * changing the trigger is the job of a replacement.
         */
        data object TriggerMismatch : WriteResult
    }

    private val serializer = DurablePayloadSerializer()
    private val jdbc = AutodetectJdbcCustomization(dataSource)
    private val claimVersions = AtomicLong(store.schedulerRows().maxOfOrNull { it.claimVersion } ?: 0L)
    private val scheduler: Scheduler

    init {
        val work = Tasks.custom<DurableWorkPayload>(WORK_TASK, DurableWorkPayload::class.java)
            .onFailure { complete, _ ->
                // The engine's own retry policy is neutralised: the library decides whether a
                // failed run is retried, how long it waits and when it gives up. The handler
                // below never throws, so this only runs when the handler itself failed - in
                // which case the registration is left where it is and the next poll tries again.
                complete
            }
            .onDeadExecution { complete, operations ->
                // The lease of the execution expired: the process that owned it is gone. The
                // library - not the engine - decides what happens to the work item.
                @Suppress("UNCHECKED_CAST")
                val payload = complete.execution.taskInstance.data as DurableWorkPayload
                val version = complete.execution.version
                observeClaim(version)
                finishClaim(payload, version) {
                    deadHandler(payload, version).completion.complete(complete, operations)
                }
            }
            .execute { instance, context ->
                // The engine's handler model is synchronous and Core's worker contract is
                // suspending. The bridge below is the proven bridge (see the spike): the handler
                // runs on the engine's thread and blocks until the worker is done.
                val dueAt = context.execution.executionTime.toEpochMilli()
                val version = context.execution.version
                observeClaim(version)
                val execution = kotlinx.coroutines.runBlocking { handler(instance.data, dueAt, version) }
                CompletionHandler { complete, operations ->
                    finishClaim(instance.data, version) {
                        execution.completion.complete(complete, operations)
                    }
                }
            }

        scheduler = Scheduler.create(dataSource, listOf(work))
            .serializer(serializer)
            .jdbcCustomization(jdbc)
            .tableName(config.tableName)
            .threads(config.threads)
            .pollingInterval(config.pollingInterval)
            .heartbeatInterval(config.heartbeatInterval)
            .missedHeartbeatsLimit(config.missedHeartbeatsLimit)
            .shutdownMaxWait(config.shutdownMaxWait)
            // SQLite does not support `select ... for update`, so the `fetch` polling strategy is
            // mandatory here. Claiming is done optimistically with a versioned `update` instead.
            .pollUsingFetch(0.5, 3.0)
            .build()
    }

    /** Starts the polling of the engine. */
    fun start() = scheduler.start()

    /** Stops the polling of the engine. The persisted work stays where it is. */
    fun stop() = scheduler.stop()

    /**
     * Registers the work item if it is not registered yet.
     *
     * The existing-work policy `KEEP` uses this directly: an existing registration is not
     * touched, not even its payload.
     */
    fun scheduleIfAbsent(payload: DurableWorkPayload, executionTime: Instant): Boolean {
        // The engine's INSERT starts every row at version 1. Allocate the initial version in
        // the INSERT so a late callback cannot match a row recreated after lease recovery.
        // The engine still increments and checks this column for picks and completions.
        val version = claimVersions.incrementAndGet()
        return try {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "insert into ${config.tableName} " +
                        "(task_name, task_instance, task_data, execution_time, picked, version) " +
                        "values (?, ?, ?, ?, ?, ?)"
                ).use { statement ->
                    statement.setString(1, WORK_TASK)
                    statement.setString(2, payload.workId)
                    jdbc.setTaskData(statement, 3, serializer.serialize(payload))
                    jdbc.setInstant(statement, 4, executionTime)
                    statement.setBoolean(5, false)
                    statement.setLong(6, version)
                    statement.executeUpdate() == 1
                }
            }
        } catch (failure: SQLException) {
            val row = store.schedulerRow(payload.workId) ?: throw failure
            row.claimVersion == version + 1
        }
    }

    private fun observeClaim(version: Long) {
        claimVersions.accumulateAndGet(version, ::maxOf)
    }

    /**
     * Replaces the payload and the schedule of an existing registration in one statement.
     *
     * The row is never removed and never re-created, so the work id stays registered throughout:
     * there is no window in which the work item is lost. The engine implements the replacement as
     * a single statement, so a crash either leaves the old registration or the new one - never
     * nothing.
     */
    @Suppress("SwallowedException") // The type of the exception is the decision.
    fun reschedule(payload: DurableWorkPayload, executionTime: Instant): WriteResult = try {
        scheduler.reschedule(TaskInstanceId.of(WORK_TASK, payload.workId), executionTime, payload)
        WriteResult.Written(created = false)
    } catch (notFound: TaskInstanceNotFoundException) {
        // The item was executed and removed between the read and the write: the replacement
        // creates a fresh registration, which is exactly what a replacement means here.
        val created = scheduleIfAbsent(payload, executionTime)
        WriteResult.Written(created = created, changed = created)
    } catch (running: TaskInstanceCurrentlyExecutingException) {
        WriteResult.CurrentlyExecuting
    }

    /**
     * The outcome of the compensation that gives a replaced registration back.
     *
     * The compensation is the counterpart of [reschedule]: it writes the payload and the next
     * run of the registration that was replaced, so that a failed replacement leaves the
     * previous registration in the database.
     */
    internal sealed interface RestoreOutcome {
        /** The previous registration is in the database again. */
        data object Restored : RestoreOutcome

        /**
         * The scheduler claimed the row: the row belongs to the execution that is running, and
         * that execution gives the previous registration back when it is done.
         */
        data object CurrentlyExecuting : RestoreOutcome

        /** The registration is gone: there is nothing to restore. */
        data object NotFound : RestoreOutcome
    }

    /**
     * Gives the registration of a work item back: its payload and its next run are written
     * again.
     *
     * The engine refuses to write a registration that it claimed in the meantime - the row
     * belongs to the execution that is running. The caller restores it there, in the completion
     * of that execution, instead of overwriting the row behind the engine's back.
     */
    @Suppress("SwallowedException") // The type of the exception is the decision.
    fun restoreRegistration(
        payload: DurableWorkPayload,
        executionTimeMillis: Long
    ): RestoreOutcome = try {
        scheduler.reschedule(
            TaskInstanceId.of(WORK_TASK, payload.workId),
            Instant.ofEpochMilli(executionTimeMillis),
            payload
        )
        RestoreOutcome.Restored
    } catch (notFound: TaskInstanceNotFoundException) {
        RestoreOutcome.NotFound
    } catch (running: TaskInstanceCurrentlyExecutingException) {
        RestoreOutcome.CurrentlyExecuting
    }

    /**
     * Writes the payload of an existing registration without touching its schedule.
     *
     * The next execution time of a periodic registration belongs to the scheduler: it moves
     * forward every time the task runs. Writing a value that was read earlier would move the
     * next run into the past and make the task fire immediately.
     *
     * db-scheduler 17.3.0 has no public payload-only update API, so the adapter performs the
     * minimal conditional write itself. It stays here, inside the adapter: no table name, no
     * column name and no SQL of the engine leaks into the shared execution policy or into the
     * durable payload.
     *
     * @param preserved the fields that the update must not touch: the trigger, the attempt
     * counter and the chain checkpoint of the registration as it is right now.
     */
    @Suppress("SwallowedException", "TooGenericExceptionCaught") // The type of the exception is the decision.
    fun updatePayload(
        payload: DurableWorkPayload,
        preserved: DurableWorkPayload
    ): WriteResult {
        repeat(MAX_UPDATE_ATTEMPTS) {
            // Everything that is preserved is read from the row as it is *now*: the
            // registration is never re-created from a stale snapshot.
            val row = store.schedulerRows().firstOrNull {
                it.taskName == WORK_TASK && it.taskInstance == payload.workId
            } ?: return WriteResult.NotFound
            if (row.picked) {
                // The scheduler is running the work item: it must not be overwritten.
                return WriteResult.CurrentlyExecuting
            }
            val current = try {
                DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8))
            } catch (error: Throwable) {
                // A payload this build cannot read is not updated blindly: it is reported as
                // unresolved work during the recovery instead.
                return WriteResult.NotFound
            }
            // The new payload wins - it carries the new input, the new tags and the new
            // deadline. The fields that belong to the registration are taken from the row as
            // it is right now: the trigger owns the schedule, and the attempt counter and the
            // chain checkpoint belong to the library, not to the caller.
            val merged = payload.copy(
                trigger = current.trigger,
                attempt = preserved.attempt,
                anchorEpochMillis = current.anchorEpochMillis,
                createdAtEpochMillis = current.createdAtEpochMillis,
                completedStepIndex = preserved.completedStepIndex
            )
            val updated = store.transaction { connection ->
                store.updateSchedulerPayloadIfUnchanged(
                    connection = connection,
                    taskName = WORK_TASK,
                    workId = payload.workId,
                    expectedVersion = row.version,
                    payloadBytes = DurablePayloadCodec.encode(merged).toByteArray(Charsets.UTF_8)
                )
            }
            if (updated == 1) return WriteResult.Written(created = false)
            // The row changed between the read and the write: the next attempt works on the
            // actual state.
        }
        return WriteResult.ConcurrentModification
    }

    /** Removes the registration of a work item. */
    @Suppress("SwallowedException") // The type of the exception is the decision.
    fun cancel(workId: String): WriteResult = try {
        scheduler.cancel(TaskInstanceId.of(WORK_TASK, workId))
        WriteResult.Written(created = false)
    } catch (notFound: TaskInstanceNotFoundException) {
        WriteResult.NotFound
    } catch (running: TaskInstanceCurrentlyExecutingException) {
        WriteResult.CurrentlyExecuting
    }

    /** The rows of the scheduler table, read straight from the database. */
    fun rawRows(): List<DurableSchedulerRow> = store.schedulerRows()
}

/** db-scheduler 17.3.0 increments the row version when it claims an unpicked row. */
internal val DurableSchedulerRow.claimVersion: Long
    get() = if (picked) version else version + 1

/**
 * The db-scheduler serializer of the durable payload.
 *
 * db-scheduler defaults to Java object serialization. The adapter installs this serializer
 * instead, so the persisted `task_data` blob is UTF-8 JSON and stays readable across releases.
 */
internal class DurablePayloadSerializer : Serializer {

    override fun serialize(data: Any?): ByteArray {
        require(data is DurableWorkPayload) {
            "The scheduler may only persist DurableWorkPayload payloads, got ${data?.javaClass?.name}"
        }
        return DurablePayloadCodec.encode(data).toByteArray(Charsets.UTF_8)
    }

    override fun <T : Any> deserialize(clazz: Class<T>, serializedData: ByteArray): T {
        require(clazz == DurableWorkPayload::class.java) {
            "The scheduler may only deserialize DurableWorkPayload payloads, got ${clazz.name}"
        }
        @Suppress("UNCHECKED_CAST")
        return DurablePayloadCodec.decode(String(serializedData, Charsets.UTF_8)) as T
    }
}
