package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import android.content.SharedPreferences
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** The preferences the reservations of the executions are stored in. */
private const val PREFERENCES = "kmp_execution_slots"

/** The key of the persisted state. */
private const val STATE_KEY = "state"

/** The json of the persisted state of the executions. */
private val stateJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** Encodes the state of the moment. */
private fun encodeState(state: PersistedState): String =
    stateJson.encodeToString(PersistedState.serializer(), state)

/** Reads the state that is on disk. */
private fun readState(preferences: SharedPreferences): PersistedState {
    val raw = preferences.getString(STATE_KEY, null) ?: return PersistedState()
    return runCatching { stateJson.decodeFromString<PersistedState>(raw) }.getOrElse { cause ->
        Logger.w(LogTags.SCHEDULER, "The stored reservations are unreadable: " + cause.message)
        PersistedState()
    }
}

/**
 * The persisted reservations of the Android backend: the registered tasks and the pending
 * follow-ups.
 *
 * The reservations outlive the process: a follow-up survives a process restart, so the worker
 * that was running finishes in the new process and releases the follow-up it was waiting for.
 *
 * **The registrations are written with a delay.** A registration happens on every enqueue,
 * and a task that is enqueued in a loop must not pay for a disk write every time: the write
 * is coalesced and happens shortly after the last change. The follow-ups - which are rare
 * and which a process death would lose - are written at once.
 *
 * **A write always carries the state of the moment of the write.** The write happens under
 * the lock, together with the change it persists: a write that carried an *older* snapshot
 * could land after a newer one and restore a follow-up that had been dropped in the meantime.
 * The order of the writes is therefore the order of the changes, and the state on disk is
 * never older than the last change.
 *
 * **The follow-ups are written durably.** A follow-up is rare, and a process death loses
 * it: the write that reserves it, the write that hands it over to WorkManager and the
 * write that removes it after WorkManager has taken the work all wait until the state is
 * on disk. The write itself runs on the writer thread - the caller does no disk I/O - and
 * the caller waits for its result. The registrations keep their coalesced write: a task
 * that is enqueued in a loop must not pay for a disk write every time.
 *
 * **A durable write that fails is not a durable write.** The state is published only when
 * the platform confirms that it is on disk: a write that returns false, that throws or that
 * runs into the timeout leaves the state of the moment untouched, and the caller learns
 * that the transition did not happen. A follow-up that was not written is a follow-up that
 * was not accepted - reporting it as accepted would lose it in the next process.
 */
