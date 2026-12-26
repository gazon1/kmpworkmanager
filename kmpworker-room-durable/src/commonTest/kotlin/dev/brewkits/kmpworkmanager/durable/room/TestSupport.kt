package dev.brewkits.kmpworkmanager.durable.room

import dev.brewkits.kmpworkmanager.backend.BackendConfiguration
import dev.brewkits.kmpworkmanager.backend.BackendContext
import dev.brewkits.kmpworkmanager.backend.BackendExecutionHost
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.delay

internal class MutableClock(var now: Long) : DurableClock {
    override fun nowMillis(): Long = now
    fun advance(millis: Long) {
        now += millis
    }
}

internal class RecordingHost(
    private val supported: Set<String> = emptySet(),
    private val onExecute: suspend (BackendExecutionRequest) -> WorkerResult =
        { WorkerResult.Success("done") }
) : BackendExecutionHost {
    val requests = mutableListOf<BackendExecutionRequest>()
    val logs = mutableListOf<String>()
    var active = 0
    var maxActive = 0

    override suspend fun execute(request: BackendExecutionRequest): WorkerResult {
        requests += request
        active++
        if (active > maxActive) maxActive = active
        try {
            return onExecute(request)
        } finally {
            active--
        }
    }

    override fun supports(workerKey: String): Boolean =
        supported.isEmpty() || workerKey in supported

    fun logger(): BackendLogger = BackendLogger { level, tag, message, _ ->
        logs += "${level}: ${tag}: ${message}"
    }

    fun countOf(workId: String): Int = requests.count { it.taskId == workId }
}

internal fun BackendResult<ScheduleReceipt>.receipt(): ScheduleReceipt = when (this) {
    is BackendResult.Success -> value
    else -> error("expected a successful receipt, got $this")
}

internal fun <T> BackendResult<T>.valueOrError(): T = when (this) {
    is BackendResult.Success -> value
    else -> error("expected a successful result, got $this")
}

internal fun oneTime(
    id: String,
    workerKey: String = "worker",
    delayMillis: Long = 0,
    inputJson: String? = null,
    policy: ExistingPolicy = ExistingPolicy.REPLACE,
    tags: Set<String> = emptySet(),
    isIdempotent: Boolean = true,
    constraints: Constraints = Constraints()
): BackendTaskRequest = BackendTaskRequest(
    id = id,
    trigger = TaskTrigger.OneTime(initialDelayMs = delayMillis),
    workerKey = workerKey,
    inputJson = inputJson,
    constraints = constraints,
    tags = tags,
    policy = policy,
    isIdempotent = isIdempotent
)

internal fun periodic(
    id: String,
    workerKey: String = "worker",
    intervalMillis: Long = 900_000L,
    initialDelayMillis: Long = 0,
    inputJson: String? = null,
    policy: ExistingPolicy = ExistingPolicy.REPLACE,
    tags: Set<String> = emptySet(),
    isIdempotent: Boolean = true
): BackendTaskRequest = BackendTaskRequest(
    id = id,
    trigger = TaskTrigger.Periodic(
        intervalMs = intervalMillis,
        initialDelayMs = initialDelayMillis
    ),
    workerKey = workerKey,
    inputJson = inputJson,
    tags = tags,
    policy = policy,
    isIdempotent = isIdempotent
)

internal fun fastConfig(
    clock: DurableClock,
    pollingIntervalMs: Long = 20L,
    heartbeatIntervalMs: Long = 80L,
    missedHeartbeatsLimit: Int = 4,
    defaultMaxRetries: Int = 2,
    maxConcurrentExecutions: Int = 1,
    defaultMissedRunPolicy: DurableMissedRunPolicy = DurableMissedRunPolicy(),
    ownerLeaseDurationMs: Long? = null,
    shutdownMaxWaitMs: Long = 3_000L
): RoomDurableConfig = RoomDurableConfig(
    pollingIntervalMs = pollingIntervalMs,
    heartbeatIntervalMs = heartbeatIntervalMs,
    missedHeartbeatsLimit = missedHeartbeatsLimit,
    ownerLeaseDurationMs = ownerLeaseDurationMs,
    shutdownMaxWaitMs = shutdownMaxWaitMs,
    defaultMaxRetries = defaultMaxRetries,
    defaultMissedRunPolicy = defaultMissedRunPolicy,
    maxConcurrentExecutions = maxConcurrentExecutions,
    clock = clock
)

internal suspend fun awaitCondition(
    timeoutMillis: Long = 10_000L,
    description: String = "the condition",
    condition: suspend () -> Boolean
) {
    val deadline = platformEpochMillis() + timeoutMillis
    while (platformEpochMillis() < deadline) {
        if (condition()) return
        delay(15)
    }
    if (!condition()) {
        throw AssertionError("Timed out after ${timeoutMillis}ms waiting for $description")
    }
}

internal suspend fun awaitConditionOrFalse(
    timeoutMillis: Long = 1_000L,
    condition: suspend () -> Boolean
): Boolean {
    val deadline = platformEpochMillis() + timeoutMillis
    while (platformEpochMillis() < deadline) {
        if (condition()) return true
        delay(15)
    }
    return condition()
}

internal fun backendContext(host: RecordingHost): BackendContext = BackendContext(
    executionHost = host,
    logger = host.logger(),
    configuration = BackendConfiguration()
)

internal suspend fun PlatformBackendCompat.start(host: RecordingHost) {
    start(backendContext(host))
}

internal typealias PlatformBackendCompat = dev.brewkits.kmpworkmanager.backend.PlatformBackend
