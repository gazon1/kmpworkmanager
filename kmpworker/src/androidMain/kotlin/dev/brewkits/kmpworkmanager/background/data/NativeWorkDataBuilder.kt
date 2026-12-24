package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.work.Data
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.utils.BackoffJitter
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import java.io.IOException
import java.util.UUID

/**
 * The WorkManager payload of the tasks: the data of a work request, its constraints and its
 * backoff.
 *
 * The payload of a work carries the identity of the task and of the execution it runs: the
 * worker reports the outcome of the execution under its id and releases the slot of the task.
 */
internal class NativeWorkDataBuilder(private val context: Context) {

    /**
     * The data of a one-time or chained work request.
     *
     * An input that does not fit into the WorkManager budget is spilled to a file in the
     * cache directory; the file is registered, so that a cancel of the task can delete it.
     */
    fun build(
        taskId: String,
        workerClassName: String,
        inputJson: String?,
        maxRetries: Int,
        chainId: String? = null,
        stepIndex: Int? = null,
        totalSteps: Int? = null,
        deadlineMs: Long? = null,
        mergeOutputFromPreviousStep: Boolean = false,
        executionId: String? = null,
        runNow: Boolean = false,
        overflowKey: String = taskId
    ): Data {
        val builder = Data.Builder().putString("workerClassName", workerClassName)
        builder.putString(NativeTaskScheduler.KEY_TASK_ID, taskId)
        if (executionId != null) builder.putString(NativeTaskScheduler.KEY_EXECUTION_ID, executionId)
        // Stamp the retry ceiling before any early return so null-input tasks are capped too.
        if (maxRetries >= 0) builder.putInt(NativeTaskScheduler.KEY_MAX_RETRIES, maxRetries)
        if (chainId != null) builder.putString(NativeTaskScheduler.KEY_CHAIN_ID, chainId)
        if (stepIndex != null) builder.putInt(NativeTaskScheduler.KEY_STEP_INDEX, stepIndex)
        if (totalSteps != null) builder.putInt(NativeTaskScheduler.KEY_TOTAL_STEPS, totalSteps)
        // Stamp deadline so BaseKmpWorker can skip the task if it runs too late.
        if (deadlineMs != null) builder.putLong(NativeTaskScheduler.KEY_DEADLINE_MS, deadlineMs)
        // Stamp InputMerger flag so BaseKmpWorker merges the previous step's output.
        if (mergeOutputFromPreviousStep) builder.putBoolean(NativeTaskScheduler.KEY_MERGE_PREVIOUS_OUTPUT, true)
        // Stamp the run-now flag: the worker of an execution that a caller waits for reports
        // its outcome under the id of the execution.
        if (runNow) builder.putBoolean(NativeTaskScheduler.KEY_RUN_NOW, true)
        if (inputJson == null) return builder.build()

        val bytes = inputJson.encodeToByteArray()
        // A chain step shares its Data budget with the predecessor's forwarded output, which
        // WorkManager merges in before the worker runs - see CHAIN_STEP_INPUT_BUDGET_BYTES.
        // Standalone tasks have no prerequisite and keep the full 8 KB.
        val spillThreshold =
            if (chainId != null) {
                NativeTaskScheduler.CHAIN_STEP_INPUT_BUDGET_BYTES
            } else {
                NativeTaskScheduler.OVERFLOW_THRESHOLD_BYTES
            }
        return if (bytes.size <= spillThreshold) {
            builder.putString("inputJson", inputJson).build()
        } else {
            spillToDisk(overflowKey, inputJson, builder)
        }
    }

