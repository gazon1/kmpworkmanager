package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException
import com.github.kagkarlsson.scheduler.task.CompletionHandler
import com.github.kagkarlsson.scheduler.task.ExecutionComplete
import com.github.kagkarlsson.scheduler.task.ExecutionOperations
import com.github.kagkarlsson.scheduler.task.TaskInstance
import com.github.kagkarlsson.scheduler.task.TaskInstanceId
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/** Result of an enqueue against the durable engine. */
data class EnqueueOutcome(
    val scheduled: Boolean,
    val keptExisting: Boolean = false,
    val replaced: Boolean = false,
    val updated: Boolean = false,
    /** Why the request was refused, see [DurableSpikeBackend]. */
    val rejection: String? = null,
)

/**
 * Result of a cancel request.
 *
 * The SPI's `cancel(id)` addresses one *user* id and carries no trigger, while the engine
 * identifies a row by `(task_name, task_instance)`. The spike registers every id under one task
 * name, so the id and the row coincide; a second row under a different task name can only come
 * from another writer, and is reported explicitly instead of being ignored.
 */
data class CancelOutcome(
    val cancelled: Boolean = false,
    /** `NOT_FOUND`, `WORK_ITEM_CURRENTLY_EXECUTING` or `AMBIGUOUS_IDENTITY`, see [DurableSpikeBackend]. */
    val rejection: String? = null,
    /** True when the id was registered under more than one scheduler task name. */
    val multipleRegistrations: Boolean = false,
)

/** Observed execution outcome, used by the spike assertions. */
data class ExecutionOutcome(
    val workId: String,
    val kind: Kind,
    val error: Throwable? = null,
) {
    enum class Kind { SUCCESS, FAILED, CANCELLED }
}

class WorkerFailedException(message: String) : RuntimeException(message)

data class SpikeConfig(
    val threads: Int = 4,
    val pollingInterval: Duration = Duration.ofMillis(200),
    val heartbeatInterval: Duration = Duration.ofSeconds(1),
    val missedHeartbeatsLimit: Int = 4,
    val tableName: String = SqliteSchema.TABLE_NAME,
)

/**
 * Spike adapter that maps the shipped Core SPI requests onto db-scheduler.
 *
 * It is deliberately a *thin* adapter: it shows what the future `:kmpworker-jvm` durable backend
 * would have to do, without implementing the full backend contract (chains, history, tags,
 * cancellation groups). The findings are recorded in the ADR.
 */
