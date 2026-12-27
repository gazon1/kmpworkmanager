package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BACKEND_SPI_MAJOR
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.BackendChainRequest
import dev.brewkits.kmpworkmanager.backend.BackendExecutionRequest
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.Guarantee
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.backend.ScheduleReceipt
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.AfterClass
import org.junit.AssumptionViolatedException
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.rules.TestRule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The reusable conformance suite of the KMP WorkManager backend SPI.
 *
 * A backend author subclasses this class, returns one backend instance per test and runs the
 * ordinary Gradle test task:
 *
 * ```kotlin
 * class MyBackendConformanceTest : BackendConformanceTest() {
 *     override fun createBackend(scope: CoroutineScope): PlatformBackend = MyBackend(scope)
 * }
 * ```
 *
 * The suite only uses the published Core/SPI API: no internal declaration, no friend path,
 * no repository source directory and no Android dependency. A capability the backend does not
 * advertise is skipped with a reason that names the capability; a capability the backend does
 * advertise is exercised, and a missing implementation fails the run instead of being skipped.
 *
 * The suite is deterministic: it drives the backends with virtual time and waits for explicit
 * signals instead of sleeping.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
// The suite is one class of independent groups, and the groups are named after the
// guarantee they check.
@Suppress("TooManyFunctions", "FunctionNaming", "LargeClass")
abstract class BackendConformanceTest {

    /** Creates the backend instance one test runs against. */
    protected abstract fun createBackend(scope: CoroutineScope): PlatformBackend

    /** The knobs of this run. */
    protected open fun options(): ConformanceOptions = ConformanceOptions()

    /**
     * The durable seam of this run, when the backend is a durable one.
     *
     * `null` means "this run is not a durable run": the durable groups of the suite are then
     * skipped with that reason, and the report says that they were not covered.
     */
    protected open fun durableProfile(): DurableConformanceProfile? = null

    /**
     * The groups this run exercises.
     *
     * `null` means "every group of the suite". A backend that cannot express a guarantee the
     * suite checks - a durable backend has no in-memory progress channel, for example - names
     * the groups it leaves out here. A group that is left out is reported as skipped with that
     * reason; it is never counted as a pass.
     */
    protected open fun enabledGroups(): Set<String>? = null

    /** The profile of this run: a run with a durable seam is a durable run. */
    protected val profile: ConformanceProfile
        get() = if (durableProfile() != null) ConformanceProfile.DURABLE else ConformanceProfile.IN_PROCESS

    /** The wall clock of the machine, in Unix epoch milliseconds. */
    private fun now(): Long = System.currentTimeMillis()

    // ── The fixture every test owns ────────────────────────────────────────────

    private class Fixture(
        val backend: RecordingBackend,
        val runtime: BackendRuntime,
        val probe: ConformanceProbe,
        val gate: ConformanceGate
    ) {
        val capabilities: BackendCapabilities get() = backend.capabilities
        val backendId: String get() = backend.descriptor.id.value

        suspend fun close() {
            // The cleanup of a failing test must run too: a test that leaves a backend behind
            // would leak into the next one.
            runCatching { runtime.close() }
        }
    }

    private suspend fun newFixture(scope: CoroutineScope): Fixture {
        val probe = ConformanceProbe()
        val gate = ConformanceGate()
        val backend = RecordingBackend(createBackend(scope))
        val runtime = BackendRuntime.create(backend, SuiteWorkerFactory(probe, gate), scope = scope)
        register(backend)
        return Fixture(backend, runtime, probe, gate)
    }

    /** The request of a task that runs the given worker once. */
    private fun request(
        id: String,
        workerKey: String = ConformanceWorkers.SUCCESS,
        trigger: TaskTrigger = TaskTrigger.OneTime(0),
        tags: Set<String> = emptySet(),
        deadlineEpochMillis: Long? = null
    ): BackendTaskRequest = BackendTaskRequest(
        id = id,
        trigger = trigger,
        workerKey = workerKey,
        inputJson = id,
        tags = tags,
        deadlineEpochMillis = deadlineEpochMillis
    )

    /** Fails the group when the backend does not advertise [capability]. */
    private fun requireCapability(fixture: Fixture, capability: BackendCapability) {
        assumeTrue(
            "capability $capability is not advertised by backend '${fixture.backendId}'",
            fixture.capabilities.supports(capability)
        )
    }

    // ── The groups ─────────────────────────────────────────────────────────────

