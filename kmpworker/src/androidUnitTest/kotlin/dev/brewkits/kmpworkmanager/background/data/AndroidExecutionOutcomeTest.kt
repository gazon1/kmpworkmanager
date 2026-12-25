package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.util.concurrent.ListenableFuture
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.asListenableFuture
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
        val configuration = Configuration.Builder().setWorkerFactory(RecoveryWorkerFactory()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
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
    fun `a failed immediate acknowledgement releases the slot without returning Started`() = runTest {
        val coordinator = immediateCoordinator()
        val acknowledgement = ControlledAcknowledgement()
        try {
            val realEnqueue = coordinator.work.enqueueWork
            val submitted = CompletableDeferred<UUID>()
            coordinator.work.enqueueWork = { _, request ->
                submitted.complete(request.id)
                acknowledgement
            }
            val call = async { runCatching { coordinator.runNow(TASK_ID) } }
            val failedId = submitted.await()
            assertFalse(call.isCompleted, "runNow reported an execution before WorkManager acknowledged it")
            acknowledgement.answer.completeExceptionally(IllegalStateException("enqueue failed"))

            assertIs<IllegalStateException>(call.await().exceptionOrNull())
            assertNull(workManager.getWorkInfoById(failedId).await())
            assertEquals(ExecutionOutcome.Unknown, coordinator.awaitExecution(ExecutionId(failedId.toString())))
            coordinator.work.enqueueWork = realEnqueue
            val nextId = assertIs<RunNowOutcome.Started>(coordinator.runNow(TASK_ID)).executionId
            assertNotEquals(failedId.toString(), nextId.value)
        } finally {
            acknowledgement.answer.cancel()
            coordinator.close()
        }
    }

    @Test
    fun `a synchronous refusal of immediate enqueue allows a fresh run`() = runTest {
        val coordinator = immediateCoordinator()
        try {
            val realEnqueue = coordinator.work.enqueueWork
            val refused = IllegalStateException("WorkManager refused enqueue")
            coordinator.work.enqueueWork = { _, _ -> throw refused }
            assertEquals(refused.message, assertFailsWith<IllegalStateException> { coordinator.runNow(TASK_ID) }.message)

            coordinator.work.enqueueWork = realEnqueue
            val accepted = assertIs<RunNowOutcome.Started>(coordinator.runNow(TASK_ID))
            assertNotNull(workManager.getWorkInfoById(UUID.fromString(accepted.executionId.value)).await())
        } finally {
            coordinator.close()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a durable successor is handed off when the unconfirmed predecessor never starts`() = runTest {
        val coordinator = immediateCoordinator(StandardTestDispatcher(testScheduler))
        val acknowledgement = ControlledAcknowledgement()
        try {
            val enqueue = coordinator.work.enqueueWork
            val submitted = CompletableDeferred<UUID>()
            coordinator.work.enqueueWork = { _, request ->
                submitted.complete(request.id)
                acknowledgement
            }
            val caller = async { runCatching { coordinator.runNow(TASK_ID) } }
            val predecessor = submitted.await()
            val successor = RegisteredTask(
                RECOVERY_WORKER, "first accepted payload", Constraints(requiresCharging = true), null, emptySet()
            )
            assertEquals(FollowUpDecision.Retained, coordinator.handleEnqueueFollowUp(TASK_ID, successor))
            val reserved = assertNotNull(coordinator.store.followUp(TASK_ID))
            assertEquals(predecessor.toString(), reserved.waitsFor)
            assertEquals("first accepted payload", reserved.task.inputJson)
            assertNull(workManager.getWorkInfoById(UUID.fromString(reserved.executionId)).await())

            coordinator.work.enqueueWork = enqueue
            acknowledgement.answer.completeExceptionally(IllegalStateException("enqueue failed"))
            assertIs<IllegalStateException>(caller.await().exceptionOrNull())
            runCurrent()
            val works = workManager.getWorkInfosForUniqueWork(NativeExecutionWork.executionWorkName(TASK_ID)).await()
            assertEquals(listOf(reserved.executionId), works.map { it.id.toString() })
        } finally {
            acknowledgement.answer.cancel()
            coordinator.close()
        }
    }

    @Test
    fun `parallel runNow callers share one acknowledged execution and its outcome`() = runTest {
        checkImmediateAcknowledgement(lostAcknowledgement = false)
    }

    @Test
    fun `a lost immediate acknowledgement is reconciled by the submitted UUID`() = runTest {
        checkImmediateAcknowledgement(lostAcknowledgement = true)
    }

    @Test
    fun `cancellation fences an immediate submission before acknowledgement`() = runTest {
        checkImmediateInvalidation(replace = false)
    }

    @Test
    fun `replacement fences an immediate submission before acknowledgement`() = runTest {
        checkImmediateInvalidation(replace = true)
    }

    private suspend fun checkImmediateInvalidation(replace: Boolean) = kotlinx.coroutines.coroutineScope {
        val coordinator = immediateCoordinator()
        val acknowledgement = ControlledAcknowledgement()
        try {
            val submitted = CompletableDeferred<Pair<UUID, Operation>>()
            coordinator.work.enqueueWork = { name, request ->
                val operation = workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
                submitted.complete(request.id to operation)
                acknowledgement
            }
            val caller = async { coordinator.runNow(TASK_ID) }
            val (id, operation) = submitted.await()
            operation.result.await()

            if (replace) {
                val replacement = RegisteredTask(RECOVERY_WORKER, "replacement", Constraints(), null, emptySet())
                assertTrue(coordinator.register(TASK_ID, replacement, ExistingPolicy.REPLACE))
            } else {
                coordinator.cancelTasks { taskId, _ -> taskId == TASK_ID }
            }
            assertIs<RunNowOutcome.Rejected>(caller.await())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(id).await()?.state)
            assertFalse(coordinator.onExecutionStarted(TASK_ID, id.toString(), immediate = true))
            acknowledgement.answer.complete(Operation.SUCCESS)
        } finally {
            acknowledgement.answer.cancel()
            coordinator.close()
        }
    }

    private suspend fun checkImmediateAcknowledgement(lostAcknowledgement: Boolean) = kotlinx.coroutines.coroutineScope {
        val coordinator = immediateCoordinator()
        NativeExecutionCoordinatorHolder.install(coordinator)
        val acknowledgement = ControlledAcknowledgement()
        try {
            val submitted = CompletableDeferred<Pair<UUID, Operation>>()
            var enqueues = 0
            coordinator.work.enqueueWork = { name, request ->
                enqueues++
                val operation = workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
                submitted.complete(request.id to operation)
                acknowledgement
            }
            val first = async { runCatching { coordinator.runNow(TASK_ID) } }
            val (id, operation) = submitted.await()
            operation.result.await()
            val joined = async(start = CoroutineStart.UNDISPATCHED) { coordinator.runNow(TASK_ID) }

            assertFalse(first.isCompleted, "Started must follow the acknowledgement")
            assertFalse(joined.isCompleted, "Coalescing must wait for confirmation of the same execution")
            if (lostAcknowledgement) {
                acknowledgement.answer.completeExceptionally(IllegalStateException("acknowledgement lost"))
            } else {
                acknowledgement.answer.complete(Operation.SUCCESS)
            }
            val execution = ExecutionId(id.toString())
            assertEquals(RunNowOutcome.Started(execution), first.await().getOrThrow())
            assertEquals(RunNowOutcome.Coalesced(execution), joined.await())
            assertEquals(1, enqueues)

            val firstWaiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(execution) }
            val secondWaiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(execution) }
            requireNotNull(WorkManagerTestInitHelper.getTestDriver(context)).setAllConstraintsMet(id)
            assertEquals(ExecutionOutcome.Succeeded(RECOVERY_MESSAGE), firstWaiter.await())
            assertEquals(firstWaiter.await(), secondWaiter.await())
        } finally {
            acknowledgement.answer.cancel()
            coordinator.close()
            NativeExecutionCoordinatorHolder.uninstall(coordinator)
        }
    }

    private suspend fun immediateCoordinator(dispatcher: CoroutineDispatcher = Dispatchers.Default) =
        NativeExecutionCoordinator(context, workManager, dispatcher).also { coordinator ->
            coordinator.recovery.await()
            assertTrue(coordinator.register(
                TASK_ID,
                RegisteredTask(RECOVERY_WORKER, null, Constraints(requiresCharging = true), null, emptySet()),
                ExistingPolicy.REPLACE
            ))
        }

    private class ControlledAcknowledgement : Operation {
        val answer = CompletableDeferred<Operation.State.SUCCESS>()

        override fun getState(): LiveData<Operation.State> = MutableLiveData()
        override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = answer.asListenableFuture()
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

    @Test
    fun `closing observation leaves active scheduled work available to the next runtime`() = runTest {
        checkCloseLeavesWork(immediate = false)
    }

    @Test
    fun `closing observation leaves active immediate work available to the next runtime`() = runTest {
        checkCloseLeavesWork(immediate = true)
    }

    private suspend fun checkCloseLeavesWork(immediate: Boolean) = kotlinx.coroutines.coroutineScope {
        val scheduler = NativeTaskScheduler(context)
        val first = coordinator()
        try {
            val executionId = registerClosableExecution(scheduler, immediate)
            val workId = UUID.fromString(executionId.value)
            assertTrue(first.onExecutionStarted(TASK_ID, executionId.value, immediate))
            val one = async(start = CoroutineStart.UNDISPATCHED) { first.awaitExecution(executionId) }
            val two = async(start = CoroutineStart.UNDISPATCHED) { first.awaitExecution(executionId) }

            scheduler.closeCoordinator()
            assertEquals(WorkInfo.State.ENQUEUED, workManager.getWorkInfoById(workId).await()?.state)
            assertEquals(ExecutionOutcome.Unknown, one.await())
            assertEquals(ExecutionOutcome.Unknown, two.await())
            assertEquals(ExecutionOutcome.Unknown, first.awaitExecution(executionId))

            val restored = NativeTaskScheduler(context)
            try {
                val driver = requireNotNull(WorkManagerTestInitHelper.getTestDriver(context))
                if (!immediate) driver.setInitialDelayMet(workId)
                driver.setAllConstraintsMet(workId)
                val terminal = workManager.getWorkInfoByIdFlow(workId).first { it?.state?.isFinished == true }
                assertEquals(WorkInfo.State.SUCCEEDED, terminal?.state)
                assertEquals(ExecutionOutcome.Succeeded(RECOVERY_MESSAGE), restored.awaitExecution(executionId))
            } finally {
                restored.closeCoordinator()
            }
        } finally {
            scheduler.closeCoordinator()
        }
    }

    private suspend fun registerClosableExecution(scheduler: NativeTaskScheduler, immediate: Boolean): ExecutionId {
        assertEquals(ScheduleResult.ACCEPTED, scheduler.enqueue(
            id = TASK_ID,
            trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000L),
            workerClassName = RECOVERY_WORKER,
            constraints = Constraints(requiresCharging = true)
        ))
        if (immediate) return assertIs<RunNowOutcome.Started>(scheduler.runNow(TASK_ID)).executionId
        return ExecutionId(workManager.getWorkInfosForUniqueWork(TASK_ID).await().single().id.toString())
    }

    @Test
    fun `close keeps a published outcome and cancels a durable follow-up it drops`() = runTest {
        val coordinator = immediateCoordinator()
        try {
            val predecessor = "00000000-0000-0000-0000-000000000123"
            val completed = "00000000-0000-0000-0000-000000000456"
            val completedOutcome = ExecutionOutcome.Succeeded("finished before close")
            coordinator.onExecutionFinished(TASK_ID, completed, completedOutcome)
            assertTrue(coordinator.onExecutionStarted(TASK_ID, predecessor, immediate = false))
            val followUp = assertNotNull(assertIs<RunNowOutcome.Queued>(coordinator.runNow(TASK_ID)).executionId)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(followUp) }

            coordinator.close()
            assertEquals(ExecutionOutcome.Cancelled, waiter.await())
            assertEquals(completedOutcome, coordinator.awaitExecution(ExecutionId(completed)))
            assertNull(workManager.getWorkInfoById(UUID.fromString(followUp.value)).await())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `close releases a caller waiting for immediate acknowledgement and leaves the work intact`() = runTest {
        val coordinator = immediateCoordinator()
        val acknowledgement = ControlledAcknowledgement()
        try {
            val submitted = CompletableDeferred<Pair<UUID, Operation>>()
            coordinator.work.enqueueWork = { name, request ->
                val operation = workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
                submitted.complete(request.id to operation)
                acknowledgement
            }
            val caller = async { coordinator.runNow(TASK_ID) }
            val (id, operation) = submitted.await()
            operation.result.await()
            assertFalse(caller.isCompleted)

            coordinator.close()
            assertIs<RunNowOutcome.Rejected>(caller.await())
            acknowledgement.answer.complete(Operation.SUCCESS)
            assertEquals(WorkInfo.State.ENQUEUED, workManager.getWorkInfoById(id).await()?.state)
            assertEquals(ExecutionOutcome.Unknown, coordinator.awaitExecution(ExecutionId(id.toString())))
        } finally {
            acknowledgement.answer.cancel()
            coordinator.close()
        }
    }

    @Test
    fun `close reports Cancelled when WorkManager cancels a started follow-up`() = runTest {
        val coordinator = immediateCoordinator()
        try {
            val predecessor = "00000000-0000-0000-0000-000000000123"
            assertTrue(coordinator.onExecutionStarted(TASK_ID, predecessor, immediate = false))
            val followUp = assertNotNull(assertIs<RunNowOutcome.Queued>(coordinator.runNow(TASK_ID)).executionId)
            coordinator.onExecutionFinished(TASK_ID, predecessor, ExecutionOutcome.Succeeded("done"))
            assertTrue(coordinator.onExecutionStarted(TASK_ID, followUp.value, immediate = true))
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitExecution(followUp) }

            coordinator.close()
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(UUID.fromString(followUp.value)).await()?.state)
            assertEquals(ExecutionOutcome.Cancelled, waiter.await())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `a follow-up observed as unknown at close reports its worker result after recovery`() = runTest {
        val old = NativeExecutionCoordinator(context, workManager)
        old.recovery.await()
        val task = RegisteredTask(
            workerClassName = RECOVERY_WORKER,
            inputJson = null,
            constraints = Constraints(requiresCharging = true),
            deadlineMs = null,
            tags = emptySet()
        )
        assertTrue(old.register(TASK_ID, task, ExistingPolicy.REPLACE))
        val predecessor = "11111111-1111-1111-1111-111111111111"
        assertTrue(old.onExecutionStarted(TASK_ID, predecessor, immediate = false))
        val queued = assertNotNull(assertIs<RunNowOutcome.Queued>(old.runNow(TASK_ID)).executionId)
        val oldWaiter = async(start = CoroutineStart.UNDISPATCHED) { old.awaitExecution(queued) }
        old.store.durableWrite = { false }
        old.close()
        assertEquals(ExecutionOutcome.Unknown, oldWaiter.await())

        val restored = NativeExecutionCoordinator(context, workManager)
        NativeExecutionCoordinatorHolder.install(restored)
        try {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { restored.awaitExecution(queued) }
            restored.recovery.await()
            val workId = UUID.fromString(queued.value)
            assertEquals(workId, workManager.getWorkInfoById(workId).await()?.id)
            assertNull(restored.store.followUp(TASK_ID))

            requireNotNull(WorkManagerTestInitHelper.getTestDriver(context)).setAllConstraintsMet(workId)
            assertEquals(ExecutionOutcome.Succeeded(RECOVERY_MESSAGE), waiter.await())
            assertEquals(WorkInfo.State.SUCCEEDED, workManager.getWorkInfoByIdFlow(workId).first {
                it?.state?.isFinished == true
            }?.state)
            assertEquals(ExecutionOutcome.Succeeded(RECOVERY_MESSAGE), restored.awaitExecution(queued))
        } finally {
            restored.close()
            NativeExecutionCoordinatorHolder.uninstall(restored)
        }
    }

    @Test
    fun `losing work observation does not retain unknown as a terminal outcome`() = runTest {
        val registry = NativeOutcomeRegistry(Any())
        val waiter = registry.waiterFor(TASK_ID)
        registry.publishDerived(TASK_ID, ExecutionOutcome.Unknown)
        assertEquals(ExecutionOutcome.Unknown, waiter.await())
        assertNull(registry.outcomeOf(TASK_ID))

        val nextWaiter = registry.waiterFor(TASK_ID)
        val result = ExecutionOutcome.Succeeded("observed again")
        registry.publish(TASK_ID, result)
        assertEquals(result, nextWaiter.await())
    }

    private class RecoveryWorkerFactory : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters
        ): ListenableWorker? {
            if (workerClassName != KmpWorker::class.java.name ||
                workerParameters.inputData.getString("workerClassName") != RECOVERY_WORKER
            ) return null

            val workers = object : AndroidWorkerFactory {
                override fun createWorker(workerClassName: String): AndroidWorker = object : AndroidWorker {
                    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
                        WorkerResult.Success(RECOVERY_MESSAGE)
                }
            }
            return KmpWorker(appContext, workerParameters, workers)
        }
    }

    companion object {
        private const val TASK_ID = "task-with-an-outcome"
        private const val WORKER_CLASS = "dev.brewkits.kmpworkmanager.background.data.TestWorker"
        private const val RECOVERY_WORKER = "RecoveryWorker"
        private const val RECOVERY_MESSAGE = "the recovered worker completed"
    }
}
