package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import kotlinx.coroutines.CompletableDeferred

/**
 * The outcomes of the executions of this process and the waiters that wait for them.
 *
 * The waiters of one execution share one deferred: several callers that await the same
 * execution get the same answer, and one of them leaving changes nothing for the others.
 */
internal class NativeOutcomeRegistry(private val lock: Any) {
    private val outcomes = LinkedHashMap<String, ExecutionOutcome>()
    private val waiters = LinkedHashMap<String, CompletableDeferred<ExecutionOutcome>>()

    /** The identities this process issued: the executions it started or reserved. */
    private val knownExecutions = LinkedHashSet<String>()

    /**
     * The identities whose worker of *this* process has started.
     *
     * The worker of such an execution reports its outcome itself, and that report is the
     * authoritative one: it knows the message of a failure and tells a cancellation from a
     * failure. The state of the WorkManager work is only a fallback - it is the answer for an
     * execution of an *earlier* process, which no worker of this process will report.
     */
    private val ownedExecutions = LinkedHashSet<String>()

    /** The identities whose WorkManager work is already being watched. */
    private val watched = LinkedHashSet<String>()

    /** Records the outcome of an execution and hands it to its waiters. */
    fun record(executionId: String, outcome: ExecutionOutcome) = synchronized(lock) {
        outcomes[executionId] = outcome
        while (outcomes.size > OUTCOME_RETENTION) {
            val oldest = outcomes.keys.firstOrNull() ?: break
            outcomes.remove(oldest)
        }
        waiters.remove(executionId)?.complete(outcome)
    }

    /**
     * Records an outcome that was *derived*, not reported - and only when the execution
     * has no outcome yet.
     *
     * The outcome of an execution is terminal: it never changes after it has been reported.
     * The report of the worker is authoritative; the outcome that WorkManager's state
     * suggests is a fallback for an execution whose worker did not report (because the
     * process died, for example). A fallback therefore never overwrites a report - it only
     * fills a gap.
     */
    fun recordIfAbsent(executionId: String, outcome: ExecutionOutcome) = synchronized(lock) {
        if (outcomes.containsKey(executionId)) return@synchronized
        record(executionId, outcome)
    }

    /** The recorded outcome of an execution, if it is already known. */
    fun outcomeOf(executionId: String): ExecutionOutcome? = synchronized(lock) { outcomes[executionId] }

    /** The shared deferred of the waiters of an execution. */
    fun waiterFor(executionId: String): CompletableDeferred<ExecutionOutcome> = synchronized(lock) {
        waiters.getOrPut(executionId) { CompletableDeferred() }
    }

    /** Remembers an identity this process issued. */
    fun markKnown(executionId: String) = synchronized(lock) { knownExecutions += executionId }

    /** Whether this process issued the identity. */
    fun isKnown(executionId: String): Boolean = synchronized(lock) { executionId in knownExecutions }

    /** Remembers that the worker of this process has taken the execution. */
    fun markOwned(executionId: String) = synchronized(lock) { ownedExecutions += executionId }

    /** Whether the worker of this process has taken the execution. */
    fun isOwned(executionId: String): Boolean = synchronized(lock) { executionId in ownedExecutions }

    /** Marks the identity as watched; returns false when it was watched already. */
    fun markWatched(executionId: String): Boolean = synchronized(lock) { watched.add(executionId) }

    /** Completes every waiter: the backend is closing and starts no new work. */
    fun completeAll(outcome: ExecutionOutcome) = synchronized(lock) {
        waiters.values.forEach { it.complete(outcome) }
        waiters.clear()
    }

    companion object {
        private const val OUTCOME_RETENTION = 500
    }
}

/**
 * The execution slots of the tasks: at most one execution per task identity.
 *
 * The slot is what keeps a run-now execution and the scheduled execution of the same task
 * from overlapping.
 */
internal class NativeExecutionSlots(private val lock: Any) {
    private val active = LinkedHashMap<String, ActiveExecution>()

    /** The execution that currently occupies the slot of a task, if any. */
    fun current(taskId: String): ActiveExecution? = synchronized(lock) { active[taskId] }

    /** Gives the slot of a task to an execution. */
    fun occupy(taskId: String, executionId: String, immediate: Boolean) = synchronized(lock) {
        active[taskId] = ActiveExecution(executionId, immediate = immediate)
    }

    /** Gives the slot back, but only when the given execution is the one that holds it. */
    fun release(taskId: String, executionId: String) = synchronized(lock) {
        val slot = active[taskId]
        if (slot != null && slot.executionId == executionId) active.remove(taskId)
    }

    /** Releases every slot. */
    fun clear() = synchronized(lock) { active.clear() }
}
