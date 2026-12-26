package dev.brewkits.kmpworkmanager.jvm.durable

import androidx.room3.RoomDatabase
import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendDescriptor
import dev.brewkits.kmpworkmanager.backend.BackendId
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.durable.room.DurableClock
import dev.brewkits.kmpworkmanager.durable.room.RoomDurableBackend
import dev.brewkits.kmpworkmanager.durable.room.RoomDurableConfig
import dev.brewkits.kmpworkmanager.durable.room.roomDurableBackendCapabilities
import kotlinx.coroutines.flow.Flow

/**
 * The capability table of the durable JVM backend (Room Scheduler Engine).
 *
 * It is the capability table of the shared Room backend: the JVM artifact delegates to the
 * cross-platform implementation (issues #87-#91).
 */
val durableJvmBackendCapabilities: BackendCapabilities = roomDurableBackendCapabilities

/**
 * The durable JVM backend — a JVM-facing facade over the Room Scheduler Engine.
 *
 * Scheduler state and KMP metadata live in the caller-owned [RoomDatabase] and commit in one
 * Room transaction. The backend never closes the database and never deletes committed work.
 *
 * ```kotlin
 * val backend = DurableJvmBackend(roomDatabase)
 * val runtime = BackendRuntime.create(backend = backend, workerFactory = myFactory)
 * ```
 *
 * The first release is single-process: one engine owner per database. A second live owner is
 * refused explicitly; a crashed owner is replaced after its owner lease expires. Execution is
 * at-least-once; exactly-once is never claimed.
 */
@Suppress("TooManyFunctions")
class DurableJvmBackend(
    database: RoomDatabase,
    config: DurableBackendConfig = DurableBackendConfig()
) : PlatformBackend {

    private val room = RoomDurableBackend(database, config.toRoomConfig())

    override val descriptor: BackendDescriptor = BackendDescriptor(
        id = BackendId("jvm-durable"),
        displayName = "KMP Work Manager durable JVM backend",
        spiMajor = BACKEND_SPI_MAJOR
    )

    override val capabilities: BackendCapabilities get() = room.capabilities

    override fun start(context: BackendContext) = room.start(context)

    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> =
        room.enqueue(request)

    override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> =
        room.enqueueChain(request)

    override fun cancel(id: String): BackendResult<Unit> = room.cancel(id)

    override fun cancelAll(): BackendResult<Unit> = room.cancelAll()

    override fun cancelByTag(tag: String): BackendResult<Unit> = room.cancelByTag(tag)

    override fun cancelByWorkerKey(workerKey: String): BackendResult<Unit> = room.cancelByWorkerKey(workerKey)

    override fun observeTaskState(id: String): BackendResult<Flow<TaskState>> = room.observeTaskState(id)

    override suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>> =
        room.queryTasks(query)

    override suspend fun getExecutionHistory(limit: Int): BackendResult<List<ExecutionRecord>> =
        room.getExecutionHistory(limit)

    override suspend fun clearExecutionHistory(): BackendResult<Unit> = room.clearExecutionHistory()

    override fun flushPendingProgress(): BackendResult<Unit> = room.flushPendingProgress()

    override suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> =
        room.runNow(request)

    override suspend fun awaitExecution(executionId: ExecutionId): BackendResult<ExecutionOutcome> =
        room.awaitExecution(executionId)

    override suspend fun close() = room.close()

    /**
     * The work items this build could not resolve.
     *
     * A renamed worker key, an unsupported payload version or a corrupt record end up here:
     * they are never executed blindly and never dropped. The payload bytes are preserved in
     * the database, so that the consumer can repair the item.
     */
    fun unresolvedWork(): List<DurableUnresolvedWork> = room.unresolvedWork()

    /**
     * Removes the metadata of the work items that finished before [beforeEpochMillis].
     *
     * Only terminal work is pruned; pending, retrying and unresolved work is never touched.
     */
    fun purgeTerminalHistory(beforeEpochMillis: Long): Int = room.purgeTerminalHistory(beforeEpochMillis)

    /**
     * The metadata of the persisted work, as JSON lines. It never contains the worker input.
     */
    fun exportMetadata(): String = room.exportMetadata()

    companion object {
        /** The platform identifier of the records this backend writes. */
        const val PLATFORM: String = "jvm-durable"
    }
}

/** Translates the JVM configuration onto the shared Room backend configuration. */
internal fun DurableBackendConfig.toRoomConfig(): RoomDurableConfig = RoomDurableConfig(
    legacySchedulerTable = tableName,
    pollingIntervalMs = pollingInterval.toMillis().coerceAtLeast(1L),
    heartbeatIntervalMs = heartbeatInterval.toMillis().coerceAtLeast(1L),
    missedHeartbeatsLimit = missedHeartbeatsLimit.coerceAtLeast(1),
    shutdownMaxWaitMs = shutdownMaxWait.toMillis().coerceAtLeast(0L),
    defaultMaxRetries = defaultMaxRetries,
    defaultMissedRunPolicy = missedRunPolicy,
    maxConcurrentExecutions = maxConcurrentExecutions.coerceAtLeast(1),
    clock = DurableClock { clock.millis() },
    platformName = DurableJvmBackend.PLATFORM
)
