package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkRequest
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy as CoreBackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskPriority
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A task that waits for an idle device must not carry a backoff policy (issue #81).
 *
 * WorkManager does not support the combination: `OneTimeWorkRequest.Builder.build()` and
 * its periodic twin throw `IllegalArgumentException("Cannot set backoff criteria on an
 * idle mode job")` when the request carries both a backoff policy and the device-idle
 * constraint. The library attached a backoff policy to *every* request, so a task with
 * [SystemConstraint.DEVICE_IDLE] was rejected outright:
 *
 * - a one-time task was answered with `REJECTED_OS_POLICY`;
 * - a periodic task was answered with `REJECTED_OS_POLICY`;
 * - a chain step threw the exception out of the enqueue call.
 *
 * A request without [SystemConstraint.DEVICE_IDLE] keeps its backoff policy, its delay and
 * its jitter exactly as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeviceIdleBackoffTest {

    private lateinit var context: Context
    private lateinit var scheduler: NativeTaskScheduler

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        scheduler = NativeTaskScheduler(context)
    }

    private val idleConstraints = Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE))

    // ── The request paths ─────────────────────────────────────────────────────

    @Test
    fun oneTimeTaskWithDeviceIdle_isAccepted() = runTest {
        val result = scheduler.enqueue(
            id = "idle-one-time",
            trigger = TaskTrigger.OneTime(),
            workerClassName = "SomeWorker",
            constraints = idleConstraints
        )

        assertEquals(
            ScheduleResult.ACCEPTED,
            result,
            "A one-time task that waits for an idle device must not be rejected for its backoff"
        )
    }

    @Test
    fun periodicTaskWithDeviceIdle_isAccepted() = runTest {
        val result = scheduler.enqueue(
            id = "idle-periodic",
            trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L),
            workerClassName = "SomeWorker",
            constraints = idleConstraints
        )

        assertEquals(
            ScheduleResult.ACCEPTED,
            result,
            "A periodic task that waits for an idle device must not be rejected for its backoff"
        )
    }

    @Test
    fun chainStepWithDeviceIdle_isAccepted() = runTest {
        // The chain path builds its steps through the same request builder — before the fix
        // the exception escaped the enqueue call instead of being answered as a result.
        scheduler.enqueueChain(
            scheduler.beginWith(
                TaskRequest(
                    workerClassName = "SomeWorker",
                    constraints = idleConstraints
                )
            ),
            id = "idle-chain",
            policy = ExistingPolicy.REPLACE
        )

        val work = workManagerWorkInfos("idle-chain")
        assertTrue(
            work.isNotEmpty(),
            "The chain step must be enqueued, got no work for 'idle-chain'"
        )
    }

    @Test
    fun aTaskWithoutDeviceIdle_isUnaffected() = runTest {
        val result = scheduler.enqueue(
            id = "no-idle-one-time",
            trigger = TaskTrigger.OneTime(),
            workerClassName = "SomeWorker",
            constraints = Constraints()
        )

        assertEquals(ScheduleResult.ACCEPTED, result)
    }

    // ── The expedited eligibility ──────────────────────────────────────────────

    /**
     * The fix must not change which requests are expedited.
     *
     * WorkManager supports neither a backoff policy nor the device-idle constraint for an
     * expedited request, so a device-idle task was already excluded from the expedited path
     * before the backoff was left out — that has to stay exactly as it is.
     */
    @Test
    fun theExpeditedEligibilityIsUnchanged() {
        val urgent = TaskRequest(
            workerClassName = "SomeWorker",
            priority = TaskPriority.HIGH
        )

        assertTrue(
            scheduler.shouldExpedite(urgent, Constraints(), 0L),
            "an urgent task without the idle constraint is still expedited"
        )
        assertFalse(
            scheduler.shouldExpedite(urgent, idleConstraints, 0L),
            "a device-idle task is still not expedited"
        )
    }

    // ── The backoff itself ────────────────────────────────────────────────────

    @Test
    fun aRequestWithDeviceIdle_carriesNoBackoff() {
        // The library's own backoff settings — deliberately not WorkManager's defaults, so
        // that "the backoff was not applied" is distinguishable from "the backoff happens
        // to have the default values".
        val constraints = Constraints(
            backoffPolicy = CoreBackoffPolicy.LINEAR,
            backoffDelayMs = 120_000,
            systemConstraints = setOf(SystemConstraint.DEVICE_IDLE)
        )

        val request = with(scheduler) {
            OneTimeWorkRequestBuilder<KmpWorker>()
                .setConstraints(workManagerConstraints(idle = true))
                .applyBackoff(constraints)
                .build()
        }

        // The idle constraint is still there — only the backoff is left out.
        assertTrue(request.workSpec.constraints.requiresDeviceIdle())

        // WorkManager's own defaults, i.e. the library's backoff was not applied.
        assertEquals(
            BackoffPolicy.EXPONENTIAL,
            request.workSpec.backoffPolicy,
            "A device-idle request must not carry a backoff policy"
        )
        assertEquals(
            WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS,
            request.workSpec.backoffDelayDuration,
            "A device-idle request must not carry a backoff delay"
        )
    }

    @Test
    fun aRequestWithoutDeviceIdle_keepsItsBackoff() {
        val constraints = Constraints(
            backoffPolicy = CoreBackoffPolicy.LINEAR,
            backoffDelayMs = 120_000
        )

        val request = with(scheduler) {
            OneTimeWorkRequestBuilder<KmpWorker>()
                .setConstraints(workManagerConstraints(idle = false))
                .applyBackoff(constraints)
                .build()
        }

        assertEquals(BackoffPolicy.LINEAR, request.workSpec.backoffPolicy)

        // The delay is jittered (equal jitter: half of the configured delay up to the delay
        // itself), so only the window can be asserted.
        val delay = request.workSpec.backoffDelayDuration
        assertTrue(
            delay in 60_000..120_000,
            "The jittered backoff delay must stay inside [60000, 120000], was $delay"
        )
    }

    @Test
    fun aPeriodicRequestWithDeviceIdle_carriesNoBackoff() {
        val constraints = Constraints(
            backoffPolicy = CoreBackoffPolicy.LINEAR,
            backoffDelayMs = 120_000,
            systemConstraints = setOf(SystemConstraint.DEVICE_IDLE)
        )

        val request = with(scheduler) {
            PeriodicWorkRequestBuilder<KmpWorker>(15, TimeUnit.MINUTES)
                .setConstraints(workManagerConstraints(idle = true))
                .applyBackoff(constraints)
                .build()
        }

        assertTrue(request.workSpec.constraints.requiresDeviceIdle())
        assertEquals(BackoffPolicy.EXPONENTIAL, request.workSpec.backoffPolicy)
        assertEquals(WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, request.workSpec.backoffDelayDuration)
    }

    @Test
    fun aPeriodicRequestWithoutDeviceIdle_keepsItsBackoff() {
        val constraints = Constraints(
            backoffPolicy = CoreBackoffPolicy.LINEAR,
            backoffDelayMs = 120_000
        )

        val request = with(scheduler) {
            PeriodicWorkRequestBuilder<KmpWorker>(15, TimeUnit.MINUTES)
                .setConstraints(workManagerConstraints(idle = false))
                .applyBackoff(constraints)
                .build()
        }

        assertEquals(BackoffPolicy.LINEAR, request.workSpec.backoffPolicy)
        assertTrue(request.workSpec.backoffDelayDuration in 60_000..120_000)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** The WorkManager constraints of a task, with or without the device-idle constraint. */
    private fun workManagerConstraints(idle: Boolean): androidx.work.Constraints =
        androidx.work.Constraints.Builder()
            .setRequiresDeviceIdle(idle)
            .build()

    /** The work that WorkManager holds under a unique name. */
    private fun workManagerWorkInfos(uniqueName: String): List<androidx.work.WorkInfo> =
        androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(uniqueName)
            .get()
}
