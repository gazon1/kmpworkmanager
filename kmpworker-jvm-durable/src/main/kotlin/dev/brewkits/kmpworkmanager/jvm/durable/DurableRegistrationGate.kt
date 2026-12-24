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
 * The registration that was in the database before the one that failed.
 *
 * A failed replacement has to give the previous registration back: its payload **and** its
 * next run are the truth about what was registered before - a periodic registration that is
 * restored with a recomputed schedule would move its cadence.
 */
internal data class DurablePreviousRegistration(
    val payload: DurableWorkPayload,
    val executionTimeMillis: Long
)

/** What the gate knows about a registration that settled. */
internal data class DurableRegistrationState(
    val outcome: DurableRegistrationOutcome,
    /** The registration that has to be restored, when the failed one replaced it. */
    val previous: DurablePreviousRegistration? = null
)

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
 * worker only when the registration of **its own payload** committed.
 *
 * The outcome belongs to the **payload of the registration**, not to the work id: two
 * registrations of one work id that race each other are two different registrations, and the
 * failure of one of them may not decide the fate of the other. The outcome is published in the
 * same critical section that removes the registration from the pending set, so an execution can
 * never see an empty pending set before the outcome of the registration is published.
 *
 * The registrations of one work id are **serialized**: a registration waits for the previous
 * registration of the same work id, so that the compensation of a failed registration cannot
 * touch the row of a registration that came after it. Registrations of different work ids never
 * wait for each other.
 *
 * The gate is **local**: it lives in the backend instance, it is not persisted and it does not
 * survive a restart. It does not have to: a registration that was interrupted by the death of
 * the process is reconciled by the recovery, not by the gate.
 */
internal class DurableRegistrationGate {

    /** One registration in flight. */
    class Registration internal constructor(internal val workId: String) {
        /** Completed when the registration settled - whatever its outcome was. */
        internal val settled = CompletableDeferred<Unit>()
    }

    private companion object {
        /** How many settled registrations of one work id are remembered. */
        const val REMEMBERED_PER_WORK_ID = 8

        /** How many work ids are remembered at the same time. */
        const val REMEMBERED_WORK_IDS = 64
    }

    private val lock = Any()

    /** The registrations that are in flight, per work id. */
    private val pending = mutableMapOf<String, MutableList<Registration>>()

    /**
     * What the settled registrations left behind, per work id and per payload.
     *
     * The memory of the gate is bounded: the oldest work id is forgotten when too many of them
     * are remembered. A forgotten outcome is not a problem - an execution that finds no outcome
     * decides with the metadata and the row of the registration, and it fails closed when they
     * do not describe it.
     */
    private val settled = LinkedHashMap<String, LinkedHashMap<DurableWorkPayload, DurableRegistrationState>>()

    /** How many executions wait at the gate right now. */
    private var waiting = 0

    /**
     * Announces a registration of [workId] that is about to write its row.
     *
     * The announcement happens **before** the row becomes visible to the scheduler: an
     * execution that is called for the row waits for this registration, and it never sees a
     * registration that has not announced itself.
     *
     * The registration waits for the previous registration of the same work id: one work id has
     * one registration at a time, and the compensation of a failed registration may not touch
     * the row of the registration that follows it.
     */
    suspend fun begin(workId: String): Registration {
        while (true) {
            var waitFor: CompletableDeferred<Unit>? = null
            val registration = Registration(workId)
            synchronized(lock) {
                val registrations = pending.getOrPut(workId) { mutableListOf() }
                if (registrations.isEmpty()) {
                    registrations += registration
                } else {
                    waitFor = registrations.first().settled
                }
            }
            if (waitFor == null) return registration
            waitFor.await()
        }
    }

    /**
     * Closes the registration and publishes its outcome.
     *
     * The outcome and the removal from the pending set happen in **one** critical section: an
     * execution that finds an empty pending set therefore always finds the published outcome
     * of the registration it waited for.
     *
     * @param identity the payload the registration wrote into the scheduler row. The outcome
     * belongs to this payload: a callback of another payload is not decided by it.
     * @param previous the registration that was replaced and has to be restored, when the
     * registration of [identity] failed.
     */
    fun complete(
        registration: Registration,
        identity: DurableWorkPayload,
        outcome: DurableRegistrationOutcome,
        previous: DurablePreviousRegistration? = null
    ) {
        synchronized(lock) {
            val registrations = pending[registration.workId]
            registrations?.remove(registration)
            if (registrations != null && registrations.isEmpty()) {
                pending.remove(registration.workId)
            }
            val states = settled.getOrPut(registration.workId) { LinkedHashMap() }
            states[identity] = DurableRegistrationState(outcome, previous)
            if (previous != null) {
                // The previous registration is in the database again: it may run, and its
                // metadata is the one that describes it.
                states[previous.payload] =
                    DurableRegistrationState(DurableRegistrationOutcome.CONSISTENT)
            }
            while (states.size > REMEMBERED_PER_WORK_ID) {
                states.remove(states.keys.first())
            }
            while (settled.size > REMEMBERED_WORK_IDS) {
                settled.remove(settled.keys.first())
            }
        }
        registration.settled.complete(Unit)
    }

    /**
     * Waits until no registration of [workId] is in flight and reports what the registration of
     * [payload] did.
     *
     * The wait covers the whole window between the write of the scheduler row and the commit of
     * the metadata - and nothing else: the gate is released as soon as the metadata is
     * committed, so it never serialises the execution of the worker itself.
     *
     * @return the state of the registration of [payload], or `null` when this build did not
     * register that payload - a registration of an earlier process, or one that the recovery
     * reconciled.
     */
    suspend fun await(workId: String, payload: DurableWorkPayload): DurableRegistrationState? {
        while (true) {
            var waitFor: CompletableDeferred<Unit>? = null
            var state: DurableRegistrationState? = null
            synchronized(lock) {
                val registrations = pending[workId]
                if (registrations.isNullOrEmpty()) {
                    state = settled[workId]?.get(payload)
                } else {
                    waitFor = registrations.first().settled
                }
            }
            if (waitFor == null) return state
            awaitSettled(waitFor)
        }
    }

    /** How many executions wait at the gate right now. */
    fun waitingCount(): Int = synchronized(lock) { waiting }

    /** Waits for the registration to settle. */
    private suspend fun awaitSettled(settled: CompletableDeferred<Unit>) {
        synchronized(lock) { waiting += 1 }
        try {
            settled.await()
        } finally {
            synchronized(lock) { waiting -= 1 }
        }
    }
}
