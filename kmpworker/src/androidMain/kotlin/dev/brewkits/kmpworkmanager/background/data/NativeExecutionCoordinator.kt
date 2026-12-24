package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowRejection
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * The library-owned execution slot of the Android backend.
 *
 * **Why the library owns it and not WorkManager.** WorkManager serializes the work of one
 * *unique name*; a run-now execution and the scheduled execution of the same task live under
 * different names, so WorkManager would happily run them side by side. The contract of a
 * run-now request is the opposite: two executions of one task identity never overlap, and a
 * repeated request never piles up. The slot - one execution per task identity, plus at most
 * one reserved follow-up - is therefore state the library keeps and enforces.
 *
 * The slot itself is process state, but the *reservations* (the registered tasks and the
 * pending follow-ups) are persisted, so a follow-up survives a process restart: the worker
 * that was running finishes in the new process and releases the follow-up it was waiting for.
 *
 * The execution identity of an Android execution is the id of the WorkManager request that
 * runs it. That has two consequences worth knowing:
 * - a caller can reattach to an execution after a process recreation, because WorkManager
 *   still knows the work;
 * - a *periodic* work has one id for all of its periods, so the periods of a periodic task
 *   share one execution identity. The run-now executions - the ones a caller waits for - are
 *   always one-time works with an id of their own.
 *
 * The state is split by concern: [NativeExecutionStore] persists the reservations,
 * [NativeExecutionSlots] holds the occupied slots, [NativeOutcomeRegistry] holds the outcomes
 * and their waiters, and [NativeExecutionWork] talks to WorkManager.
 */
