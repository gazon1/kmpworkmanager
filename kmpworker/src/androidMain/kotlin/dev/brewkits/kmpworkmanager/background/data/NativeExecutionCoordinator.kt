package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.Operation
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.asDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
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
@Suppress("TooManyFunctions") // The coordinator owns the entry points and the handoff protocol.
internal class NativeExecutionCoordinator(
    context: Context,
    private val workManager: WorkManager,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    internal val store = NativeExecutionStore(context)
    internal val outcomes = NativeOutcomeRegistry(lock)
    private val slots = NativeExecutionSlots(lock)
    internal val work = NativeExecutionWork(workManager, outcomes, scope, NativeWorkDataBuilder(context))
    private var closed = false

    /** Lets a predecessor callback find its reservation even before the commit is published. */
    private var preparingReservation: Pair<String, PersistedFollowUp>? = null

    // Lock order: store transition, coordinator, store state. Runtime-only callbacks and
    // readers skip the transition. The writer takes only the store state lock.
    private inline fun <T> transition(block: () -> T): T {
        check(!Thread.holdsLock(lock))
        return store.inTransition(block)
    }

    /**
     * The follow-ups that were started and are running or waiting for WorkManager.
     *
     * A follow-up that was taken out of the store is not a reservation any more: it is a
     * work of WorkManager. A replacement or a cancellation has to reach it as well, and it
     * has to reach the waiter of its execution - the execution is over, whether it ever ran
     * or not.
     */
    private val startedFollowUps = LinkedHashMap<String, MutableSet<String>>()

    /** One owner for lookup, claim and enqueue of a given reservation. */
    private val followUpAttempts = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** A retry coroutine per execution ID, recording whether its predecessor reported completion. */
    private val followUpRetries = mutableMapOf<String, Boolean>()

    /**
     * Result of the initial recovery pass. A failed attempt is reported here even when a
     * retry is scheduled. Independent scheduler operations do not wait for this pass.
     */
    internal val recovery = CompletableDeferred<Unit>()

    /**
     * A seam for the tests: it is awaited right before a decision is taken.
     *
     * A test uses it to change the state of a task while a request is in flight - the
     * replacement that a request that was prepared before it must not overtake.
     */
    internal var decisionBarrier: (suspend () -> Unit)? = null

    init {
        // Observation can begin while recovery is still checking WorkManager.
        store.followUps().values.forEach { outcomes.markKnown(it.executionId) }
        // A process that was recreated may find a follow-up whose transfer was interrupted:
        // the work it belongs to may or may not have reached WorkManager. The recovery hands
        // it over again - or removes the reservation, when WorkManager already has the work.
        scope.launch {
            recoverFollowUps()
        }.invokeOnCompletion { cause ->
            if (cause != null) recovery.completeExceptionally(cause)
        }
    }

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
    fun register(taskId: String, task: RegisteredTask, policy: ExistingPolicy): Boolean =
        transition {
            if (synchronized(lock) { closed }) return false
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
            val removed = store.register(taskId, task.copy(generation = generation, cancelled = false)) ?: return false
            val started = synchronized(lock) {
                if (generation != current) startedFollowUps.remove(taskId).orEmpty() else emptySet()
            }
            removed.forEach { cancelExecution(it.executionId) }
            started.forEach { cancelExecution(it) }
            true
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
        transition {
            if (synchronized(lock) { closed }) return
            val matching = store.registrations()
                .filter { matches(it.key, it.value) }
                .keys
            val removed = store.cancelRegistrations(matching) ?: return
            val started = synchronized(lock) { matching.flatMap { startedFollowUps.remove(it).orEmpty() } }
            removed.forEach { cancelExecution(it.executionId) }
            started.forEach { cancelExecution(it) }
        }
    }

    /**
     * Completes the executions of the follow-ups that are dropped and cancels their work.
     *
     * A follow-up that is dropped is over: the execution it handed out is completed with
     * [ExecutionOutcome.Cancelled], and the work that belongs to it - if it was started
     * already - is cancelled with it.
     */
    private fun cancelExecution(executionId: String) {
        val deliver = outcomes.prepareOutcome(executionId, ExecutionOutcome.Cancelled)
        work.cancel(executionId)
        deliver?.invoke()
    }

    private fun canHandleReservation(taskId: String, followUp: PersistedFollowUp): Boolean =
        !closed && !store.isBlocked(taskId) && store.followUp(taskId)?.executionId == followUp.executionId

    /** Publishes the outcome of this exact reservation after its removal is confirmed. */
    private fun discardFollowUp(taskId: String, followUp: PersistedFollowUp, outcome: ExecutionOutcome) = transition {
        if (!synchronized(lock) { canHandleReservation(taskId, followUp) }) return
        val removed = checkNotNull(store.dropFollowUps(listOf(taskId), followUp.executionId)) {
            "Could not persist removal of the follow-up for '$taskId'"
        }
        removed.forEach {
            if (outcome == ExecutionOutcome.Cancelled) {
                cancelExecution(it.executionId)
            } else {
                outcomes.publish(it.executionId, outcome)
            }
        }
    }

    // Called by the transition owner after recording the reservation intent under the coordinator lock.
    private fun commitReservation(taskId: String, followUp: PersistedFollowUp): Boolean {
        try {
            if (!store.reserveFollowUp(taskId, followUp)) {
                Logger.e(LogTags.SCHEDULER, "The follow-up of the task '$taskId' could not be stored")
                return false
            }
            outcomes.markKnown(followUp.executionId)
            return true
        } finally {
            synchronized(lock) { preparingReservation = null }
        }
    }

    // -- Run now ---------------------------------------------------------------

    /**
     * Starts a registered task right now, without touching its schedule.
     *
     * The contract is the portable one:
     * - an idle task starts an execution;
     * - an accepted immediate execution that has yet to start satisfies the request;
     * - a running execution gets the one pending follow-up of the task.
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
        val executionWorkName = NativeExecutionWork.executionWorkName(taskId)
        val pendingExecution = workManager.getWorkInfosForUniqueWork(executionWorkName).await()
            .firstOrNull { !it.state.isFinished }

        // The seam the tests use to change the state of the task while the request is in
        // flight.
        decisionBarrier?.invoke()

        return transition {
            val request = synchronized(lock) {
                // The registration is read again: the snapshot may be one that is gone by now.
                val task = store.registration(taskId)
                    ?: return RunNowDecision.Finished(RunNowOutcome.UnknownTask)
                // A cancelled task stays cancelled: running it now would undo the cancellation
                // the caller already observed.
                val refusal = refusalOf(taskId, task, closed, store.isBlocked(taskId))
                if (refusal != null) {
                    return RunNowDecision.Finished(refusal)
                }
                if (task.generation != snapshot.generation && !lastChance) {
                    // The registration was replaced while the request was prepared: the payload
                    // of the snapshot is stale and must not run. The request starts over.
                    return RunNowDecision.Stale
                }
                val slot = slots.current(taskId)
                if (slot != null && slot.generation != task.generation) {
                    return RunNowDecision.Finished(
                        RunNowOutcome.Rejected(
                            RunNowRejection.INVALID_REQUEST,
                            "A previous registration is still running"
                        )
                    )
                }
                val pending = pendingExecution?.takeIf { outcomes.outcomeOf(it.id.toString()) == null }
                val runningId = runningPredecessor(slot, pending, runningInfo)
                val reserved = store.followUp(taskId)
                // A running follow-up can reserve a successor even while its own transfer
                // cleanup is pending. The worker's slot confirms that WorkManager took it.
                if (reserved != null && reserved.executionId != runningId) {
                    return RunNowDecision.Finished(RunNowOutcome.Queued(ExecutionId(reserved.executionId)))
                }
                if (runningId != null) {
                    val followUp = PersistedFollowUp(
                        executionId = UUID.randomUUID().toString(),
                        waitsFor = runningId,
                        origin = FollowUpOrigin.RUN_NOW,
                        task = task.toPersisted(),
                        generation = task.generation
                    )
                    preparingReservation = taskId to followUp
                    return@synchronized RunNowRequest(task, followUp.executionId, followUp)
                }

                val unstartedId = slot?.executionId ?: pending?.id?.toString()
                if (unstartedId != null) {
                    return RunNowDecision.Finished(RunNowOutcome.Coalesced(ExecutionId(unstartedId)))
                }

                // The task is idle: the request starts an execution of its own.
                val executionId = UUID.randomUUID().toString()
                slots.occupy(taskId, executionId, task.generation, executionWork = true)
                RunNowRequest(task, executionId)
            }
            val followUp = request.followUp
            val executionId = ExecutionId(request.executionId)
            val outcome = if (followUp != null) {
                if (commitReservation(taskId, followUp)) RunNowOutcome.Queued(executionId)
                else RunNowOutcome.Rejected(RunNowRejection.INVALID_REQUEST, "The follow-up could not be stored")
            } else {
                startImmediateWork(taskId, request)
                RunNowOutcome.Started(executionId)
            }
            RunNowDecision.Finished(outcome)
        }
    }

    private fun runningPredecessor(slot: ActiveExecution?, immediate: WorkInfo?, scheduled: WorkInfo?): String? = when {
        slot != null -> slot.executionId.takeIf { slot.started }
        immediate?.state == WorkInfo.State.RUNNING -> immediate.id.toString()
        else -> scheduled?.id?.toString()
    }

    private data class RunNowRequest(
        val task: RegisteredTask,
        val executionId: String,
        val followUp: PersistedFollowUp? = null
    )

    private fun startImmediateWork(taskId: String, request: RunNowRequest) {
        var submitted = false
        try {
            work.enqueue(taskId, request.task, request.executionId, FollowUpOrigin.RUN_NOW)
            submitted = true
        } finally {
            synchronized(lock) {
                if (!submitted) {
                    slots.release(taskId, request.executionId)
                } else if (outcomes.outcomeOf(request.executionId) == null) {
                    outcomes.markKnown(request.executionId)
                }
            }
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

        return transition {
            val followUp = synchronized(lock) {
                if (closed || store.isBlocked(taskId)) return FollowUpDecision.Failed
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
                    preparingReservation = taskId to followUp
                    return@synchronized followUp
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
            if (commitReservation(taskId, followUp)) FollowUpDecision.Retained else FollowUpDecision.Failed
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
        val id = executionId.value
        val deferred = outcomes.waiterFor(id)

        if (outcomes.isOwned(id) || deferred.isCompleted) return deferred.await()
        val workId = runCatching { UUID.fromString(id) }.getOrNull()
        if (workId == null) {
            outcomes.publishDerived(id, ExecutionOutcome.Unknown)
            return deferred.await()
        }

        // A worker report or close can answer the waiter while the WorkManager query is pending.
        val lookup = workManager.getWorkInfoById(workId).asDeferred()
        val info = try {
            select<WorkInfo?> {
                deferred.onAwait { null }
                lookup.onAwait { it }
            }
        } finally {
            lookup.cancel()
        }

        if (!deferred.isCompleted && !outcomes.isOwned(id)) {
            when {
                info == null -> outcomes.publishDerived(id, ExecutionOutcome.Unknown, unlessKnown = true)
                info.state.isFinished -> outcomes.publishDerived(id, work.outcomeOf(info))
                else -> work.watch(id, workId)
            }
        }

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
            if (closed) return@synchronized false
            val slot = slots.current(taskId)
            if (slot != null && slot.executionId != executionId) {
                Logger.i(
                    LogTags.SCHEDULER,
                    "Task is busy with another execution - the new execution waits for it"
                )
                false
            } else {
                slots.occupy(
                    taskId, executionId, slot?.generation ?: store.generation(taskId),
                    executionWork = slot?.executionWork == true || immediate, started = true
                )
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
     *
     * The follow-up is handed to WorkManager *after* this call returns the lock: the
     * acceptance of the work is awaited, and a reservation is only removed once WorkManager
     * has taken the work. A process that dies in between finds the reservation again and
     * hands the follow-up over a second time - it never loses it.
     */
    suspend fun onExecutionFinished(taskId: String, executionId: String, outcome: ExecutionOutcome) {
        val (deliver, reserved, workManagerPredecessor) = synchronized(lock) {
            if (closed) return
            val slot = slots.current(taskId)?.takeIf { it.executionId == executionId }
            if (slot?.finished == true) return
            if (slot == null && outcomes.outcomeOf(executionId) != null) return
            val executionWork = slot?.executionWork == true ||
                executionId in followUpAttempts || executionId in startedFollowUps[taskId].orEmpty()
            val failedExecutionWork = executionWork && outcome !is ExecutionOutcome.Succeeded &&
                outcome !is ExecutionOutcome.Skipped
            val workId = if (failedExecutionWork && slot != null) {
                runCatching { UUID.fromString(executionId) }.getOrNull()
            } else null
            val deliver = outcomes.prepareOutcome(executionId, outcome)
            val followUp = if (workId == null) releaseFinishedExecution(taskId, executionId) else {
                slots.markFinished(taskId, checkNotNull(slot))
                null
            }
            Triple(deliver, followUp, workId)
        }
        deliver?.invoke()

        if (workManagerPredecessor != null) {
            finishAfterWorkManager(taskId, workManagerPredecessor)
        } else if (reserved != null) {
            handleFollowUp(taskId, reserved, predecessorFinished = true)
        }
    }

    @Suppress("TooGenericExceptionCaught") // WorkManager forwards failures from its database executor.
    private suspend fun finishAfterWorkManager(taskId: String, workId: UUID) {
        // The worker reports before WorkManager records the result. Wait outside the
        // worker so APPEND_OR_REPLACE sees a failed prerequisite and can drop it.
        val finished = try {
            work.findFollowUpWork(workId)?.state?.isFinished != false
        } catch (cause: Exception) {
            currentCoroutineContext().ensureActive()
            Logger.w(LogTags.SCHEDULER, "Could not inspect predecessor $workId: " + cause.message)
            false
        }
        if (finished) {
            finishWorkManagerExecution(taskId, workId.toString())
        } else {
            scope.launch {
                var waitMillis = INITIAL_FOLLOW_UP_RETRY_MS
                workManager.getWorkInfoByIdFlow(workId)
                    .retryWhen { cause, _ ->
                        if (cause !is Exception || cause is CancellationException) return@retryWhen false
                        delay(waitMillis)
                        waitMillis = nextRetryDelay(waitMillis)
                        true
                    }
                    .first { it == null || it.state.isFinished }
                finishWorkManagerExecution(taskId, workId.toString())
            }
        }
    }

    private suspend fun finishWorkManagerExecution(taskId: String, executionId: String) {
        val pending = synchronized(lock) { releaseFinishedExecution(taskId, executionId) }
        if (pending != null) handleFollowUp(taskId, pending, predecessorFinished = true)
    }

    /** Releases the known predecessor and reads the reservation that was made behind it. */
    private fun releaseFinishedExecution(taskId: String, executionId: String): PersistedFollowUp? {
        slots.release(taskId, executionId)
        val persisted = store.followUp(taskId)
        if (persisted?.executionId != executionId) forgetStartedFollowUp(taskId, executionId)
        val pending = persisted ?: preparingReservation?.takeIf { it.first == taskId }?.second
        return pending?.takeIf { it.waitsFor == executionId }
    }

    private suspend fun recoverFollowUps() {
        var firstFailure: Exception? = null
        for ((taskId, followUp) in store.followUps()) {
            val failure = handleFollowUp(taskId, followUp, predecessorFinished = false)
            if (firstFailure == null) firstFailure = failure
        }
        if (firstFailure == null) recovery.complete(Unit) else recovery.completeExceptionally(firstFailure)
    }

    private suspend fun handleFollowUp(
        taskId: String,
        followUp: PersistedFollowUp,
        predecessorFinished: Boolean
    ): Exception? {
        val failure = attemptFollowUp(taskId, followUp, predecessorFinished)
        if (failure != null) retryFollowUp(taskId, followUp, predecessorFinished)
        return failure
    }

    /**
     * Serializes lookup and handoff for the same execution ID. A predecessor callback can
     * arrive during startup's lookup, so it awaits the owner and rechecks the reservation.
     */
    // Both WorkManager and the durable store can fail before this attempt settles.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun attemptFollowUp(
        taskId: String,
        followUp: PersistedFollowUp,
        predecessorFinished: Boolean
    ): Exception? {
        val id = followUp.executionId
        val attempt = CompletableDeferred<Unit>()
        while (true) {
            val previous = synchronized(lock) { followUpAttempts.putIfAbsent(id, attempt) } ?: break
            previous.await()
        }
        try {
            // Wait for any in-progress reservation commit and read its latest durable phase.
            val current = transition {
                synchronized(lock) { store.followUp(taskId)?.takeIf { canHandleReservation(taskId, followUp) } }
            } ?: return null
            reconcileFollowUp(taskId, current, predecessorFinished)
            return null
        } catch (cause: Exception) {
            currentCoroutineContext().ensureActive()
            Logger.w(LogTags.SCHEDULER, "Could not recover the follow-up for '$taskId': " + cause.message)
            return cause
        } finally {
            synchronized(lock) { followUpAttempts.remove(id) }
            attempt.complete(Unit)
        }
    }

    private fun retryFollowUp(taskId: String, followUp: PersistedFollowUp, predecessorFinished: Boolean) {
        val id = followUp.executionId
        synchronized(lock) {
            if (!canHandleReservation(taskId, followUp)) return
            val previous = followUpRetries[id]
            followUpRetries[id] = previous == true || predecessorFinished
            if (previous != null) return
        }
        scope.launch { retryFollowUpWithBackoff(taskId, followUp) }
    }

    private suspend fun retryFollowUpWithBackoff(taskId: String, followUp: PersistedFollowUp) {
        val id = followUp.executionId
        var waitMillis = INITIAL_FOLLOW_UP_RETRY_MS
        try {
            while (true) {
                delay(waitMillis)
                val predecessorFinished = synchronized(lock) { followUpRetries.getValue(id) }
                if (attemptFollowUp(taskId, followUp, predecessorFinished) == null) {
                    synchronized(lock) {
                        // A callback may have reported completion during a retry that found
                        // the predecessor active. Keep that signal for the next attempt.
                        if (predecessorFinished || followUpRetries[id] == false) {
                            followUpRetries.remove(id)
                            return
                        }
                    }
                }
                waitMillis = nextRetryDelay(waitMillis)
            }
        } catch (cancelled: CancellationException) {
            synchronized(lock) { followUpRetries.remove(id) }
            throw cancelled
        }
    }

    private fun nextRetryDelay(waitMillis: Long): Long =
        (waitMillis * 2).coerceAtMost(MAX_FOLLOW_UP_RETRY_MS)

    /**
     * Reconciles startup and runtime attempts by WorkManager ID. A TRANSFERRING reservation
     * may already have been accepted. Look it up before trying the same ID again.
     */
    private suspend fun reconcileFollowUp(
        taskId: String,
        followUp: PersistedFollowUp,
        predecessorFinished: Boolean
    ) {
        if (store.generation(taskId) != followUp.generation) {
            discardFollowUp(taskId, followUp, ExecutionOutcome.Cancelled)
            return
        }
        val workId = followUp.executionId.toWorkId()
        if (workId == null) {
            discardFollowUp(taskId, followUp, ExecutionOutcome.Skipped("The follow-up has an invalid execution ID"))
            return
        }
        val accepted = work.findFollowUpWork(workId)
        if (accepted != null) {
            confirmHandoff(taskId, followUp, finished = accepted.state.isFinished)
            return
        }
        if (followUp.state == FollowUpState.RESERVED && !predecessorFinished) {
            val predecessor = followUp.waitsFor?.toWorkId()
            if (predecessor == null) {
                discardFollowUp(
                    taskId, followUp, ExecutionOutcome.Skipped("The execution the follow-up waited for is unknown")
                )
                return
            }
            // A missing WorkManager record is an ended predecessor. An occupied local
            // slot still takes precedence over a terminal WorkManager record.
            if (synchronized(lock) { slots.current(taskId)?.executionId == followUp.waitsFor }) return
            if (work.findFollowUpWork(predecessor)?.state?.isFinished == false) return
        }
        transferFollowUp(taskId, followUp)
    }

    private fun String.toWorkId(): UUID? = try {
        UUID.fromString(this)
    } catch (_: IllegalArgumentException) {
        null
    }

    private suspend fun transferFollowUp(taskId: String, followUp: PersistedFollowUp) {
        val operation = transition {
            if (!synchronized(lock) { canHandleReservation(taskId, followUp) }) return
            if (store.generation(taskId) != followUp.generation) return
            if (synchronized(lock) {
                    followUp.executionId in startedFollowUps[taskId].orEmpty() ||
                        outcomes.outcomeOf(followUp.executionId) != null
                }
            ) {
                // This runtime already confirmed the handoff, even if WorkManager pruned its record.
                confirmHandoff(taskId, followUp, finished = true)
                return
            }
            val deadline = followUp.task.deadlineMs
            if (deadline != null && deadline < System.currentTimeMillis()) {
                discardFollowUp(taskId, followUp, ExecutionOutcome.Skipped("The deadline of the follow-up passed"))
                return
            }
            when (store.claimTransfer(taskId, followUp, takeOver = true)) {
                TransferClaim.CLAIMED -> enqueueClaimedFollowUp(taskId, followUp)
                TransferClaim.REFUSED -> return
                TransferClaim.FAILED -> error("Could not commit the follow-up transfer claim for '$taskId'")
            }
        }
        var confirmed = false
        try {
            // Cancellation of an await cannot prove that WorkManager stopped enqueuing.
            // Hold the attempt until the Operation settles, with no transition lock held.
            withContext(NonCancellable) { operation.result.await() }
            confirmed = true
        } finally {
            if (!confirmed) releaseUnstartedFollowUp(taskId, followUp)
        }
        confirmHandoff(taskId, followUp)
    }

    /** Called within the claim transition, so cancellation and replacement cannot overtake the enqueue. */
    private fun enqueueClaimedFollowUp(taskId: String, followUp: PersistedFollowUp): Operation {
        synchronized(lock) {
            if (slots.current(taskId) == null) {
                slots.occupy(taskId, followUp.executionId, followUp.generation, executionWork = true)
            }
        }
        var submitted = false
        try {
            return work.enqueue(taskId, followUp.task.toRegisteredTask(), followUp.executionId, followUp.origin)
                .also { submitted = true }
        } finally {
            if (!submitted) releaseUnstartedFollowUp(taskId, followUp)
        }
    }

    private fun releaseUnstartedFollowUp(taskId: String, followUp: PersistedFollowUp) {
        synchronized(lock) {
            if (slots.current(taskId)?.started == false) slots.release(taskId, followUp.executionId)
        }
    }

    /** WorkManager owns the execution. Keep tracking it even if durable cleanup needs a retry. */
    private fun confirmHandoff(taskId: String, followUp: PersistedFollowUp, finished: Boolean = false) = transition {
        synchronized(lock) {
            if (closed || store.generation(taskId) != followUp.generation) return
            startedFollowUps.getOrPut(taskId) { mutableSetOf() } += followUp.executionId
        }
        check(store.completeTransfer(taskId, followUp.executionId)) {
            "Could not persist cleanup of the accepted follow-up for '$taskId'"
        }
        synchronized(lock) {
            if (finished || outcomes.outcomeOf(followUp.executionId) != null) {
                forgetStartedFollowUp(taskId, followUp.executionId)
            }
        }
    }

    private fun forgetStartedFollowUp(taskId: String, executionId: String) {
        startedFollowUps[taskId]?.let { started ->
            started.remove(executionId)
            if (started.isEmpty()) startedFollowUps.remove(taskId)
        }
    }

    companion object {
        /** How often a run-now request starts over when its registration changed. */
        private const val RUN_NOW_ATTEMPTS = 3
        private const val INITIAL_FOLLOW_UP_RETRY_MS = 1_000L
        private const val MAX_FOLLOW_UP_RETRY_MS = 30_000L
    }

    /** Releases every reservation: the backend is closing and starts no new work. */
    fun close() {
        transition {
            synchronized(lock) {
                if (closed) return
                closed = true
            }
            val removed = store.dropFollowUps()
            val recoverable = if (removed == null) {
                store.followUps().values.mapTo(mutableSetOf()) { it.executionId }
            } else {
                removed.forEach { cancelExecution(it.executionId) }
                emptySet()
            }
            val started = synchronized(lock) {
                slots.clear()
                startedFollowUps.values.flatten().also { startedFollowUps.clear() }
            }
            started.filterNot { it in recoverable }.forEach(::cancelExecution)
            outcomes.completeAll(ExecutionOutcome.Cancelled, recoverable)
            store.close()
        }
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
    Stale,

    /**
     * The reservation of the follow-up did not reach the disk: the request is not
     * accepted. A follow-up that was not stored would be lost in the next process.
     */
    Failed
}

