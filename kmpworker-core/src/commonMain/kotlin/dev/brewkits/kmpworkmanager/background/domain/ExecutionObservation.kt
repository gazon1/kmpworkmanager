package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.serialization.json.JsonObject

/**
 * A stable, opaque identity of **one logical execution** of a task.
 *
 * A task identity and an execution identity are different things:
 *
 * - a *task id* names a registration - a schedule, a work definition;
 * - one task runs many times (a periodic task runs forever, a task is retried, a caller
 *   asks for an immediate run), and every one of those runs is its own **execution**.
 *
 * Reading "the current state of the task" or "the latest history record" therefore
 * answers a different question than "how did *my* request end?": a later execution can
 * overtake the record a caller is about to read. [ExecutionId] names the execution a caller
 * actually cares about, so the outcome it observes belongs to the request it made.
 *
 * The value is opaque: a caller compares it, hands it back to `awaitExecution` and stores
 * it, but it does not parse it. Backends choose their own format - a UUID on the JVM, a
 * WorkManager request id on Android - and the only guarantee is that the same execution
 * always carries the same id.
 */
@JvmInline
value class ExecutionId(val value: String) {
    init {
        require(value.isNotBlank()) { "An execution id must not be blank" }
    }

    override fun toString(): String = value
}

/**
 * The terminal outcome of one execution.
 *
 * The outcome is *terminal*: an execution ends exactly once, and the outcome that is
 * reported for it never changes afterwards. A caller that observes [Unknown] learns that
 * the outcome is not available any more - it was never produced, or it has already been
 * pruned from the backend's retention window. It does **not** mean that the execution is
 * still running: a running execution is awaited, not reported as unknown.
 */
sealed interface ExecutionOutcome {
    /** The worker finished successfully. */
    data class Succeeded(
        /** The message the worker reported, if it reported one. */
        val message: String? = null,
        /** The structured output of the worker, if it produced any. */
        val outputData: JsonObject? = null
    ) : ExecutionOutcome

    /**
     * The worker failed and will not be retried any more.
     *
     * @property message The failure message, if the backend has one.
     * @property cause The original throwable, when the failure happened in-process and the
     *   backend kept it. It is `null` for a failure that crossed a process boundary - the
     *   message is then the only thing that survived.
     */
    data class Failed(
        val message: String? = null,
        val cause: Throwable? = null
    ) : ExecutionOutcome

    /** The execution was cancelled before it could finish. */
    data object Cancelled : ExecutionOutcome

    /**
     * The execution did not run: its deadline had passed when it was about to start.
     *
     * A skip is not a failure - the work was never attempted, so there is nothing to retry.
     */
    data class Skipped(val reason: String? = null) : ExecutionOutcome

    /**
     * The execution was abandoned: it could not be completed and will not be retried.
     *
     * Used by backends that distinguish "the work gave up" from "the work failed" - for
     * example a chain whose non-idempotent steps forbid another attempt.
     */
    data object Abandoned : ExecutionOutcome

    /**
     * The outcome is not (or no longer) known.
     *
     * The execution id was never issued by this backend, or its outcome has already been
     * pruned from the backend's retention window. The caller gets a defined answer
     * instead of waiting for an outcome that will never arrive.
     */
    data object Unknown : ExecutionOutcome
}

/**
 * What a run-now request did.
 *
 * A run-now request never promises that the work is *done* when it returns - it says what
 * became of the request. Completion is observed through `awaitExecution`.
 */
sealed interface RunNowOutcome {
    /**
     * The request started an execution.
     *
     * @property executionId The identity of the execution that was started. Awaiting it
     *   yields the outcome of *this* request.
     */
    data class Started(val executionId: ExecutionId) : RunNowOutcome

    /**
     * The request was coalesced into an execution that already exists.
     *
     * An immediate run of the task had already been requested: it is either waiting to start
     * or already running. The execution named here satisfies both requests - a request that
     * arrives while an immediate execution runs does not start a second one.
     *
     * @property executionId The identity of the execution that satisfies the request, when
     *   the backend knows it. It is `null` when the backend coalesced the request but cannot
     *   name the execution - the request is satisfied all the same.
     */
    data class Coalesced(val executionId: ExecutionId? = null) : RunNowOutcome

    /**
     * The request reserved or joined the one pending follow-up of the task.
     *
     * A *scheduled* execution of the task was in flight, so the request could not start a
     * second one. The follow-up starts as soon as the running execution has physically
     * exited, and it never runs next to it.
     *
     * @property executionId The identity that the follow-up will carry, when the backend
     *   already knows it.
     */
    data class Queued(val executionId: ExecutionId? = null) : RunNowOutcome

    /** No task is registered under the requested id. */
    data object UnknownTask : RunNowOutcome

    /** The request was refused. */
    data class Rejected(
        val reason: RunNowRejection,
        val message: String? = null
    ) : RunNowOutcome
}

/** Why a run-now request was refused. */
enum class RunNowRejection {
    /** The backend does not implement immediate execution. */
    UNSUPPORTED,

    /** The runtime or the backend is closed; it starts no new work. */
    BACKEND_CLOSED,

    /** The deadline of the task has passed; the work is stale and must not start. */
    DEADLINE_ALREADY_PASSED,

    /** The id names a chain, not a standalone task. */
    CHAIN_ID,

    /** The request itself was not usable - a blank id, for example. */
    INVALID_REQUEST
}