internal class NativeExecutionCoordinator(
    context: Context,
    private val workManager: WorkManager
) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val store = NativeExecutionStore(context, lock)
    private val outcomes = NativeOutcomeRegistry(lock)
    private val slots = NativeExecutionSlots(lock)
    internal val work = NativeExecutionWork(workManager, outcomes, slots, scope, NativeWorkDataBuilder(context))

    /**
     * The follow-ups that were started and are running or waiting for WorkManager.
     *
     * A follow-up that was taken out of the store is not a reservation any more: it is a
     * work of WorkManager. A replacement or a cancellation has to reach it as well, and it
     * has to reach the waiter of its execution - the execution is over, whether it ever ran
     * or not.
     */
    private val startedFollowUps = LinkedHashMap<String, MutableSet<String>>()

    /**
     * A seam for the tests: it is awaited right before a decision is taken.
     *
     * A test uses it to change the state of a task while a request is in flight - the
     * replacement that a request that was prepared before it must not overtake.
     */
    internal var decisionBarrier: (suspend () -> Unit)? = null

    // -- Registration ----------------------------------------------------------

    /**
     * Remembers a registered task so that a run-now request can execute it again.
     *
     * The registration has a *generation*: the identity of the lifecycle of that
     * registration. A registration that replaces the previous one moves the generation on,
     * and the pending follow-up of the previous generation is dropped with it - it belongs
     * to a registration that is gone. An update keeps the generation: it changes the
     * payload of the registration, not the registration itself, and the follow-up it already
     * accepted stays valid.
     *
     * [policy] is the *effective* policy - the one that was really applied. A one-time task
     * that was updated is a replacement: WorkManager replaces the work of a one-time task,
     * and the registration has to say the same, or a follow-up of the replaced registration
     * would still be started.
     */
    fun register(taskId: String, task: RegisteredTask, policy: ExistingPolicy) {
        synchronized(lock) {
            val current = store.generation(taskId)
            val registration = store.registration(taskId)
            val generation = when {
                current == 0L -> 1L
                // A registration that follows a cancellation starts a new lifecycle: the
                // generation of the cancelled one is never handed out again, so that a
                // worker of the cancelled registration cannot be mistaken for a worker of
                // the new one.
                registration?.cancelled == true -> current + 1L
                policy == ExistingPolicy.UPDATE || policy == ExistingPolicy.KEEP -> current
                else -> current + 1L
            }
            if (generation != current) {
                // The follow-up of the previous generation must not start any more, and the
                // work of a follow-up that was already started belongs to it as well.
                invalidateFollowUps(taskId)
            }
            store.register(taskId, task.copy(generation = generation, cancelled = false))
        }
    }

    /**
     * Cancels the registrations that match, with everything that belongs to them.
     *
     * A cancellation is more than the cancellation of a work: the pending follow-up of a task
     * is not a work of WorkManager yet, and it would start as soon as the execution it waits
     * for is over. The follow-up of a cancelled task is therefore dropped with it, and the
     * execution it handed out is completed with [ExecutionOutcome.Cancelled]. The work of a
     * follow-up that was already started is cancelled with it.
     *
     * The registration of a cancelled task is kept as its tombstone and its generation moves
     * on: a cancelled task must not run any more, not even through a run-now request, and a
     * worker that is still winding down must not be able to write the state of a
     * registration that comes after it.
     */
    fun cancelTasks(matches: (taskId: String, task: RegisteredTask) -> Boolean) {
        synchronized(lock) {
            val matching = store.registrations()
                .filter { matches(it.key, it.value) }
                .keys
            // The pending follow-ups of the matching tasks are dropped in one step...
            store.dropFollowUps(matching).forEach { cancelFollowUp(it) }
            // ...the follow-ups that were already started are cancelled with them...
            matching.forEach { cancelStartedFollowUps(it) }
            // ...and the registrations themselves are cancelled: they must not run any more.
            store.cancelRegistrations(matching)
        }
    }

    /**
     * Drops the follow-up of a task: the registration it belonged to is gone.
     *
     * The lock is held: the check that the follow-up is still the current one and the start
     * of its work are one step, so that a replacement cannot slip in between them.
     */
    private fun invalidateFollowUps(taskId: String) {
        store.dropFollowUps(listOf(taskId)).forEach { cancelFollowUp(it) }
        cancelStartedFollowUps(taskId)
    }

    /** Completes the execution of a dropped follow-up and cancels its work. */
    private fun cancelFollowUp(followUp: PersistedFollowUp) {
        outcomes.markKnown(followUp.executionId)
        outcomes.publish(followUp.executionId, ExecutionOutcome.Cancelled)
        work.cancel(followUp.executionId)
    }

    /** Completes the executions of the follow-ups that were started and cancels their work. */
    private fun cancelStartedFollowUps(taskId: String) {
        val started = startedFollowUps.remove(taskId) ?: return
        started.forEach { executionId ->
            outcomes.publish(executionId, ExecutionOutcome.Cancelled)
            work.cancel(executionId)
        }
    }

    /**
     * Whether a pending follow-up still belongs to the generation that is registered now.
     *
     * A follow-up of a replaced generation must not start: it would run the payload of a
     * registration that is gone. The lock is held by the caller.
     */
    private fun isCurrentGeneration(taskId: String, followUp: PersistedFollowUp): Boolean {
        val current = store.generation(taskId)
        return current == followUp.generation
    }

    // -- Run now ---------------------------------------------------------------

    /**
     * Starts a registered task right now, without touching its schedule.
     *
     * The contract is the portable one:
     * - an idle task starts an execution;
     * - an immediate execution that is already in flight satisfies the request;
     * - a scheduled execution that is in flight gets the one pending follow-up of the task.
     */
    suspend fun runNow(taskId: String): RunNowOutcome {
        if (taskId.isBlank()) {
            return RunNowOutcome.Rejected(RunNowRejection.INVALID_REQUEST, "The task id must not be blank")
        }
        // The registration is read again under the lock, after the queries of WorkManager:
        // the queries are suspending calls, and a registration that was replaced while they
        // were running must not deliver its payload.
        var attempt = 0
        while (true) {
            attempt++
            val snapshot = store.registration(taskId) ?: return RunNowOutcome.UnknownTask
            when (val decision = decideRunNow(taskId, snapshot, lastChance = attempt >= RUN_NOW_ATTEMPTS)) {
                is RunNowDecision.Finished -> return decision.outcome
                // The registration changed while the request was prepared: the request starts
                // over with the registration that is current now.
                RunNowDecision.Stale -> Unit
            }
        }
    }

    /**
     * Takes the decision of a run-now request against the registration that is current.
     *
     * The queries of WorkManager happen before the lock: they are suspending calls, and the
     * decision that follows is the part that has to be atomic with the enqueue. The lock is
     * never held while they run.
     */
    private suspend fun decideRunNow(
        taskId: String,
        snapshot: RegisteredTask,
        lastChance: Boolean
    ): RunNowDecision {
        val scheduledInfos = workManager.getWorkInfosForUniqueWork(taskId).await()
        val runningInfo = scheduledInfos.firstOrNull { it.state == WorkInfo.State.RUNNING }
        val scheduledRunning = runningInfo != null
        val executionWorkName = NativeExecutionWork.executionWorkName(taskId)
        val pendingExecution = workManager.getWorkInfosForUniqueWork(executionWorkName).await()
            .firstOrNull { !it.state.isFinished }

        // The seam the tests use to change the state of the task while the request is in
        // flight.
        decisionBarrier?.invoke()

        synchronized(lock) {
            // The registration is read again: the snapshot may be one that is gone by now.
            val task = store.registration(taskId)
                ?: return RunNowDecision.Finished(RunNowOutcome.UnknownTask)
            // A cancelled task stays cancelled: running it now would undo the cancellation
            // the caller already observed.
            val refusal = refusalOf(taskId, task)
            if (refusal != null) {
                return RunNowDecision.Finished(refusal)
            }
            if (task.generation != snapshot.generation && !lastChance) {
                // The registration was replaced while the request was prepared: the payload
                // of the snapshot is stale and must not run. The request starts over.
                return RunNowDecision.Stale
            }
            val slot = slots.current(taskId)

            // An immediate execution of the task is already in flight: the request is
            // satisfied by it. No second execution starts.
            if (slot != null && slot.immediate) {
                return RunNowDecision.Finished(RunNowOutcome.Coalesced(ExecutionId(slot.executionId)))
            }

            // A scheduled execution of the task is in flight. It cannot be interrupted, so
            // the request is reserved as the one pending follow-up of the task - and every
            // further request is coalesced into that same follow-up.
            if (scheduledRunning || slot != null) {
                val reserved = store.followUp(taskId)
                if (reserved != null) {
                    return RunNowDecision.Finished(RunNowOutcome.Queued(ExecutionId(reserved.executionId)))
                }
                val followUp = PersistedFollowUp(
                    executionId = UUID.randomUUID().toString(),
                    waitsFor = slot?.executionId ?: runningInfo?.id?.toString(),
                    origin = FollowUpOrigin.RUN_NOW,
                    task = task.toPersisted(),
                    generation = task.generation
                )
                store.reserveFollowUp(taskId, followUp)
                outcomes.markKnown(followUp.executionId)
                return RunNowDecision.Finished(RunNowOutcome.Queued(ExecutionId(followUp.executionId)))
            }

            // The process may have been recreated: an execution that is still pending in
            // WorkManager satisfies the request, it does not start a second one.
            if (pendingExecution != null) {
                return RunNowDecision.Finished(RunNowOutcome.Coalesced(ExecutionId(pendingExecution.id.toString())))
            }

            // The task is idle: the request starts an execution of its own.
            val executionId = UUID.randomUUID().toString()
            work.enqueue(taskId, task, executionId, FollowUpOrigin.RUN_NOW)
            slots.occupy(taskId, executionId, immediate = true)
            outcomes.markKnown(executionId)
            return RunNowDecision.Finished(RunNowOutcome.Started(ExecutionId(executionId)))
        }
    }

    /**
     * Decides what an enqueue request with
     * [dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy.QUEUE_ONE_FOLLOW_UP]
     * has to do with the work that already exists, and applies it.
     *
     * - a running execution of the task - a scheduled one or an immediate one: exactly one
     *   follow-up is retained, and the request that created it defines its payload - a
     *   request that arrives while that follow-up is pending is coalesced into it;
     * - a pending execution that has not started: the request is coalesced into it, and the
     *   payload of the first registration wins;
     * - nothing of that identity is active: the request is enqueued normally.
     *
     * The decision tells the caller what became of the request: it was retained as the one
     * pending follow-up of the task, it was coalesced into a pending execution, it does not
     * apply to anything that is active - or it is stale and creates nothing at all.
     */
    suspend fun handleEnqueueFollowUp(taskId: String, task: RegisteredTask): FollowUpDecision {
        // The generation the request is prepared against: a request that was prepared
        // against a registration that is gone by now must not create a follow-up, and its
        // payload must not be bound to the generation that replaced it.
        val generation = store.generation(taskId)
        val infos = workManager.getWorkInfosForUniqueWork(taskId).await()
        val runningInfo = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
        val pending = infos.any { !it.state.isFinished }

        // The seam the tests use to change the state of the task while the request is in
        // flight.
        decisionBarrier?.invoke()

        synchronized(lock) {
            if (store.generation(taskId) != generation) {
                // The registration was replaced or cancelled while the request was prepared:
                // the request is stale and creates nothing.
                Logger.i(
                    LogTags.SCHEDULER,
                    "Task '" + taskId + "' was replaced while the request was prepared - the request is dropped"
                )
                return FollowUpDecision.Stale
            }
            val slot = slots.current(taskId)
            // Any occupied slot is an active execution of the task - a scheduled one and an
            // immediate one alike. A request that collides with it is retained as the one
            // pending follow-up of the task; the immediate execution is not an exception,
            // or a request that arrives during a run-now would escape the follow-up
            // mechanism of the backend and become an ordinary work of WorkManager.
            if (runningInfo != null || slot != null) {
                if (store.followUp(taskId) == null) {
                    // The follow-up belongs to the generation that is registered now: a
                    // registration that replaces this one drops it again.
                    val followUp = PersistedFollowUp(
                        executionId = UUID.randomUUID().toString(),
                        waitsFor = slot?.executionId ?: runningInfo?.id?.toString(),
                        origin = FollowUpOrigin.ENQUEUE,
                        task = task.toPersisted().copy(generation = generation),
                        generation = generation
                    )
                    store.reserveFollowUp(taskId, followUp)
                    outcomes.markKnown(followUp.executionId)
                }
                Logger.i(
                    LogTags.SCHEDULER,
                    "Task '" + taskId + "' is running - the request is retained as its one pending follow-up"
                )
                return FollowUpDecision.Retained
            }
            if (pending) {
                Logger.i(
                    LogTags.SCHEDULER,
                    "Task '" + taskId + "' is pending - the request is coalesced into it, its payload is dropped"
                )
                return FollowUpDecision.Coalesced
            }
            return FollowUpDecision.NotApplicable
        }
    }

    // -- Execution observation -------------------------------------------------

    /**
     * Awaits the terminal outcome of one execution.
     *
     * An execution of this process is awaited through its own deferred, so that several
     * waiters share one answer and cancelling one of them changes nothing for the others. An
     * execution of an *earlier* process is reattached through WorkManager, which still knows
     * the work; an id that was never issued comes back as [ExecutionOutcome.Unknown].
     */
    suspend fun awaitExecution(executionId: ExecutionId): ExecutionOutcome {
        val known = outcomes.outcomeOf(executionId.value)
        if (known != null) return known

        // The waiters of one execution share one deferred: several callers that await the
        // same execution get the same answer, and one of them leaving changes nothing for
        // the others.
        val deferred = outcomes.waiterFor(executionId.value)

        // The worker of an execution of *this* process reports the outcome itself, and that
        // report is authoritative: it knows the message of a failure and tells a
        // cancellation from a failure. The state of the WorkManager work is a fallback - it
        // is the answer for an execution of an *earlier* process, which no worker of this
        // process will report.
        if (outcomes.isOwned(executionId.value)) {
            return deferred.await()
        }

        // An identity that was never issued is answered right away: nobody will ever
        // report an outcome for it, and a waiter must not wait for that.
        val workId = runCatching { UUID.fromString(executionId.value) }.getOrNull()
        if (workId == null) {
            deferred.complete(ExecutionOutcome.Unknown)
            return deferred.await()
        }

        // The work of the execution may belong to an earlier process: WorkManager still
        // knows it, and that is how a caller reattaches to an execution after the process
        // was recreated.
        val info = workManager.getWorkInfoByIdFlow(workId).first()
        if (info == null) {
            if (!outcomes.isKnown(executionId.value)) {
                deferred.complete(ExecutionOutcome.Unknown)
                return deferred.await()
            }
            // The execution is this process's own: its worker reports the outcome.
            return deferred.await()
        }
        if (info.state.isFinished) {
            val outcome = work.outcomeOf(info)
            // The state of the work is a fallback: the report of the worker wins.
            outcomes.publishDerived(executionId.value, outcome)
            return outcome
        }

        // The work is still running: watch it. The watcher completes the shared deferred,
        // so the answer of the execution reaches every waiter.
        work.watch(executionId.value, workId)
        return deferred.await()
    }

    // -- Worker callbacks ------------------------------------------------------

    /**
     * Takes the slot of the task for the execution that is about to run.
     *
     * Returns false when another execution of the same task holds the slot: the caller has to
     * wait instead of running next to it. That is what keeps a run-now execution and the
     * scheduled execution of the same task from overlapping.
     */
    fun onExecutionStarted(taskId: String, executionId: String, immediate: Boolean): Boolean =
        synchronized(lock) {
            val slot = slots.current(taskId)
            if (slot != null && slot.executionId != executionId) {
                Logger.i(
                    LogTags.SCHEDULER,
                    "Task is busy with another execution - the new execution waits for it"
                )
                false
            } else {
                slots.occupy(taskId, executionId, immediate = immediate)
                outcomes.markKnown(executionId)
                // The worker of this process runs the execution from now on: it reports the
                // outcome itself, and that report is the authoritative one.
                outcomes.markOwned(executionId)
                true
            }
        }

    /**
     * Gives the slot back and records the outcome of the execution that is over.
     *
     * A follow-up that was reserved for this very execution starts now: the execution it was
     * waiting for has physically exited, so the follow-up does not overlap with it. A follow-up
     * that was reserved for another execution is left alone - a stale completion must not
     * release work that belongs to a replacement.
     */
    fun onExecutionFinished(taskId: String, executionId: String, outcome: ExecutionOutcome) {
        synchronized(lock) {
            outcomes.publish(executionId, outcome)
            slots.release(taskId, executionId)
            // The follow-up that started this execution is over: it is not a started
            // follow-up any more, and a replacement has nothing to cancel.
            startedFollowUps[taskId]?.let { started ->
                started.remove(executionId)
                if (started.isEmpty()) startedFollowUps.remove(taskId)
            }
            val reserved = store.followUp(taskId)
            if (reserved != null && reserved.waitsFor == executionId) {
                if (!isCurrentGeneration(taskId, reserved)) {
                    // The follow-up belongs to a generation that is gone: a worker that is
                    // still winding down must not start the work of a replaced registration.
                    Logger.i(
                        LogTags.SCHEDULER,
                        "Task '" + taskId + "' was replaced - the follow-up of the old generation does not start"
                    )
                    invalidateFollowUps(taskId)
                    return
                }
                val taken = store.followUp(taskId, take = true)
                if (taken != null) {
                    // The check and the start happen under the same lock: a replacement that
                    // arrives now cannot slip in between them.
                    val started = work.startFollowUp(taskId, taken) { isCurrentGeneration(taskId, taken) }
                    if (started) {
                        startedFollowUps.getOrPut(taskId) { mutableSetOf() } += taken.executionId
                    }
                }
            }
        }
    }

    companion object {
        /** How often a run-now request starts over when its registration changed. */
        private const val RUN_NOW_ATTEMPTS = 3
    }

    /** Releases every reservation: the backend is closing and starts no new work. */
    fun close() {
        synchronized(lock) {
            store.dropFollowUps().forEach { cancelFollowUp(it) }
            startedFollowUps.keys.toList().forEach { cancelStartedFollowUps(it) }
            outcomes.completeAll(ExecutionOutcome.Cancelled)
            slots.clear()
        }
        // The registrations that are still waiting for their write are flushed, so that a
        // task that was registered before the close is still known after a restart.
        store.close()
        scope.cancel()
    }
}

