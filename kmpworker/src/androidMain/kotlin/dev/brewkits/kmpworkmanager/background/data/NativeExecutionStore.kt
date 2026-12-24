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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
    val stored = preferences.all
    if (STATE_KEY !in stored) return PersistedState()

    return try {
        val raw = requireNotNull(stored[STATE_KEY] as? String) { "Expected a JSON string" }
        stateJson.decodeFromString<PersistedState>(raw)
    } catch (cause: IllegalArgumentException) {
        val message = "Could not restore Android execution state from $PREFERENCES/$STATE_KEY"
        val failure = IllegalStateException(message, cause)
        runCatching { Logger.w(LogTags.SCHEDULER, message) }.onFailure(failure::addSuppressed)
        throw failure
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
 * State changes enter the transition lock before reading their base snapshot. The owner
 * waits for the writer outside the state lock and publishes the result before releasing
 * the transition lock. Readers can inspect the last published state during that wait.
 *
 * **The follow-ups are written durably.** A follow-up is rare, and a process death loses
 * it: the write that reserves it, the write that hands it over to WorkManager and the
 * write that removes it after WorkManager has taken the work all wait until the state is
 * on disk. The write itself runs on the writer thread - the caller does no disk I/O - and
 * the caller waits for its result. The registrations keep their coalesced write: a task
 * that is enqueued in a loop must not pay for a disk write every time.
 *
 * **The result comes from the completed write.** A diagnostic timeout warns about a slow
 * commit. The caller retains the transition and waits for its result, even if interrupted, because
 * the writer can still commit the transition. A false result or exception leaves the
 * published snapshot intact.
 */
@Suppress("TooManyFunctions") // Keep the persisted transitions and their writer in one store.
internal class NativeExecutionStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val transitionLock = ReentrantLock(true)
    private val stateLock = Any()

    private var state: PersistedState = readState(preferences)

    /** The writer takes a snapshot of this value under the state lock before calling apply(). */
    private var encodedState: String = encodeState(state)

    /** The sole commit in flight, from submission through publication of its result. */
    private var pendingCommit: Future<Boolean>? = null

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

    /** Acquire outside the coordinator and state locks. Callers can group a decision and its writes. */
    internal inline fun <T> inTransition(block: () -> T): T = transitionLock.withLock(block)

    private fun snapshot(): PersistedState = synchronized(stateLock) { state }

    /** Registers a task, returning the follow-up removed by replacement or null on failure. */
    fun register(taskId: String, task: RegisteredTask): List<PersistedFollowUp>? = inTransition {
        if (writer.isShutdown) return@inTransition null
        val current = snapshot()
        val previous = generation(taskId)
        val issued = maxOf(previous, task.generation)
        val replaces = issued > previous
        val blocked = isBlocked(taskId)
        if (!replaces && blocked) return@inTransition null
        val newState = current.copy(
            registrations = current.registrations + (taskId to task.toPersisted()),
            generations = current.generations + (taskId to issued)
        )
        if (replaces && (taskId in current.followUps || blocked)) {
            return@inTransition persistRemoval(newState.copy(followUps = current.followUps - taskId), setOf(taskId))
        }
        val encoded = encodeState(newState)
        synchronized(stateLock) {
            state = newState
            encodedState = encoded
            scheduleRegistrationWrite()
        }
        emptyList()
    }

    private fun scheduleRegistrationWrite() {
        pendingWrite?.cancel(false)
        pendingWrite = writer.schedule(::writePublishedState, WRITE_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun writePublishedState() {
        val encoded = synchronized(stateLock) { encodedState }
        preferences.edit().putString(STATE_KEY, encoded).apply()
    }

    /** Confirms the published snapshot before a handoff that otherwise needs no new commit. */
    fun confirmSnapshot(): Boolean = inTransition {
        val unconfirmed = synchronized(stateLock) { state.takeIf { snapshotNeedsConfirmation } }
        unconfirmed == null || persist(unconfirmed)
    }

    fun isBlocked(taskId: String): Boolean = synchronized(stateLock) { taskId in blockedTasks }

    /** Every registration this process knows. */
    fun registrations(): Map<String, RegisteredTask> =
        snapshot().registrations.mapValues { it.value.toRegisteredTask() }

    /** The registration of a task, if this process knows it. */
    fun registration(taskId: String): RegisteredTask? = snapshot().registrations[taskId]?.toRegisteredTask()

    /**
     * The generation that was issued last for a task.
     *
     * The generation is the identity of the lifecycle of a registration: every
     * registration that replaces the previous one moves it on, a cancellation moves it on
     * as well, and it never moves back - a worker of an old lifecycle can therefore never
     * be mistaken for a worker of a new one. Zero means that the task was never registered.
     */
    fun generation(taskId: String): Long {
        val current = snapshot()
        return current.generations[taskId] ?: current.registrations[taskId]?.generation ?: 0L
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
    fun cancelRegistrations(taskIds: Collection<String>): List<PersistedFollowUp>? = inTransition {
        val ids = taskIds.toSet()
        if (ids.isEmpty()) return@inTransition emptyList()
        val current = snapshot()
        val registrations = current.registrations.mapValues { (taskId, task) ->
            if (taskId in ids) task.copy(cancelled = true) else task
        }
        val generations = current.generations.toMutableMap()
        ids.forEach { taskId ->
            val registration = current.registrations[taskId] ?: return@forEach
            if (!registration.cancelled) {
                generations[taskId] = (generations[taskId] ?: registration.generation) + 1L
            }
        }
        persistRemoval(
            current.copy(registrations = registrations, generations = generations, followUps = current.followUps - ids),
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
    fun reserveFollowUp(taskId: String, followUp: PersistedFollowUp): Boolean = inTransition {
        val current = snapshot()
        !isBlocked(taskId) && persist(current.copy(followUps = current.followUps + (taskId to followUp)))
    }

    /**
     * The follow-up of a task.
     *
     * The reservation stays in the store until WorkManager has taken its work: it is the
     * durable half of the handoff, and a process that dies in between finds it again.
     */
    fun followUp(taskId: String): PersistedFollowUp? = snapshot().followUps[taskId]

    /**
     * Every follow-up the store knows, by the task it belongs to.
     *
     * A reservation stays in the store until WorkManager has taken its work: it is the
     * durable half of the handoff, and a process that dies in between finds it again.
     */
    fun followUps(): Map<String, PersistedFollowUp> = snapshot().followUps.toMap()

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
        inTransition {
            if (isBlocked(taskId)) return@inTransition TransferClaim.REFUSED
            val base = snapshot()
            val current = base.followUps[taskId] ?: return@inTransition TransferClaim.REFUSED
            if (current.executionId != followUp.executionId) return@inTransition TransferClaim.REFUSED
            when {
                current.state == FollowUpState.RESERVED -> {
                    val claimed = persist(
                        base.copy(
                            followUps = base.followUps + (taskId to current.copy(state = FollowUpState.TRANSFERRING))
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
    fun completeTransfer(taskId: String, executionId: String): Boolean = inTransition {
        val base = snapshot()
        val current = base.followUps[taskId] ?: return@inTransition true
        if (current.executionId != executionId) return@inTransition true
        !isBlocked(taskId) && persist(base.copy(followUps = base.followUps - taskId))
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
    ): List<PersistedFollowUp>? = inTransition {
        val current = snapshot()
        val ids = current.followUps.filter { (taskId, followUp) ->
            (taskIds == null || taskId in taskIds) && (executionId == null || followUp.executionId == executionId)
        }.keys
        if (ids.isEmpty()) return@inTransition emptyList()
        persistRemoval(current.copy(followUps = current.followUps - ids), ids)
    }

    private fun persistRemoval(newState: PersistedState, taskIds: Set<String>): List<PersistedFollowUp>? {
        val removed = taskIds.mapNotNull(snapshot().followUps::get)
        return if (persist(newState, taskIds)) removed else null
    }

    /**
     * Writes everything that is still pending and stops the writer.
     *
     * The pending write of the registrations is flushed with `apply()`: it is not a
     * durable write, and it does not pretend to be one. A registration that is written
     * this way is written soon - the write that follows the last change carries it.
     */
    fun close() {
        val flush = inTransition {
            synchronized(stateLock) {
                if (writer.isShutdown) return
                pendingWrite?.cancel(false)
                pendingWrite = null
                writer.submit(::writePublishedState).also { writer.shutdown() }
            }
        }
        runCatching { flush.get(DURABLE_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.onFailure { cause ->
            if (cause is InterruptedException) Thread.currentThread().interrupt()
            Logger.w(LogTags.SCHEDULER, "The registrations could not be flushed: " + cause.message)
        }
    }

    /**
     * Called by the transition owner. The writer shares the state lock for reading the
     * coalesced snapshot, so I/O and waiting for its result both happen outside that lock.
     */
    private fun persist(newState: PersistedState, removedTasks: Set<String> = emptySet()): Boolean {
        val encoded = encodeState(newState)
        val write = synchronized(stateLock) {
            if (writer.isShutdown) return false
            check(pendingCommit == null)
            // Any coalesced write already running finishes ahead of this commit on the writer.
            pendingWrite?.cancel(false)
            pendingWrite = null
            writer.submit<Boolean> {
                durableWrite?.invoke(encoded) ?: preferences.edit().putString(STATE_KEY, encoded).commit()
            }.also { pendingCommit = it }
        }
        val written = try {
            waitForCommit(write)
        } catch (cause: ExecutionException) {
            Logger.w(LogTags.SCHEDULER, "The reservations could not be written: " + cause.cause?.message)
            false
        }
        synchronized(stateLock) {
            check(pendingCommit === write)
            if (written) {
                state = newState
                encodedState = encoded
                snapshotNeedsConfirmation = false
                blockedTasks -= removedTasks
            } else {
                snapshotNeedsConfirmation = true
                blockedTasks += removedTasks
                scheduleRegistrationWrite()
            }
            pendingCommit = null
        }
        if (!written) Logger.w(LogTags.SCHEDULER, "The reservations could not be written to disk")
        return written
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