internal class NativeExecutionStore(
    context: Context,
    private val lock: Any
) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private var state: PersistedState = readState(preferences)

    /**
     * The encoded state of the moment.
     *
     * The writer writes this string instead of taking the lock: a durable write waits for
     * the writer while the lock is held, and a writer that needs the lock would deadlock
     * with it. Every change keeps the string up to date, so the coalesced write of the
     * registrations can never carry an older snapshot than the last change.
     */
    @Volatile
    private var encodedState: String = encodeState(state)

    /** The write of the registrations that is waiting for the last change to settle. */
    private var pendingWrite: ScheduledFuture<*>? = null

    private val writer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "kmp-execution-store").apply { isDaemon = true }
    }

    /**
     * A seam for the tests: it replaces the durable write of the store.
     *
     * A test installs a write that fails - with a false, with an exception or with a
     * delay - to see what the store does when the state does not reach the disk. The seam
     * is internal: the persistence of the store is not a public setting.
     */
    @Volatile
    internal var durableWrite: ((String) -> Boolean)? = null

    /** Remembers a registered task so that a run-now request can execute it again. */
    fun register(taskId: String, task: RegisteredTask) {
        synchronized(lock) {
            // The generation that was issued for the task never moves back: a registration
            // that is older than the last issued generation belongs to a lifecycle that is
            // over.
            val issued = maxOf(state.generations[taskId] ?: 0L, task.generation)
            val newState = state.copy(
                registrations = state.registrations + (taskId to task.toPersisted()),
                generations = state.generations + (taskId to issued)
            )
            state = newState
            encodedState = encodeState(newState)
            // The registrations are written with a delay: a task that is enqueued in a loop
            // must not pay for a disk write every time. The write carries the state of the
            // moment it runs in, so it can never restore an older snapshot.
            pendingWrite?.cancel(false)
            pendingWrite = writer.schedule(
                { preferences.edit().putString(STATE_KEY, encodedState).apply() },
                WRITE_DELAY_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /** Every registration this process knows. */
    fun registrations(): Map<String, RegisteredTask> = synchronized(lock) {
        state.registrations.mapValues { it.value.toRegisteredTask() }
    }

    /** The registration of a task, if this process knows it. */
    fun registration(taskId: String): RegisteredTask? = synchronized(lock) {
        state.registrations[taskId]?.toRegisteredTask()
    }

    /**
     * The generation that was issued last for a task.
     *
     * The generation is the identity of the lifecycle of a registration: every
     * registration that replaces the previous one moves it on, a cancellation moves it on
     * as well, and it never moves back - a worker of an old lifecycle can therefore never
     * be mistaken for a worker of a new one. Zero means that the task was never registered.
     */
    fun generation(taskId: String): Long = synchronized(lock) {
        state.generations[taskId] ?: state.registrations[taskId]?.generation ?: 0L
    }

    /**
     * Cancels the registrations of the given tasks: they must not run any more.
     *
     * A registration is kept as the tombstone of a cancelled task - it is what tells a later
     * run-now request that the task was cancelled. The generation of every cancelled task
     * moves on, so that a worker of a cancelled registration cannot write the state of a
     * registration that comes after it. The generation never moves back, not even when the
     * task is registered again.
     */
    fun cancelRegistrations(taskIds: Collection<String>) = synchronized(lock) {
        if (taskIds.isEmpty()) return@synchronized true
        val registrations = state.registrations.mapValues { (taskId, task) ->
            if (taskId in taskIds) task.copy(cancelled = true) else task
        }
        val generations = state.generations.toMutableMap()
        taskIds.forEach { taskId ->
            val registration = state.registrations[taskId] ?: return@forEach
            generations[taskId] = (generations[taskId] ?: registration.generation) + 1L
        }
        val newState = state.copy(registrations = registrations, generations = generations)
        val written = persist(newState)
        if (!written) {
            // The platform refused to store the cancellation. It still takes effect in this
            // process - a cancellation that does not cancel is worse than one that is not
            // persisted - and the next write of the registrations carries it to the disk.
            state = newState
            encodedState = encodeState(newState)
        }
        written
    }

    /**
     * Retains the one follow-up of a task.
     *
     * The reservation is written durably: a reservation that is not on the disk is a
     * reservation that the next process does not find, and the follow-up it holds would be
     * lost. The caller learns whether the reservation is durable - a follow-up that is not
     * durable was not accepted.
     */
    fun reserveFollowUp(taskId: String, followUp: PersistedFollowUp): Boolean = synchronized(lock) {
        persist(state.copy(followUps = state.followUps + (taskId to followUp)))
    }

    /**
     * The follow-up of a task.
     *
     * The reservation stays in the store until WorkManager has taken its work: it is the
     * durable half of the handoff, and a process that dies in between finds it again.
     */
    fun followUp(taskId: String): PersistedFollowUp? = synchronized(lock) { state.followUps[taskId] }

    /**
     * Every follow-up the store knows, by the task it belongs to.
     *
     * A reservation stays in the store until WorkManager has taken its work: it is the
     * durable half of the handoff, and a process that dies in between finds it again.
     */
    fun followUps(): Map<String, PersistedFollowUp> = synchronized(lock) { state.followUps.toMap() }

    /**
     * Claims the reservation of a task for its transfer to WorkManager.
     *
     * The claim is the durable transition that says "this reservation is being handed
     * over". It is what keeps two callbacks - or a callback and the recovery of a process
     * that died - from handing the same reservation over twice: only the first claim wins.
     *
     * [takeOver] claims a reservation whose transfer was already started. Only the
     * recovery of a process that died does that - a transfer of this process is never
     * taken over.
     */
    fun claimTransfer(taskId: String, followUp: PersistedFollowUp, takeOver: Boolean = false): TransferClaim =
        synchronized(lock) {
            val current = state.followUps[taskId] ?: return@synchronized TransferClaim.REFUSED
            if (current.executionId != followUp.executionId) return@synchronized TransferClaim.REFUSED
            when {
                current.state == FollowUpState.RESERVED -> {
                    val claimed = persist(
                        state.copy(
                            followUps = state.followUps + (taskId to current.copy(state = FollowUpState.TRANSFERRING))
                        ),
                    )
                    if (claimed) TransferClaim.CLAIMED else TransferClaim.FAILED
                }
                // The transfer of this reservation was started by a process that died: the
                // recovery takes it over. A transfer of this process is never taken over.
                current.state == FollowUpState.TRANSFERRING && takeOver -> TransferClaim.CLAIMED
                else -> TransferClaim.REFUSED
            }
        }

    /**
     * Removes the reservation of a task: WorkManager has taken its work.
     *
     * The removal is the last step of the handoff, and it is durable: a process that dies
     * after it finds no reservation and no work to recover.
     */
    fun completeTransfer(taskId: String, executionId: String): Boolean = synchronized(lock) {
        val current = state.followUps[taskId] ?: return@synchronized true
        if (current.executionId != executionId) return@synchronized true
        persist(state.copy(followUps = state.followUps - taskId))
    }

    /**
     * Drops the follow-ups of the given tasks - or every pending follow-up when no task is
     * named.
     *
     * A follow-up whose registration is gone must not start; a scheduler that closes drops
     * them all, because it starts no new work any more.
     *
     * The dropped follow-ups are handed back to the caller: the execution they handed out is
     * over now, and only the caller knows the waiters that have to be released.
     */
    fun dropFollowUps(taskIds: Collection<String>? = null): List<PersistedFollowUp> = synchronized(lock) {
        val dropped = when {
            taskIds == null -> state.followUps.values.toList()
            taskIds.isEmpty() -> emptyList()
            else -> taskIds.mapNotNull { state.followUps[it] }
        }
        if (dropped.isNotEmpty()) {
            persist(
                state.copy(
                    followUps = if (taskIds == null) emptyMap() else state.followUps - taskIds.toSet()
                )
            )
        }
        dropped
    }

    /**
     * Writes everything that is still pending and stops the writer.
     *
     * The pending write of the registrations is flushed with `apply()`: it is not a
     * durable write, and it does not pretend to be one. A registration that is written
     * this way is written soon - the write that follows the last change carries it.
     */
    fun close() {
        synchronized(lock) {
            pendingWrite?.cancel(false)
            pendingWrite = null
            preferences.edit().putString(STATE_KEY, encodedState).apply()
        }
        writer.shutdownNow()
    }

    /**
     * Writes the state durably and publishes it when the platform confirms it. The lock is
     * held.
     *
     * A durable change waits until the state is on disk: the write runs on the writer
     * thread - the caller does no disk I/O - and the caller waits for its result. A
     * follow-up that is handed to WorkManager has to be durable before WorkManager knows
     * about it, or a crash in between loses it.
     *
     * **The state is published only when the write succeeded.** A write that returns false,
     * that throws or that runs into the timeout leaves the state of the moment untouched and
     * reports the failure to the caller: a transition that is not on the disk did not
     * happen, and the caller must not go on as if it had.
     *
     * The writer thread does not take the lock: it writes the encoded state of the moment,
     * which every change keeps up to date. A writer that needed the lock would deadlock
     * with the durable write, which waits for the writer while the lock is held.
     */
    private fun persist(newState: PersistedState): Boolean {
        val encoded = encodeState(newState)
        val written = runCatching {
            writer.submit<Boolean> {
                val custom = durableWrite
                val ok = if (custom != null) {
                    custom(encoded)
                } else {
                    preferences.edit().putString(STATE_KEY, encoded).commit()
                }
                // The state that is on disk is the state that every write carries from now
                // on: the coalesced write of the registrations must never put an older
                // snapshot on the disk than the one that was written durably.
                if (ok) encodedState = encoded
                ok
            }.get(DURABLE_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrElse { cause ->
            Logger.w(LogTags.SCHEDULER, "The reservations could not be written: " + cause.message)
            false
        }
        if (!written) {
            Logger.w(LogTags.SCHEDULER, "The reservations could not be written to disk")
            return false
        }
        state = newState
        encodedState = encoded
        return true
    }

    companion object {
        /** How long the registrations wait for the last change before they are written. */
        private const val WRITE_DELAY_MS = 250L

        /** How long a durable write waits for the writer thread. */
        private const val DURABLE_WRITE_TIMEOUT_MS = 5_000L
    }
}