/**
 * The coordinator the workers reach.
 *
 * WorkManager creates the workers itself, outside any scheduler instance, so the worker
 * cannot hold a reference to the coordinator of its task. The registry that owns the
 * scheduler installs it here, and the workers read it when they start.
 */
internal object NativeExecutionCoordinatorHolder {
    @Volatile
    private var coordinator: NativeExecutionCoordinator? = null

    /** Installs the coordinator of the running scheduler. */
    fun install(instance: NativeExecutionCoordinator) {
        coordinator = instance
    }

    /** Removes the coordinator of a scheduler that is going away. */
    fun uninstall(instance: NativeExecutionCoordinator) {
        if (coordinator === instance) coordinator = null
    }

    /** The coordinator of the running scheduler, if there is one. */
    fun current(): NativeExecutionCoordinator? = coordinator

    /**
     * Shuts the installed coordinator down.
     *
     * A scheduler that goes away starts no new work: the pending follow-ups of its tasks are
     * dropped and the waiters of its executions are completed, so that nobody waits forever.
     */
    fun shutdown() {
        coordinator?.close()
        coordinator = null
    }
}

/** The origin of an execution: a run-now request or a follow-up of an enqueue request. */
internal enum class FollowUpOrigin { RUN_NOW, ENQUEUE }