    /**
     * The data of a periodic work request.
     *
     * A periodic work has one id for all of its periods, so the periods of a periodic task
     * share one execution identity - the run-now executions, the ones a caller waits for,
     * always have an id of their own.
     */
    fun buildPeriodic(
        taskId: String,
        workerClassName: String,
        inputJson: String?,
        executionId: String
    ): Data {
        // maxRetries is intentionally NOT stamped for periodic work. A periodic task runs
        // indefinitely by design, so "N+1 total runs" is meaningless; and WorkManager's
        // runAttemptCount for periodic work is version-dependent (may accumulate across periods),
        // which would silently disable retries forever once the cap is hit. maxRetries applies to
        // one-time and chained tasks only - see Constraints.maxRetries.
        val builder = Data.Builder().putString("workerClassName", workerClassName)
        builder.putString(NativeTaskScheduler.KEY_TASK_ID, taskId)
        builder.putString(NativeTaskScheduler.KEY_EXECUTION_ID, executionId)
        if (inputJson == null) return builder.build()

        val bytes = inputJson.encodeToByteArray()
        require(bytes.size <= NativeTaskScheduler.OVERFLOW_THRESHOLD_BYTES) {
            "Periodic task input too large (> 8KB). WorkManager reuses Data, so disk spill is unsafe."
        }
        return builder.putString("inputJson", inputJson).build()
    }

    /**
     * Resolves the flex window WorkManager will actually use, and says so when that differs
     * from what the caller asked for.
     *
     * The clamp itself is not optional - WorkManager enforces [MIN_FLEX_MS], and a flex window
     * wider than the interval is meaningless - but it used to happen in complete silence
     * (I-23, open since v2.4.2). A caller who asked for a 60 s window got 5 minutes and could
     * only discover it by observing when the task ran.
     *
     * The warning fires only for an **explicit** `flexMs`. When the caller sets none the
     * library derives one (`interval / 2`, or the full interval under `runImmediately`) and
     * that derived value is clamped by the same code - warning about it would fire on every
     * periodic schedule in every app and teach people to filter the message out.
     */
    fun resolveFlexMs(id: String, trigger: TaskTrigger.Periodic, intervalMs: Long): Long {
        val requested = trigger.flexMs ?: if (trigger.runImmediately) intervalMs else (intervalMs / 2)
        val effective = requested.coerceAtLeast(NativeTaskScheduler.MIN_FLEX_MS).coerceAtMost(intervalMs)
        if (trigger.flexMs != null && effective != requested) {
            Logger.w(
                LogTags.SCHEDULER,
                "Periodic task '" + id + "': requested flexMs=" + requested + "ms was clamped to " +
                    effective + "ms. WorkManager enforces a " + NativeTaskScheduler.MIN_FLEX_MS +
                    "ms minimum, and a flex window larger than the interval (" + intervalMs +
                    "ms) is meaningless. The task will run with the clamped window."
            )
        }
        return effective
    }

    /** The WorkManager constraints of a task. */
    fun buildConstraints(
        constraints: Constraints,
        block: ((androidx.work.Constraints.Builder) -> Unit)? = null
    ): androidx.work.Constraints {
        val builder = androidx.work.Constraints.Builder()
            .setRequiredNetworkType(
                if (constraints.requiresUnmeteredNetwork) {
                    androidx.work.NetworkType.UNMETERED
                } else if (constraints.requiresNetwork) {
                    androidx.work.NetworkType.CONNECTED
                } else {
                    androidx.work.NetworkType.NOT_REQUIRED
                }
            )
            .setRequiresCharging(constraints.requiresCharging)

        // REQUIRE_BATTERY_NOT_LOW and ALLOW_LOW_BATTERY are direct opposites and nothing stops
        // a caller putting both in the same Set. The old `forEach` + `when` applied whichever
        // came last in iteration order, so the effective constraint depended on the Set
        // implementation the caller happened to build - and flipped silently if they reordered
        // the arguments. Resolve it explicitly instead, and say so in the log: the restrictive
        // side wins, because deferring a task until the battery recovers is recoverable while
        // draining a nearly-flat battery is not.
        val systemConstraints = constraints.systemConstraints
        val requireBatteryNotLow = SystemConstraint.REQUIRE_BATTERY_NOT_LOW in systemConstraints
        val allowLowBattery = SystemConstraint.ALLOW_LOW_BATTERY in systemConstraints
        if (requireBatteryNotLow && allowLowBattery) {
            Logger.w(
                LogTags.SCHEDULER,
                "Constraints list both REQUIRE_BATTERY_NOT_LOW and ALLOW_LOW_BATTERY - " +
                    "honouring REQUIRE_BATTERY_NOT_LOW (the restrictive one). Drop one of them " +
                    "to make the intent explicit."
            )
        }
        if (requireBatteryNotLow) {
            builder.setRequiresBatteryNotLow(true)
        } else if (allowLowBattery) {
            builder.setRequiresBatteryNotLow(false)
        }
        if (SystemConstraint.DEVICE_IDLE in systemConstraints) builder.setRequiresDeviceIdle(true)
        if (SystemConstraint.ALLOW_LOW_STORAGE in systemConstraints) builder.setRequiresStorageNotLow(false)

        block?.invoke(builder)
        return builder.build()
    }

