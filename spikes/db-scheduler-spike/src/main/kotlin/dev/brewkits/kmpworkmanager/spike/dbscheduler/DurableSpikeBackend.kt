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
    }

    private val bridgeJob: Job = SupervisorJob()
    private val observed = ConcurrentLinkedQueue<ExecutionOutcome>()
    private val scheduler: Scheduler

    init {
        SqliteSchema.initialize(dataSource)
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

        return when (request.policy) {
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
                        scheduler.reschedule(TaskInstanceId.of(taskName, request.id), executionTime, envelope)
                        EnqueueOutcome(scheduled = true, replaced = true)
                    } catch (notFound: TaskInstanceNotFoundException) {
                        // The item was executed and removed between the two statements.
                        val recreated = scheduler.scheduleIfNotExists(instance, executionTime)
                        EnqueueOutcome(scheduled = recreated, replaced = recreated)
                    } catch (running: TaskInstanceCurrentlyExecutingException) {
                        EnqueueOutcome(scheduled = false, rejection = "WORK_ITEM_CURRENTLY_EXECUTING")
                    }
                }
            }

            ExistingPolicy.UPDATE -> {
                val existing = scheduler.getScheduledExecution(TaskInstanceId.of(taskName, request.id))
                if (existing.isEmpty) {
                    val created = scheduler.scheduleIfNotExists(instance, executionTime)
                    EnqueueOutcome(scheduled = created)
                } else {
                    try {
                        // Timer is preserved: only the payload is replaced.
                        scheduler.reschedule(
                            TaskInstanceId.of(taskName, request.id),
                            existing.get().executionTime,
                            envelope,
                        )
                        EnqueueOutcome(scheduled = true, updated = true)
                    } catch (notFound: TaskInstanceNotFoundException) {
                        val recreated = scheduler.scheduleIfNotExists(instance, executionTime)
                        EnqueueOutcome(scheduled = recreated)
                    } catch (running: TaskInstanceCurrentlyExecutingException) {
                        EnqueueOutcome(scheduled = false, rejection = "WORK_ITEM_CURRENTLY_EXECUTING")
                    }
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

    /** Cancels a scheduled work item by its stable id. */
    fun cancel(workId: String): EnqueueOutcome = try {
        scheduler.cancel(TaskInstanceId.of(ONE_TIME_TASK, workId))
        EnqueueOutcome(scheduled = false)
    } catch (notFound: TaskInstanceNotFoundException) {
        EnqueueOutcome(scheduled = false, rejection = "NOT_FOUND")
    } catch (running: TaskInstanceCurrentlyExecutingException) {
        EnqueueOutcome(scheduled = false, rejection = "WORK_ITEM_CURRENTLY_EXECUTING")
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
