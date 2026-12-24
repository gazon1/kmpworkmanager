package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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

    @Test
    fun `a dropped follow-up is not restored by a concurrent write`() {
        val store = NativeExecutionStore(context, Any())
        // The payload is big: the write that reserves the follow-up takes much longer than
        // the write that drops it, so the two writes overlap.
        val big = "x".repeat(BIG_PAYLOAD)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val reserved = executor.submit {
                store.reserveFollowUp(
                    "task",
                    PersistedFollowUp(
                        executionId = "44444444-4444-4444-4444-444444444444",
                        waitsFor = null,
                        origin = FollowUpOrigin.RUN_NOW,
                        task = PersistedTask(workerClassName = "Sync", inputJson = big)
                    )
                )
            }
            // The follow-up is reserved: the write of its state is still in flight.
            val deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS
            while (store.followUp("task") == null && System.currentTimeMillis() < deadline) {
                Thread.yield()
            }
            assertNotNull(store.followUp("task"), "the follow-up was not reserved")
            // It is dropped while that write is still in flight.
            store.dropFollowUps("task")
            reserved.get()

            // The persisted state must not hold the dropped follow-up: an older snapshot of
            // the state must never overwrite a newer one.
            assertNull(
                NativeExecutionStore(context, Any()).followUp("task"),
                "a stale write restored the dropped follow-up"
            )
        } finally {
            executor.shutdownNow()
            // The big payload must not stay in the persisted state.
            store.dropFollowUps()
        }
    }

    companion object {
        /** How long a waiter may wait for an outcome before the check gives up. */
        private const val AWAIT_TIMEOUT_MS = 5_000L

        /** How many rounds the race between a cancel and a worker completion is run. */
        private const val RACE_ROUNDS = 10

        /** The size of the payload that makes one write of the state slower than another. */
        private const val BIG_PAYLOAD = 8_000_000
    }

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

    // ── The lifecycle of a pending follow-up ──────────────────────────────────────

    /**
     * Registers a task, starts a scheduled execution of it and asks for a run-now: the
     * request is queued as the one pending follow-up of the task.
     *
     * Returns the identity of the execution the queued request handed out.
     */
    private suspend fun reservePendingFollowUp(
        id: String,
        running: String,
        inputJson: String = "first"
    ): ExecutionId {
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = inputJson
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false)) {
            "the running execution could not take the slot of the task"
        }
        val queued = assertIs<RunNowOutcome.Queued>(scheduler.runNow(id))
        return requireNotNull(queued.executionId) {
            "the queued request did not name the execution it reserved"
        }
    }

    /** The work that the executions of a task run under. */
    private suspend fun executionWorks(id: String): List<WorkInfo> =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkFlow(NativeExecutionWork.executionWorkName(id))
            .first()

    @Test
    fun `a cancel completes the execution of the pending follow-up`() = runTest {
        val id = "follow-up-android-cancel"
        val running = "11111111-1111-1111-1111-111111111111"
        val executionId = reservePendingFollowUp(id, running)

        // A caller waits for the outcome of the execution the queued request handed out.
        val waiter = async { scheduler.awaitExecution(executionId) }
        yield()

        // The task is cancelled: the pending follow-up is dropped with it.
        scheduler.cancel(id)

        // The waiter is released: a dropped execution is over, not forgotten.
        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { waiter.await() },
            "the dropped follow-up left its waiter without an outcome"
        )
    }

    @Test
    fun `a replace drops the follow-up of the previous generation`() = runTest {
        val id = "follow-up-android-replace"
        val running = "22222222-2222-2222-2222-222222222222"
        val executionId = reservePendingFollowUp(id, running)

        // The task is registered again with a new payload: the registration is replaced.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "second",
            policy = ExistingPolicy.REPLACE
        )

        // The follow-up of the previous generation is gone...
        assertNull(
            coordinator().store.followUp(id),
            "the replaced generation kept the follow-up it had reserved"
        )
        // ...and the execution it had handed out is over.
        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { scheduler.awaitExecution(executionId) }
        )
    }

    @Test
    fun `the finish of the replaced worker does not start the follow-up of the old generation`() = runTest {
        val id = "follow-up-android-stale"
        val running = "33333333-3333-3333-3333-333333333333"
        reservePendingFollowUp(id, running)

        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "second",
            policy = ExistingPolicy.REPLACE
        )

        // The old worker finishes after the replacement.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))

        // The follow-up of the old generation did not start.
        assertTrue(
            executionWorks(id).isEmpty(),
            "the follow-up of the replaced generation started"
        )
    }

    @Test
    fun `the finish of the replaced worker does not change the new registration`() = runTest {
        val id = "follow-up-android-registration"
        val running = "44444444-4444-4444-4444-444444444444"
        reservePendingFollowUp(id, running)

        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "second",
            policy = ExistingPolicy.REPLACE
        )

        // The old worker finishes: it is allowed to finish, but it does not get a say in
        // the registration that replaced it.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))

        assertEquals(
            "second",
            coordinator().store.registration(id)?.inputJson,
            "the old worker overwrote the registration that replaced it"
        )
    }

    @Test
    fun `an update keeps the follow-up that was already accepted`() = runTest {
        val id = "follow-up-android-update"
        val running = "55555555-5555-5555-5555-555555555555"

        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first"
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false))
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val reserved = assertNotNull(coordinator().store.followUp(id))

        // The registration is updated: the payload of the registration changes, the payload
        // of the follow-up that was already accepted does not.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "updated",
            policy = ExistingPolicy.UPDATE
        )

        val kept = assertNotNull(
            coordinator().store.followUp(id),
            "the update dropped the follow-up that had been accepted"
        )
        assertEquals(reserved.executionId, kept.executionId, "the update reserved a second follow-up")
        assertEquals("first", kept.task.inputJson, "the update changed the payload of the accepted follow-up")
        assertEquals("updated", coordinator().store.registration(id)?.inputJson)
    }

    @Test
    fun `an expired follow-up is skipped`() = runTest {
        val id = "follow-up-android-expired"
        val running = "66666666-6666-6666-6666-666666666666"
        val expired = System.currentTimeMillis() - 60_000L

        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first",
            deadlineMs = expired
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false))
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first",
            deadlineMs = expired,
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val reserved = assertNotNull(coordinator().store.followUp(id))

        // The running execution is over: the follow-up is stale and must not start.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))

        val outcome = withTimeout(AWAIT_TIMEOUT_MS) {
            scheduler.awaitExecution(ExecutionId(reserved.executionId))
        }
        assertIs<ExecutionOutcome.Skipped>(outcome)
        assertTrue(executionWorks(id).isEmpty(), "the expired follow-up started")
    }

    @Test
    fun `a repeated cancel does not change a published outcome`() = runTest {
        val id = "follow-up-android-repeat"
        val running = "77777777-7777-7777-7777-777777777777"
        val executionId = reservePendingFollowUp(id, running)

        scheduler.cancel(id)
        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { scheduler.awaitExecution(executionId) }
        )

        // The worker of the running execution finishes after the cancel: the outcome of the
        // dropped follow-up does not change.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))
        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { scheduler.awaitExecution(executionId) },
            "the late completion of the worker changed a published outcome"
        )

        // The task is cancelled again: the published outcome does not change either.
        scheduler.cancel(id)
        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { scheduler.awaitExecution(executionId) }
        )
    }

    @Test
    fun `a cancel and the completion of the worker in parallel leave no waiter behind`() = runTest {
        // The race is repeated: which of the two wins is not decided, but no round may
        // leave a waiter behind.
        repeat(RACE_ROUNDS) { round ->
            val id = "follow-up-android-race-cancel-$round"
            val running = "8888888$round-8888-8888-8888-888888888888"
            val executionId = reservePendingFollowUp(id, running)

            val waiter = async { scheduler.awaitExecution(executionId) }
            yield()

            // The cancel and the completion of the worker race.
            val cancel = async(Dispatchers.Default) { scheduler.cancel(id) }
            val finish = async(Dispatchers.Default) {
                coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))
            }
            cancel.await()
            finish.await()

            // The follow-up was either dropped or started: in the second case its worker
            // reports the outcome, exactly as a real worker does.
            if (executionWorks(id).isNotEmpty()) {
                coordinator().onExecutionFinished(id, executionId.value, ExecutionOutcome.Succeeded("done"))
            }

            val outcome = withTimeout(AWAIT_TIMEOUT_MS) { waiter.await() }
            assertTrue(
                outcome is ExecutionOutcome.Cancelled || outcome is ExecutionOutcome.Succeeded,
                "the race left the waiter of the execution without an outcome: $outcome"
            )
        }
    }

    @Test
    fun `a replace and the completion of the worker in parallel do not start the stale work`() = runTest {
        val id = "follow-up-android-race-replace"
        val running = "99999999-9999-9999-9999-999999999999"
        reservePendingFollowUp(id, running)
        val stale = ExecutionId(requireNotNull(coordinator().store.followUp(id)).executionId)

        // The replacement and the completion of the worker race.
        val replace = async(Dispatchers.Default) {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
                workerClassName = "Sync",
                inputJson = "second",
                policy = ExistingPolicy.REPLACE
            )
        }
        val finish = async(Dispatchers.Default) {
            coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))
        }
        replace.await()
        finish.await()

        // The follow-up of the replaced generation never delivered its payload: whichever of
        // the two came first, the replacement invalidated it and its execution is over.
        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { scheduler.awaitExecution(stale) },
            "the stale follow-up of the replaced generation was not invalidated"
        )

        // Its work does not run the payload of the old registration either.
        val works = executionWorks(id)
        assertTrue(
            works.none { it.state == WorkInfo.State.SUCCEEDED },
            "the work of the replaced generation ran: $works"
        )
    }
}
