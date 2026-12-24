package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ExistingPolicy.QUEUE_ONE_FOLLOW_UP on the Android backend.
 *
 * The rules are the ones the JVM backend follows, and they are the ones the issue asks for:
 *
 * - a request that collides with a *running* execution of the task is retained as the one
 *   pending follow-up - never as a second execution;
 * - a request that arrives while that follow-up is pending is coalesced into it, so the
 *   payload of the request that reserved the follow-up wins;
 * - the follow-up starts only after the running execution has physically exited.
 *
 * The running execution is staged through the coordinator - the same seam the worker uses -
 * because WorkManager cannot be made to report a RUNNING work from a test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidFollowUpPolicyTest {

    private lateinit var context: Context
    private lateinit var scheduler: NativeTaskScheduler

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        scheduler = NativeTaskScheduler(context)
    }

    /** The coordinator the workers reach; the scheduler installs it. */
    private fun coordinator(): NativeExecutionCoordinator =
        requireNotNull(NativeExecutionCoordinatorHolder.current()) {
            "The scheduler did not install its execution coordinator"
        }

    @Test
    fun `an enqueue against a running task retains one follow-up with the first payload`() = runTest {
        val id = "follow-up-android-1"
        val running = "11111111-1111-1111-1111-111111111111"

        // A scheduled execution of the task is running: it holds the slot of the task.
        assertTrue(coordinator().onExecutionStarted(id, running, immediate = false))

        // The first request is retained as the one pending follow-up.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val reserved = assertNotNull(
            coordinator().store.followUp(id),
            "the request against the running task was not retained as a follow-up"
        )
        assertEquals("first", reserved.task.inputJson)

        // A second request while the follow-up is pending is coalesced into it.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "second",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val coalesced = assertNotNull(coordinator().store.followUp(id))
        assertEquals(reserved.executionId, coalesced.executionId, "the request produced a second follow-up")
        assertEquals("first", coalesced.task.inputJson, "the coalesced request merged its payload in")

        // The follow-up waits for the running execution: nothing runs next to it.
        assertTrue(
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(NativeExecutionWork.executionWorkName(id))
                .first()
                .isEmpty(),
            "the follow-up started before the running execution was over"
        )

        // The running execution is over: the follow-up starts now, and not before.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))
        assertNull(coordinator().store.followUp(id), "the follow-up was not consumed")
        assertEquals(
            1,
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(NativeExecutionWork.executionWorkName(id))
                .first()
                .size,
            "the follow-up did not produce exactly one execution"
        )
    }

    @Test
    fun `an enqueue against a task that is only waiting is coalesced into the pending execution`() = runTest {
        val id = "follow-up-android-2"

        // The task is armed but has not started.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "original"
        )
        // The duplicate is coalesced into the pending execution.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "duplicate",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )

        assertNull(
            coordinator().store.followUp(id),
            "a duplicate of a pending task was retained as a follow-up"
        )
        assertEquals(
            1,
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(id)
                .first()
                .size,
            "the duplicate produced a second execution"
        )
    }
}
