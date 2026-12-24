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
 * The write itself never happens under the lock: a slow disk must not hold up the callers.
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
    fun unregister(taskId: String) {
        val snapshot = synchronized(lock) {
            state = state.copy(registrations = state.registrations - taskId)
            state
        }
        write(snapshot)
    }

    /** The registration of a task, if this process knows it. */
    fun registration(taskId: String): RegisteredTask? = synchronized(lock) {
        state.registrations[taskId]?.toRegisteredTask()
    }

    /** Retains the one follow-up of a task. */
    fun reserveFollowUp(taskId: String, followUp: PersistedFollowUp) {
        val snapshot = synchronized(lock) {
            state = state.copy(followUps = state.followUps + (taskId to followUp))
            state
        }
        write(snapshot)
    }

    /**
     * The follow-up of a task.
     *
     * With [take] the follow-up is removed from the store and handed to the caller; without
     * it the follow-up stays reserved and the caller only looks at it.
     */
    fun followUp(taskId: String, take: Boolean = false): PersistedFollowUp? {
        val reserved = synchronized(lock) {
            val found = state.followUps[taskId] ?: return@synchronized null
            if (take) state = state.copy(followUps = state.followUps - taskId)
            found
        } ?: return null
        if (take) write(synchronized(lock) { state })
        return reserved
    }

    /**
     * Drops the follow-up of a task - or every pending follow-up when no task is named.
     *
     * A follow-up whose registration is gone must not start; a scheduler that closes drops
     * them all, because it starts no new work any more.
     */
    fun dropFollowUps(taskId: String? = null) {
        val snapshot = synchronized(lock) {
            if (taskId == null) {
                state = state.copy(followUps = emptyMap())
            } else if (taskId in state.followUps) {
                state = state.copy(followUps = state.followUps - taskId)
            } else {
                return@synchronized null
            }
            state
        } ?: return
        write(snapshot)
    }

    /** Writes everything that is still pending and stops the writer. */
    fun close() {
        val snapshot = synchronized(lock) {
            pendingWrite?.cancel(false)
            pendingWrite = null
            state
        }
        write(snapshot)
        writer.shutdownNow()
    }

    private fun writeSafely() {
        val snapshot = synchronized(lock) {
            pendingWrite = null
            state
        }
        write(snapshot)
    }

    private fun write(snapshot: PersistedState) {
        preferences.edit().putString(STATE_KEY, json.encodeToString(PersistedState.serializer(), snapshot)).apply()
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