    @Test
    fun `the backend starts and describes itself`() = runTest(timeout = TEST_TIMEOUT) {
        runGroup(ConformanceCatalog.GROUP_STARTUP) {
            val fixture = newFixture(backgroundScope)
            try {
                assertEquals(BACKEND_SPI_MAJOR, fixture.runtime.backendDescriptor.spiMajor)
                assertEquals(fixture.capabilities, fixture.runtime.backendCapabilities)
                assertTrue(fixture.runtime.backendDescriptor.id.value.isNotBlank())
                assertTrue(fixture.runtime.backendDescriptor.displayName.isNotBlank())
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the capability declaration does not change during the life of a runtime`() =
        runTest(timeout = TEST_TIMEOUT) {
            runGroup(ConformanceCatalog.GROUP_CAPABILITY_DECLARATION) {
                val fixture = newFixture(backgroundScope)
                try {
                    val declared = fixture.capabilities
                    val exposed = fixture.runtime.backendCapabilities
                    fixture.runtime.operations.enqueue(request("immutable"))
                    assertEquals(declared, fixture.runtime.backendCapabilities)
                    assertEquals(exposed, fixture.runtime.backendCapabilities)
                    assertEquals(
                        declared.supported.map { it.capability }.toSet(),
                        fixture.capabilities.supported.map { it.capability }.toSet()
                    )
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun `an operation the backend does not implement reports Unsupported`() =
        runTest(timeout = TEST_TIMEOUT) {
            runGroup(ConformanceCatalog.GROUP_UNSUPPORTED_OPERATION) {
                val fixture = newFixture(backgroundScope)
                try {
                    val candidates: List<Pair<BackendCapability, suspend () -> BackendResult<*>>> = listOf(
                        BackendCapability.CHAIN_PROGRESS to { fixture.runtime.operations.flushPendingProgress() },
                        BackendCapability.TAG_CANCELLATION to { fixture.runtime.operations.cancelByTag("tag") },
                        BackendCapability.ALL_TASK_CANCELLATION to { fixture.runtime.operations.cancelAll() },
                        BackendCapability.WORKER_TYPE_CANCELLATION to {
                            fixture.runtime.operations.cancelByWorkerKey(ConformanceWorkers.SUCCESS)
                        },
                        BackendCapability.EXECUTION_HISTORY to { fixture.runtime.operations.getExecutionHistory(1) },
                        BackendCapability.TASK_QUERY to { fixture.runtime.operations.queryTasks(BackendTaskQuery()) },
                        BackendCapability.TASK_STATE_OBSERVATION to {
                            fixture.runtime.operations.observeTaskState("unknown")
                        }
                    )
                    val unsupported = candidates.firstOrNull { !fixture.capabilities.supports(it.first) }
                    assumeTrue(
                        "this backend implements every operation the suite knows",
                        unsupported != null
                    )
                    val capability = unsupported!!.first
                    val result = unsupported.second()
                    assertIs<BackendResult.Unsupported>(result)
                    assertEquals(capability, (result as BackendResult.Unsupported).capability)
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun `closing the runtime closes the backend once and stops the operations`() =
        runTest(timeout = TEST_TIMEOUT) {
            runGroup(ConformanceCatalog.GROUP_CLOSE) {
                val fixture = newFixture(backgroundScope)
                fixture.runtime.close()
                // The runtime closes the backend exactly once, even when it is closed twice.
                fixture.runtime.close()
                assertEquals(1, fixture.backend.closeCount)
                assertEquals(
                    BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY),
                    fixture.runtime.operations.enqueue(request("after-close"))
                )
            }
        }

    @Test
    fun `the runtime does not cancel the scope of the caller`() = runTest(timeout = TEST_TIMEOUT) {
        runGroup(ConformanceCatalog.GROUP_SCOPE_OWNERSHIP) {
            val callerScope = CoroutineScope(Job() + Dispatchers.Default)
            try {
                val probe = ConformanceProbe()
                val backend = RecordingBackend(createBackend(callerScope))
                val runtime = BackendRuntime.create(backend, ConformanceWorkerFactory(probe), scope = callerScope)
                runtime.close()
                assertTrue(
                    callerScope.coroutineContext[Job]?.isActive == true,
                    "the runtime must not cancel the caller-owned scope"
                )
            } finally {
                callerScope.cancel()
            }
        }
    }

    @Test
    fun `an operation that races the close does not fail with an unexpected error`() =
        runTest(timeout = TEST_TIMEOUT) {
            runGroup(ConformanceCatalog.GROUP_CLOSE_RACE) {
                val fixture = newFixture(backgroundScope)
                val outcome = CompletableDeferred<BackendResult<ScheduleReceipt>?>()
                val operation = launch {
                    val result = runCatching { fixture.runtime.operations.enqueue(request("race")) }
                    outcome.complete(result.getOrNull())
                }
                fixture.runtime.close()
                operation.join()
                val result = outcome.await()
                if (result != null) {
                    assertTrue(
                        result is BackendResult.Success<*> ||
                            result is BackendResult.Rejected ||
                            result is BackendResult.Unsupported,
                        "an operation that races the close reports an explicit result, got $result"
                    )
                }
            }
        }

    @Test
    fun `a callback that arrives after the close is answered instead of crashing`() =
        runTest(timeout = TEST_TIMEOUT) {
            runGroup(ConformanceCatalog.GROUP_LATE_CALLBACKS) {
                val fixture = newFixture(backgroundScope)
                val host = fixture.backend.executionHost
                assumeTrue("the backend was started and received an execution host", host != null)
                fixture.runtime.close()
                val late = runCatching {
                    host!!.execute(
                        BackendExecutionRequest("late", ConformanceWorkers.SUCCESS, "late")
                    )
                }
                assertTrue(late.isSuccess, "a late callback must not throw: ${late.exceptionOrNull()}")
            }
        }

    @Test
    fun `two runtimes do not see the work of each other`() = runTest(timeout = TEST_TIMEOUT) {
        runGroup(ConformanceCatalog.GROUP_RUNTIME_ISOLATION) {
            val first = newFixture(backgroundScope)
            val second = newFixture(backgroundScope)
            try {
                first.runtime.operations.enqueue(request("isolated"))
                val event = first.runtime.completionEvents.first { it.message == "done:isolated" }
                assertTrue(event.success)
                assertTrue(
                    second.runtime.completionEvents.replayCache.none { it.message == "done:isolated" },
                    "the second runtime must not see the work of the first one"
                )
            } finally {
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun `a failed start releases the backend`() = runTest(timeout = TEST_TIMEOUT) {
        runGroup(ConformanceCatalog.GROUP_STARTUP_FAILURE) {
            val probe = ConformanceProbe()
            val backend = FailingStartBackend(createBackend(backgroundScope))
            val failure = runCatching {
                BackendRuntime.create(backend, ConformanceWorkerFactory(probe), scope = backgroundScope)
            }
            assertTrue(failure.isFailure, "a backend that fails to start must fail the runtime")
            assertEquals(1, backend.closeCount, "a failed start must release the backend")
        }
    }

    @Test
    fun `a one time task runs its worker`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.ONE_TIME)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val result = fixture.runtime.operations.enqueue(request("one-time"))
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
                assertEquals("one-time", result.value.taskId)
                val event = fixture.runtime.completionEvents.first { it.message == "done:one-time" }
                assertTrue(event.success)
                assertEquals(ConformanceWorkers.SUCCESS, event.taskName)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the same task id can be enqueued again`() = runTest(timeout = TEST_TIMEOUT) {
        runGroup(ConformanceCatalog.GROUP_DUPLICATE_ENQUEUE) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val first = fixture.runtime.operations.enqueue(
                    request("duplicate", trigger = TaskTrigger.OneTime(options().futureDelayMs))
                )
                val second = fixture.runtime.operations.enqueue(request("duplicate"))
                assertIs<BackendResult.Success<ScheduleReceipt>>(first)
                assertIs<BackendResult.Success<ScheduleReceipt>>(second)
                assertEquals("duplicate", second.value.taskId)
                val event = fixture.runtime.completionEvents.first { it.message == "done:duplicate" }
                assertTrue(event.success)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a failing worker is reported as a failure`() = runTest(timeout = TEST_TIMEOUT) {
        runGroup(ConformanceCatalog.GROUP_WORKER_FAILURE) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.ONE_TIME)
                fixture.runtime.operations.enqueue(
                    request("failing", ConformanceWorkers.FAILURE)
                )
                val event = fixture.runtime.completionEvents.first { it.taskName == ConformanceWorkers.FAILURE }
                assertTrue(!event.success, "a failing worker is not a success")
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a worker that asks for a retry is not reported as a terminal failure`() =
        runTest(timeout = TEST_TIMEOUT) {
            runGroup(ConformanceCatalog.GROUP_WORKER_RETRY) {
                val fixture = newFixture(backgroundScope)
                try {
                    requireCapability(fixture, BackendCapability.ONE_TIME)
                    fixture.runtime.operations.enqueue(
                        request("retrying", ConformanceWorkers.RETRY)
                    )
                    fixture.probe.awaitStarted("retrying")
                    runCurrent()
                    assertTrue(
                        fixture.runtime.completionEvents.replayCache
                            .none { it.taskName == ConformanceWorkers.RETRY },
                        "a retry is not a terminal failure"
                    )
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun `a worker is closed after it ran and reports its progress`() = runTest(timeout = TEST_TIMEOUT) {
        runGroup(ConformanceCatalog.GROUP_WORKER_PROGRESS) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.ONE_TIME)
                fixture.runtime.operations.enqueue(
                    request("progress", ConformanceWorkers.PROGRESS)
                )
                val progress = fixture.runtime.progressEvents.first { it.taskId == "progress" }
                assertEquals(50, progress.progress.progress)
                val event = fixture.runtime.completionEvents.first { it.message == "done:progress" }
                assertTrue(event.success)
                assertEquals(1, fixture.probe.closeCount("progress"), "the worker is closed after it ran")
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a periodic task is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.PERIODIC)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.PERIODIC)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val result = fixture.runtime.operations.enqueue(
                    request(
                        "periodic",
                        trigger = TaskTrigger.Periodic(
                            intervalMs = TaskTrigger.Periodic.MIN_INTERVAL_MS,
                            initialDelayMs = options().futureDelayMs
                        )
                    )
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a periodic task with a flex window is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.PERIODIC_FLEX)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.PERIODIC_FLEX)
                requireCapability(fixture, BackendCapability.PERIODIC)
                val result = fixture.runtime.operations.enqueue(
                    request(
                        "flex",
                        trigger = TaskTrigger.Periodic(
                            intervalMs = TaskTrigger.Periodic.MIN_INTERVAL_MS,
                            flexMs = TaskTrigger.Periodic.MIN_INTERVAL_MS / 2,
                            initialDelayMs = options().futureDelayMs
                        )
                    )
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `an exact time task is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.EXACT_TIME)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.EXACT_TIME)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val result = fixture.runtime.operations.enqueue(
                    request(
                        "exact",
                        trigger = TaskTrigger.Exact(now() + options().futureDelayMs)
                    )
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a windowed task is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.WINDOWED)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.WINDOWED)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val result = fixture.runtime.operations.enqueue(
                    request(
                        "windowed",
                        trigger = TaskTrigger.Windowed(
                            earliest = now() + options().futureDelayMs,
                            latest = now() + 2 * options().futureDelayMs
                        )
                    )
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a content uri task is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.CONTENT_URI)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.CONTENT_URI)
                val result = fixture.runtime.operations.enqueue(
                    request("content", trigger = TaskTrigger.ContentUri("content://conformance/test"))
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a task that asks for immediate execution runs`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.IMMEDIATE_EXECUTION)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.IMMEDIATE_EXECUTION)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                assertIs<BackendResult.Success<ScheduleReceipt>>(
                    fixture.runtime.operations.enqueue(
                        request("immediate", trigger = TaskTrigger.OneTime(options().futureDelayMs))
                    )
                )
                val receipt = assertIs<BackendResult.Success<RunNowReceipt>>(
                    fixture.runtime.operations.runNow(BackendRunNowRequest("immediate"))
                ).value
                assertEquals(RunNowDisposition.STARTED, receipt.disposition)
                val event = fixture.runtime.completionEvents.first { it.message == "done:immediate" }
                assertTrue(event.success)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a run-now during a running scheduled execution reserves one follow-up`() =
        runTest(timeout = TEST_TIMEOUT) {
            val group = ConformanceCatalog.groupIdOf(BackendCapability.IMMEDIATE_EXECUTION)!!
            runGroup(group, "follow-up-reservation") {
                val fixture = newFixture(backgroundScope)
                try {
                    requireCapability(fixture, BackendCapability.IMMEDIATE_EXECUTION)
                    requireCapability(fixture, BackendCapability.ONE_TIME)
                    fixture.runtime.operations.enqueue(
                        request("scheduled-run", workerKey = GATED_WORKER)
                    )
                    fixture.gate.awaitFirstStart()
                    val first = assertIs<BackendResult.Success<RunNowReceipt>>(
                        fixture.runtime.operations.runNow(BackendRunNowRequest("scheduled-run"))
                    ).value
                    assertEquals(
                        RunNowDisposition.QUEUED,
                        first.disposition,
                        "a run-now during a running scheduled execution must reserve a follow-up"
                    )
                    val second = assertIs<BackendResult.Success<RunNowReceipt>>(
                        fixture.runtime.operations.runNow(BackendRunNowRequest("scheduled-run"))
                    ).value
                    assertEquals(
                        RunNowDisposition.QUEUED,
                        second.disposition,
                        "a second run-now must join the pending follow-up"
                    )
                    assertEquals(
                        first.executionId,
                        second.executionId,
                        "every request that joins the follow-up names the same execution"
                    )
                    assertEquals(
                        1,
                        fixture.gate.startCount(),
                        "the follow-up must not start next to the running worker"
                    )
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun `a run-now during a running immediate execution is coalesced into it`() =
        runTest(timeout = TEST_TIMEOUT) {
            val group = ConformanceCatalog.groupIdOf(BackendCapability.IMMEDIATE_EXECUTION)!!
            runGroup(group, "immediate-coalescing") {
                val fixture = newFixture(backgroundScope)
                try {
                    requireCapability(fixture, BackendCapability.IMMEDIATE_EXECUTION)
                    requireCapability(fixture, BackendCapability.ONE_TIME)
                    // The task waits for its period: the execution that runs is the one the
                    // run-now starts, and it is an *immediate* execution.
                    fixture.runtime.operations.enqueue(
                        request(
                            "immediate-run",
                            workerKey = GATED_WORKER,
                            trigger = TaskTrigger.OneTime(options().futureDelayMs)
                        )
                    )
                    val first = assertIs<BackendResult.Success<RunNowReceipt>>(
                        fixture.runtime.operations.runNow(BackendRunNowRequest("immediate-run"))
                    ).value
                    assertEquals(RunNowDisposition.STARTED, first.disposition)
                    fixture.gate.awaitFirstStart()

                    // The immediate execution runs: the request is coalesced into it. No
                    // second execution starts next to it, and the receipt names the
                    // execution that satisfies the request.
                    val second = assertIs<BackendResult.Success<RunNowReceipt>>(
                        fixture.runtime.operations.runNow(BackendRunNowRequest("immediate-run"))
                    ).value
                    assertEquals(
                        RunNowDisposition.COALESCED,
                        second.disposition,
                        "a run-now during a running immediate execution must be coalesced into it"
                    )
                    assertEquals(
                        first.executionId,
                        second.executionId,
                        "the coalesced request must name the execution that satisfies it"
                    )
                    assertEquals(
                        1,
                        fixture.gate.startCount(),
                        "a second worker of the task started next to the running one"
                    )
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun `the follow-up of a task starts only after the running worker exited`() =
        runTest(timeout = TEST_TIMEOUT) {
            val group = ConformanceCatalog.groupIdOf(BackendCapability.IMMEDIATE_EXECUTION)!!
            runGroup(group, "no-parallel-execution") {
                val fixture = newFixture(backgroundScope)
                try {
                    requireCapability(fixture, BackendCapability.IMMEDIATE_EXECUTION)
                    requireCapability(fixture, BackendCapability.ONE_TIME)
                    fixture.runtime.operations.enqueue(
                        request("follow-up", workerKey = GATED_WORKER)
                    )
                    fixture.gate.awaitFirstStart()
                    val receipt = assertIs<BackendResult.Success<RunNowReceipt>>(
                        fixture.runtime.operations.runNow(BackendRunNowRequest("follow-up"))
                    ).value
                    assertEquals(RunNowDisposition.QUEUED, receipt.disposition)
                    assertEquals(
                        1,
                        fixture.gate.startCount(),
                        "a second worker of the task started next to the running one"
                    )
                    // The worker of the running execution exits: only now the follow-up runs.
                    fixture.gate.release()
                    fixture.gate.awaitSecondStart()
                    assertEquals(2, fixture.gate.startCount())
                    assertEquals(
                        1,
                        fixture.gate.maxActive(),
                        "the follow-up ran next to the worker that was still running"
                    )
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun `a task with tags is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TASK_TAGS)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TASK_TAGS)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val result = fixture.runtime.operations.enqueue(
                    request("tagged", tags = setOf("conformance"))
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a deadline that already passed is rejected`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TASK_DEADLINE)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TASK_DEADLINE)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val expired = fixture.runtime.operations.enqueue(
                    request("expired", deadlineEpochMillis = now() - 1_000)
                )
                assertIs<BackendResult.Rejected>(expired)
                assertEquals(
                    RejectionReason.DEADLINE_ALREADY_PASSED,
                    (expired as BackendResult.Rejected).reason
                )
                val accepted = fixture.runtime.operations.enqueue(
                    request("fresh", deadlineEpochMillis = now() + options().futureDelayMs)
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(accepted)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a task that is cancelled before it runs never runs`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TASK_CANCELLATION)!!
        runGroup(group, "a task that is cancelled before it runs never runs") {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TASK_CANCELLATION)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val id = "cancelled-before"
                fixture.runtime.operations.enqueue(
                    request(id, trigger = TaskTrigger.OneTime(options().futureDelayMs))
                )
                assertEquals(
                    BackendResult.Success(Unit),
                    fixture.runtime.operations.cancel(id)
                )
                advanceTimeBy(options().futureDelayMs + 1_000)
                runCurrent()
                assertEquals(0, fixture.probe.startCount(id), "a cancelled task must not run")
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a task that is cancelled while it runs stops the worker`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TASK_CANCELLATION)!!
        runGroup(group, "a task that is cancelled while it runs stops the worker") {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TASK_CANCELLATION)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val id = "cancelled-while-running"
                fixture.runtime.operations.enqueue(
                    request(id, ConformanceWorkers.BLOCKING)
                )
                fixture.probe.awaitStarted(id)
                val outcome = fixture.runtime.operations.cancel(id)
                if (profile == ConformanceProfile.DURABLE) {
                    // A durable backend owns the claim of the work item: it cannot promise that a
                    // running worker stopped, so it refuses the cancellation explicitly instead
                    // of reporting a stopped worker. Both outcomes are explicit - what is not
                    // allowed is a silent success.
                    assertTrue(
                        outcome == BackendResult.Success(Unit) ||
                            (outcome is BackendResult.Rejected &&
                                outcome.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING),
                        "the cancellation of a running work item is reported explicitly, got $outcome"
                    )
                } else {
                    assertEquals(BackendResult.Success(Unit), outcome)
                }
                val guaranteed = fixture.capabilities.supportFor(BackendCapability.TASK_CANCELLATION)
                    ?.guarantee == Guarantee.GUARANTEED
                if (guaranteed || options().requireCooperativeCancellation) {
                    fixture.probe.awaitCancelled(id)
                    assertEquals(1, fixture.probe.cancelCount(id), "the worker observed the cancellation")
                }
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `every task can be cancelled at once`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.ALL_TASK_CANCELLATION)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.ALL_TASK_CANCELLATION)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                fixture.runtime.operations.enqueue(
                    request("all", trigger = TaskTrigger.OneTime(options().futureDelayMs))
                )
                assertEquals(BackendResult.Success(Unit), fixture.runtime.operations.cancelAll())
                assertEquals(0, fixture.probe.startCount("all"))
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the tasks of a tag can be cancelled`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TAG_CANCELLATION)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TAG_CANCELLATION)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                fixture.runtime.operations.enqueue(
                    request(
                        "tagged",
                        trigger = TaskTrigger.OneTime(options().futureDelayMs),
                        tags = setOf("conformance")
                    )
                )
                assertEquals(BackendResult.Success(Unit), fixture.runtime.operations.cancelByTag("conformance"))
                assertEquals(0, fixture.probe.startCount("tagged"))
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the tasks of a worker key can be cancelled`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.WORKER_TYPE_CANCELLATION)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.WORKER_TYPE_CANCELLATION)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                fixture.runtime.operations.enqueue(
                    request("by-worker", trigger = TaskTrigger.OneTime(options().futureDelayMs))
                )
                assertEquals(
                    BackendResult.Success(Unit),
                    fixture.runtime.operations.cancelByWorkerKey(ConformanceWorkers.SUCCESS)
                )
                assertEquals(0, fixture.probe.startCount("by-worker"))
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the state of a task can be observed`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TASK_STATE_OBSERVATION)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TASK_STATE_OBSERVATION)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val unknown = fixture.runtime.operations.observeTaskState("never-registered")
                assertIs<BackendResult.Success<Flow<TaskState>>>(unknown)
                assertEquals(
                    TaskState.Unknown,
                    (unknown as BackendResult.Success<Flow<TaskState>>).value.first()
                )
                fixture.runtime.operations.enqueue(request("observed"))
                val event = fixture.runtime.completionEvents.first { it.message == "done:observed" }
                assertTrue(event.success)
                val observed = fixture.runtime.operations.observeTaskState("observed")
                assertIs<BackendResult.Success<Flow<TaskState>>>(observed)
                val terminal = (observed as BackendResult.Success<Flow<TaskState>>)
                    .value.first { it.kind == TaskState.Kind.SUCCEEDED }
                assertEquals(TaskState.Kind.SUCCEEDED, terminal.kind)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the tasks of a backend can be queried`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TASK_QUERY)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TASK_QUERY)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                fixture.runtime.operations.enqueue(
                    request(
                        "tagged",
                        trigger = TaskTrigger.OneTime(options().futureDelayMs),
                        tags = setOf("conformance")
                    )
                )
                fixture.runtime.operations.enqueue(
                    request("other", trigger = TaskTrigger.OneTime(options().futureDelayMs))
                )
                val byTag = fixture.runtime.operations.queryTasks(BackendTaskQuery(tags = setOf("conformance")))
                assertIs<BackendResult.Success<List<QueriedTask>>>(byTag)
                val tasks = (byTag as BackendResult.Success<List<QueriedTask>>)
                    .value
                assertEquals(listOf("tagged"), tasks.map { it.id })
                val byWorker = fixture.runtime.operations.queryTasks(
                    BackendTaskQuery(workerKeys = setOf(ConformanceWorkers.FAILURE))
                )
                assertIs<BackendResult.Success<List<QueriedTask>>>(byWorker)
                assertTrue(
                    (byWorker as BackendResult.Success<List<QueriedTask>>)
                        .value.isEmpty()
                )
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the execution history records the work that ran`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.EXECUTION_HISTORY)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.EXECUTION_HISTORY)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                fixture.runtime.operations.enqueue(request("recorded"))
                val event = fixture.runtime.completionEvents.first { it.message == "done:recorded" }
                assertTrue(event.success)
                runCurrent()
                advanceTimeBy(1_000)
                runCurrent()
                val history = fixture.runtime.operations.getExecutionHistory(10)
                assertIs<BackendResult.Success<List<ExecutionRecord>>>(history)
                val records = (history as BackendResult.Success<List<ExecutionRecord>>)
                    .value
                assertTrue(
                    records.any { it.chainId == "recorded" },
                    "the execution of the task is recorded: $records"
                )
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a chain runs its steps in order`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.TASK_CHAINS)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.TASK_CHAINS)
                val result = fixture.runtime.operations.enqueueChain(
                    BackendChainRequest(
                        id = "chain",
                        steps = listOf(
                            listOf(TaskRequest(ConformanceWorkers.CHAIN_FIRST, inputJson = "chain-first")),
                            listOf(TaskRequest(ConformanceWorkers.CHAIN_SECOND, inputJson = "chain-second"))
                        )
                    )
                )
                assertIs<BackendResult.Success<ScheduleReceipt>>(result)
                fixture.probe.awaitStarted("chain-second")
                val order = fixture.probe.startedOrder()
                assertTrue(
                    order.indexOf("chain-first") < order.indexOf("chain-second"),
                    "the steps of a chain run in order: $order"
                )
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `the pending progress of a chain can be flushed`() = runTest(timeout = TEST_TIMEOUT) {
        val group = ConformanceCatalog.groupIdOf(BackendCapability.CHAIN_PROGRESS)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, BackendCapability.CHAIN_PROGRESS)
                assertEquals(BackendResult.Success(Unit), fixture.runtime.operations.flushPendingProgress())
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a task that requires a network is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        constraintGroup(BackendCapability.NETWORK_CONSTRAINTS) { fixture ->
            fixture.runtime.operations.enqueue(
                request(
                    "network",
                    trigger = TaskTrigger.OneTime(options().futureDelayMs)
                ).copy(
                    constraints = Constraints(
                        requiresNetwork = true
                    )
                )
            )
        }
    }

    @Test
    fun `a task that requires an unmetered network is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        constraintGroup(BackendCapability.UNMETERED_NETWORK_CONSTRAINT) { fixture ->
            fixture.runtime.operations.enqueue(
                request("unmetered", trigger = TaskTrigger.OneTime(options().futureDelayMs)).copy(
                    constraints = Constraints(
                        requiresUnmeteredNetwork = true
                    )
                )
            )
        }
    }

    @Test
    fun `a task that requires charging is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        constraintGroup(BackendCapability.CHARGING_CONSTRAINT) { fixture ->
            fixture.runtime.operations.enqueue(
                request("charging", trigger = TaskTrigger.OneTime(options().futureDelayMs)).copy(
                    constraints = Constraints(
                        requiresCharging = true
                    )
                )
            )
        }
    }

    @Test
    fun `a task that requires a low battery is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        constraintGroup(BackendCapability.BATTERY_CONSTRAINTS) { fixture ->
            fixture.runtime.operations.enqueue(
                request("battery", trigger = TaskTrigger.OneTime(options().futureDelayMs)).copy(
                    constraints = Constraints(
                        systemConstraints = setOf(
                            SystemConstraint.REQUIRE_BATTERY_NOT_LOW
                        )
                    )
                )
            )
        }
    }

    @Test
    fun `a task that requires low storage is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        constraintGroup(BackendCapability.STORAGE_CONSTRAINTS) { fixture ->
            fixture.runtime.operations.enqueue(
                request("storage", trigger = TaskTrigger.OneTime(options().futureDelayMs)).copy(
                    constraints = Constraints(
                        systemConstraints = setOf(
                            SystemConstraint.ALLOW_LOW_STORAGE
                        )
                    )
                )
            )
        }
    }

    @Test
    fun `a task that requires device idle is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        constraintGroup(BackendCapability.DEVICE_IDLE) { fixture ->
            fixture.runtime.operations.enqueue(
                request("idle", trigger = TaskTrigger.OneTime(options().futureDelayMs)).copy(
                    constraints = Constraints(
                        systemConstraints = setOf(
                            SystemConstraint.DEVICE_IDLE
                        )
                    )
                )
            )
        }
    }

    @Test
    fun `a task that runs while the device is idle is accepted`() = runTest(timeout = TEST_TIMEOUT) {
        constraintGroup(BackendCapability.ALLOW_WHILE_IDLE) { fixture ->
            fixture.runtime.operations.enqueue(
                request("idle-allowed", trigger = TaskTrigger.OneTime(options().futureDelayMs)).copy(
                    constraints = Constraints(
                        allowWhileIdle = true
                    )
                )
            )
        }
    }

    /** Runs the group of a constraint capability. */
    private suspend fun TestScope.constraintGroup(
        capability: BackendCapability,
        enqueue: suspend (Fixture) -> BackendResult<ScheduleReceipt>
    ) {
        val group = ConformanceCatalog.groupIdOf(capability)!!
        runGroup(group) {
            val fixture = newFixture(backgroundScope)
            try {
                requireCapability(fixture, capability)
                requireCapability(fixture, BackendCapability.ONE_TIME)
                val result = enqueue(fixture)
                val coverage = ConformanceCatalog.groupOf(capability)!!.coverage
                if (coverage == ConformanceCoverage.TOLERANT) {
                    // A backend may refuse a constraint depending on the trigger - but it has
                    // to say so instead of accepting the request and ignoring the constraint.
                    assertTrue(
                        result is BackendResult.Success || result is BackendResult.Unsupported,
                        "a refused constraint is reported explicitly, got $result"
                    )
                    if (result is BackendResult.Unsupported) {
                        assertEquals(capability, result.capability)
                    }
                } else {
                    assertIs<BackendResult.Success<ScheduleReceipt>>(result)
                }
            } finally {
                fixture.close()
            }
        }
    }

    /**
     * The durable group: a registration survives the close of the backend.
     *
     * This is the only group of the suite that works on the wall clock: the guarantee is
     * checked by closing the backend and opening a second one against the *same* storage. The
     * work item is armed in the future, so it is still pending when the first backend is
     * closed, and the second backend runs it.
     */
    @Test
    fun `a durable registration survives the close of the backend`() {
        runDurableGroup(ConformanceCatalog.groupIdOf(BackendCapability.PERSISTENT_SCHEDULE)!!) {
            val durable = durableProfile() ?: throw AssumptionViolatedException(
                "this run is not a durable run: there is no storage that outlives the backend"
            )
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            try {
                val probe = ConformanceProbe()
                val backend = durable.open(scope)
                val runtime = BackendRuntime.create(backend, ConformanceWorkerFactory(probe), scope = scope)
                try {
                    assumeTrue(
                        "the backend does not advertise PERSISTENT_SCHEDULE",
                        backend.capabilities.supports(BackendCapability.PERSISTENT_SCHEDULE)
                    )
                    val result = runtime.operations.enqueue(
                        request("durable", trigger = TaskTrigger.OneTime(durable.dueDelayMs))
                    )
                    assertIs<BackendResult.Success<ScheduleReceipt>>(result)
                    assertEquals("durable", result.value.taskId)
                } finally {
                    runtime.close()
                }
                // The work item was still pending when the backend was closed: the second
                // backend finds it in the storage and runs it.
                val reopened = durable.reopen(scope)
                val reopenedRuntime = BackendRuntime.create(reopened, ConformanceWorkerFactory(probe), scope = scope)
                try {
                    val event = withTimeout(DURABLE_TIMEOUT) {
                        reopenedRuntime.completionEvents.first { it.message == "done:durable" }
                    }
                    assertTrue(event.success, "the pending work item runs after the restart")
                } finally {
                    reopenedRuntime.close()
                }
            } finally {
                scope.cancel()
            }
        }
    }

    // ── The report ────────────────────────────────────────────────────────────

    /**
     * Runs one scenario of a group and records how it ended.
     *
     * A group can consist of more than one scenario - the cancellation group has two - and
     * every scenario is recorded on its own: the group is only as good as its worst scenario.
     */
    @Suppress("TooGenericExceptionCaught") // A group may fail with any exception.
    private suspend fun TestScope.runGroup(
        id: String,
        scenario: String = id,
        body: suspend TestScope.() -> Unit
    ) {
        val enabled = enabledGroups()
        try {
            assumeTrue(
                "the group '$id' is not part of this run",
                enabled == null || id in enabled
            )
            body()
            record(id, scenario, ConformanceStatus.PASSED, null)
        } catch (skip: AssumptionViolatedException) {
            record(id, scenario, ConformanceStatus.SKIPPED, skip.message)
            throw skip
        } catch (failure: Throwable) {
            record(id, scenario, ConformanceStatus.FAILED, failure.message ?: failure.toString())
            throw failure
        }
    }

    /** Remembers the backend this class runs against. */
    private fun register(backend: PlatformBackend) {
        val state = state()
        state.backendId = backend.descriptor.id.value
        state.backendName = backend.descriptor.displayName
        state.implementationVersion = backend.descriptor.implementationVersion
        state.capabilities = backend.capabilities
        state.options = options()
        state.profile = profile
    }

    /**
     * Runs one scenario of a group outside of the virtual clock of a test.
     *
     * The durable groups work on the wall clock - a durable backend owns a storage that
     * outlives the process - so they cannot be driven by the virtual time of `runTest`.
     */
    @Suppress("TooGenericExceptionCaught") // A durable group may fail with any exception.
    private fun runDurableGroup(id: String, body: suspend CoroutineScope.() -> Unit) {
        try {
            runBlocking { body() }
            record(id, id, ConformanceStatus.PASSED, null)
        } catch (skip: AssumptionViolatedException) {
            record(id, id, ConformanceStatus.SKIPPED, skip.message)
            throw skip
        } catch (failure: Throwable) {
            record(id, id, ConformanceStatus.FAILED, failure.message ?: failure.toString())
            throw failure
        }
    }

    /** Records the outcome of a scenario of a group. */
    private fun record(id: String, scenario: String, status: ConformanceStatus, reason: String?) {
        state().record(id, scenario, status, reason)
    }

    /** The state of the test class this instance belongs to. */
    private fun state(): ConformanceState = ConformanceState.of(javaClass.name)

    companion object {
        /** How long a group may take before the suite gives up on it. */
        private val TEST_TIMEOUT = 30.seconds

        /** How long a durable group may take before the suite gives up on it. */
        private val DURABLE_TIMEOUT = 60.seconds

        /**
         * The rule that gives every suite class its own conformance state.
         *
         * The rule starts the run of the class - with a fresh state, even when the class ran
         * before in the same JVM - and ends it: the report of that class is printed, verified
         * and released. Two suites can therefore run side by side without influencing each
         * other.
         */
        @ClassRule
        @JvmField
        val CONFORMANCE_CLASS_RULE: TestRule = ConformanceClassRule()

        /**
         * Prints the conformance report of the class that just ran and fails the run when the
         * backend advertises a capability the suite did not exercise.
         *
         * Only the state of that class is verified: the run of another class is verified when
         * that class ends.
         */
        @JvmStatic
        @AfterClass
        fun printReport() {
            ConformanceState.finishCurrentRun()
        }
    }
}

