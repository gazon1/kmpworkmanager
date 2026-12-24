package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.async
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.assertIs

/**
 * The outcomes of the Android backend - the ones that cannot be written down in the shared
 * contract suite, because they are about the *process* the backend runs in.
 *
 * The Android backend survives a process recreation: WorkManager still knows the work of an
 * execution, so a caller can reattach to it. The JVM backend cannot - its outcomes live in
 * the memory of the process and are lost with it. These checks pin down both halves of that
 * difference.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidExecutionOutcomeTest {

    private lateinit var context: Context

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    /** The coordinator of the scheduler that is running right now. */
    private fun coordinator(): NativeExecutionCoordinator =
        requireNotNull(NativeExecutionCoordinatorHolder.current()) {
            "The scheduler did not install its execution coordinator"
        }

    /** Registers an idle task and starts one execution of it. */
    private suspend fun startExecution(
        scheduler: NativeTaskScheduler,
        taskId: String = TASK_ID
    ): ExecutionId {
        scheduler.enqueue(
            id = taskId,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000L),
            workerClassName = WORKER_CLASS
        )
        val outcome = scheduler.runNow(taskId)
        return assertIs<RunNowOutcome.Started>(outcome).executionId
    }

    @Test
    fun `an execution of an earlier process is reattached through WorkManager`() = runTest {
        val first = NativeTaskScheduler(context)
        val executionId = startExecution(first)

        // The work of the execution is over and the process that ran it is gone.
        workManager.cancelUniqueWork(NativeExecutionWork.executionWorkName(TASK_ID)).result.await()
        first.closeCoordinator()

        // A new process: a fresh scheduler with a fresh registry, which knows nothing about
        // the execution any more.
        val second = NativeTaskScheduler(context)
        val outcome = coordinator().awaitExecution(executionId)

        // WorkManager still knows the work of the execution, so the caller gets a terminal
        // answer - not the "unknown" of an identity that was never issued.
        assertNotEquals(
            ExecutionOutcome.Unknown,
            outcome,
            "The outcome of an execution of an earlier process must not be unknown"
        )
        assertTrue(
            outcome is ExecutionOutcome.Failed ||
                outcome is ExecutionOutcome.Cancelled ||
                outcome is ExecutionOutcome.Succeeded,
            "The outcome of an execution of an earlier process must be terminal, but was $outcome"
        )
        second.closeCoordinator()
    }

    @Test
    fun `a skipped execution reports a skipped outcome`() = runTest {
        val scheduler = NativeTaskScheduler(context)
        val executionId = startExecution(scheduler)

        // The worker of the execution skipped it: its deadline had passed.
        coordinator().onExecutionFinished(
            TASK_ID,
            executionId.value,
            ExecutionOutcome.Skipped("The deadline of the task passed")
        )

        val outcome = coordinator().awaitExecution(executionId)
        assertEquals(ExecutionOutcome.Skipped("The deadline of the task passed"), outcome)
        scheduler.closeCoordinator()
    }

    @Test
    fun `the report of the worker wins over the state of the work`() = runTest {
        val scheduler = NativeTaskScheduler(context)
        val executionId = startExecution(scheduler)
        val coordinator = coordinator()

        // The worker of this process takes the execution: it reports the outcome itself.
        check(coordinator.onExecutionStarted(TASK_ID, executionId.value, immediate = true))

        // The waiter is already waiting when the work of the execution ends - the state of
        // the work says "cancelled", but the worker knows better.
        val waiter = async { coordinator.awaitExecution(executionId) }
        workManager.cancelUniqueWork(NativeExecutionWork.executionWorkName(TASK_ID)).result.await()
        yield()

        coordinator.onExecutionFinished(
            TASK_ID,
            executionId.value,
            ExecutionOutcome.Failed("the worker failed", IllegalStateException("boom"))
        )

        val outcome = waiter.await()
        assertIs<ExecutionOutcome.Failed>(outcome)
        assertEquals("the worker failed", outcome.message)
        scheduler.closeCoordinator()
    }

    @Test
    fun `an identity that was never issued is unknown`() = runTest {
        val scheduler = NativeTaskScheduler(context)
        val neverIssued = ExecutionId("00000000-0000-0000-0000-000000000000")
        assertEquals(ExecutionOutcome.Unknown, coordinator().awaitExecution(neverIssued))
        scheduler.closeCoordinator()
    }

    companion object {
        private const val TASK_ID = "task-with-an-outcome"
        private const val WORKER_CLASS = "dev.brewkits.kmpworkmanager.background.data.TestWorker"
    }
}
