package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException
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
    val rejection: String? = null,
)

/**
 * Result of a cancel request.
 *
 * The SPI's `cancel(id)` addresses one *user* id, while the engine identifies a row by
 * `(task_name, task_instance)`. When the same user id is registered under more than one scheduler
 * task name the outcome says so explicitly instead of silently picking one of the registrations.
 */
data class CancelOutcome(
    val cancelled: Boolean = false,
    /** `NOT_FOUND` or `WORK_ITEM_CURRENTLY_EXECUTING`, see [DurableSpikeBackend]. */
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
        const val ONE_TIME_TASK: String = "kmp-one-time"
        const val PERIODIC_TASK: String = "kmp-periodic"

        /** Rejection reason: nothing is registered under the given id. */
        const val REJECTION_NOT_FOUND: String = "NOT_FOUND"

        /** Rejection reason: the execution is running and cannot be cancelled. */
        const val REJECTION_CURRENTLY_EXECUTING: String = "WORK_ITEM_CURRENTLY_EXECUTING"

        /** Every scheduler task name the adapter maps a user id onto. */
        val SUPPORTED_TASK_NAMES: List<String> = listOf(ONE_TIME_TASK, PERIODIC_TASK)
    }

    private val bridgeJob: Job = SupervisorJob()
    private val observed = ConcurrentLinkedQueue<ExecutionOutcome>()
    private val scheduler: Scheduler

    init {
        // The schema belongs to the application and must live in the very table the engine is
        // configured with, otherwise the engine would look for a table that does not exist.
        SqliteSchema.initialize(dataSource, config.tableName)
        val oneTime = Tasks.oneTime<WorkEnvelope>(ONE_TIME_TASK, WorkEnvelope::class.java)
            .execute { instance, _ -> runWork(instance.data) }
        val periodic =
            Tasks.recurringWithPersistentSchedule<WorkEnvelope>(PERIODIC_TASK, WorkEnvelope::class.java)
                .execute { instance, _ -> runWork(instance.data) }

        scheduler = Scheduler.create(dataSource, listOf(oneTime, periodic))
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
        val taskName = taskNameFor(request.trigger)
        val instance = TaskInstance(taskName, request.id, envelope)
        val executionTime = executionTimeFor(request.trigger)

        // The engine identifies a row by (task_name, task_instance). One user id must not end up as
        // two independent registrations, so the adapter resolves the id to a single registration
        // instead of treating the two scheduler task names as two user identities.
        val foreign = foreignRegistrations(taskName, request.id)
        if (foreign.isNotEmpty()) {
            return when (request.policy) {
                ExistingPolicy.KEEP -> {
                    // "There is already one of these, do nothing": the existing registration wins,
                    // even though it was created for a different trigger kind.
                    EnqueueOutcome(scheduled = false, keptExisting = true)
                }

                ExistingPolicy.REPLACE, ExistingPolicy.UPDATE -> {
                    // The trigger kind is part of the schedule, so the previous registration cannot
                    // keep its schedule across a trigger change. The registration is therefore
                    // replaced - also for UPDATE, whose "preserve the schedule" promise cannot be
                    // kept when the schedule kind itself changes.
                    //
                    // Removing the old row and writing the new one are two statements on the
                    // engine's own connections, so this is not atomic: the old registration can
                    // still start in between. The limitation is recorded in the ADR.
                    val rejection = foreign.firstNotNullOfOrNull { cancelRegistration(it, request.id) }
                    if (rejection != null) {
                        EnqueueOutcome(scheduled = false, rejection = rejection)
                    } else {
                        register(instance, taskName, executionTime, request.policy)
                            .copy(replaced = true, updated = false)
                    }
                }
            }
        }

        return register(instance, taskName, executionTime, request.policy)
    }

    /** Engine-level registration for one scheduler task name. */
    private fun register(
        instance: TaskInstance<WorkEnvelope>,
        taskName: String,
        executionTime: Instant,
        policy: ExistingPolicy,
    ): EnqueueOutcome = when (policy) {
        ExistingPolicy.KEEP -> {
            val created = scheduler.scheduleIfNotExists(instance, executionTime)
            EnqueueOutcome(scheduled = created, keptExisting = !created)
        }

        ExistingPolicy.REPLACE -> {
            val created = scheduler.scheduleIfNotExists(instance, executionTime)
            if (created) {
                EnqueueOutcome(scheduled = true)
            } else {
                try {
                    // Single atomic `update` of the existing row: new data, new execution time.
                    scheduler.reschedule(TaskInstanceId.of(taskName, instance.id), executionTime, instance.data)
                    EnqueueOutcome(scheduled = true, replaced = true)
                } catch (notFound: TaskInstanceNotFoundException) {
                    // The item was executed and removed between the two statements.
                    val recreated = scheduler.scheduleIfNotExists(instance, executionTime)
                    EnqueueOutcome(scheduled = recreated, replaced = recreated)
                } catch (running: TaskInstanceCurrentlyExecutingException) {
                    EnqueueOutcome(scheduled = false, rejection = REJECTION_CURRENTLY_EXECUTING)
                }
            }
        }

        ExistingPolicy.UPDATE -> {
            val existing = scheduler.getScheduledExecution(TaskInstanceId.of(taskName, instance.id))
            if (existing.isEmpty) {
                val created = scheduler.scheduleIfNotExists(instance, executionTime)
                EnqueueOutcome(scheduled = created)
            } else {
                try {
                    // Timer is preserved: only the payload is replaced.
                    scheduler.reschedule(
                        TaskInstanceId.of(taskName, instance.id),
                        existing.get().executionTime,
                        instance.data,
                    )
                    EnqueueOutcome(scheduled = true, updated = true)
                } catch (notFound: TaskInstanceNotFoundException) {
                    val recreated = scheduler.scheduleIfNotExists(instance, executionTime)
                    EnqueueOutcome(scheduled = recreated)
                } catch (running: TaskInstanceCurrentlyExecutingException) {
                    EnqueueOutcome(scheduled = false, rejection = REJECTION_CURRENTLY_EXECUTING)
                }
            }
        }
    }

    /**
     * Schedules a raw envelope. The spike uses this for engine-level scenarios that the SPI
     * trigger types cannot express (sub-15-minute intervals, deliberately corrupt payloads).
     */
    fun enqueueEnvelope(envelope: WorkEnvelope, executionTime: Instant): Boolean {
        val taskName = if (envelope.triggerKind == WorkEnvelope.TRIGGER_PERIODIC) {
            PERIODIC_TASK
        } else {
            ONE_TIME_TASK
        }
        return scheduler.scheduleIfNotExists(TaskInstance(taskName, envelope.workId, envelope), executionTime)
    }

    /**
     * Cancels a scheduled work item by its stable id.
     *
     * The user id may be registered under any of the supported scheduler task names, so all of them
     * are checked. The result is verified against the table instead of assumed: the engine works on
     * its own connections, and a cancel is only successful when nothing is registered under the id
     * any more.
     */
    fun cancel(workId: String): CancelOutcome {
        val registered = SUPPORTED_TASK_NAMES.filter { isRegistered(it, workId) }
        if (registered.isEmpty()) {
            return CancelOutcome(cancelled = false, rejection = REJECTION_NOT_FOUND)
        }

        var currentlyExecuting = false
        registered.forEach { taskName ->
            if (cancelRegistration(taskName, workId) == REJECTION_CURRENTLY_EXECUTING) {
                currentlyExecuting = true
            }
        }

        val remaining = SUPPORTED_TASK_NAMES.filter { isRegistered(it, workId) }
        val cancelled = remaining.isEmpty()
        return CancelOutcome(
            cancelled = cancelled,
            rejection = if (!cancelled && currentlyExecuting) REJECTION_CURRENTLY_EXECUTING else null,
            multipleRegistrations = registered.size > 1,
        )
    }

    /** Registrations of the same user id under a different scheduler task name. */
    private fun foreignRegistrations(taskName: String, workId: String): List<String> =
        SUPPORTED_TASK_NAMES.filter { it != taskName }.filter { isRegistered(it, workId) }

    /** True when the user id is registered under [taskName]. Read straight from the table. */
    private fun isRegistered(taskName: String, workId: String): Boolean =
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "select 1 from " + config.tableName + " where task_name = ? and task_instance = ?"
            ).use { statement ->
                statement.setString(1, taskName)
                statement.setString(2, workId)
                statement.executeQuery().use { rs -> rs.next() }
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
                "select task_name, task_instance, task_data, execution_time, picked, version, " +
                    "last_success, last_failure, consecutive_failures " +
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

    /** Resolves a scheduled item's payload through the engine's own deserialization path. */
    fun payloadOf(workId: String): WorkEnvelope? {
        val row = rawRows().firstOrNull { it.taskInstance == workId } ?: return null
        return EnvelopeCodec.decode(String(row.taskData, Charsets.UTF_8))
    }

    override fun close() {
        // Cancel the coroutine bridge first: a running Core worker has to unwind before the
        // engine's executor can be shut down, otherwise `stop()` blocks on the worker.
        bridgeJob.cancel()
        scheduler.stop()
    }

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

    private fun taskNameFor(trigger: TaskTrigger): String = when (trigger) {
        is TaskTrigger.Periodic -> PERIODIC_TASK
        else -> ONE_TIME_TASK
    }

    private fun executionTimeFor(trigger: TaskTrigger): Instant = when (trigger) {
        is TaskTrigger.OneTime -> Instant.now().plusMillis(trigger.initialDelayMs)
        is TaskTrigger.Exact -> Instant.ofEpochMilli(trigger.atEpochMillis)
        is TaskTrigger.Periodic -> Instant.now().plusMillis(trigger.initialDelayMs)
        else -> Instant.now()
    }
}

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