/**
 * What became of an enqueue request with the one-follow-up policy.
 */
internal enum class FollowUpDecision {
    /** The request is retained as the one pending follow-up of the task. */
    Retained,

    /** The request is coalesced into a pending execution of the task. */
    Coalesced,

    /** Nothing of that identity is active: the request is enqueued normally. */
    NotApplicable,

    /**
     * The registration was replaced or cancelled while the request was prepared: the
     * request is stale and creates nothing.
     */
    Stale
}

/**
 * The refusal a registration produces, if it cannot be run right now.
 *
 * A cancelled task, a chain and a task whose deadline has passed are refused - the same
 * way the JVM backend refuses them.
 */
private fun refusalOf(taskId: String, task: RegisteredTask): RunNowOutcome.Rejected? = when {
    task.cancelled -> RunNowOutcome.Rejected(
        RunNowRejection.INVALID_REQUEST,
        "The task '" + taskId + "' was cancelled"
    )
    task.isChain -> RunNowOutcome.Rejected(
        RunNowRejection.CHAIN_ID,
        "The id names a chain; a chain is not run as a whole"
    )
    !task.immediateSupported -> RunNowOutcome.Rejected(
        RunNowRejection.UNSUPPORTED,
        "The task runs on a path that has no immediate execution"
    )
    task.deadlineMs != null && task.deadlineMs < System.currentTimeMillis() -> RunNowOutcome.Rejected(
        RunNowRejection.DEADLINE_ALREADY_PASSED,
        "The deadline of the task has passed"
    )
    else -> null
}

