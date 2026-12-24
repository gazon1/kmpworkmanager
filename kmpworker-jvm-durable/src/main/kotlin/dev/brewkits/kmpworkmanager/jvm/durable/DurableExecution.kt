
package dev.brewkits.kmpworkmanager.jvm.durable

import com.github.kagkarlsson.scheduler.task.CompletionHandler
import java.time.Instant

/**
 * The outcome of one execution: what the engine has to do with the registration afterwards.
 *
 * The engine's completion handler is the only place where the backend may tell the engine to
 * remove or to reschedule a registration. The library decides *what* happens - the engine only
 * carries it out.
 */
internal data class DurableExecution(
    val completion: CompletionHandler<DurableWorkPayload>
)

/**
 * The completion of a registration that is over: the row is removed.
 *
 * The metadata of the work item stays, so that the history and the state survive the removal of
 * the scheduler row.
 */
internal fun removeCompletion(): CompletionHandler<DurableWorkPayload> =
    CompletionHandler.OnCompleteRemove<DurableWorkPayload>()

/**
 * The completion of a registration that runs again: it is rescheduled after [delayMillis].
 *
 * The delay is measured from the **completion** of the run, which is what makes the cadence a
 * fixed delay: a run that takes longer than the period shifts the next run instead of producing
 * a burst of catch-up runs.
 */
internal fun rescheduleCompletion(delayMillis: Long): CompletionHandler<DurableWorkPayload> =
    CompletionHandler { complete, operations ->
        operations.reschedule(complete, complete.timeDone.plusMillis(delayMillis.coerceAtLeast(0)))
    }

/**
 * The completion of a registration that runs again at an **absolute** instant.
 *
 * The fixed-delay cadence uses a delay, but the missed-run policy needs an absolute point in
 * time: the next regular occurrence of a periodic registration is derived from the occurrence
 * that was missed, not from the moment the recovery happened. A restart therefore does not move
 * the schedule.
 */
internal fun rescheduleAtCompletion(epochMillis: Long): CompletionHandler<DurableWorkPayload> =
    CompletionHandler { complete, operations ->
        operations.reschedule(complete, Instant.ofEpochMilli(epochMillis))
    }

/**
 * The completion of a registration that keeps its row but writes another payload into it.
 *
 * The engine owns the row of a running execution, and it removes the row when the execution is
 * over. A registration that may not run - or a row that belongs to another registration - must
 * not be removed: the completion writes the payload and the next run of the registration that
 * the row is supposed to hold, and the row stays.
 *
 * @param payload the payload the row has to hold when the execution is over.
 * @param executionTimeMillis the next run of that registration, in epoch millis.
 */
internal fun rescheduleWithCompletion(
    payload: DurableWorkPayload,
    executionTimeMillis: Long
): CompletionHandler<DurableWorkPayload> =
    CompletionHandler { complete, operations ->
        operations.reschedule(complete, Instant.ofEpochMilli(executionTimeMillis), payload)
    }