/**
 * The refusal a registration produces, if it cannot be run right now.
 *
 * A cancelled task, a chain and a task whose deadline has passed are refused - the same
 * way the JVM backend refuses them.
 */
private fun refusalOf(
    taskId: String,
    task: RegisteredTask,
    closed: Boolean,
    blocked: Boolean
): RunNowOutcome.Rejected? = when {
    closed -> RunNowOutcome.Rejected(RunNowRejection.BACKEND_CLOSED)
    blocked -> RunNowOutcome.Rejected(RunNowRejection.INVALID_REQUEST, "The task has an unconfirmed state change")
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
internal data class ActiveExecution(
    val executionId: String,
    val generation: Long,
    val executionWork: Boolean,
    val started: Boolean,
    val finished: Boolean = false
)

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
    val generation: Long = 0L,
    /**
     * Where the follow-up is in its hand-over to WorkManager.
     *
     * The state is what makes the hand-over recoverable: a reservation that is being handed
     * over stays in the store until WorkManager has confirmed that it has taken the work.
     */
    val state: FollowUpState = FollowUpState.RESERVED
)

/**
 * The state of a pending follow-up.
 *
 * - [RESERVED]: the follow-up waits for the execution it belongs to;
 * - [TRANSFERRING]: the follow-up is being handed to WorkManager. The reservation stays in
 *   the store until WorkManager has confirmed that it has taken the work - a process that
 *   dies in between finds the reservation and hands the follow-up over again.
 */
internal enum class FollowUpState {
    RESERVED,
    TRANSFERRING
}

/** What became of the claim of a reservation for its transfer to WorkManager. */
internal enum class TransferClaim {
    /** The reservation is claimed by this caller: it hands the follow-up over. */
    CLAIMED,

    /** Another hand-over owns the reservation: this one creates nothing. */
    REFUSED,

    /** The claim did not reach the disk: the hand-over must not happen. */
    FAILED
}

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
