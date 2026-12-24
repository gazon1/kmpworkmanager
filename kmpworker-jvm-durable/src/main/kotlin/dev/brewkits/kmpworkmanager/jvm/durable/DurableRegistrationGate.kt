package dev.brewkits.kmpworkmanager.jvm.durable

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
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
 * What an operation did to the registration of a work item.
 *
 * The outcome of an operation is **not** the result of its call: a call that was refused
 * without touching the registration says nothing about the registration that is in the
 * database, and it may not publish an outcome for it.
 */
internal enum class DurableRegistrationEffect {
    /** The operation wrote the registration and the metadata of the work item agrees with it. */
    COMMITTED,

    /**
     * The operation wrote the registration, but the metadata did not commit: the work item is
     * left without the bookkeeping that describes it, and it may not run.
     */
    FAILED,

    /**
     * The operation left the registration as it was: nothing was written, and the registration
     * that is in the database is the one that was there before.
     */
    UNCHANGED,

    /**
     * The operation changed nothing: it was refused before it wrote anything. There is no
     * outcome to publish - the registration in the database is not this operation's.
     */
    REJECTED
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

/** What the gate knows about the registration that wrote the row of a work item. */
internal data class DurableRegistrationState(
    val outcome: DurableRegistrationOutcome,
    /** The payload the registration wrote into the scheduler row. */
    val identity: DurableWorkPayload,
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
 * worker only when the registration that wrote **its own payload** committed.
 *
 * The outcome belongs to the **operation that wrote the row**, not to the work id and not to
 * the payload alone: two operations of one work id that race each other are two different
 * operations, and the failure of one of them may not decide the fate of the other. An operation
 * that changed nothing - a refused `REPLACE` of a running work item, an update of a missing
 * registration - publishes **no** outcome at all: the registration in the database is not its
 * own, and it may not overwrite the outcome of the operation that wrote it. The outcome is
 * published in the same critical section that removes the registration from the pending set, so
 * an execution can never see an empty pending set before the outcome is published.
 *
 * The outcomes of the operations of one work id are **remembered side by side**: an execution
 * that was called for a registration finds the outcome of the operation that wrote **that**
 * registration - and not the outcome of a later operation of the same work id. The information
 * about a registration that has to be given back therefore survives the operations that follow
 * it, until the execution that owns it handled it.
 *
 * The registrations of one work id are **serialized**: a registration waits for the previous
 * registration of the same work id, so that the compensation of a failed registration cannot
 * touch the row of a registration that came after it. Registrations of different work ids never
 * wait for each other.
 *
 * The gate holds a second, **local** lock per work id: the *mutation* lock. A registration and
 * a cancellation write the same two things - the row of the scheduler and the metadata of the
 * work item - and they may not interleave: a cancellation that runs between the two writes
 * would leave a registration without a row and a metadata that claims the work item is queued.
 * The mutation lock is held for the two writes only: a worker never runs under it, and the
 * locks of different work ids are independent.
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
        /** How many work ids are remembered at the same time. */
        const val REMEMBERED_WORK_IDS = 64

        /** How many outcomes of the operations of one work id are remembered. */
        const val REMEMBERED_STATES_PER_WORK_ID = 8
    }

    private val lock = Any()

    /** The registrations that are in flight, per work id. */
    private val pending = mutableMapOf<String, MutableList<Registration>>()

    /**
     * The outcomes of the operations that wrote the row of a work item, per work id.
     *
     * Only an operation that **wrote** the row publishes an outcome: an operation that changed
     * nothing leaves the outcome of the operation that wrote the row alone. The outcomes of the
     * operations of one work id are kept side by side, so that the outcome of the operation that
     * wrote a registration survives the operations that came after it - the information about
     * the registration that has to be given back belongs to that operation.
     *
     * The memory of the gate is bounded: the oldest outcomes are forgotten when there are too
     * many of them. A forgotten outcome is not a problem - an execution that finds no outcome
     * decides with the metadata and the row of the registration, and it fails closed when they
     * do not describe it.
     */
    private val published = LinkedHashMap<String, MutableList<DurableRegistrationState>>()

    /** The mutation locks of the work ids, and how many operations hold every one of them. */
    private class WorkLock {
        val lock = ReentrantLock()
        var users: Int = 0
    }