/** The key of the worker that parks until the suite releases it. */
private const val GATED_WORKER: String = "conformance.gated"

/**
 * The gate the parked worker of the suite waits at.
 *
 * The gate is the deterministic channel between the suite and a worker that must not finish
 * on its own: the suite releases it explicitly, so a test can observe what a backend does
 * while the worker of the task is still running.
 */
private class ConformanceGate {
    private val lock = Any()
    private var starts = 0
    private var active = 0
    private var maxActive = 0
    private val firstStart = CompletableDeferred<Unit>()
    private val secondStart = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Unit>()

    /**
     * Records the start of a run of the parked worker.
     *
     * The worker is inside its work now: the number of the workers that run at the same
     * time is what proves that two executions of one task never run together.
     */
    fun onStart() {
        val count = synchronized(lock) {
            starts += 1
            active += 1
            if (active > maxActive) maxActive = active
            starts
        }
        if (count == 1) firstStart.complete(Unit) else secondStart.complete(Unit)
    }

    /** Waits until the suite releases the parked worker. */
    suspend fun awaitRelease() {
        released.await()
    }

    /** Releases the parked worker. */
    fun release() {
        released.complete(Unit)
    }

    /** How often the parked worker started. */
    fun startCount(): Int = synchronized(lock) { starts }

