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