/** The decision a run-now request came to. */
internal sealed interface RunNowDecision {
    /** The request was decided. */
    data class Finished(val outcome: RunNowOutcome) : RunNowDecision

    /** The registration changed while the request was prepared: the request starts over. */
    data object Stale : RunNowDecision
}

/** The execution that occupies the slot of a task. */
internal data class ActiveExecution(val executionId: String, val immediate: Boolean)

/** A registered task, as the coordinator knows it. */
internal data class RegisteredTask(
    val workerClassName: String,
    val inputJson: String?,
    val constraints: Constraints,
    val deadlineMs: Long?,
    val tags: Set<String>,
    val isChain: Boolean = false,
    val immediateSupported: Boolean = true,
    /** The generation of the registration: it moves on with every replacement. */
    val generation: Long = 0L,
    /** A cancelled registration must not run any more - not even through a run-now. */
    val cancelled: Boolean = false
)

@Serializable
internal data class PersistedTask(
    val workerClassName: String,
    val inputJson: String? = null,
    val deadlineMs: Long? = null,
    val requiresNetwork: Boolean = false,
    val requiresUnmeteredNetwork: Boolean = false,
    val requiresCharging: Boolean = false,
    val isHeavyTask: Boolean = false,
    val maxRetries: Int = -1,
    val backoffPolicy: String = BackoffPolicy.EXPONENTIAL.name,
    val backoffDelayMs: Long = 30_000,
    val systemConstraints: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val isChain: Boolean = false,
    val immediateSupported: Boolean = true,
    val generation: Long = 0L,
    val cancelled: Boolean = false
)

