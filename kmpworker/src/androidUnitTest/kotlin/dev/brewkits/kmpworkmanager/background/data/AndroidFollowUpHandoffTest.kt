package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.util.concurrent.ListenableFuture
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.asListenableFuture
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The hand-over of a pending follow-up to WorkManager.
 *
 * The reservation of a follow-up has to survive the death of the process that made it:
 * the work of the follow-up is only handed to WorkManager when the execution it waits for
 * is over, and a process that dies between the reservation and the hand-over must not lose
 * the follow-up.
 *
 * The hand-over is therefore a protocol with durable steps:
 *
 * 1. the reservation is claimed - the durable transition that says "this reservation is
 *    being handed over";
 * 2. WorkManager takes the work, and the acceptance is awaited;
 * 3. the reservation is removed - durably - once WorkManager has confirmed the work.
 *
 * A process that died in the middle of it finds the reservation again and finishes the
 * hand-over. The id of an execution is the id of its work, so a work that WorkManager
 * already knows is never handed over a second time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidFollowUpHandoffTest {

    private lateinit var context: Context

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    /** A coordinator of a process - the same persisted state, a fresh set of records. */
    private fun newCoordinator(): NativeExecutionCoordinator =
        NativeExecutionCoordinator(context, workManager)

    private fun TestScope.controlledCoordinator(): NativeExecutionCoordinator =
        NativeExecutionCoordinator(context, workManager, StandardTestDispatcher(testScheduler))

    /**
     * The death of the process that made the reservation.
     *
     * A process that dies does not clean up: the state of the process stays on disk, so
     * that a new process finds the reservation again. The dead process stops writing it,
     * though - its writer is shut down, so that the state of the dead process cannot
     * overwrite the state of the new one.
     */
    private fun dies(coordinator: NativeExecutionCoordinator) {
        coordinator.store.close()
    }

    /** The work that the executions of a task run under. */
    private suspend fun executionWorks(taskId: String): List<WorkInfo> =
        workManager.getWorkInfosForUniqueWorkFlow(NativeExecutionWork.executionWorkName(taskId)).first()

    /** The registration of the task the tests work with. */
    private fun registration() = RegisteredTask(
        workerClassName = "Sync",
        inputJson = "payload",
        constraints = Constraints(),
        deadlineMs = null,
        tags = emptySet()
    )

    @Test
    fun `startup lookup failure is reported and retries without holding up other reservations`() = runTest {
        val otherTask = "independent-handoff"
        val otherExecution = "77777777-7777-7777-7777-777777777777"
        val store = NativeExecutionStore(context)
        try {
            for ((task, execution) in listOf(TASK_ID to FOLLOW_UP_ID, otherTask to otherExecution)) {
                store.register(task, registration().copy(generation = 1))
                assertTrue(store.reserveFollowUp(task, followUp(execution, GONE_ID, 1, FollowUpState.RESERVED)))
            }
        } finally {
            store.close()
        }
        val coordinator = controlledCoordinator()
        val lookupFailure = IllegalStateException("WorkManager lookup temporarily unavailable")
        try {
            var failed = false
            coordinator.work.refuseLookup = { id ->
                if (id.toString() == FOLLOW_UP_ID && !failed) {
                    failed = true
                    throw lookupFailure
                }
            }
            val recoveryFailure = assertFailsWith<IllegalStateException> { coordinator.recovery.await() }
            assertEquals(lookupFailure.message, recoveryFailure.message)
            assertEquals(otherExecution, executionWorks(otherTask).single().id.toString())
            assertTrue(executionWorks(TASK_ID).isEmpty())
            assertEquals(FOLLOW_UP_ID, coordinator.store.followUp(TASK_ID)?.executionId)

            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(FOLLOW_UP_ID, executionWorks(TASK_ID).single().id.toString())
            assertNull(coordinator.store.followUp(TASK_ID))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `an invalid persisted execution identity is skipped without retrying WorkManager`() = runTest {
        val invalidId = "invalid-execution-id"
        val store = NativeExecutionStore(context)
        try {
            store.register(TASK_ID, registration().copy(generation = 1))
            assertTrue(store.reserveFollowUp(TASK_ID, followUp(invalidId, GONE_ID, 1, FollowUpState.RESERVED)))
        } finally {
            store.close()
        }
        val coordinator = controlledCoordinator()
        try {
            coordinator.work.refuseLookup = { error("Invalid execution IDs must not be looked up") }
            coordinator.recovery.await()
            assertIs<ExecutionOutcome.Skipped>(coordinator.awaitExecution(ExecutionId(invalidId)))
            assertNull(coordinator.store.followUp(TASK_ID))
            assertTrue(executionWorks(TASK_ID).isEmpty())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `an enqueue refusal retries the same reservation in this process`() = runTest {
        val coordinator = controlledCoordinator()
        try {
            val queued = reserveRunNowFollowUp(coordinator)
            var attempts = 0
            coordinator.work.refuseWork = {
                if (++attempts == 1) error("WorkManager temporarily refused the work")
            }
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
            assertTrue(executionWorks(TASK_ID).isEmpty())
            assertEquals(queued.value, coordinator.store.followUp(TASK_ID)?.executionId)

            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(queued.value), executionWorks(TASK_ID).map { it.id.toString() })
            assertEquals(2, attempts)
            assertNull(coordinator.store.followUp(TASK_ID))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `retry cleans up an accepted handoff without enqueuing it again`() = runTest {
        val coordinator = controlledCoordinator()
        try {
            val queued = reserveRunNowFollowUp(coordinator)
            var enqueues = 0
            coordinator.work.refuseWork = {
                enqueues++
                coordinator.store.durableWrite = { false }
            }
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
            assertEquals(listOf(queued.value), executionWorks(TASK_ID).map { it.id.toString() })
            assertEquals(queued.value, coordinator.store.followUp(TASK_ID)?.executionId)

            coordinator.store.durableWrite = null
            advanceTimeBy(1_000)
            runCurrent()
            assertNull(coordinator.store.followUp(TASK_ID))
            assertEquals(1, enqueues)
            assertEquals(listOf(queued.value), executionWorks(TASK_ID).map { it.id.toString() })
        } finally {
            coordinator.store.durableWrite = null
            coordinator.close()
        }
    }

    @Test
    fun `an asynchronous enqueue failure checks WorkManager before retrying`() = runTest {
        val coordinator = controlledCoordinator()
        val acknowledgement = CompletableDeferred<Operation.State.SUCCESS>()
        try {
            val queued = reserveRunNowFollowUp(coordinator)
            val submitted = CompletableDeferred<Operation>()
            var enqueues = 0
            coordinator.work.enqueueWork = { name, request ->
                enqueues++
                submitted.complete(workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request))
                object : Operation {
                    override fun getState(): LiveData<Operation.State> = MutableLiveData()
                    override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = acknowledgement.asListenableFuture()
                }
            }
            val handoff = async {
                coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
            }
            submitted.await().result.await()
            assertEquals(queued.value, coordinator.store.followUp(TASK_ID)?.executionId)
            acknowledgement.completeExceptionally(IllegalStateException("WorkManager lost the acknowledgement"))
            handoff.await()

            advanceTimeBy(1_000)
            runCurrent()
            assertNull(coordinator.store.followUp(TASK_ID))
            assertEquals(1, enqueues)
            assertEquals(listOf(queued.value), executionWorks(TASK_ID).map { it.id.toString() })
        } finally {
            acknowledgement.cancel()
            coordinator.close()
        }
    }

    @Test
    fun `persistent refusal backs off and replacement stops the old retry`() = runTest {
        val coordinator = controlledCoordinator()
        try {
            val queued = reserveRunNowFollowUp(coordinator)
            var attempts = 0
            coordinator.work.refuseWork = {
                attempts++
                error("WorkManager refused the work")
            }
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
            runCurrent()
            assertEquals(1, attempts)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(1, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, attempts)
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(2, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, attempts)

            coordinator.work.refuseWork = { attempts++ }
            assertTrue(coordinator.register(TASK_ID, registration().copy(inputJson = "replacement"), ExistingPolicy.REPLACE))
            advanceTimeBy(30_000)
            runCurrent()
            assertEquals(3, attempts)
            assertTrue(executionWorks(TASK_ID).isEmpty())
            assertEquals(ExecutionOutcome.Cancelled, coordinator.awaitExecution(queued))
        } finally {
            coordinator.close()
        }
    }

    private suspend fun reserveRunNowFollowUp(coordinator: NativeExecutionCoordinator): ExecutionId {
        coordinator.recovery.await()
        val task = registration().copy(constraints = Constraints(requiresCharging = true))
        assertTrue(coordinator.register(TASK_ID, task, ExistingPolicy.REPLACE))
        assertTrue(coordinator.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        return assertNotNull(assertIs<RunNowOutcome.Queued>(coordinator.runNow(TASK_ID)).executionId)
    }

    @Test
    fun `a run-now during a running immediate execution is coalesced into it`() = runTest {
        val coordinator = controlledCoordinator()
        try {
            coordinator.recovery.await()
            val registration = registration().copy(constraints = Constraints(requiresCharging = true))
            coordinator.register(TASK_ID, registration, ExistingPolicy.REPLACE)
            val first = assertIs<RunNowOutcome.Started>(coordinator.runNow(TASK_ID)).executionId
            assertEquals(RunNowOutcome.Coalesced(first), coordinator.runNow(TASK_ID))
            assertTrue(coordinator.onExecutionStarted(TASK_ID, first.value, immediate = true))
            // The immediate execution runs: the request is coalesced into it. No successor
            // is reserved - the running execution satisfies the request.
            assertEquals(RunNowOutcome.Coalesced(first), coordinator.runNow(TASK_ID))
            assertEquals(listOf(first.value), executionWorks(TASK_ID).map { it.id.toString() })
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `an immediate successor survives a failed predecessor and duplicate completion`() = runTest {
        val coordinator = controlledCoordinator()
        try {
            coordinator.recovery.await()
            val registration = registration().copy(constraints = Constraints(requiresCharging = true))
            coordinator.register(TASK_ID, registration, ExistingPolicy.REPLACE)
            val first = assertIs<RunNowOutcome.Started>(coordinator.runNow(TASK_ID)).executionId
            assertTrue(coordinator.onExecutionStarted(TASK_ID, first.value, immediate = true))
            // The successor of the running execution is the one pending follow-up of the task:
            // the enqueue that asked for it retains it, and it waits for the predecessor.
            val successor = registration().copy(
                inputJson = "successor",
                constraints = Constraints(requiresCharging = true)
            )
            assertEquals(FollowUpDecision.Retained, coordinator.handleEnqueueFollowUp(TASK_ID, successor))
            val reserved = assertNotNull(coordinator.store.followUp(TASK_ID))
            assertEquals(first.value, reserved.waitsFor)
            assertEquals("successor", reserved.task.inputJson)

            // A worker reports before WorkManager records its terminal state. Appending here
            // would make the successor inherit a failed or cancelled prerequisite.
            val failure = ExecutionOutcome.Failed("predecessor failed")
            coordinator.work.refuseLookup = { id ->
                if (id.toString() == first.value) error("WorkManager temporarily refused the predecessor lookup")
            }
            coordinator.onExecutionFinished(TASK_ID, first.value, failure)
            coordinator.onExecutionFinished(TASK_ID, first.value, failure)
            assertEquals(failure, coordinator.awaitExecution(first))
            assertEquals(listOf(first.value), executionWorks(TASK_ID).map { it.id.toString() })

            workManager.cancelWorkById(UUID.fromString(first.value)).result.await()
            runCurrent()
            val works = executionWorks(TASK_ID)
            assertEquals(1, works.count { it.id.toString() == reserved.executionId })
            assertEquals(
                WorkInfo.State.ENQUEUED,
                works.single { it.id.toString() == reserved.executionId }.state
            )
        } finally {
            coordinator.close()
        }
    }

    /** The reservation of a follow-up, as it is persisted. */
    private fun followUp(
        executionId: String,
        waitsFor: String?,
        generation: Long,
        state: FollowUpState
    ) = PersistedFollowUp(
        executionId = executionId,
        waitsFor = waitsFor,
        origin = FollowUpOrigin.ENQUEUE,
        task = PersistedTask(workerClassName = "Sync", inputJson = "payload"),
        generation = generation,
        state = state
    )

    @Test
    fun `a reservation is on disk before the work is handed over`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = coordinator.store.generation(TASK_ID)

        assertTrue(
            coordinator.store.reserveFollowUp(
                TASK_ID,
                followUp(FOLLOW_UP_ID, waitsFor = null, generation = generation, state = FollowUpState.RESERVED)
            ),
            "the reservation was not written - the platform refused the write"
        )

        // A new process reads the persisted state: the reservation is there.
        val reloaded = NativeExecutionStore(context)
        val found = assertNotNull(reloaded.followUp(TASK_ID), "the reservation was not persisted")
        assertEquals(FOLLOW_UP_ID, found.executionId)
        coordinator.close()
    }

    @Test
    fun `a transfer that never reached WorkManager is handed over again`() = runTest {
        // The process that reserved the follow-up and died while it was handing it over.
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(FOLLOW_UP_ID, waitsFor = null, generation = generation, state = FollowUpState.TRANSFERRING)
        )
        dies(first)

        // A new process: the recovery finds the interrupted hand-over.
        val second = newCoordinator()
        second.recovery.await()

        // The follow-up is handed over - once, under the execution id it handed out.
        val works = executionWorks(TASK_ID)
        assertEquals(
            1,
            works.count { it.id.toString() == FOLLOW_UP_ID },
            "the follow-up was not handed over with its own execution id: $works"
        )
        assertNull(
            second.store.followUp(TASK_ID),
            "the reservation was not removed after WorkManager took the work"
        )
        second.close()
    }

    @Test
    fun `a transfer that WorkManager already accepted is not handed over twice`() = runTest {
        // The process that reserved the follow-up handed it over and died before it could
        // remove the reservation.
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(FOLLOW_UP_ID, waitsFor = null, generation = generation, state = FollowUpState.TRANSFERRING)
        )
        dies(first)

        // WorkManager took the work before the process died.
        workManager.enqueueUniqueWork(
            NativeExecutionWork.executionWorkName(TASK_ID),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<KmpWorker>().setId(UUID.fromString(FOLLOW_UP_ID)).build()
        )

        // A new process: the recovery finds the work WorkManager already has.
        val second = newCoordinator()
        second.recovery.await()

        // The work was not created a second time - and the reservation is over.
        val works = executionWorks(TASK_ID)
        assertEquals(
            1,
            works.count { it.id.toString() == FOLLOW_UP_ID },
            "the recovery created a second work for the same follow-up: $works"
        )
        assertNull(
            second.store.followUp(TASK_ID),
            "the reservation of an accepted follow-up was not removed"
        )
        second.close()
    }

    @Test
    fun `a follow-up whose execution is over is started by the recovery`() = runTest {
        // The process that ran the execution died before it could hand the follow-up over.
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        val started = assertIs<RunNowOutcome.Started>(first.runNow(TASK_ID))
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(
                executionId = FOLLOW_UP_ID,
                waitsFor = started.executionId.value,
                generation = generation,
                state = FollowUpState.RESERVED
            )
        )
        // The execution is over: its work is finished in WorkManager.
        workManager.cancelUniqueWork(NativeExecutionWork.executionWorkName(TASK_ID)).result.await()
        dies(first)

        // A new process: the recovery finds the follow-up whose execution is over.
        val second = newCoordinator()
        second.recovery.await()

        val works = executionWorks(TASK_ID)
        assertEquals(
            1,
            works.count { it.id.toString() == FOLLOW_UP_ID },
            "the follow-up of the finished execution was not started: $works"
        )
        assertNull(
            second.store.followUp(TASK_ID),
            "the reservation of the recovered follow-up was not removed"
        )
        second.close()
    }

    @Test
    fun `a follow-up whose predecessor is gone is handed over`() = runTest {
        // The process that reserved the follow-up died after the end of the predecessor.
        val first = newCoordinator()
        // The recovery of this process is over: it must not take the reservation of the
        // next one - the reservation is crafted after it.
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(
                executionId = FOLLOW_UP_ID,
                // The record of the predecessor is gone: WorkManager keeps the record of a
                // finished work for a limited time only, and this one was removed. The
                // coordinator cannot tell that apart from a predecessor that never ran -
                // and a predecessor that WorkManager does not know cannot be running.
                waitsFor = GONE_ID,
                generation = generation,
                state = FollowUpState.RESERVED
            )
        )
        dies(first)

        // A new process: the recovery finds the follow-up whose predecessor is gone.
        val second = newCoordinator()
        second.recovery.await()

        val works = executionWorks(TASK_ID)
        assertEquals(
            1,
            works.count { it.id.toString() == FOLLOW_UP_ID },
            "the follow-up of the finished execution was not started: $works"
        )
        assertNull(
            second.store.followUp(TASK_ID),
            "the reservation of the recovered follow-up was not removed"
        )
        second.close()
    }

    @Test
    fun `a follow-up that WorkManager already took is not handed over twice`() = runTest {
        // The process that reserved the follow-up handed it over and died before the
        // reservation could be removed.
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(FOLLOW_UP_ID, waitsFor = GONE_ID, generation = generation, state = FollowUpState.RESERVED)
        )
        dies(first)

        // WorkManager took the work of the follow-up before the process died.
        workManager.enqueueUniqueWork(
            NativeExecutionWork.executionWorkName(TASK_ID),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<KmpWorker>().setId(UUID.fromString(FOLLOW_UP_ID)).build()
        )

        // A new process: the recovery finds the work WorkManager already has.
        val second = newCoordinator()
        second.recovery.await()

        val works = executionWorks(TASK_ID)
        assertEquals(
            1,
            works.count { it.id.toString() == FOLLOW_UP_ID },
            "the recovery created a second work for the same follow-up: $works"
        )
        assertNull(
            second.store.followUp(TASK_ID),
            "the reservation of an accepted follow-up was not removed"
        )
        second.close()
    }

    @Test
    fun `a repeated recovery does not create a second follow-up`() = runTest {
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(FOLLOW_UP_ID, waitsFor = GONE_ID, generation = generation, state = FollowUpState.RESERVED)
        )
        dies(first)

        // Two processes in a row recover the same reservation.
        val second = newCoordinator()
        second.recovery.await()
        val third = newCoordinator()
        third.recovery.await()

        val works = executionWorks(TASK_ID)
        assertEquals(
            1,
            works.count { it.id.toString() == FOLLOW_UP_ID },
            "the repeated recovery created a second work: $works"
        )
        third.close()
        second.close()
    }

    @Test
    fun `a follow-up that waits for an unknown execution is skipped`() = runTest {
        // The predecessor of the follow-up cannot be identified: the persisted state does
        // not name one.
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(FOLLOW_UP_ID, waitsFor = null, generation = generation, state = FollowUpState.RESERVED)
        )
        dies(first)

        val second = newCoordinator()
        second.recovery.await()

        assertTrue(
            executionWorks(TASK_ID).isEmpty(),
            "the follow-up of an unknown predecessor was started"
        )
        assertNull(
            second.store.followUp(TASK_ID),
            "the reservation of the skipped follow-up stayed behind"
        )
        assertIs<ExecutionOutcome.Skipped>(
            second.awaitExecution(ExecutionId(FOLLOW_UP_ID)),
            "the waiter of the skipped follow-up was left without an outcome"
        )
        second.close()
    }

    @Test
    fun `a follow-up of a replaced generation is not started by the recovery`() = runTest {
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = first.store.generation(TASK_ID)
        // A reservation of a lifecycle that is over: its generation is not the one of the
        // registration.
        first.store.reserveFollowUp(
            TASK_ID,
            followUp(FOLLOW_UP_ID, waitsFor = GONE_ID, generation = generation + 100, state = FollowUpState.RESERVED)
        )
        dies(first)

        val second = newCoordinator()
        second.recovery.await()

        assertTrue(
            executionWorks(TASK_ID).isEmpty(),
            "the follow-up of a replaced generation was started"
        )
        assertNull(second.store.followUp(TASK_ID), "the reservation of the replaced generation stayed behind")
        assertIs<ExecutionOutcome.Cancelled>(
            second.awaitExecution(ExecutionId(FOLLOW_UP_ID)),
            "the waiter of the replaced follow-up was left without an outcome"
        )
        second.close()
    }

    @Test
    fun `a pending reservation commit leaves independent worker callbacks available`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(coordinator.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))

        val preferences = context.getSharedPreferences("kmp_execution_slots", Context.MODE_PRIVATE)
        val writeStarted = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        coordinator.store.durableWrite = { encoded ->
            writeStarted.countDown()
            check(releaseWrite.await(15, TimeUnit.SECONDS))
            preferences.edit().putString("state", encoded).commit()
        }
        val request = async(Dispatchers.Default) { coordinator.runNow(TASK_ID) }
        try {
            assertTrue(writeStarted.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            val independentStart = FutureTask {
                coordinator.onExecutionStarted("independent-task", GONE_ID, immediate = false)
            }
            Thread(independentStart, "independent-worker").apply { isDaemon = true; start() }
            assertTrue(independentStart.get(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            coordinator.onExecutionFinished("independent-task", GONE_ID, ExecutionOutcome.Succeeded("done"))
            assertEquals(ExecutionOutcome.Succeeded("done"), coordinator.awaitExecution(ExecutionId(GONE_ID)))
            assertNull(coordinator.store.followUp(TASK_ID))

            val predecessor = coordinator.outcomes.waiterFor(RUNNING_ID)
            val completion = async(Dispatchers.Default) {
                coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("finished during commit"))
            }
            assertEquals(ExecutionOutcome.Succeeded("finished during commit"), predecessor.await())
            assertTrue(executionWorks(TASK_ID).isEmpty())
            // A scheduled worker can acquire the slot while the reservation is still committing.
            assertTrue(coordinator.onExecutionStarted(TASK_ID, "88888888-8888-8888-8888-888888888888", immediate = false))
            releaseWrite.countDown()
            val reservation = assertNotNull(assertIs<RunNowOutcome.Queued>(request.await()).executionId)
            completion.await()
            assertEquals(reservation.value, executionWorks(TASK_ID).single().id.toString())
            assertFalse(coordinator.onExecutionStarted(TASK_ID, reservation.value, immediate = true))
        } finally {
            releaseWrite.countDown()
            request.join()
            coordinator.close()
        }
    }

    @Test
    fun `coordinator close waits for reservation before committing its removal`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(coordinator.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        val preferences = context.getSharedPreferences("kmp_execution_slots", Context.MODE_PRIVATE)
        val writeStarted = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val committed = mutableListOf<String?>()
        coordinator.store.durableWrite = { encoded ->
            writeStarted.countDown()
            check(releaseWrite.await(15, TimeUnit.SECONDS))
            preferences.edit().putString("state", encoded).commit().also {
                committed += NativeExecutionStore(context).followUp(TASK_ID)?.executionId
            }
        }
        val request = async(Dispatchers.Default) { coordinator.runNow(TASK_ID) }
        try {
            assertTrue(writeStarted.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            val closeStarted = CountDownLatch(1)
            val close = FutureTask {
                closeStarted.countDown()
                coordinator.close()
            }
            Thread(close, "close-coordinator").apply { isDaemon = true; start() }
            assertTrue(closeStarted.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            assertFalse(close.isDone)
            val independent = FutureTask {
                coordinator.onExecutionStarted("independent-task", GONE_ID, immediate = false)
            }
            Thread(independent, "independent-during-close").apply { isDaemon = true; start() }
            assertTrue(independent.get(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            releaseWrite.countDown()
            val reservation = assertNotNull(assertIs<RunNowOutcome.Queued>(request.await()).executionId)
            close.get(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            assertEquals(listOf(reservation.value, null), committed)
            assertEquals(ExecutionOutcome.Cancelled, coordinator.awaitExecution(reservation))
            assertNull(NativeExecutionStore(context).followUp(TASK_ID))
            assertTrue(executionWorks(TASK_ID).isEmpty())
        } finally {
            releaseWrite.countDown()
            request.join()
            coordinator.close()
        }
    }

    @Test
    fun `a claim that could not be written does not hand the follow-up to WorkManager`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(coordinator.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        val queued = assertNotNull(assertIs<RunNowOutcome.Queued>(coordinator.runNow(TASK_ID)).executionId)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(queued) }
        try {
            coordinator.store.durableWrite = { false }
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))

            assertTrue(executionWorks(TASK_ID).isEmpty(), "WorkManager received an unconfirmed claim")
            val reserved = assertNotNull(coordinator.store.followUp(TASK_ID))
            assertEquals(queued.value, reserved.executionId)
            assertEquals(FollowUpState.RESERVED, reserved.state)
            assertNull(coordinator.outcomes.outcomeOf(queued.value), "the failed claim ended the execution")
            assertFalse(waiter.isCompleted)

            coordinator.store.durableWrite = null
            coordinator.cancelTasks { taskId, _ -> taskId == TASK_ID }
            assertNull(NativeExecutionStore(context).followUp(TASK_ID))
            assertEquals(ExecutionOutcome.Cancelled, waiter.await())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `failed cancellation leaves the follow-up pending and a successful retry survives recreation`() = runTest {
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(first.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        val queued = assertNotNull(assertIs<RunNowOutcome.Queued>(first.runNow(TASK_ID)).executionId)
        val generation = first.store.generation(TASK_ID)
        first.store.durableWrite = { false }

        try {
            first.cancelTasks { taskId, _ -> taskId == TASK_ID }
            assertNull(first.outcomes.outcomeOf(queued.value), "an unconfirmed cancellation was published")
            assertEquals(queued.value, first.store.followUp(TASK_ID)?.executionId)

            // Storage is writable again, but the failed cancellation still fences handoff.
            first.store.durableWrite = null
            first.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
            assertTrue(executionWorks(TASK_ID).isEmpty(), "the follow-up escaped a failed cancellation")
            assertIs<RunNowOutcome.Rejected>(first.runNow(TASK_ID))

            first.cancelTasks { taskId, _ -> taskId == TASK_ID }
            assertIs<ExecutionOutcome.Cancelled>(
                withTimeout(AWAIT_TIMEOUT_MS) { first.awaitExecution(queued) }
            )
            first.cancelTasks { taskId, _ -> taskId == TASK_ID }
            assertEquals(generation + 1, first.store.generation(TASK_ID))
            val restored = newCoordinator()
            try {
                restored.recovery.await()
                assertNull(restored.store.followUp(TASK_ID))
                assertEquals(true, restored.store.registration(TASK_ID)?.cancelled)
                assertIs<RunNowOutcome.Rejected>(restored.runNow(TASK_ID))
                assertTrue(executionWorks(TASK_ID).isEmpty())
            } finally {
                restored.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun `replacement durably advances the generation and removes its old follow-up together`() = runTest {
        val first = newCoordinator()
        first.recovery.await()
        first.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(first.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        val queued = assertNotNull(assertIs<RunNowOutcome.Queued>(first.runNow(TASK_ID)).executionId)
        val generation = first.store.generation(TASK_ID)
        val replacement = registration().copy(inputJson = "replacement")
        var committed: NativeExecutionStore? = null
        first.store.awaitDurableWrite = { write, _ ->
            write.get(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS).also {
                committed = NativeExecutionStore(context)
            }
        }

        try {
            assertTrue(first.register(TASK_ID, replacement, ExistingPolicy.REPLACE))
            val restored = assertNotNull(committed, "the replacement did not have a durable write")
            try {
                assertNull(restored.followUp(TASK_ID))
                assertEquals(generation + 1, restored.generation(TASK_ID), "replacement was left to a later write")
                assertEquals(replacement.inputJson, restored.registration(TASK_ID)?.inputJson)
            } finally {
                restored.close()
            }
            assertIs<ExecutionOutcome.Cancelled>(first.awaitExecution(queued))
            first.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
            assertTrue(executionWorks(TASK_ID).isEmpty())
        } finally {
            first.close()
        }
    }

    @Test
    fun `a failed replacement fences its follow-up until a replacement is written`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(coordinator.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        val queued = assertNotNull(assertIs<RunNowOutcome.Queued>(coordinator.runNow(TASK_ID)).executionId)
        val generation = coordinator.store.generation(TASK_ID)
        val replacement = registration().copy(inputJson = "replacement")
        coordinator.store.durableWrite = { false }

        try {
            val replaced = coordinator.register(TASK_ID, replacement, ExistingPolicy.REPLACE)
            assertEquals(generation, coordinator.store.generation(TASK_ID), "the replacement was not committed")
            assertFalse(replaced)
            assertNull(coordinator.outcomes.outcomeOf(queued.value))
            coordinator.store.durableWrite = null
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
            assertTrue(executionWorks(TASK_ID).isEmpty())

            assertTrue(coordinator.register(TASK_ID, replacement, ExistingPolicy.REPLACE))
            assertEquals(generation + 1, coordinator.store.generation(TASK_ID))
            assertNull(coordinator.store.followUp(TASK_ID))
            assertIs<ExecutionOutcome.Cancelled>(coordinator.awaitExecution(queued))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `close releases waiters without reporting an unconfirmed cancellation`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(coordinator.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        val queued = assertNotNull(assertIs<RunNowOutcome.Queued>(coordinator.runNow(TASK_ID)).executionId)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(queued) }
        val cancelledWaiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(queued) }
        cancelledWaiter.cancelAndJoin()
        assertFalse(waiter.isCompleted)
        coordinator.store.durableWrite = { false }

        coordinator.close()

        assertEquals(ExecutionOutcome.Unknown, waiter.await())
        assertEquals(ExecutionOutcome.Unknown, coordinator.awaitExecution(queued))
        assertNull(coordinator.outcomes.outcomeOf(queued.value), "Unknown was retained as a terminal outcome")
        val restored = NativeExecutionStore(context)
        assertEquals(queued.value, restored.followUp(TASK_ID)?.executionId)
        restored.close()
    }

    @Test
    fun `an expired follow-up is skipped after its reservation is removed`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val reservation = followUp(
            FOLLOW_UP_ID, RUNNING_ID, coordinator.store.generation(TASK_ID), FollowUpState.RESERVED
        )
        val expired = reservation.copy(task = reservation.task.copy(deadlineMs = 1L))
        assertTrue(coordinator.store.reserveFollowUp(TASK_ID, expired))
        try {
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))

            assertNull(NativeExecutionStore(context).followUp(TASK_ID))
            assertEquals(
                ExecutionOutcome.Skipped("The deadline of the follow-up passed"),
                coordinator.awaitExecution(ExecutionId(FOLLOW_UP_ID))
            )
            assertTrue(executionWorks(TASK_ID).isEmpty())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `two completions in parallel hand the follow-up over once`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        val generation = coordinator.store.generation(TASK_ID)
        coordinator.store.reserveFollowUp(
            TASK_ID,
            followUp(FOLLOW_UP_ID, waitsFor = RUNNING_ID, generation = generation, state = FollowUpState.RESERVED)
        )

        // Two callbacks of the same execution race: only one of them may hand the follow-up
        // over.
        val first = async(Dispatchers.Default) {
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
        }
        val second = async(Dispatchers.Default) {
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))
        }
        first.await()
        second.await()

        val works = executionWorks(TASK_ID)
        assertEquals(
            1,
            works.count { it.id.toString() == FOLLOW_UP_ID },
            "the follow-up was handed over twice: $works"
        )
        coordinator.close()
    }

    @Test
    fun `a WorkManager that refuses the work leaves the reservation recoverable`() = runTest {
        val coordinator = newCoordinator()
        coordinator.recovery.await()
        coordinator.register(TASK_ID, registration(), ExistingPolicy.REPLACE)
        assertTrue(coordinator.onExecutionStarted(TASK_ID, RUNNING_ID, immediate = false))
        val queued = assertNotNull(assertIs<RunNowOutcome.Queued>(coordinator.runNow(TASK_ID)).executionId)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(queued) }
        try {
            coordinator.work.refuseWork = { throw IllegalStateException("WorkManager refused the work") }
            coordinator.onExecutionFinished(TASK_ID, RUNNING_ID, ExecutionOutcome.Succeeded("done"))

            assertTrue(executionWorks(TASK_ID).isEmpty())
            val reserved = assertNotNull(coordinator.store.followUp(TASK_ID))
            assertEquals(queued.value, reserved.executionId)
            assertEquals(FollowUpState.TRANSFERRING, reserved.state)
            assertNull(coordinator.outcomes.outcomeOf(queued.value), "the refused handoff ended the execution")
            assertFalse(waiter.isCompleted)
        } finally {
            coordinator.store.durableWrite = { false }
            coordinator.close()
        }
        assertEquals(ExecutionOutcome.Unknown, waiter.await())

        val recovering = newCoordinator()
        try {
            recovering.recovery.await()
            val works = executionWorks(TASK_ID)
            assertEquals(1, works.count { it.id.toString() == queued.value })
            assertNull(recovering.store.followUp(TASK_ID))
        } finally {
            recovering.close()
        }
    }

    companion object {
        private const val TASK_ID = "handoff-task"
        private const val FOLLOW_UP_ID = "33333333-3333-3333-3333-333333333333"
        private const val RUNNING_ID = "44444444-4444-4444-4444-444444444444"
        /** The predecessor whose record WorkManager does not know any more. */
        private const val GONE_ID = "55555555-5555-5555-5555-555555555555"
        private const val AWAIT_TIMEOUT_MS = 5_000L
    }
}
