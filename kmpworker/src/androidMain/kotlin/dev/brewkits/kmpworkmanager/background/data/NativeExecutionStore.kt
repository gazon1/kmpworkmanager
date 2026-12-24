package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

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
 */
internal class NativeExecutionStore(
    context: Context,
    private val lock: Any
) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private var state: PersistedState = readState()

    /** The write of the registrations that is waiting for the last change to settle. */
    private var pendingWrite: ScheduledFuture<*>? = null

    private val writer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "kmp-execution-store").apply { isDaemon = true }
    }

    /** Remembers a registered task so that a run-now request can execute it again. */
    fun register(taskId: String, task: RegisteredTask) {
        synchronized(lock) {
            // The generation that was issued for the task never moves back: a registration
            // that is older than the last issued generation belongs to a lifecycle that is
            // over.
            val issued = maxOf(state.generations[taskId] ?: 0L, task.generation)
            state = state.copy(
                registrations = state.registrations + (taskId to task.toPersisted()),
                generations = state.generations + (taskId to issued)
            )
            pendingWrite?.cancel(false)
            pendingWrite = writer.schedule(
                { writeSafely() },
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
        if (taskIds.isEmpty()) return@synchronized
        val registrations = state.registrations.mapValues { (taskId, task) ->
            if (taskId in taskIds) task.copy(cancelled = true) else task
        }
        val generations = state.generations.toMutableMap()
        taskIds.forEach { taskId ->
            val registration = state.registrations[taskId] ?: return@forEach
            generations[taskId] = (generations[taskId] ?: registration.generation) + 1L
        }
        state = state.copy(registrations = registrations, generations = generations)
        writeCurrent()
    }

    /** Retains the one follow-up of a task. */
    fun reserveFollowUp(taskId: String, followUp: PersistedFollowUp) = synchronized(lock) {
            state = state.copy(followUps = state.followUps + (taskId to followUp))
            writeCurrent()
    }

    /**
     * The follow-up of a task.
     *
     * With [take] the follow-up is removed from the store and handed to the caller; without
     * it the follow-up stays reserved and the caller only looks at it.
     */
    fun followUp(taskId: String, take: Boolean = false): PersistedFollowUp? {
        return synchronized(lock) {
            val found = state.followUps[taskId] ?: return@synchronized null
            if (take) {
                state = state.copy(followUps = state.followUps - taskId)
                writeCurrent()
            }
            found
        }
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
            state = state.copy(
                followUps = if (taskIds == null) emptyMap() else state.followUps - taskIds.toSet()
            )
            writeCurrent()
        }
        dropped
    }

    /** Writes everything that is still pending and stops the writer. */
    fun close() {
        synchronized(lock) {
            pendingWrite?.cancel(false)
            pendingWrite = null
            writeCurrent()
        }
        writer.shutdownNow()
    }

    private fun writeSafely() {
        synchronized(lock) {
            pendingWrite = null
            writeCurrent()
        }
    }

    /**
     * Writes the state of the moment. The lock is held: the state that is written is the
     * state that was changed, and the writes land in the order of the changes.
     */
    private fun writeCurrent() {
        preferences.edit().putString(STATE_KEY, json.encodeToString(PersistedState.serializer(), state)).apply()
    }

    private fun readState(): PersistedState {
        val raw = preferences.getString(STATE_KEY, null) ?: return PersistedState()
        return runCatching { json.decodeFromString<PersistedState>(raw) }.getOrElse { cause ->
            Logger.w(LogTags.SCHEDULER, "The stored reservations are unreadable: " + cause.message)
            PersistedState()
        }
    }

    companion object {
        private const val PREFERENCES = "kmp_execution_slots"
        private const val STATE_KEY = "state"

        /** How long the registrations wait for the last change before they are written. */
        private const val WRITE_DELAY_MS = 250L
    }
}
