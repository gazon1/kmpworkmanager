package dev.brewkits.kmpworkmanager.jvm.durable

import kotlinx.coroutines.CompletableDeferred

/** How a registration of a work item ended. */
internal enum class DurableRegistrationOutcome {
    /**
     * The registration left the database in a consistent state: the metadata of the work item
     * describes the registration, so the work item may run.
     */
    CONSISTENT,

    /**
     * The registration did not commit: the metadata of the work item does not describe the
     * registration, so the work item must not run.
     */
    INCONSISTENT
}

/**
 * The coordination between the registration of a work item and the execution it may trigger.
 *
 * ## The window it closes
 *
 * A registration of the durable backend is **two writes**: the row of the scheduler first, the
 * metadata of the work item in its own transaction afterwards. The scheduler polls in between,
 * so it may claim the row and call the execution handler before the metadata is committed. Two
 * things go wrong in that window:
 *
 * - the worker runs while the metadata does not exist: it has its side effect, and the
 *   bookkeeping that describes the run is missing;
 * - the registration fails, its row is compensated away - and the worker the scheduler already
 *   handed the row to is running all the same.
 *
 * ## How it works
 *
 * A registration announces itself **before** its row becomes visible to the scheduler, and it
 * closes the announcement when its metadata is committed - or when the registration failed. An
 * execution waits at the gate until no registration of its work id is in flight, and it runs a
 * worker only when the registration committed.
 *
 * Every registration carries **its own** outcome: the completion of one registration never
 * resolves the wait of another one. An execution that waits collects the outcomes of all the
 * registrations it waited for, and it fails closed when one of them did not commit.
 *
 * The gate is **local**: it lives in the backend instance, it is not persisted and it does not
 * survive a restart. It does not have to: a registration that was interrupted by the death of
 * the process is reconciled by the recovery, not by the gate.
 *
 * The gate is **per work id**: a registration of one work item never holds the registration of
 * another one, and it never blocks the execution of another work item.
 */
internal class DurableRegistrationGate {

    /** One registration in flight. */
    class Registration internal constructor(internal val workId: String) {
        /** How this registration ended. The waiters of the work id are released by it. */
        internal val outcome: CompletableDeferred<DurableRegistrationOutcome> = CompletableDeferred()
    }

    private val lock = Any()

    /** The registrations that are in flight, per work id. */
    private val pending = mutableMapOf<String, MutableList<Registration>>()

    /** How many executions wait at the gate right now. */
    private var waiting = 0

    /**
     * Announces a registration of [workId] that is about to write its row.
     *
     * The announcement happens **before** the row becomes visible to the scheduler: an
     * execution that is called for the row waits for this registration, and it never sees a
     * registration that has not announced itself.
     */
    fun begin(workId: String): Registration {
        val registration = Registration(workId)
        synchronized(lock) {
            pending.getOrPut(workId) { mutableListOf() } += registration
        }
        return registration
    }

    /**
     * Closes the registration and releases the executions that wait for it.
     *
     * The registration is removed from the pending set even when its completion fails: a gate
     * that keeps a registration forever would block every later execution of the work id.
     */
    fun complete(registration: Registration, outcome: DurableRegistrationOutcome) {
        synchronized(lock) {
            val registrations = pending[registration.workId]
            registrations?.remove(registration)
            if (registrations != null && registrations.isEmpty()) {
                pending.remove(registration.workId)
            }
        }
        registration.outcome.complete(outcome)
    }

    /**
     * Waits until no registration of [workId] is in flight and reports what the registrations
     * did.
     *
     * The wait covers the whole window between the write of the scheduler row and the commit of
     * the metadata - and nothing else: the gate is released as soon as the metadata is
     * committed, so it never serialises the execution of the worker itself.
     */
    suspend fun await(workId: String): DurableRegistrationOutcome {
        var failed = false
        while (true) {
            val registrations = synchronized(lock) { pending[workId]?.toList().orEmpty() }
            if (registrations.isEmpty()) {
                return if (failed) {
                    DurableRegistrationOutcome.INCONSISTENT
                } else {
                    DurableRegistrationOutcome.CONSISTENT
                }
            }
            val outcomes = awaitAll(registrations)
            // A registration that failed leaves the work item without the metadata that
            // describes it: the work item may not run. A registration that committed may run.
            if (outcomes.any { it == DurableRegistrationOutcome.INCONSISTENT }) failed = true
        }
    }

    /** How many executions wait at the gate right now. */
    fun waitingCount(): Int = synchronized(lock) { waiting }

    /** Waits for the registrations and reports their outcomes. */
    private suspend fun awaitAll(registrations: List<Registration>): List<DurableRegistrationOutcome> {
        synchronized(lock) { waiting += 1 }
        try {
            return registrations.map { it.outcome.await() }
        } finally {
            synchronized(lock) { waiting -= 1 }
        }
    }
}