@Serializable
internal data class PersistedFollowUp(
    val executionId: String,
    val waitsFor: String? = null,
    val origin: FollowUpOrigin = FollowUpOrigin.RUN_NOW,
    val task: PersistedTask,
    /** The generation of the registration the follow-up belongs to. */
    val generation: Long = 0L
)

@Serializable
internal data class PersistedState(
    val registrations: Map<String, PersistedTask> = emptyMap(),
    val followUps: Map<String, PersistedFollowUp> = emptyMap(),
    /** The generation that was issued last for every task: it never moves back. */
    val generations: Map<String, Long> = emptyMap()
)

internal fun RegisteredTask.toPersisted(): PersistedTask = PersistedTask(
    workerClassName = workerClassName,
    inputJson = inputJson,
    deadlineMs = deadlineMs,
    requiresNetwork = constraints.requiresNetwork,
    requiresUnmeteredNetwork = constraints.requiresUnmeteredNetwork,
    requiresCharging = constraints.requiresCharging,
    isHeavyTask = constraints.isHeavyTask,
    maxRetries = constraints.maxRetries,
    backoffPolicy = constraints.backoffPolicy.name,
    backoffDelayMs = constraints.backoffDelayMs,
    systemConstraints = constraints.systemConstraints.map { it.name },
    tags = tags.toList(),
    isChain = isChain,
    immediateSupported = immediateSupported,
    generation = generation,
    cancelled = cancelled
)

internal fun PersistedTask.toRegisteredTask(): RegisteredTask = RegisteredTask(
    workerClassName = workerClassName,
    inputJson = inputJson,
    constraints = Constraints(
        requiresNetwork = requiresNetwork,
        requiresUnmeteredNetwork = requiresUnmeteredNetwork,
        requiresCharging = requiresCharging,
        isHeavyTask = isHeavyTask,
        maxRetries = maxRetries,
        backoffPolicy = runCatching { BackoffPolicy.valueOf(backoffPolicy) }
            .getOrDefault(BackoffPolicy.EXPONENTIAL),
        backoffDelayMs = backoffDelayMs,
        systemConstraints = systemConstraints.mapNotNull {
            runCatching { SystemConstraint.valueOf(it) }.getOrNull()
        }.toSet()
    ),
    deadlineMs = deadlineMs,
    tags = tags.toSet(),
    isChain = isChain,
    immediateSupported = immediateSupported,
    generation = generation,
    cancelled = cancelled
)