    /**
     * Records the exit of a run of the parked worker from its work.
     *
     * The exit is recorded in the `finally` of the worker, so it is seen when the worker
     * returned, when it failed and when it was cancelled.
     */
    fun onExit() {
        synchronized(lock) {
            if (active > 0) active -= 1
        }
    }

    /** The highest number of workers that were inside their work at the same time. */
    fun maxActive(): Int = synchronized(lock) { maxActive }

    /** Waits until the parked worker started for the first time. */
    suspend fun awaitFirstStart() {
        firstStart.await()
    }

    /** Waits until the parked worker started a second time. */
    suspend fun awaitSecondStart() {
        secondStart.await()
    }
}

/** The worker that parks at the gate until the suite releases it. */
private class GatedWorker(private val gate: ConformanceGate) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        try {
            gate.onStart()
            gate.awaitRelease()
            return WorkerResult.Success("done")
        } finally {
            // The worker physically left its work - released, failed or cancelled. Only
            // after this point a follow-up may start.
            gate.onExit()
        }
    }
}

/**
 * The factory of the suite: the workers of the conformance suite and the parked one.
 *
 * The parked worker is private to the suite: a backend under test never has to know it.
 */
private class SuiteWorkerFactory(
    probe: ConformanceProbe,
    private val gate: ConformanceGate
) : WorkerFactory {
    private val delegate = ConformanceWorkerFactory(probe)

    override fun createWorker(workerClassName: String): Worker? =
        if (workerClassName == GATED_WORKER) GatedWorker(gate) else delegate.createWorker(workerClassName)
}
