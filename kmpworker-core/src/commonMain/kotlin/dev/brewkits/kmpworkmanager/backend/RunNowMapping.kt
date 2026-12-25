package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowRejection

/**
 * Maps the answer of the backend SPI to the public run-now outcome.
 *
 * The mapping lives in Core so that every facade - the Android one and the JVM one - reports
 * the same thing for the same backend answer. A backend that does not implement immediate
 * execution is an error the caller has to see ([UnsupportedBackendCapabilityException]), and
 * a backend that failed is an error too ([BackendResult.Failure]); everything else is a
 * documented outcome the caller can branch on.
 */
fun BackendResult<RunNowReceipt>.toRunNowOutcome(): RunNowOutcome = when (this) {
    is BackendResult.Success -> when (value.disposition) {
        RunNowDisposition.STARTED -> RunNowOutcome.Started(
            requireNotNull(value.executionId) {
                "A started run-now must name the execution it started"
            }
        )
        RunNowDisposition.COALESCED -> RunNowOutcome.Coalesced(value.executionId)
        RunNowDisposition.QUEUED -> RunNowOutcome.Queued(value.executionId)
    }

    is BackendResult.Rejected -> when (reason) {
        // No task of that name is registered: the caller asked for work that does not exist.
        RejectionReason.UNKNOWN_TASK -> RunNowOutcome.UnknownTask
        else -> RunNowOutcome.Rejected(reason.toRunNowRejection(), message)
    }

    is BackendResult.Unsupported -> throw UnsupportedBackendCapabilityException(capability, message)
    is BackendResult.Failure -> throw cause
}

/**
 * The public vocabulary of a refused run-now request.
 *
 * The SPI reasons are finer-grained than the public ones, so a few of them collapse into
 * [RunNowRejection.UNSUPPORTED]: the platform refused to start the work (OS policy, quota,
 * no storage). The caller learns that the request did not start anything - the exact reason
 * stays in the log of the backend.
 */
fun RejectionReason.toRunNowRejection(): RunNowRejection = when (this) {
    RejectionReason.INVALID_REQUEST -> RunNowRejection.INVALID_REQUEST
    RejectionReason.DEADLINE_ALREADY_PASSED -> RunNowRejection.DEADLINE_ALREADY_PASSED
    RejectionReason.BACKEND_NOT_READY -> RunNowRejection.BACKEND_CLOSED
    RejectionReason.OS_POLICY,
    RejectionReason.QUOTA,
    RejectionReason.STORAGE_UNAVAILABLE -> RunNowRejection.UNSUPPORTED
    RejectionReason.UNKNOWN_TASK,
    RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING -> RunNowRejection.INVALID_REQUEST
}