class DurableSpikeBackend(
    private val dataSource: DataSource,
    private val executionHost: BackendExecutionHost,
    val config: SpikeConfig = SpikeConfig(),
) : AutoCloseable {

    companion object {
        /**
         * The one and only scheduler task name.
         *
         * db-scheduler identifies a row by `(task_name, task_instance)`, while the SPI identifies a
         * work item by `BackendTaskRequest.id` alone and `cancel(id)` carries no trigger. With a
         * single task name the engine's primary key *is* the SPI contract: one id, one row,
         * whatever the trigger kind is.
         *
         * The task is a custom task whose completion handler is chosen per instance from the
         * persisted payload: a one-time item is removed after a successful run, a periodic item is
         * rescheduled with a fixed delay relative to the completion. Both are db-scheduler 17.3.0
         * public API (`Tasks.custom`, `CompletionHandler`, `ExecutionOperations`).
         */
        const val WORK_TASK: String = "kmp-work"

        /** Rejection reason: nothing is registered under the given id. */
        const val REJECTION_NOT_FOUND: String = "NOT_FOUND"

        /** Rejection reason: the execution is running and cannot be cancelled. */
        const val REJECTION_CURRENTLY_EXECUTING: String = "WORK_ITEM_CURRENTLY_EXECUTING"

        /** Rejection reason: the id is registered more than once, so no single row can be chosen. */
        const val REJECTION_AMBIGUOUS_IDENTITY: String = "AMBIGUOUS_IDENTITY"

        /** Rejection reason: the id is registered under a task name this adapter does not own. */
        const val REJECTION_FOREIGN_REGISTRATION: String = "FOREIGN_REGISTRATION"

        /** Fault-injection label: the registration write has not happened yet. */
        const val FAULT_BEFORE_WRITE: String = "beforeWrite"

        /** Fault-injection label: the registration write has been committed. */
        const val FAULT_AFTER_WRITE: String = "afterWrite"
    }

    private val bridgeJob: Job = SupervisorJob()
    private val observed = ConcurrentLinkedQueue<ExecutionOutcome>()
    private val scheduler: Scheduler

    /**
     * Deterministic failure injection point, used by the spike tests only.
     *
     * The tests abort an operation at a labelled point and then inspect the real SQLite state, so
     * that a crash scenario is deterministic instead of a race that has to be caught by luck. The
     * labels are [FAULT_BEFORE_WRITE] and [FAULT_AFTER_WRITE].
     */
    internal var faultInjector: ((String) -> Unit)? = null

    init {
        // The schema belongs to the application and must live in the very table the engine is
        // configured with, otherwise the engine would look for a table that does not exist.
        SqliteSchema.initialize(dataSource, config.tableName)

        // One task, both trigger kinds. db-scheduler's own one-time and recurring task classes
        // differ exactly in the completion handler they return, and a custom task may return a
        // per-instance handler - so the payload decides what happens after a successful run.
        val work = Tasks.custom<WorkEnvelope>(WORK_TASK, WorkEnvelope::class.java)
            .onFailure { complete, operations -> onFailure(complete, operations) }
            .execute { instance, _ ->
                runWork(instance.data)
                completionFor(instance.data)
            }

        scheduler = Scheduler.create(dataSource, listOf(work))
            .serializer(EnvelopeSerializer())
            .tableName(config.tableName)
            .threads(config.threads)
            .pollingInterval(config.pollingInterval)
            .heartbeatInterval(config.heartbeatInterval)
            .missedHeartbeatsLimit(config.missedHeartbeatsLimit)
            .shutdownMaxWait(Duration.ofSeconds(10))
            // SQLite does not support `select ... for update`, so the `fetch` polling strategy is
            // mandatory here. Claiming is done optimistically with a versioned `update` instead.
            .pollUsingFetch(0.5, 3.0)
            .build()
    }

    val outcomes: List<ExecutionOutcome> get() = observed.toList()

    fun start() = scheduler.start()

    /** Enqueues a work item using the shipped SPI request/policy types. */
    fun enqueue(request: BackendTaskRequest): EnqueueOutcome {
        val envelope = envelopeFor(request)
        val executionTime = executionTimeFor(request.trigger)

        // One user id, one registration. Because every id is registered under the same task name,
        // the engine's primary key enforces this. The checks below only cover rows this adapter
        // does not own (the same instance id under a different task name): those are reported,
        // never guessed and never silently merged.
        val registrations = registrationsOf(request.id)
        if (registrations.size > 1) {
            return EnqueueOutcome(scheduled = false, rejection = REJECTION_AMBIGUOUS_IDENTITY)
        }
        if (registrations.any { it != WORK_TASK }) {
            return EnqueueOutcome(scheduled = false, rejection = REJECTION_FOREIGN_REGISTRATION)
        }

        return register(TaskInstance(WORK_TASK, request.id, envelope), executionTime, request.policy)
    }

    /** Engine-level registration for one scheduler task name. */
    private fun register(
        instance: TaskInstance<WorkEnvelope>,
        executionTime: Instant,
        policy: ExistingPolicy,
    ): EnqueueOutcome = when (policy) {
        ExistingPolicy.KEEP -> {
            // "There is already one of these, do nothing": the existing row is not touched at all,
            // so neither its payload nor its schedule can change.
            val created = scheduler.scheduleIfNotExists(instance, executionTime)
            EnqueueOutcome(scheduled = created, keptExisting = !created)
        }

        ExistingPolicy.REPLACE -> {
            val created = scheduler.scheduleIfNotExists(instance, executionTime)
            if (created) {
                EnqueueOutcome(scheduled = true)
            } else {
                replaceExisting(instance, executionTime)
            }
        }

        ExistingPolicy.UPDATE -> {
            val existing = scheduler.getScheduledExecution(TaskInstanceId.of(WORK_TASK, instance.id))
            if (existing.isEmpty) {
                val created = scheduler.scheduleIfNotExists(instance, executionTime)
                EnqueueOutcome(scheduled = created)
            } else {
                val current = existing.get().data as WorkEnvelope
                if (current.isOneTime()) {
                    // The SPI ignores UPDATE for one-time tasks: it is treated as a replacement.
                    replaceExisting(instance, executionTime)
                } else {
                    updateExisting(instance, existing.get().executionTime, current)
                }
            }
        }
    }

    /**
     * Replaces an existing registration with one atomic `UPDATE`.
     *
     * The row is never removed and never re-created, so the id stays registered throughout: there
     * is no window in which the work item is lost. db-scheduler implements the replacement as a
     * single statement (`update ... set task_data = ?, execution_time = ?, version = version + 1
     * where task_name = ? and task_instance = ? and picked = 0`), so a crash either leaves the old
     * registration or the new one - never nothing.
     */
    private fun replaceExisting(
        instance: TaskInstance<WorkEnvelope>,
        executionTime: Instant,
    ): EnqueueOutcome = try {
        faultInjector?.invoke(FAULT_BEFORE_WRITE)
        scheduler.reschedule(
            TaskInstanceId.of(WORK_TASK, instance.id),
            executionTime,
            instance.data,
        )
        faultInjector?.invoke(FAULT_AFTER_WRITE)
        EnqueueOutcome(scheduled = true, replaced = true)
    } catch (notFound: TaskInstanceNotFoundException) {
        // The item was executed and removed between the two statements.
        val recreated = scheduler.scheduleIfNotExists(instance, executionTime)
        EnqueueOutcome(scheduled = recreated, replaced = recreated)
    } catch (running: TaskInstanceCurrentlyExecutingException) {
        EnqueueOutcome(scheduled = false, rejection = REJECTION_CURRENTLY_EXECUTING)
    }

    /**
     * Updates the payload of an existing registration without touching its schedule.
     *
     * The next execution time, the trigger kind and the repetition of the existing registration are
     * preserved, so a request that changes the trigger kind cannot silently re-schedule the work
     * item. The attempt counter is preserved as well: an update is not a new attempt.
     */
    private fun updateExisting(
        instance: TaskInstance<WorkEnvelope>,
        existingExecutionTime: Instant,
        current: WorkEnvelope,
    ): EnqueueOutcome = try {
        val preserved = instance.data.copy(
            triggerKind = current.triggerKind,
            intervalMillis = current.intervalMillis,
            dueAtEpochMillis = current.dueAtEpochMillis,
            attempt = current.attempt,
        )
        faultInjector?.invoke(FAULT_BEFORE_WRITE)
        scheduler.reschedule(
            TaskInstanceId.of(WORK_TASK, instance.id),
            existingExecutionTime,
            preserved,
        )
        faultInjector?.invoke(FAULT_AFTER_WRITE)
        EnqueueOutcome(scheduled = true, updated = true)
    } catch (notFound: TaskInstanceNotFoundException) {
        val recreated = scheduler.scheduleIfNotExists(instance, existingExecutionTime)
        EnqueueOutcome(scheduled = recreated)
    } catch (running: TaskInstanceCurrentlyExecutingException) {
        EnqueueOutcome(scheduled = false, rejection = REJECTION_CURRENTLY_EXECUTING)
    }

    /**
     * Schedules a raw envelope. The spike uses this for engine-level scenarios that the SPI
     * trigger types cannot express (sub-15-minute intervals, deliberately corrupt payloads).
     */
    fun enqueueEnvelope(envelope: WorkEnvelope, executionTime: Instant): Boolean =
        scheduler.scheduleIfNotExists(TaskInstance(WORK_TASK, envelope.workId, envelope), executionTime)

    /**
     * Cancels a scheduled work item by its stable id.
     *
     * The SPI cancels by id and carries no trigger. Every registration of the id is cancelled -
     * including a row under a task name this adapter does not own - and the result is verified
     * against the table instead of assumed: the engine works on its own connections, and a cancel
     * is only successful when nothing is registered under the id any more.
     */
    fun cancel(workId: String): CancelOutcome {
        val registered = registrationsOf(workId)
        if (registered.isEmpty()) {
            return CancelOutcome(cancelled = false, rejection = REJECTION_NOT_FOUND)
        }

        var currentlyExecuting = false
        registered.forEach { taskName ->
            if (cancelRegistration(taskName, workId) == REJECTION_CURRENTLY_EXECUTING) {
                currentlyExecuting = true
            }
        }

        val remaining = registrationsOf(workId)
        val cancelled = remaining.isEmpty()
        return CancelOutcome(
            cancelled = cancelled,
            rejection = if (!cancelled && currentlyExecuting) REJECTION_CURRENTLY_EXECUTING else null,
            multipleRegistrations = registered.size > 1,
        )
    }

    /** The task names under which the user id is registered. Read straight from the table. */
    private fun registrationsOf(workId: String): List<String> =
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "select task_name from " + config.tableName +
                    " where task_instance = ? order by task_name"
            ).use { statement ->
                statement.setString(1, workId)
                statement.executeQuery().use { rs ->
                    val names = mutableListOf<String>()
                    while (rs.next()) names += rs.getString(1)
                    names
                }
            }
        }

    /**
     * Removes one registration through the engine. Returns a rejection reason, or null on success.
     * Unexpected engine failures are not swallowed.
     */
    private fun cancelRegistration(taskName: String, workId: String): String? = try {
        scheduler.cancel(TaskInstanceId.of(taskName, workId))
        null
    } catch (notFound: TaskInstanceNotFoundException) {
        // Removed concurrently: there is nothing left to remove.
        null
    } catch (running: TaskInstanceCurrentlyExecutingException) {
        REJECTION_CURRENTLY_EXECUTING
    }

    /** Reads the raw scheduler rows, bypassing the engine API, for spike assertions. */
    fun rawRows(): List<RawRow> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "select task_name, task_instance, task_data, execution_time, picked, " +
                    "version, last_success, last_failure, consecutive_failures " +
                    "from " + config.tableName + " order by task_name, task_instance"
            ).use { rs ->
                val rows = mutableListOf<RawRow>()
                while (rs.next()) {
                    rows += RawRow(
                        taskName = rs.getString("task_name"),
                        taskInstance = rs.getString("task_instance"),
                        taskData = rs.getBytes("task_data"),
                        executionTimeMillis = rs.getTimestamp("execution_time").time,
                        picked = rs.getBoolean("picked"),
                        version = rs.getLong("version"),
                        lastSuccessMillis = rs.getTimestamp("last_success")?.time,
                        lastFailureMillis = rs.getTimestamp("last_failure")?.time,
                        consecutiveFailures = rs.getInt("consecutive_failures"),
                    )
                }
                rows
            }
        }
    }

    /**
     * Resolves a scheduled item's payload through the engine's own deserialization path.
     *
     * An id that is registered more than once is an identity conflict, not a question of which row
     * to read: the method fails loudly instead of returning an arbitrary payload.
     */
    fun payloadOf(workId: String): WorkEnvelope? {
        val rows = rawRows().filter { it.taskInstance == workId }
        if (rows.size > 1) {
            throw AmbiguousRegistrationException(workId, rows.map { it.taskName })
        }
        val row = rows.singleOrNull() ?: return null
        return EnvelopeCodec.decode(String(row.taskData, Charsets.UTF_8))
    }

    override fun close() {
        // Cancel the coroutine bridge first: a running Core worker has to unwind before the
        // engine's executor can be shut down, otherwise `stop()` blocks on the worker.
        bridgeJob.cancel()
        scheduler.stop()
    }

    /**
     * The completion behaviour of one registration, decided by its persisted payload.
     *
     * db-scheduler's own task classes differ exactly here: `OneTimeTask` returns
     * `OnCompleteRemove` (the row is deleted), `RecurringTask` reschedules with its schedule. A
     * custom task may return a per-instance completion handler, which is what lets a single task
     * name serve both kinds.
     */
    private fun completionFor(envelope: WorkEnvelope): CompletionHandler<WorkEnvelope> =
        if (envelope.isPeriodic()) {
            CompletionHandler<WorkEnvelope> { complete, operations ->
                // Fixed delay: the next run is one interval after the *completion*.
                operations.reschedule(complete, nextExecution(complete, envelope))
            }
        } else {
            CompletionHandler.OnCompleteRemove<WorkEnvelope>()
        }

    /**
     * The failure behaviour of one registration, decided by its persisted payload.
     *
     * A periodic item keeps its own cadence (one interval after the failure); a one-time item is
     * retried later, like db-scheduler's default one-time failure handler.
     */
    private fun onFailure(complete: ExecutionComplete, operations: ExecutionOperations<WorkEnvelope>) {
        val envelope = complete.execution.taskInstance.data as WorkEnvelope
        if (envelope.isPeriodic()) {
            operations.reschedule(complete, nextExecution(complete, envelope))
        } else {
            operations.reschedule(complete, complete.timeDone.plus(Tasks.DEFAULT_RETRY_INTERVAL))
        }
    }

    /** The next execution time of a periodic registration: one interval after the completion. */
    private fun nextExecution(complete: ExecutionComplete, envelope: WorkEnvelope): Instant =
        complete.timeDone.plusMillis(envelope.repetitionMillis() ?: WorkEnvelope.DEFAULT_INTERVAL_MILLIS)

    private fun runWork(envelope: WorkEnvelope) {
        val request = BackendExecutionRequest(
            taskId = envelope.workId,
            workerKey = envelope.workerKey,
            inputJson = envelope.inputJson,
            attempt = envelope.attempt,
        )
        val result = try {
            // The bridge between db-scheduler's synchronous handler model and Core's suspending
            // worker contract. The body runs on the db-scheduler handler thread; the bridge job
            // makes `close()` cancel a running worker.
            runBlocking(bridgeJob) { executionHost.execute(request) }
        } catch (cancellation: CancellationException) {
            // CancellationException must never be swallowed: the execution has to be reported as
            // failed so the engine does not treat it as a success.
            observed += ExecutionOutcome(envelope.workId, ExecutionOutcome.Kind.CANCELLED, cancellation)
            throw cancellation
        } catch (error: Throwable) {
            observed += ExecutionOutcome(envelope.workId, ExecutionOutcome.Kind.FAILED, error)
            throw error
        }

        when (result) {
            is WorkerResult.Success -> observed += ExecutionOutcome(envelope.workId, ExecutionOutcome.Kind.SUCCESS)
            is WorkerResult.Failure -> {
                observed += ExecutionOutcome(envelope.workId, ExecutionOutcome.Kind.FAILED)
                throw WorkerFailedException(result.message)
            }
            is WorkerResult.Retry -> {
                observed += ExecutionOutcome(envelope.workId, ExecutionOutcome.Kind.FAILED)
                throw WorkerFailedException(result.reason)
            }
        }
    }

    private fun envelopeFor(request: BackendTaskRequest): WorkEnvelope = when (val trigger = request.trigger) {
        is TaskTrigger.OneTime -> WorkEnvelope(
            workId = request.id,
            workerKey = request.workerKey,
            inputJson = request.inputJson,
            triggerKind = WorkEnvelope.TRIGGER_ONE_TIME,
            dueAtEpochMillis = System.currentTimeMillis() + trigger.initialDelayMs,
        )

        is TaskTrigger.Exact -> WorkEnvelope(
            workId = request.id,
            workerKey = request.workerKey,
            inputJson = request.inputJson,
            triggerKind = WorkEnvelope.TRIGGER_ONE_TIME,
            dueAtEpochMillis = trigger.atEpochMillis,
        )

        is TaskTrigger.Periodic -> WorkEnvelope(
            workId = request.id,
            workerKey = request.workerKey,
            inputJson = request.inputJson,
            triggerKind = WorkEnvelope.TRIGGER_PERIODIC,
            dueAtEpochMillis = System.currentTimeMillis() + trigger.initialDelayMs,
            intervalMillis = trigger.intervalMs,
        )

        else -> throw IllegalArgumentException("Unsupported trigger in spike: " + trigger)
    }

    private fun executionTimeFor(trigger: TaskTrigger): Instant = when (trigger) {
        is TaskTrigger.OneTime -> Instant.now().plusMillis(trigger.initialDelayMs)
        is TaskTrigger.Exact -> Instant.ofEpochMilli(trigger.atEpochMillis)
        is TaskTrigger.Periodic -> Instant.now().plusMillis(trigger.initialDelayMs)
        else -> Instant.now()
    }
}

/** Raised when one user id is registered more than once, so no single registration can be named. */
class AmbiguousRegistrationException(
    val workId: String,
    val taskNames: List<String>,
) : IllegalStateException(
    "Work id '" + workId + "' is registered under several task names (" +
        taskNames.joinToString(", ") + "). The identity of the work item is ambiguous."
)

data class RawRow(
    val taskName: String,
    val taskInstance: String,
    val taskData: ByteArray,
    val executionTimeMillis: Long,
    val picked: Boolean,
    val version: Long,
    val lastSuccessMillis: Long? = null,
    val lastFailureMillis: Long? = null,
    val consecutiveFailures: Int = 0,
)
