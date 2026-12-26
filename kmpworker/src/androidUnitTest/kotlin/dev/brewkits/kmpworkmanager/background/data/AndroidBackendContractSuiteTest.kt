package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.testing.BackendContractSuite
import dev.brewkits.kmpworkmanager.testing.ContractSubject
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The Android backend against the shared contract suite.
 *
 * The suite is `BackendContractSuite` of the module `:kmpworker-testing-android` - the legacy
 * test doubles of the Android facade. It is written against the public scheduler API, so the
 * very same checks run against the JVM backend (JvmContractSuiteTest of the module
 * `:kmpworker-jvm`) - the two backends cannot drift apart without a test failing.
 *
 * This is **not** the reusable conformance suite of the backend SPI
 * (`BackendConformanceTest` of the published module `:kmpworker-testing`). That suite drives a
 * backend through the Core execution host; the Android backend dispatches its workers through
 * its own native registry (WorkManager and the AlarmManager), so it cannot run that suite
 * without a change of the production execution path (ADR-001). The guarantees that the
 * reusable suite checks for the Android backend and the groups that remain uncovered are
 * reported by `AndroidConformanceSuiteTest`.
 *
 * What this suite checks: the run-now contract over the public scheduler API - a request for
 * an unknown task is refused, a request without an id is rejected, a request against an idle
 * task starts an execution, repeated requests during a running *immediate* execution are
 * coalesced into it, and the outcome of an execution is observed by its waiters (a shared
 * outcome, a failed and a cancelled execution, an unknown execution id, a waiter that cancels,
 * an earlier outcome that a later execution does not change) and the close of the backend
 * completes its waiters.
 *
 * The guarantees that this suite does not check are checked beside it:
 * [AndroidFollowUpPolicyTest] covers the pending follow-up of a task - a run-now during a
 * running *scheduled* execution reserves exactly one follow-up, a cancel or a replacement drops
 * it, an expired follow-up is skipped - and [AndroidFollowUpHandoffTest] covers the handoff of
 * an execution to WorkManager, the recovery of a persisted follow-up and the coalescing of a
 * run-now into a running immediate execution.
 *
 * The worker of an execution is not run by WorkManager here: the test scheduler keeps the
 * work pending, and the suite's `startWorker` / `finishWorker` drive the very callbacks the
 * real worker drives ([NativeExecutionCoordinator.onExecutionStarted] and
 * [NativeExecutionCoordinator.onExecutionFinished]). That keeps the test about the
 * *contract* - what a run-now request does and what an execution reports - and not about
 * WorkManager's own scheduling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidBackendContractSuiteTest {

    private lateinit var context: Context

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    /** The Android backend, driven through the public scheduler API. */
    private class AndroidSubject(context: Context) : ContractSubject {
        private val native = NativeTaskScheduler(context)
        private val workManager = WorkManager.getInstance(context)

        override val scheduler: BackgroundTaskScheduler = native

        /** The execution that the suite started last, per task. */
        private val executions = mutableMapOf<String, ExecutionId>()

        private val coordinator: NativeExecutionCoordinator
            get() = requireNotNull(NativeExecutionCoordinatorHolder.current()) {
                "The scheduler did not install its execution coordinator"
            }

        override suspend fun registerIdleTask(id: String, workerKey: String) {
            // An armed task that waits: it is registered, but it does not run on its own,
            // so a run-now request against it has to start an execution.
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000L),
                workerClassName = workerKey
            )
        }

        override suspend fun startWorker(id: String, executionId: ExecutionId) {
            checkNotNull(workManager.getWorkInfoById(UUID.fromString(executionId.value)).await())
            executions[id] = executionId
            // The worker takes the slot of the task before it runs - exactly what the real
            // worker does when it starts.
            check(coordinator.onExecutionStarted(id, executionId.value, immediate = true)) {
                "The execution could not take the slot of the task"
            }
        }

        override suspend fun finishWorkerWith(id: String, outcome: ExecutionOutcome) {
            val executionId = requireNotNull(executions[id]) { "No execution was started for $id" }
            // The worker is simulated. Retire just its work record and report its outcome,
            // leaving any successor that the callback enqueues available to the fixture.
            workManager.cancelWorkById(UUID.fromString(executionId.value)).result.await()
            coordinator.onExecutionFinished(id, executionId.value, outcome)
        }

        override suspend fun closeBackend() {
            native.closeCoordinator()
        }
    }

    private fun suite() = BackendContractSuite(AndroidSubject(context))

    @Test
    fun `a request for an unknown task is refused`() = runTest {
        suite().checkUnknownTaskIsRefused()
    }

    @Test
    fun `a request without an id is rejected`() = runTest {
        suite().checkBlankIdIsRejected()
    }

    @Test
    fun `a request against an idle task starts an execution`() = runTest {
        suite().checkRunNowStartsAnIdleTask()
    }

    @Test
    fun `repeated requests during a running execution are coalesced into it`() = runTest {
        suite().checkRepeatedRequestIsCoalesced()
    }

    @Test
    fun `two waiters share the outcome of one execution`() = runTest {
        suite().checkConcurrentWaitersShareTheOutcome()
    }

    @Test
    fun `an unknown execution id has a defined answer`() = runTest {
        suite().checkUnknownExecutionIsUnknown()
    }

    @Test
    fun `a failed worker reports a failed execution`() = runTest {
        suite().checkFailedExecutionIsReported()
    }

    @Test
    fun `a cancelled execution reports a cancelled outcome`() = runTest {
        suite().checkCancelledExecutionIsReported()
    }

    @Test
    fun `cancelling one waiter leaves the execution alone`() = runTest {
        suite().checkCancellingOneWaiterKeepsTheExecution()
    }

    @Test
    fun `a later execution does not change an earlier outcome`() = runTest {
        suite().checkLaterExecutionDoesNotChangeAnEarlierOutcome()
    }

    @Test
    fun `a closed backend releases its waiters`() = runTest {
        suite().checkCloseCompletesWaiters()
    }
}
