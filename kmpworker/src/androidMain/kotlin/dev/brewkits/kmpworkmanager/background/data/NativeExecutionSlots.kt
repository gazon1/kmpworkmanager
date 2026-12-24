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
    private var closed = false

    /** The identities whose outcome was *derived* from the state of the WorkManager work. */
    private val derived = LinkedHashSet<String>()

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

    /**
     * Publishes the terminal outcome of an execution and hands it to its waiters.
     *
     * The outcome of an execution is terminal and it is published once: the first outcome
     * that reaches an execution is its answer, and a later one - the report of a worker that
     * was cancelled after the fact, for example - does not change it. Only a *derived*
     * outcome may be replaced by a reported one: the report of the worker knows more than
     * the state of the WorkManager work does.
     *
     * Returns the outcome the execution stands for.
     */
    fun publish(executionId: String, outcome: ExecutionOutcome): ExecutionOutcome = synchronized(lock) {
        val known = outcomes[executionId]
        val published = if (known == null || derived.remove(executionId)) outcome else known
        outcomes[executionId] = published
        trim()
        waiters.remove(executionId)?.complete(published)
        // The outcome is terminal: the identity of the execution does not have to be
        // tracked any more, and the report that reaches it now is the authoritative one.
        derived.remove(executionId)
        // The identity of an execution that is over is neither known, nor owned, nor
        // watched any more: without this, a long-lived process accumulates the identities
        // of every execution it ever ran - the retention of the outcomes would bound one
        // collection and leave the others growing.
        forgetTracking(executionId)
        published
    }

    /**
     * Publishes an outcome that was *derived*, not reported - and only when the execution
     * has no outcome yet.
     *
     * The outcome that WorkManager's state suggests is a fallback for an execution whose
     * worker did not report (because the process died, for example). A fallback therefore
     * never overwrites a report - it only fills a gap.
     */
    fun publishDerived(executionId: String, outcome: ExecutionOutcome): ExecutionOutcome =
        synchronized(lock) {
            outcomes[executionId]?.let { return@synchronized it }
            if (closed || executionId in ownedExecutions) return@synchronized ExecutionOutcome.Unknown
            if (outcome != ExecutionOutcome.Unknown) {
                outcomes[executionId] = outcome
                derived += executionId
                trim()
            }
            forgetTracking(executionId)
            waiters.remove(executionId)?.complete(outcome)
            outcome
        }

    private fun forgetTracking(executionId: String) {
        knownExecutions.remove(executionId)
        ownedExecutions.remove(executionId)
        watched.remove(executionId)
    }

    private fun trim() {
        val excess = outcomes.size - OUTCOME_RETENTION
        if (excess <= 0) return
        outcomes.keys.take(excess).forEach { oldest ->
            outcomes.remove(oldest)
            derived.remove(oldest)
            forgetTracking(oldest)
        }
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

    /**
     * The size of the records of this registry.
     *
     * The tracking records are released together with the outcome of the execution they
     * belong to, so they cannot grow beyond the number of the executions that are still
     * running. The seam exists for the checks that watch the memory of a long-lived process.
     */
    internal fun sizes(): Map<String, Int> = synchronized(lock) {
        mapOf(
            "outcomes" to outcomes.size,
            "tracked" to (knownExecutions + ownedExecutions + watched).size,
            "waiters" to waiters.size
        )
    }

    /** Closes observation and releases waiters whose execution can still be recovered with Unknown. */
    fun completeAll(outcome: ExecutionOutcome, recoverable: Set<String>) = synchronized(lock) {
        closed = true
        knownExecutions.filter { it !in recoverable && it !in outcomes }.forEach { publish(it, outcome) }
        val pending = waiters.toMap()
        waiters.clear()
        knownExecutions.clear()
        ownedExecutions.clear()
        watched.clear()
        pending.forEach { (id, waiter) ->
            waiter.complete(if (id in recoverable) ExecutionOutcome.Unknown else outcome)
        }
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
