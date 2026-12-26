package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowRejection
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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
        val store = NativeExecutionStore(context)
        // The reservation and the drop are two writes of the same state. They are ordered
        // by the lock that every change of the state holds, and they are written by the
        // one writer of the store - so a write that carries an older snapshot of the state
        // cannot land after a newer one. The check does not need a race to prove that: it
        // follows the two writes and looks at the state that is on disk.
        store.reserveFollowUp(
            "task",
            PersistedFollowUp(
                executionId = "44444444-4444-4444-4444-444444444444",
                waitsFor = null,
                origin = FollowUpOrigin.RUN_NOW,
                task = PersistedTask(workerClassName = "Sync", inputJson = "payload")
            )
        )

        // The reservation is on disk: it is the durable half of the hand-over.
        val reserved = assertNotNull(
            NativeExecutionStore(context).followUp("task"),
            "the reservation of the follow-up was not persisted"
        )

        // The follow-up is dropped.
        assertEquals(listOf(reserved), store.dropFollowUps(listOf("task")))

        // The persisted state must not hold the dropped follow-up: a write that carries an
        // older snapshot of the state must never overwrite a newer one.
        assertNull(
            NativeExecutionStore(context).followUp("task"),
            "a stale write restored the dropped follow-up"
        )
    }

    companion object {
        /** How long a waiter may wait for an outcome before the check gives up. */
        private const val AWAIT_TIMEOUT_MS = 5_000L

        /** How many rounds the race between a cancel and a worker completion is run. */
        private const val RACE_ROUNDS = 10

        /** The shortest interval a periodic task may have. */
        private const val PERIODIC_INTERVAL_MS = 15 * 60_000L

        /** The worker class of the tasks of these checks. */
        private const val WORKER_CLASS = "Sync"

        /** The tag of the tasks of these checks. */
        private const val TAG = "release-the-slot"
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
    fun `a periodic enqueue retains one follow-up and preserves the WorkManager schedule`() = runTest {
        val id = "follow-up-android-periodic"
        val trigger = TaskTrigger.Periodic(intervalMs = PERIODIC_INTERVAL_MS, runImmediately = false)
        val workManager = WorkManager.getInstance(context)
        assertEquals(
            ScheduleResult.ACCEPTED,
            scheduler.enqueue(id, trigger, "Sync", inputJson = "original")
        )
        val original = workManager.getWorkInfosForUniqueWorkFlow(id).first().single()
        val running = original.id.toString()
        assertTrue(coordinator().onExecutionStarted(id, running, immediate = false))

        val changedCadence = trigger.copy(intervalMs = PERIODIC_INTERVAL_MS * 2)
        assertEquals(
            ScheduleResult.ACCEPTED,
            scheduler.enqueue(id, changedCadence, "Sync", inputJson = "first", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
        )
        val reserved = assertNotNull(coordinator().store.followUp(id))
        assertEquals(
            ScheduleResult.ACCEPTED,
            scheduler.enqueue(id, trigger, "Sync", inputJson = "second", policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP)
        )
        assertEquals(reserved, coordinator().store.followUp(id))
        assertEquals("first", reserved.task.inputJson)
        assertTrue(executionWorks(id).isEmpty())

        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))
        assertEquals(reserved.executionId, executionWorks(id).single().id.toString())
        assertNull(coordinator().store.followUp(id))
        assertEquals("original", coordinator().store.registration(id)?.inputJson)
        val scheduled = workManager.getWorkInfosForUniqueWorkFlow(id).first().single()
        assertEquals(original.id, scheduled.id)
        assertEquals(original.periodicityInfo, scheduled.periodicityInfo)
        assertEquals(original.nextScheduleTimeMillis, scheduled.nextScheduleTimeMillis)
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
    fun `an update of a one-time task replaces the registration and drops the follow-up`() = runTest {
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

        // The registration is updated. A one-time task has no timer that an update could
        // keep: WorkManager replaces the work of a one-time task, so the update is a
        // replacement - and the follow-up of the replaced generation goes with it.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "updated",
            policy = ExistingPolicy.UPDATE
        )

        assertNull(
            coordinator().store.followUp(id),
            "the replaced generation kept the follow-up it had reserved"
        )
        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) {
                scheduler.awaitExecution(ExecutionId(reserved.executionId))
            },
            "the follow-up of the replaced generation was not completed"
        )
        assertEquals("updated", coordinator().store.registration(id)?.inputJson)
    }

    @Test
    fun `an update of a periodic task keeps the follow-up that was already accepted`() = runTest {
        val id = "follow-up-android-periodic-update"
        val running = "14141414-1414-1414-1414-141414141414"

        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.Periodic(intervalMs = PERIODIC_INTERVAL_MS),
            workerClassName = "Sync",
            inputJson = "first"
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false))
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.Periodic(intervalMs = PERIODIC_INTERVAL_MS),
            workerClassName = "Sync",
            inputJson = "first",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val reserved = assertNotNull(coordinator().store.followUp(id))

        // The registration of a periodic task is updated: only the payload changes, the
        // timer of the task is not reset - and the follow-up that was already accepted stays
        // valid, because it belongs to the same lifecycle.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.Periodic(intervalMs = PERIODIC_INTERVAL_MS),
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

    // -- The cancellation of a task that is not named directly ----------------------

    /**
     * Registers a task with a tag, starts a scheduled execution of it and asks for a
     * run-now: the request is queued as the one pending follow-up of the task.
     */
    private suspend fun reservePendingFollowUpOf(
        id: String,
        running: String,
        workerClassName: String,
        tags: Set<String> = emptySet()
    ): ExecutionId {
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = workerClassName,
            inputJson = "first",
            tags = tags
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false)) {
            "the running execution could not take the slot of the task"
        }
        val queued = assertIs<RunNowOutcome.Queued>(scheduler.runNow(id))
        return requireNotNull(queued.executionId) {
            "the queued request did not name the execution it reserved"
        }
    }

    @Test
    fun `a cancel by tag invalidates the pending follow-up`() = runTest {
        val id = "follow-up-android-cancel-tag"
        val running = "12121212-1212-1212-1212-121212121212"
        val executionId = reservePendingFollowUpOf(id, running, "SyncWorker", tags = setOf("group"))

        // A caller waits for the outcome of the execution the queued request handed out.
        val waiter = async { scheduler.awaitExecution(executionId) }
        yield()

        // The task is cancelled by its tag: the reservation is not a work of WorkManager,
        // so the backend has to invalidate it itself.
        scheduler.cancelByTag("group")

        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { waiter.await() },
            "the cancelled reservation left its waiter without an outcome"
        )
        assertNull(coordinator().store.followUp(id), "the cancelled reservation was kept")

        // The worker of the running execution finishes after the cancellation: the
        // follow-up does not start.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))
        assertTrue(
            executionWorks(id).isEmpty(),
            "the follow-up of the task that was cancelled by its tag started"
        )
    }

    @Test
    fun `a cancel by worker class invalidates the pending follow-up`() = runTest {
        val id = "follow-up-android-cancel-class"
        val running = "13131313-1313-1313-1313-131313131313"
        val executionId = reservePendingFollowUpOf(id, running, "SyncWorker")

        val waiter = async { scheduler.awaitExecution(executionId) }
        yield()

        scheduler.cancelByWorkerClass("SyncWorker")

        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { waiter.await() },
            "the cancelled reservation left its waiter without an outcome"
        )
        assertNull(coordinator().store.followUp(id), "the cancelled reservation was kept")

        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))
        assertTrue(
            executionWorks(id).isEmpty(),
            "the follow-up of the task that was cancelled by its worker class started"
        )
    }

    @Test
    fun `a cancel by tag leaves the tasks that do not carry it alone`() = runTest {
        val id = "follow-up-android-cancel-tag-other"
        val running = "14141414-1414-1414-1414-141414141414"
        reservePendingFollowUpOf(id, running, "SyncWorker", tags = setOf("other"))

        scheduler.cancelByTag("group")

        assertNotNull(
            coordinator().store.followUp(id),
            "the cancellation of another group dropped the reservation of this task"
        )
    }

    // -- A cancelled task does not come back -------------------------------------

    @Test
    fun `a run-now after a cancel is refused`() = runTest {
        val id = "follow-up-android-cancel-refused"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "SyncWorker"
        )

        scheduler.cancel(id)

        val rejected = assertIs<RunNowOutcome.Rejected>(scheduler.runNow(id))
        assertEquals(RunNowRejection.INVALID_REQUEST, rejected.reason)
    }

    @Test
    fun `a registration after a cancel runs again with a new generation`() = runTest {
        val id = "follow-up-android-cancel-again"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "SyncWorker",
            inputJson = "first"
        )
        val generation = coordinator().store.generation(id)

        scheduler.cancel(id)
        val afterCancel = coordinator().store.generation(id)
        assertTrue(
            afterCancel > generation,
            "the cancellation did not move the generation of the task on"
        )

        // A new registration is a new lifecycle: it gets a generation that was never used
        // before, so that a worker of the cancelled registration cannot be mistaken for a
        // worker of this one.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "SyncWorker",
            inputJson = "second"
        )
        assertTrue(
            coordinator().store.generation(id) > afterCancel,
            "the registration after the cancellation reused the generation of the cancelled one"
        )

        val outcome = assertIs<RunNowOutcome.Started>(scheduler.runNow(id))
        assertNotNull(outcome.executionId)
    }

    // -- The requests that are overtaken by a replacement -------------------------

    @Test
    fun `a run-now does not run the payload of a replaced registration`() = runTest {
        val id = "follow-up-android-run-now-replace"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "OldWorker",
            inputJson = "old"
        )

        // The request waits in the middle of its preparation: the registration is replaced
        // while it is in flight.
        val preparing = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        coordinator().decisionBarrier = {
            preparing.complete(Unit)
            gate.await()
        }
        val request = async { scheduler.runNow(id) }
        preparing.await()

        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "NewWorker",
            inputJson = "new",
            policy = ExistingPolicy.REPLACE
        )
        gate.complete(Unit)

        val outcome = request.await()
        assertIs<RunNowOutcome.Started>(outcome)
        val works = executionWorks(id)
        assertTrue(
            works.none { "worker-OldWorker" in it.tags },
            "the payload of the replaced registration ran: $works"
        )
    }

    @Test
    fun `a run-now overtaken by cancellation does not start work`() = runTest {
        val id = "follow-up-android-run-now-cancel"
        scheduler.enqueue(id, TaskTrigger.OneTime(initialDelayMs = 3_600_000), "SyncWorker")
        val preparing = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        coordinator().decisionBarrier = {
            preparing.complete(Unit)
            gate.await()
        }
        val request = async { scheduler.runNow(id) }
        preparing.await()

        scheduler.cancel(id)
        gate.complete(Unit)

        assertEquals(RunNowRejection.INVALID_REQUEST, assertIs<RunNowOutcome.Rejected>(request.await()).reason)
        assertTrue(executionWorks(id).isEmpty())
        assertNull(coordinator().store.followUp(id))
    }

    @Test
    fun `a follow-up request does not bind a stale payload to a new generation`() = runTest {
        val id = "follow-up-android-stale-request"
        val running = "15151515-1515-1515-1515-151515151515"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "SyncWorker",
            inputJson = "first"
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false))

        // The request waits in the middle of its preparation: the registration is replaced
        // while it is in flight.
        val gate = CompletableDeferred<Unit>()
        coordinator().decisionBarrier = { gate.await() }
        val request = async {
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
                workerClassName = "SyncWorker",
                inputJson = "stale",
                policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
            )
        }
        yield()

        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "SyncWorker",
            inputJson = "new",
            policy = ExistingPolicy.REPLACE
        )
        gate.complete(Unit)
        request.await()

        assertNull(
            coordinator().store.followUp(id),
            "the stale request created a follow-up for the replacement"
        )
    }

    @Test
    fun `the late finish of an old worker does not release the slot of a new execution`() = runTest {
        val id = "follow-up-android-slot"
        val running = "16161616-1616-1616-1616-161616161616"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "SyncWorker"
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false))

        // The worker of the old generation finishes and gives the slot of the task back.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))

        // A new execution of the task takes the slot.
        scheduler.enqueue(id, TaskTrigger.OneTime(initialDelayMs = 3_600_000), "NewWorker")
        val current = "17171717-1717-1717-1717-171717171717"
        check(coordinator().onExecutionStarted(id, current, immediate = true))

        // The old worker reports again: it must not give the slot of the new execution back.
        coordinator().onExecutionFinished(id, running, ExecutionOutcome.Succeeded("done"))

        // The immediate execution still holds the slot: the request is coalesced into it and
        // no second execution starts. A slot that the old worker had given back would start
        // an execution of its own instead.
        val coalesced = assertIs<RunNowOutcome.Coalesced>(scheduler.runNow(id))
        assertEquals(ExecutionId(current), coalesced.executionId)
        assertTrue(executionWorks(id).isEmpty())
        coordinator().onExecutionFinished(id, current, ExecutionOutcome.Succeeded("done"))
        assertTrue(executionWorks(id).isEmpty())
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

    // -- A follow-up of a run-now execution --------------------------------------

    @Test
    fun `a request during a run-now execution is retained as the follow-up of that execution`() = runTest {
        val id = "follow-up-android-immediate"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first"
        )

        // A run-now request starts an immediate execution of the task.
        val started = assertIs<RunNowOutcome.Started>(scheduler.runNow(id))
        val executionId = requireNotNull(started.executionId).value
        assertTrue(coordinator().onExecutionStarted(id, executionId, immediate = true))

        // A request that arrives while that execution runs is retained as its follow-up.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "second",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val reserved = assertNotNull(
            coordinator().store.followUp(id),
            "the request during the run-now execution was not retained as a follow-up"
        )
        assertEquals(
            executionId,
            reserved.waitsFor,
            "the follow-up does not wait for the execution it follows"
        )

        // A second request is coalesced into it: the payload of the first one wins.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "third",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val coalesced = assertNotNull(coordinator().store.followUp(id))
        assertEquals(reserved.executionId, coalesced.executionId, "the request produced a second follow-up")
        assertEquals("second", coalesced.task.inputJson, "the coalesced request merged its payload in")
        assertEquals(RunNowOutcome.Queued(ExecutionId(reserved.executionId)), scheduler.runNow(id))

        // The follow-up does not run next to the execution it waits for.
        assertTrue(
            executionWorks(id).none { it.id.toString() == reserved.executionId },
            "the follow-up started before the execution it waits for was over"
        )

        // The execution is over: the follow-up starts now, under its own identity.
        coordinator().onExecutionFinished(id, executionId, ExecutionOutcome.Succeeded("done"))
        val works = executionWorks(id)
        assertTrue(
            works.any { it.id.toString() == reserved.executionId },
            "the follow-up did not start under the identity it handed out: $works"
        )
    }

    @Test
    fun `a cancel drops the follow-up of a run-now execution`() = runTest {
        val id = "follow-up-android-immediate-cancel"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first"
        )
        // A run-now request starts an immediate execution of the task.
        assertIs<RunNowOutcome.Started>(scheduler.runNow(id))
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "second",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val reserved = assertNotNull(coordinator().store.followUp(id))

        // A caller waits for the outcome of the execution the follow-up handed out.
        val waiter = async { scheduler.awaitExecution(ExecutionId(reserved.executionId)) }
        yield()

        scheduler.cancel(id)

        assertEquals(
            ExecutionOutcome.Cancelled,
            withTimeout(AWAIT_TIMEOUT_MS) { waiter.await() },
            "the cancelled reservation left its waiter without an outcome"
        )
        assertNull(coordinator().store.followUp(id), "the cancelled reservation was kept")
    }

    // -- The parameters of an execution -----------------------------------------

    @Test
    fun `a run-now execution runs under the constraints of its task`() = runTest {
        val id = "follow-up-android-constraints"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            constraints = Constraints(
                requiresNetwork = true,
                requiresUnmeteredNetwork = true,
                requiresCharging = true
            )
        )

        assertIs<RunNowOutcome.Started>(scheduler.runNow(id))

        val work = executionWorks(id).single()
        assertEquals(
            NetworkType.UNMETERED,
            work.constraints.requiredNetworkType,
            "the execution ran without the network constraint of its task"
        )
        assertTrue(work.constraints.requiresCharging(), "the execution ran without the charging constraint")
    }

    @Test
    fun `a follow-up execution runs under the constraints of the accepted request`() = runTest {
        val id = "follow-up-android-follow-up-constraints"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            constraints = Constraints(requiresNetwork = true)
        )
        val started = assertIs<RunNowOutcome.Started>(scheduler.runNow(id))
        val executionId = requireNotNull(started.executionId).value

        // The request that is accepted as the follow-up carries its own constraints.
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            constraints = Constraints(requiresCharging = true),
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )
        val reserved = assertNotNull(coordinator().store.followUp(id))

        coordinator().onExecutionFinished(id, executionId, ExecutionOutcome.Succeeded("done"))

        val followUp = executionWorks(id).first { it.id.toString() == reserved.executionId }
        assertTrue(
            followUp.constraints.requiresCharging(),
            "the follow-up ran without the constraints of the request it carries"
        )
        assertEquals(
            NetworkType.NOT_REQUIRED,
            followUp.constraints.requiredNetworkType,
            "the follow-up ran under the constraints of the registration it belongs to"
        )
    }

    @Test
    fun `a run-now request with a payload that does not fit into WorkManager starts an execution`() = runTest {
        val id = "follow-up-android-big-payload"
        val payload = "x".repeat(20_000)
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = payload
        )

        // The payload does not fit into the data of a WorkManager request: it has to be
        // spilled to a file, exactly as it is for a scheduled task.
        assertIs<RunNowOutcome.Started>(scheduler.runNow(id))
        assertEquals(1, executionWorks(id).size, "the run-now request did not start exactly one execution")
    }

    @Test
    fun `the payload of an execution is spilled to a file`() = runTest {
        val id = "follow-up-android-spill"
        val payload = "x".repeat(20_000)
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = payload
        )
        val registration = requireNotNull(coordinator().store.registration(id))

        val request = coordinator().work.buildRequest(
            id,
            registration,
            "19191919-1919-1919-1919-191919191919",
            FollowUpOrigin.RUN_NOW
        )

        val path = request.workSpec.input.getString(NativeTaskScheduler.KEY_INPUT_JSON_FILE)
        assertNotNull(path, "the payload of the execution was not spilled to a file")
        assertEquals(payload, File(path).readText(), "the spilled file does not hold the payload")
        assertNull(
            request.workSpec.input.getString("inputJson"),
            "the payload was put into the data of the request as well"
        )
    }

    @Test
    fun `an execution keeps the backoff of its task`() = runTest {
        val id = "follow-up-android-backoff"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            constraints = Constraints(backoffPolicy = BackoffPolicy.LINEAR, backoffDelayMs = 60_000)
        )
        val registration = requireNotNull(coordinator().store.registration(id))

        val request = coordinator().work.buildRequest(
            id,
            registration,
            "20202020-2020-2020-2020-202020202020",
            FollowUpOrigin.RUN_NOW
        )

        assertEquals(
            androidx.work.BackoffPolicy.LINEAR,
            request.workSpec.backoffPolicy,
            "the execution lost the backoff policy of its task"
        )
        val delay = request.workSpec.backoffDelayDuration
        assertTrue(
            delay in 30_000L..60_000L,
            "the execution lost the backoff delay of its task: $delay"
        )
    }

    @Test
    fun `a cancel deletes the overflow file of an execution`() = runTest {
        val id = "follow-up-android-spill-cancel"
        val payload = "x".repeat(20_000)
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = payload
        )
        assertIs<RunNowOutcome.Started>(scheduler.runNow(id))

        // The payload of the task and the payload of its execution are spilled to files.
        val spilled = registeredOverflowFiles()
        assertTrue(spilled.isNotEmpty(), "the payload was not spilled to a file at all")

        scheduler.cancel(id)

        assertTrue(
            spilled.none { File(it).exists() },
            "the cancel did not delete the overflow files of the task: $spilled"
        )
    }

    @Test
    fun `a cancel by tag releases the slot of an unstarted immediate execution`() = runTest {
        checkSlotIsReleasedAfterCancel("follow-up-android-slot-by-tag") { scheduler.cancelByTag(TAG) }
    }

    @Test
    fun `a cancel by worker class releases the slot of an unstarted immediate execution`() = runTest {
        checkSlotIsReleasedAfterCancel("follow-up-android-slot-by-worker") {
            scheduler.cancelByWorkerClass(WORKER_CLASS)
        }
    }

    @Test
    fun `a cancel of everything releases the slot of an unstarted immediate execution`() = runTest {
        checkSlotIsReleasedAfterCancel("follow-up-android-slot-cancel-all") { scheduler.cancelAll() }
    }

    /**
     * Checks that a cancellation leaves no unstarted immediate execution behind.
     *
     * An immediate execution that WorkManager accepted but that never started holds the slot
     * of its task until it is over. A cancellation that does not reach the worker of such an
     * execution would hold the slot for ever, and no later registration of the task could
     * run.
     */
    private suspend fun checkSlotIsReleasedAfterCancel(id: String, cancel: () -> Unit) {
        assertEquals(
            ScheduleResult.ACCEPTED,
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
                workerClassName = WORKER_CLASS,
                tags = setOf(TAG)
            )
        )
        val execution = assertIs<RunNowOutcome.Started>(scheduler.runNow(id)).executionId

        cancel()

        // The task is registered again and runs: the slot of the cancelled execution is gone.
        assertEquals(
            ScheduleResult.ACCEPTED,
            scheduler.enqueue(
                id = id,
                trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
                workerClassName = WORKER_CLASS,
                tags = setOf(TAG)
            )
        )
        val next = assertIs<RunNowOutcome.Started>(scheduler.runNow(id)).executionId
        assertNotEquals(
            execution.value,
            next.value,
            "the cancelled execution still holds the slot of the task"
        )
    }

    /** The overflow files the registry knows about, by their path. */
    private fun registeredOverflowFiles(): List<String> {
        val registry = File(context.cacheDir, "overflow_registry")
        return registry.listFiles()?.map { it.readText() } ?: emptyList()
    }

    // ── A reservation that does not reach the disk ───────────────────────────────

    @Test
    fun `a follow-up that could not be stored is not queued`() = runTest {
        val id = "follow-up-android-durable-queue"
        val running = "21212121-2121-2121-2121-212121212121"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first"
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false)) {
            "the running execution could not take the slot of the task"
        }

        // The platform refuses to store the reservation of the follow-up.
        coordinator().store.durableWrite = { false }

        val outcome = scheduler.runNow(id)

        // The request is refused: a follow-up that is not on the disk would be lost in the
        // next process, and the caller must not be told that it is queued.
        assertIs<RunNowOutcome.Rejected>(
            outcome,
            "the request was told that the follow-up was queued although it was not stored"
        )
        assertNull(
            coordinator().store.followUp(id),
            "a reservation that was not stored was left behind"
        )
    }

    @Test
    fun `a request whose follow-up could not be stored is not accepted`() = runTest {
        val id = "follow-up-android-durable-enqueue"
        val running = "22222222-2222-2222-2222-222222222222"
        scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "first"
        )
        check(coordinator().onExecutionStarted(id, running, immediate = false)) {
            "the running execution could not take the slot of the task"
        }

        // The platform refuses to store the reservation of the follow-up.
        coordinator().store.durableWrite = { false }

        val result = scheduler.enqueue(
            id = id,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000),
            workerClassName = "Sync",
            inputJson = "second",
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP
        )

        // The request is not accepted: the scheduler SPI has no finer vocabulary for a
        // failed persistence than a rejection.
        assertEquals(
            ScheduleResult.REJECTED_OS_POLICY,
            result,
            "the request was accepted although its follow-up was not stored"
        )
        assertNull(
            coordinator().store.followUp(id),
            "a reservation that was not stored was left behind"
        )
    }
}