    private val workLocks = ConcurrentHashMap<String, WorkLock>()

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
     * Closes the registration and publishes what it did.
     *
     * The outcome and the removal from the pending set happen in **one** critical section: an
     * execution that finds an empty pending set therefore always finds the published outcome
     * of the registration it waited for.
     *
     * @param identity the payload the registration wrote into the scheduler row. The outcome
     * belongs to this payload: a callback of another payload is not decided by it.
     * @param effect what the registration did to the registration of the work item. An
     * operation that changed nothing publishes nothing.
     * @param previous the registration that was replaced and has to be restored, when the
     * registration of [identity] failed.
     */
    fun complete(
        registration: Registration,
        identity: DurableWorkPayload,
        effect: DurableRegistrationEffect,
        previous: DurablePreviousRegistration? = null
    ) {
        synchronized(lock) {
            val registrations = pending[registration.workId]
            registrations?.remove(registration)
            if (registrations != null && registrations.isEmpty()) {
                pending.remove(registration.workId)
            }
            when (effect) {
                DurableRegistrationEffect.COMMITTED -> publish(
                    registration.workId,
                    DurableRegistrationState(DurableRegistrationOutcome.CONSISTENT, identity)
                )

                DurableRegistrationEffect.FAILED -> publish(
                    registration.workId,
                    DurableRegistrationState(DurableRegistrationOutcome.INCONSISTENT, identity, previous)
                )

                // The registration that is in the database is not this operation's: an operation
                // that changed nothing may not publish an outcome for it.
                DurableRegistrationEffect.UNCHANGED,
                DurableRegistrationEffect.REJECTED -> Unit
            }
        }
        registration.settled.complete(Unit)
    }

    /** Remembers the outcome of the operation that wrote the row of a work item. */
    private fun publish(workId: String, state: DurableRegistrationState) {
        val states = published.getOrPut(workId) { mutableListOf() }
        states += state
        while (states.size > REMEMBERED_STATES_PER_WORK_ID) {
            states.removeAt(0)
        }
        while (published.size > REMEMBERED_WORK_IDS) {
            published.remove(published.keys.first())
        }
    }

    /**
     * Waits until no registration of [workId] is in flight and reports what the registration
     * that wrote [payload] did.
     *
     * The wait covers the whole window between the write of the scheduler row and the commit of
     * the metadata - and nothing else: the gate is released as soon as the metadata is
     * committed, so it never serialises the execution of the worker itself.
     *
     * @return the state of the registration that wrote [payload], or `null` when this build did
     * not write that payload - a registration of an earlier process, one that the recovery
     * reconciled, or one that an operation that changed nothing left alone.
     */
    suspend fun await(workId: String, payload: DurableWorkPayload): DurableRegistrationState? {
        while (true) {
            var waitFor: CompletableDeferred<Unit>? = null
            var state: DurableRegistrationState? = null
            synchronized(lock) {
                val registrations = pending[workId]
                if (registrations.isNullOrEmpty()) {
                    // The outcome of the operation that wrote **this** payload - not the outcome
                    // of another operation of the same work id.
                    state = published[workId]?.lastOrNull { it.identity == payload }
                } else {
                    waitFor = registrations.first().settled
                }
            }
            if (waitFor == null) return state
            awaitSettled(waitFor)
        }
    }

    /**
     * Runs [block] while it holds the mutation lock of [workId].
     *
     * The lock keeps the two writes of a work item - the row of the scheduler and the metadata
     * of the work item - together against the cancellation of the same work item: a
     * cancellation that ran between them would leave a registration without a row and a
     * metadata that claims the work item is queued.
     *
     * The lock is **local** and **per work id**: the operations of different work ids never
     * wait for each other, and the lock is released before a worker runs.
     */
    fun <T> withMutationLock(workId: String, block: () -> T): T {
        val entry = workLocks.compute(workId) { _, existing ->
            val lock = existing ?: WorkLock()
            lock.users++
            lock
        }!!
        entry.lock.lock()
        try {
            return block()
        } finally {
            entry.lock.unlock()
            workLocks.computeIfPresent(workId) { _, lock ->
                lock.users--
                if (lock.users == 0) null else lock
            }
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
