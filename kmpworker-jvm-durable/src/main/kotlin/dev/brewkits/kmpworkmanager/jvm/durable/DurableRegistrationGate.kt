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
    val executionTimeMillis: Long,
    val canRun: Boolean
)

/** What the gate knows about the registration that wrote the row of a work item. */
internal data class DurableRegistrationState(
    val outcome: DurableRegistrationOutcome,
    /** The payload the registration wrote into the scheduler row. */
    val identity: DurableWorkPayload,
    /** The version db-scheduler passes to the callback after claiming this row. */
    val claimVersion: Long,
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
 * The outcome belongs to a scheduler row and its claim version. A claimed row cannot be
 * replaced by a registration or removed by cancellation. Once its callback completes, removal
 * releases the outcome and rescheduling transfers ownership to the next row version.
 * An operation that changed nothing leaves the current owner in place.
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

    private val lock = Any()

    /** The registrations that are in flight, per work id. */
    private val pending = mutableMapOf<String, MutableList<Registration>>()

    /** One outcome per live scheduler row, including claims that still owe compensation. */
    private val published = mutableMapOf<String, DurableRegistrationState>()

    /** Only a registration that wrote the row may replace or release its owner. */
    fun publish(registration: Registration, effect: DurableRegistrationEffect, state: DurableRegistrationState?) {
        if (effect == DurableRegistrationEffect.COMMITTED || effect == DurableRegistrationEffect.FAILED) {
            publish(registration.workId, state)
        }
    }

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

    /** Publishes the row's new owner under its mutation lock, before releasing the registration. */
    fun publish(workId: String, state: DurableRegistrationState?) {
        synchronized(lock) {
            if (state == null) published.remove(workId) else published[workId] = state
        }
    }

    /** Releases all row ownership once the scheduler has stopped. */
    fun clear() {
        synchronized(lock) { published.clear() }
    }

    /** Closes the announcement after the operation has published any change to the row. */
    fun complete(registration: Registration) {
        synchronized(lock) {
            val registrations = pending[registration.workId]
            registrations?.remove(registration)
            if (registrations != null && registrations.isEmpty()) {
                pending.remove(registration.workId)
            }
        }
        registration.settled.complete(Unit)
    }

    /** Returns the owner of exactly this claim, even if its payload equals an earlier payload. */
    fun owner(workId: String, claimVersion: Long): DurableRegistrationState? = synchronized(lock) {
        published[workId]?.takeIf { it.claimVersion == claimVersion }
    }

    /** Waits for the in-flight registration before looking up the claim's owner. */
    suspend fun await(workId: String, claimVersion: Long): DurableRegistrationState? {
        while (true) {
            val waitFor = synchronized(lock) {
                pending[workId]?.firstOrNull()?.settled
                    ?: return published[workId]?.takeIf { it.claimVersion == claimVersion }
            }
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
