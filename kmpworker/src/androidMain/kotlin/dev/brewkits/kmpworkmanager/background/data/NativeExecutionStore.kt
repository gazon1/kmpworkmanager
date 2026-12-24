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
            state = state.copy(registrations = state.registrations + (taskId to task.toPersisted()))
            pendingWrite?.cancel(false)
            pendingWrite = writer.schedule(
                { writeSafely() },
                WRITE_DELAY_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /** Forgets a task that is not registered any more. */
    fun unregister(taskId: String) = synchronized(lock) {
            state = state.copy(registrations = state.registrations - taskId)
            writeCurrent()
    }

    /** The registration of a task, if this process knows it. */
    fun registration(taskId: String): RegisteredTask? = synchronized(lock) {
        state.registrations[taskId]?.toRegisteredTask()
    }

    /**
     * The generation of the registration of a task.
     *
     * The generation is the identity of a registration: every registration that replaces
     * the previous one moves it on, and a pending follow-up belongs to the generation that
     * reserved it. Zero means that the task is not registered at all.
     */
    fun generation(taskId: String): Long = synchronized(lock) {
        state.registrations[taskId]?.generation ?: 0L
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
     * Drops the follow-up of a task - or every pending follow-up when no task is named.
     *
     * A follow-up whose registration is gone must not start; a scheduler that closes drops
     * them all, because it starts no new work any more.
     *
     * The dropped follow-ups are handed back to the caller: the execution they handed out is
     * over now, and only the caller knows the waiters that have to be released.
     */
    fun dropFollowUps(taskId: String? = null): List<PersistedFollowUp> = synchronized(lock) {
        val dropped = when {
            taskId == null -> state.followUps.values.toList()
            taskId in state.followUps -> listOf(state.followUps.getValue(taskId))
            else -> emptyList()
        }
        if (dropped.isNotEmpty()) {
            state = state.copy(
                followUps = if (taskId == null) emptyMap() else state.followUps - taskId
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
