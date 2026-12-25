@file:OptIn(InternalKmpWorkManagerApi::class)

package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi

/**
 * The narrow seam between the JVM backend's **scheduling drivers** and its **execution policy**.
 *
 * The in-process backend ([JvmBackend]) and the durable backend
 * (`dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend`) schedule work in completely
 * different ways: the first one owns a coroutine per task, the second one owns a row in a
 * persistent scheduler table. What both of them must do *identically* is the part that runs a
 * worker: the retry decision, the backoff, the chain orchestration, the deadline check and the
 * per-step retry.
 *
 * This interface is the boundary between the two halves. It is deliberately small:
 *
 * - **register/reschedule** - arm a work item under its id, honouring the existing-work policy;
 * - **cancel** - remove a work item by id, by tag, by worker key, or all of them;
 * - **due-state/diagnostics** - what is registered, what is due;
 * - **close** - release the driver's own resources. Persisted work is never deleted by a close.
 *
 * It is **not** a public extension point: the types are marked
 * [InternalKmpWorkManagerApi], they are excluded from the published API dump, and no third party
 * is expected to implement it. The contract exists so that the two drivers of this library - and
 * their conformance tests - share one definition.
 */
@InternalKmpWorkManagerApi
interface JvmSchedulingDriver {

    /**
     * Registers or re-arms [plan] under its id.
     *
     * The existing-work policy of the plan decides what happens to an already registered work
     * item: `KEEP` keeps it (including its next-run time), `REPLACE` swaps it for the new one,
 * `UPDATE` changes the payload without touching the schedule.
     *
     * Returns false when the driver refused the registration - it is closed, or its scope died.
     * A receipt for work that will never run would be a lie, so the caller has to be able to
     * tell the two apart.
     */
    fun register(plan: JvmTaskPlan): Boolean

    /** Cancels the work registered under [id]. Returns false when nothing was registered. */
    fun cancel(id: String): Boolean

    /** Cancels every work item this driver owns. Returns how many were cancelled. */
    fun cancelAll(): Int

    /** Cancels the work items carrying [tag]. Returns how many were cancelled. */
    fun cancelByTag(tag: String): Int

    /** Cancels the work items running [workerKey]. Returns how many were cancelled. */
    fun cancelByWorkerKey(workerKey: String): Int

    /**
     * The work that is due at [nowEpochMillis].
     *
     * A driver that triggers itself - the in-process timer - returns an empty list: it knows its
     * own due work without anybody asking. A driver that polls a persistent store returns the
     * work whose due time has passed, so that a caller can inspect what the store holds.
     */
    fun dueWork(nowEpochMillis: Long): List<JvmWorkDescription>

    /** The state of the driver, for a diagnostic report. */
    fun diagnostics(): JvmDriverDiagnostics

    /**
     * Releases the resources this driver owns.
     *
     * A close never deletes persisted work: an explicit cancel operation removes that.
     */
    suspend fun close()
}

/**
 * One decoded, immutable description of a unit of work.
 *
 * This is the runtime counterpart of the persisted payload: a driver hands it to the shared
 * execution policy, and it never carries a coroutine, a scope, a closure or a live worker.
 */
@InternalKmpWorkManagerApi
data class JvmWorkDescription(
    /** The stable work id. One id is one registration. */
    val workId: String,
    /** The worker key the runtime resolves the worker by. */
    val workerKey: String,
    /** The opaque worker input, exactly as the caller provided it. */
    val inputJson: String? = null,
    /** The 0-based attempt number. The backend owns the attempt counter. */
    val attempt: Int = 0,
    /** When the work is due, in epoch millis. */
    val dueAtEpochMillis: Long? = null,
    /** The tags of the work item, used for group cancellation. */
    val tags: Set<String> = emptySet(),
    /**
     * Whether the work may be started again from the beginning after an interrupted execution.
     *
     * Non-idempotent work is never replayed blindly after a process death: it is reported as
     * interrupted instead.
     */
    val isIdempotent: Boolean = true,
    /** The chain steps, when the work item is a chain. Empty for a single task. */
    val chainSteps: List<List<JvmChainStep>> = emptyList()
)

/** What a driver can report about itself. */
@InternalKmpWorkManagerApi
data class JvmDriverDiagnostics(
    /** The name of the driver, for a diagnostic report. */
    val driverName: String,
    /** How many work items the driver has registered. */
    val registeredWorkCount: Int,
    /** How many of them are due right now. */
    val dueWorkCount: Int = 0
)
