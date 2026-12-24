package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import android.content.SharedPreferences
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
 * **Only the caller publishes a durable change.** It holds the lock while it waits for
 * the writer. The writer serializes disk operations and reads the latest published snapshot
 * for coalesced writes.
 *
 * **The follow-ups are written durably.** A follow-up is rare, and a process death loses
 * it: the write that reserves it, the write that hands it over to WorkManager and the
 * write that removes it after WorkManager has taken the work all wait until the state is
 * on disk. The write itself runs on the writer thread - the caller does no disk I/O - and
 * the caller waits for its result. The registrations keep their coalesced write: a task
 * that is enqueued in a loop must not pay for a disk write every time.
 *
 * **The result comes from the completed write.** A diagnostic timeout warns about a slow
 * commit. The caller keeps the lock and waits for its result, even if interrupted, because
 * the writer can still commit the transition. A false result or exception leaves the
 * published snapshot intact.
 */
@Suppress("TooManyFunctions") // Keep the state transitions and their writer under one lock.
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
     * with it. Only callers holding the lock can publish a new string.
     */
    @Volatile
    private var encodedState: String = encodeState(state)

    /** The write of the registrations that is waiting for the last change to settle. */
    private var pendingWrite: ScheduledFuture<*>? = null

    /** A failed commit can still have updated the SharedPreferences cache. */
    private var snapshotNeedsConfirmation = false

    /** Tasks whose destructive transition still needs to be written. Guarded by the lock. */
    private val blockedTasks = mutableSetOf<String>()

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

    /** Lets tests observe the wait and expire its diagnostic deadline at a controlled barrier. */
    internal var awaitDurableWrite: (Future<Boolean>, Long?) -> Boolean = { write, timeoutMs ->
        if (timeoutMs == null) write.get() else write.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Registers a task, returning the follow-up removed by replacement or null on failure. */
    fun register(taskId: String, task: RegisteredTask): List<PersistedFollowUp>? = synchronized(lock) {
        val previous = generation(taskId)
        val issued = maxOf(previous, task.generation)
        val replaces = issued > previous
        if (!replaces && taskId in blockedTasks) return@synchronized null
        val newState = state.copy(
            registrations = state.registrations + (taskId to task.toPersisted()),
            generations = state.generations + (taskId to issued)
        )
        if (replaces && (taskId in state.followUps || taskId in blockedTasks)) {
            return@synchronized persistRemoval(newState.copy(followUps = state.followUps - taskId), setOf(taskId))
        }
        state = newState
        encodedState = encodeState(newState)
        scheduleRegistrationWrite()
        emptyList()
    }

    private fun scheduleRegistrationWrite() {
        pendingWrite?.cancel(false)
        pendingWrite = writer.schedule(::writePublishedState, WRITE_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun writePublishedState() {
        preferences.edit().putString(STATE_KEY, encodedState).apply()
    }

    /** Confirms the published snapshot before a handoff that otherwise needs no new commit. */
    fun confirmSnapshot(): Boolean = synchronized(lock) {
        !snapshotNeedsConfirmation || persist(state)
    }

    fun isBlocked(taskId: String): Boolean = synchronized(lock) { taskId in blockedTasks }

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
    fun cancelRegistrations(taskIds: Collection<String>): List<PersistedFollowUp>? = synchronized(lock) {
        val ids = taskIds.toSet()
        if (ids.isEmpty()) return@synchronized emptyList()
        val registrations = state.registrations.mapValues { (taskId, task) ->
            if (taskId in ids) task.copy(cancelled = true) else task
        }
        val generations = state.generations.toMutableMap()
        ids.forEach { taskId ->
            val registration = state.registrations[taskId] ?: return@forEach
            if (!registration.cancelled) {
                generations[taskId] = (generations[taskId] ?: registration.generation) + 1L
            }
        }
        persistRemoval(
            state.copy(registrations = registrations, generations = generations, followUps = state.followUps - ids),
            ids
        )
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
        taskId !in blockedTasks && persist(state.copy(followUps = state.followUps + (taskId to followUp)))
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
            if (taskId in blockedTasks) return@synchronized TransferClaim.REFUSED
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
                current.state == FollowUpState.TRANSFERRING && takeOver ->
                    if (confirmSnapshot()) TransferClaim.CLAIMED else TransferClaim.FAILED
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
        taskId !in blockedTasks && persist(state.copy(followUps = state.followUps - taskId))
    }

    /**
     * Drops the follow-ups of the given tasks - or every pending follow-up when no task is
     * named.
     *
     * A follow-up whose registration is gone must not start; a scheduler that closes drops
     * them all, because it starts no new work any more.
     *
     * Returns the confirmed removals, or null on failure. A callback can restrict the
     * removal to the execution it observed before releasing the lock.
     */
    fun dropFollowUps(
        taskIds: Collection<String>? = null,
        executionId: String? = null
    ): List<PersistedFollowUp>? = synchronized(lock) {
        val ids = state.followUps.filter { (taskId, followUp) ->
            (taskIds == null || taskId in taskIds) && (executionId == null || followUp.executionId == executionId)
        }.keys
        if (ids.isEmpty()) return@synchronized emptyList()
        persistRemoval(state.copy(followUps = state.followUps - ids), ids)
    }

    private fun persistRemoval(newState: PersistedState, taskIds: Set<String>): List<PersistedFollowUp>? {
        val removed = taskIds.mapNotNull(state.followUps::get)
        if (!persist(newState)) {
            blockedTasks += taskIds
            return null
        }
        blockedTasks -= taskIds
        return removed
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
            if (writer.isShutdown) return
            pendingWrite?.cancel(false)
            pendingWrite = null
            val flush = writer.submit(::writePublishedState)
            writer.shutdown()
            runCatching { flush.get(DURABLE_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.onFailure { cause ->
                if (cause is InterruptedException) Thread.currentThread().interrupt()
                Logger.w(LogTags.SCHEDULER, "The registrations could not be flushed: " + cause.message)
            }
        }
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
     * The writer thread does not take the lock: it writes the encoded state of the moment,
     * which every change keeps up to date. A writer that needed the lock would deadlock
     * with the durable write, which waits for the writer while the lock is held.
     */
    private fun persist(newState: PersistedState): Boolean {
        if (writer.isShutdown) return false
        // A queued coalesced write could otherwise run between commit and publication.
        // A coalesced write already in progress finishes before the durable write starts.
        pendingWrite?.cancel(false)
        pendingWrite = null
        val encoded = encodeState(newState)
        val write = writer.submit<Boolean> {
            durableWrite?.invoke(encoded) ?: preferences.edit().putString(STATE_KEY, encoded).commit()
        }
        val written = try {
            waitForCommit(write)
        } catch (cause: ExecutionException) {
            Logger.w(LogTags.SCHEDULER, "The reservations could not be written: " + cause.cause?.message)
            false
        }
        if (!written) {
            snapshotNeedsConfirmation = true
            // The published registrations may still need their coalesced write.
            scheduleRegistrationWrite()
            Logger.w(LogTags.SCHEDULER, "The reservations could not be written to disk")
            return false
        }
        state = newState
        encodedState = encoded
        snapshotNeedsConfirmation = false
        return true
    }

    private fun waitForCommit(write: Future<Boolean>): Boolean {
        var timeoutMs: Long? = DURABLE_WRITE_TIMEOUT_MS
        var interrupted = false
        try {
            while (true) {
                try {
                    return awaitDurableWrite(write, timeoutMs)
                } catch (_: TimeoutException) {
                    Logger.w(LogTags.SCHEDULER, "The reservation write is slow, waiting for the commit to finish")
                } catch (_: InterruptedException) {
                    interrupted = true
                }
                timeoutMs = null
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    companion object {
        /** How long the registrations wait for the last change before they are written. */
        private const val WRITE_DELAY_MS = 250L

        /** When to report a slow durable write, and how long to wait for a registration flush on close. */
        private const val DURABLE_WRITE_TIMEOUT_MS = 5_000L
    }
}
