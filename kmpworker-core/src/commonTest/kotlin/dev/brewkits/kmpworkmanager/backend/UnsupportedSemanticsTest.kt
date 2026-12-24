package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ALL_TASK_CANCELLATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.EXECUTION_HISTORY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.NETWORK_CONSTRAINTS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.ONE_TIME
import dev.brewkits.kmpworkmanager.backend.BackendCapability.PERIODIC
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TAG_CANCELLATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_CANCELLATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_CHAINS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_DEADLINE
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_QUERY
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_STATE_OBSERVATION
import dev.brewkits.kmpworkmanager.backend.BackendCapability.TASK_TAGS
import dev.brewkits.kmpworkmanager.backend.BackendCapability.WORKER_TYPE_CANCELLATION
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Issue #7: unsupported backend capabilities and operations must fail explicitly.
 *
 * An unsupported operation is never reported as a successful no-op, an empty successful query
 * is never reported as unsupported, and an unknown task state is never used to hide an
 * unsupported observation.
 */
@OptIn(InternalKmpWorkManagerApi::class)
class UnsupportedSemanticsTest {

    private open class TestBackend(
        supported: Set<BackendCapability> = setOf(ONE_TIME)
    ) : PlatformBackend {
        override val descriptor = BackendDescriptor(BackendId("test"), "Test", BACKEND_SPI_MAJOR)
        override val capabilities = BackendCapabilities(
            supported.map { CapabilitySupport(it, Guarantee.BEST_EFFORT) }.toSet()
        )
        var enqueues = 0
        var queries = 0
        var cancels = 0

        override fun start(context: BackendContext) = Unit

        override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
            enqueues++
            return BackendResult.Success(ScheduleReceipt(request.id))
        }

        override suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<dev.brewkits.kmpworkmanager.background.domain.QueriedTask>> {
            queries++
            return BackendResult.Success(emptyList())
        }

        override fun cancel(id: String): BackendResult<Unit> {
            cancels++
            return BackendResult.Success(Unit)
        }

