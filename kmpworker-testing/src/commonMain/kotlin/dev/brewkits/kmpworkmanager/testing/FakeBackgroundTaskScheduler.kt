package dev.brewkits.kmpworkmanager.testing

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowRejection
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskChain
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.CompletableDeferred

/**
 * Test double for [BackgroundTaskScheduler].
 *
 * Captures all scheduling calls so tests can assert on them without touching
 * the real Android WorkManager scheduler or the JVM backend.
 *
 * **Usage:**
 * ```kotlin
 * val fakeScheduler = FakeBackgroundTaskScheduler()
 *
 * // Exercise code under test
 * myViewModel.scheduleSync(fakeScheduler)
 *
 * // Assert
 * assertEquals(1, fakeScheduler.enqueuedTasks.size)
 * assertEquals("SyncWorker", fakeScheduler.enqueuedTasks.first().workerClassName)
 * assertTrue(fakeScheduler.cancelledIds.isEmpty())
 * ```
 *
 */
class FakeBackgroundTaskScheduler(
    /** Default result returned by [enqueue]. Override per test if needed. */
    private val defaultResult: ScheduleResult = ScheduleResult.ACCEPTED
) : BackgroundTaskScheduler {

    // ── Recorded calls ────────────────────────────────────────────────────────

    /** All tasks passed to [enqueue], in call order. */
    val enqueuedTasks: MutableList<EnqueuedTask> = mutableListOf()

    /** IDs passed to [cancel]. */
    val cancelledIds: MutableList<String> = mutableListOf()

    /** Tags passed to [cancelByTag], in call order. */
    val cancelledTags: MutableList<String> = mutableListOf()

    /** Worker class names passed to [cancelByWorkerClass], in call order. */
    val cancelledWorkerClasses: MutableList<String> = mutableListOf()

    /** True if [cancelAll] was called at least once. */
    var cancelAllCalled: Boolean = false
        private set

    /** All chains passed to [enqueueChain], in call order. */
    val enqueuedChains: MutableList<EnqueuedChain> = mutableListOf()

    /** Number of times [flushPendingProgress] was called. */
    var flushCount: Int = 0
        private set

    /** The executions that a run-now request started, in call order. */
    val startedExecutions: MutableList<ExecutionId> = mutableListOf()

    /** The outcome of every execution that finished. */
    val executionOutcomes: MutableMap<ExecutionId, ExecutionOutcome> = mutableMapOf()

    /** The executions that are still running: their outcome is not known yet. */
    private val runningExecutions: MutableMap<ExecutionId, CompletableDeferred<ExecutionOutcome>> = mutableMapOf()

    /** The execution that the last run-now request of a task started, if any. */
    private val executionByTask: MutableMap<String, ExecutionId> = mutableMapOf()

    /** How many executions the fake starts; the ids are readable, not random. */
    private var executionCounter: Int = 0

    // ── BackgroundTaskScheduler implementation ─────────────────────────────

    override suspend fun enqueue(
        id: String,
        trigger: TaskTrigger,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String>,
        deadlineMs: Long?
    ): ScheduleResult {
        enqueuedTasks += EnqueuedTask(id, trigger, workerClassName, constraints, inputJson, policy, tags, deadlineMs)
        return defaultResult
    }

    override fun cancel(id: String) {
        cancelledIds += id
    }

    override fun cancelAll() {
        cancelAllCalled = true
    }

    override fun cancelByTag(tag: String) {
        cancelledTags += tag
    }

    override fun cancelByWorkerClass(workerClassName: String) {
        cancelledWorkerClasses += workerClassName
    }

    override fun flushPendingProgress() {
        flushCount++
    }

    override fun beginWith(task: TaskRequest): TaskChain =
        TaskChain(this, listOf(task))

    override fun beginWith(tasks: List<TaskRequest>): TaskChain =
        TaskChain(this, tasks)

    override suspend fun enqueueChain(chain: TaskChain, id: String?, policy: ExistingPolicy) {
        enqueuedChains += EnqueuedChain(chain, id, policy)
    }

    override suspend fun getExecutionHistory(limit: Int): List<ExecutionRecord> = emptyList()

    override suspend fun clearExecutionHistory() {}

    /**
     * Starts the registered task [id] right now.
     *
     * The fake has no separate worker-start callback. Repeated requests share the same
     * accepted execution until [finishExecution] is called. Use [BackendContractSuite]
     * to verify follow-up scheduling against a backend with real worker callbacks.
     */
    override suspend fun runNow(id: String): RunNowOutcome {
        if (id.isBlank()) {
            return RunNowOutcome.Rejected(
                RunNowRejection.INVALID_REQUEST,
                "The task id must not be blank"
            )
        }
        if (!enqueuedTasks.any { it.id == id }) return RunNowOutcome.UnknownTask
        val running = executionByTask[id]
        if (running != null && running in runningExecutions) {
            return RunNowOutcome.Coalesced(running)
        }
        val executionId = ExecutionId("fake-execution-${++executionCounter}")
        executionByTask[id] = executionId
        runningExecutions[executionId] = CompletableDeferred()
        startedExecutions += executionId
        return RunNowOutcome.Started(executionId)
    }

    /**
     * Awaits the outcome of one execution.
     *
     * An execution that the fake never started answers with [ExecutionOutcome.Unknown]
     * instead of waiting for an outcome that cannot arrive.
     */
    override suspend fun awaitExecution(executionId: ExecutionId): ExecutionOutcome {
        executionOutcomes[executionId]?.let { return it }
        val running = runningExecutions[executionId] ?: return ExecutionOutcome.Unknown
        return running.await()
    }

    /**
     * Finishes an execution that a run-now request started.
     *
     * The waiters of that execution - the ones that called [awaitExecution] - are woken with
     * [outcome].
     */
    fun finishExecution(executionId: ExecutionId, outcome: ExecutionOutcome = ExecutionOutcome.Succeeded(null)) {
        executionOutcomes[executionId] = outcome
        runningExecutions.remove(executionId)?.complete(outcome)
    }

    // ── Test helpers ───────────────────────────────────────────────────────

    /** Clears all recorded state. Useful for reuse across test cases. */
    fun reset() {
        enqueuedTasks.clear()
        cancelledIds.clear()
        cancelledTags.clear()
        cancelledWorkerClasses.clear()
        cancelAllCalled = false
        enqueuedChains.clear()
        flushCount = 0
        startedExecutions.clear()
        executionOutcomes.clear()
        runningExecutions.clear()
        executionByTask.clear()
        executionCounter = 0
    }

    /** Returns true if a task with [workerClassName] was enqueued. */
    fun hasEnqueued(workerClassName: String): Boolean =
        enqueuedTasks.any { it.workerClassName == workerClassName }

    /** Returns true if a task with [id] was cancelled. */
    fun hasCancelled(id: String): Boolean = id in cancelledIds

    /**
     * Returns true if a task with [id] was enqueued AND has NOT been cancelled — by [cancel]
     * or by [cancelAll].
     *
     * The [cancelAll] half was missing: that method sets [cancelAllCalled] without adding
     * anything to [cancelledIds], so this used to report a task as still pending after every
     * task had been cancelled. [pendingTaskCount] already handled it, which meant the two
     * helpers gave contradictory answers to the same question — and a consumer asserting
     * "nothing pending after cancelAll" the natural way, per id, got a green test on a wrong
     * answer. In a module whose whole job is letting other people assert, that is the worst
     * shape a bug can take.
     */
    fun isPending(id: String): Boolean =
        !cancelAllCalled && enqueuedTasks.any { it.id == id } && id !in cancelledIds

    /**
     * Returns the number of currently pending tasks (enqueued minus cancelled).
     * Note: if [cancelAll] was called, all enqueued tasks are considered cancelled.
     */
    fun pendingTaskCount(): Int {
        if (cancelAllCalled) return 0
        return enqueuedTasks.count { it.id !in cancelledIds }
    }

    // ── Data classes ───────────────────────────────────────────────────────

    data class EnqueuedTask(
        val id: String,
        val trigger: TaskTrigger,
        val workerClassName: String,
        val constraints: Constraints,
        val inputJson: String?,
        val policy: ExistingPolicy,
        val tags: Set<String> = emptySet(),
        val deadlineMs: Long? = null
    )

    data class EnqueuedChain(
        val chain: TaskChain,
        val id: String?,
        val policy: ExistingPolicy
    )
}