    /**
     * The configured backoff base, spread by [BackoffJitter] so installs that failed together
     * do not retry together. See that class for why a deterministic schedule turns one backend
     * outage into a synchronised retry storm across every device running the app.
     *
     * **Jitter lands on the base, not on each attempt.** WorkManager derives every attempt's
     * delay from the single value stored on the WorkSpec, and there is no supported way to
     * re-randomise it between attempts without rewriting the request. Randomising the base
     * still breaks the herd - devices get different bases, so their retries fan out at every
     * attempt - it just does not re-fan them independently per attempt.
     *
     * Floored at `WorkRequest.MIN_BACKOFF_MILLIS`: WorkManager clamps anything below it
     * anyway, silently, and clamping every jittered value back to the same floor is exactly
     * the synchronisation this is meant to remove. Doing it here keeps the value we log and
     * the value WorkManager stores the same.
     */
    fun backoffDelayMs(constraints: Constraints): Long =
        BackoffJitter.apply(constraints.backoffDelayMs)
            .coerceAtLeast(androidx.work.WorkRequest.MIN_BACKOFF_MILLIS)

    /** The WorkManager backoff policy of a task. */
    fun backoffPolicy(constraints: Constraints): androidx.work.BackoffPolicy =
        when (constraints.backoffPolicy) {
            BackoffPolicy.LINEAR -> androidx.work.BackoffPolicy.LINEAR
            BackoffPolicy.EXPONENTIAL -> androidx.work.BackoffPolicy.EXPONENTIAL
        }

    /**
     * Writes the payload to a file in the cache directory and points the data at it.
     *
     * [overflowKey] is the registry key the file is filed under: the owner of the file has
     * to be able to find it again. A scheduled task is filed under its own id, an execution
     * under the key of its task and its execution - see [OverflowFileRegistry.executionKey] -
     * so that the payload of an execution does not replace the payload of the scheduled work
     * of the same task.
     */
    private fun spillToDisk(overflowKey: String, inputJson: String, builder: Data.Builder): Data {
        val tempFile = java.io.File(context.cacheDir, "kmp_input_" + UUID.randomUUID() + ".json")
        try {
            tempFile.bufferedWriter().use { it.write(inputJson) }
            // Register so cancel(taskId) can find and delete this file. v2.5 QA fix -
            // previously the file leaked until the 24 h sweep ran.
            OverflowFileRegistry.register(context, overflowKey, tempFile.absolutePath)
            return builder.putString(NativeTaskScheduler.KEY_INPUT_JSON_FILE, tempFile.absolutePath).build()
        } catch (e: IOException) {
            Logger.e(LogTags.SCHEDULER, "Failed to spill overflow JSON to cacheDir", e)
            throw IllegalArgumentException("JSON too large and failed to spill to disk", e)
        }
    }
}