        override suspend fun close() = Unit
    }

    private val emptyFactory = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = null
    }

    private fun request(id: String = "task") = BackendTaskRequest(id, TaskTrigger.OneTime(), "worker")

    @Test
    fun unsupportedQueryIsNotAnEmptySuccess() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(
                BackendResult.Unsupported(TASK_QUERY),
                runtime.operations.queryTasks(BackendTaskQuery())
            )
            assertEquals(0, backend.queries, "An unsupported query must not reach the backend")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun supportedQueryWithoutMatchesIsAnEmptySuccess() = runTest {
        val backend = TestBackend(supported = setOf(TASK_QUERY))
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(BackendResult.Success(emptyList()), runtime.operations.queryTasks(BackendTaskQuery()))
            assertEquals(1, backend.queries)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun unsupportedObservationIsNotAnUnknownState() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            val result = runtime.operations.observeTaskState("task")
            assertEquals(BackendResult.Unsupported(TASK_STATE_OBSERVATION), result)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun supportedObservationOfAnUnknownTaskEmitsUnknownState() = runTest {
        val backend = object : TestBackend(supported = setOf(TASK_STATE_OBSERVATION)) {
            override fun observeTaskState(id: String) = BackendResult.Success(flowOf(TaskState.Unknown))
        }
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            val result = runtime.operations.observeTaskState("task")
            assertTrue(result is BackendResult.Success)
            assertEquals(TaskState.Unknown, (result as BackendResult.Success).value.first())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun unsupportedCancellationIsNotASuccessfulNoOp() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(BackendResult.Unsupported(TASK_CANCELLATION), runtime.operations.cancel("task"))
            assertEquals(BackendResult.Unsupported(ALL_TASK_CANCELLATION), runtime.operations.cancelAll())
            assertEquals(BackendResult.Unsupported(TAG_CANCELLATION), runtime.operations.cancelByTag("tag"))
            assertEquals(BackendResult.Unsupported(WORKER_TYPE_CANCELLATION), runtime.operations.cancelByWorkerKey("worker"))
            assertEquals(0, backend.cancels, "An unsupported cancellation must not reach the backend")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun supportedCancellationReachesTheBackend() = runTest {
        val backend = TestBackend(supported = setOf(TASK_CANCELLATION))
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(BackendResult.Success(Unit), runtime.operations.cancel("task"))
            assertEquals(1, backend.cancels)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun unsupportedTriggerAndConstraintAreRejectedBeforeDispatch() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(
                BackendResult.Unsupported(PERIODIC),
                runtime.operations.enqueue(request().copy(trigger = TaskTrigger.Periodic(900_000)))
            )
            assertEquals(
                BackendResult.Unsupported(NETWORK_CONSTRAINTS),
                runtime.operations.enqueue(request().copy(constraints = Constraints(requiresNetwork = true)))
            )
            assertEquals(
                BackendResult.Unsupported(TASK_TAGS),
                runtime.operations.enqueue(request().copy(tags = setOf("tag")))
            )
            assertEquals(0, backend.enqueues, "An unsupported request must not reach the backend")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun unsupportedCombinationIsRejectedBeforeDispatch() = runTest {
        val backend = TestBackend(supported = setOf(PERIODIC, TASK_DEADLINE, ONE_TIME))
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            // A deadline on periodic work is self-contradictory and rejected even though both
            // capabilities are declared.
            val result = runtime.operations.enqueue(
                request().copy(
                    trigger = TaskTrigger.Periodic(900_000),
                    deadlineEpochMillis = Long.MAX_VALUE
                )
            )
            assertEquals(
                BackendResult.Unsupported(TASK_DEADLINE, "Periodic work does not support a deadline: the task repeats indefinitely"),
                result
            )
            assertEquals(0, backend.enqueues)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun anExpiredDeadlineIsRejectedExplicitly() = runTest {
        val backend = TestBackend(supported = setOf(ONE_TIME, TASK_DEADLINE))
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            val result = runtime.operations.enqueue(request().copy(deadlineEpochMillis = 1L))
            assertTrue(result is BackendResult.Rejected)
            assertEquals(RejectionReason.DEADLINE_ALREADY_PASSED, (result as BackendResult.Rejected).reason)
            assertEquals(0, backend.enqueues)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun declaredCapabilityWithAnUnsupportedResultIsPreserved() = runTest {
        val backend = object : TestBackend(supported = setOf(TASK_QUERY)) {
            override suspend fun queryTasks(query: BackendTaskQuery) =
                BackendResult.Unsupported(TASK_QUERY, "not available in this build")
        }
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            assertEquals(
                BackendResult.Unsupported(TASK_QUERY, "not available in this build"),
                runtime.operations.queryTasks(BackendTaskQuery())
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun backendFailureIsDistinctFromUnsupportedAndRejection() = runTest {
        val failure = IllegalStateException("backend exploded")
        val backend = object : TestBackend(supported = setOf(ONE_TIME, TASK_CANCELLATION, EXECUTION_HISTORY)) {
            override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> =
                BackendResult.Failure(failure, retryable = true)

            override suspend fun getExecutionHistory(limit: Int): BackendResult<List<dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord>> =
                BackendResult.Rejected(RejectionReason.QUOTA)
        }
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            val enqueue = runtime.operations.enqueue(request())
            assertTrue(enqueue is BackendResult.Failure)
            assertEquals(failure, (enqueue as BackendResult.Failure).cause)
            assertTrue((enqueue as BackendResult.Failure).retryable)

            val history = runtime.operations.getExecutionHistory(10)
            assertTrue(history is BackendResult.Rejected)
            assertEquals(RejectionReason.QUOTA, (history as BackendResult.Rejected).reason)
            assertNotEquals<BackendResult<*>>(enqueue, history)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun unsupportedChainIsRejectedBeforeDispatch() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            val request = BackendChainRequest("chain", listOf(listOf(TaskRequest("worker"))))
            assertEquals(BackendResult.Unsupported(TASK_CHAINS), runtime.operations.enqueueChain(request))
            val invalid = runtime.operations.enqueueChain(request.copy(policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP))
            assertEquals(RejectionReason.INVALID_REQUEST, assertIs<BackendResult.Rejected>(invalid).reason)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aFollowUpPolicyOnAChainIsRejectedBeforeDispatch() = runTest {
        var dispatched = 0
        val backend = object : TestBackend(setOf(TASK_CHAINS)) {
            override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> {
                dispatched++
                return BackendResult.Success(ScheduleReceipt(request.id))
            }
        }
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            val request = BackendChainRequest("chain", listOf(listOf(TaskRequest("worker"))))
            assertIs<BackendResult.Success<ScheduleReceipt>>(runtime.operations.enqueueChain(request))

            val result = runtime.operations.enqueueChain(request.copy(policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP))
            assertEquals(1, dispatched, "The chain's follow-up policy reached the backend")
            assertEquals(RejectionReason.INVALID_REQUEST, assertIs<BackendResult.Rejected>(result).reason)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aStandaloneFollowUpRequiresTheFollowUpCapability() = runTest {
        val backend = TestBackend()
        val runtime = BackendRuntime.create(backend, emptyFactory)
        try {
            val followUp = request().copy(policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            assertEquals(BackendResult.Unsupported(BackendCapability.FOLLOW_UP_SCHEDULING), runtime.operations.enqueue(followUp))
            assertEquals(0, backend.enqueues)
        } finally {
            runtime.close()
        }
    }

    /**
     * Every capability of the public model is either gated by a request field, gated by an
     * operation, or describes a backend behaviour that is not a request gate. The list below
     * is the contract: a new capability must be classified here.
     */
    @Test
    fun everyCapabilityIsClassified() {
        val requestGated = setOf(
            BackendCapability.ONE_TIME,
            BackendCapability.PERIODIC,
            BackendCapability.EXACT_TIME,
            BackendCapability.WINDOWED,
            BackendCapability.CONTENT_URI,
            BackendCapability.PERIODIC_FLEX,
            BackendCapability.DEVICE_IDLE,
            BackendCapability.ALLOW_WHILE_IDLE,
            BackendCapability.BATTERY_CONSTRAINTS,
            BackendCapability.STORAGE_CONSTRAINTS,
            BackendCapability.NETWORK_CONSTRAINTS,
            BackendCapability.UNMETERED_NETWORK_CONSTRAINT,
            BackendCapability.CHARGING_CONSTRAINT,
            BackendCapability.TASK_TAGS,
            BackendCapability.TASK_DEADLINE,
            // The one-follow-up policy is a request field: a request that asks for it needs
            // a backend that can keep the one-follow-up bound.
            BackendCapability.FOLLOW_UP_SCHEDULING
        )
        val operationGated = setOf(
            BackendCapability.TASK_CANCELLATION,
            BackendCapability.ALL_TASK_CANCELLATION,
            BackendCapability.TAG_CANCELLATION,
            BackendCapability.WORKER_TYPE_CANCELLATION,
            BackendCapability.TASK_STATE_OBSERVATION,
            BackendCapability.TASK_QUERY,
            BackendCapability.EXECUTION_HISTORY,
            BackendCapability.TASK_CHAINS,
            BackendCapability.CHAIN_PROGRESS,
            // The observation of one execution is an operation: a backend that cannot report
            // it says so instead of resolving every wait with a made-up answer.
            BackendCapability.EXECUTION_OUTCOME_OBSERVATION
        )
        // Backend behaviour claims: they describe what the backend guarantees, not a request
        // field the runtime can gate. IMMEDIATE_EXECUTION in particular is not a gate: a plain
        // one-time task without a delay is not an "immediate execution" request.
        val behaviourOnly = setOf(
            // A calendar recurrence is a backend behaviour claim as well: no request field
            // of the SPI v1 model produces it.
            BackendCapability.CALENDAR_RECURRENCE,
            BackendCapability.PERSISTENT_SCHEDULE,
            BackendCapability.PROCESS_DEATH_RECOVERY,
            BackendCapability.BOOT_RECOVERY,
            BackendCapability.IMMEDIATE_EXECUTION
        )

        assertEquals(
            BackendCapability.entries.toSet(),
            requestGated + operationGated + behaviourOnly
        )

        // Every request-gated capability is really produced by the request validation.
        val produced = mutableSetOf<BackendCapability>()
        produced += request().copy(trigger = TaskTrigger.OneTime()).requiredCapabilities()
        produced += request().copy(trigger = TaskTrigger.Periodic(900_000)).requiredCapabilities()
        produced += request().copy(trigger = TaskTrigger.Periodic(900_000, flexMs = 1000)).requiredCapabilities()
        produced += request().copy(trigger = TaskTrigger.Exact(Long.MAX_VALUE)).requiredCapabilities()
        produced += request().copy(trigger = TaskTrigger.Windowed(1L, 2L)).requiredCapabilities()
        produced += request().copy(trigger = TaskTrigger.ContentUri("content://x")).requiredCapabilities()
        produced += request().copy(constraints = Constraints(requiresNetwork = true)).requiredCapabilities()
        produced += request().copy(constraints = Constraints(requiresUnmeteredNetwork = true)).requiredCapabilities()
        produced += request().copy(constraints = Constraints(requiresCharging = true)).requiredCapabilities()
        produced += request().copy(constraints = Constraints(allowWhileIdle = true)).requiredCapabilities()
        produced += request().copy(
            constraints = Constraints(
                systemConstraints = setOf(
                    dev.brewkits.kmpworkmanager.background.domain.SystemConstraint.DEVICE_IDLE,
                    dev.brewkits.kmpworkmanager.background.domain.SystemConstraint.ALLOW_LOW_BATTERY,
                    dev.brewkits.kmpworkmanager.background.domain.SystemConstraint.ALLOW_LOW_STORAGE
                )
            )
        ).requiredCapabilities()
        produced += request().copy(tags = setOf("tag")).requiredCapabilities()
        produced += request().copy(deadlineEpochMillis = Long.MAX_VALUE).requiredCapabilities()
        produced += request()
            .copy(policy = dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
            .requiredCapabilities()

        assertEquals(requestGated, produced)
    }
}
