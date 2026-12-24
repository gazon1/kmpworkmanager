package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The memory of the outcome registry of a long-lived process.
 *
 * The registry keeps the outcomes of the executions of this process - and the identities
 * that belong to them: the ones this process issued, the ones whose worker it owns, and the
 * ones whose work it watches. A process that runs many executions must not accumulate the
 * identities of all of them: the tracking records of an execution are released together with
 * its outcome.
 *
 * The retention bounds the *finished* executions. An execution that is still running keeps
 * its records - they are what tells a report of its worker from the fallback that is derived
 * from the state of its work.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidOutcomeRetentionTest {

    private lateinit var context: Context

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    private val lock = Any()

    /** The registry of a process. */
    private fun registry() = NativeOutcomeRegistry(lock)

    @Test
    fun `the retention of the outcomes bounds the records of a long-lived process`() {
        val registry = registry()

        // A process that runs many executions: every one of them is known, owned and
        // watched, and every one of them ends.
        repeat(EXECUTIONS) { index ->
            val executionId = "execution-" + index
            registry.markKnown(executionId)
            registry.markOwned(executionId)
            registry.markWatched(executionId)
            registry.publish(executionId, ExecutionOutcome.Succeeded("done"))
        }

        val sizes = registry.sizes()
        assertTrue(
            sizes.getValue("outcomes") <= OUTCOME_RETENTION,
            "the outcomes are not bounded by the retention: $sizes"
        )
        assertEquals(
            0,
            sizes.getValue("tracked"),
            "the identities of the finished executions are still tracked: $sizes"
        )
        assertEquals(
            0,
            sizes.getValue("waiters"),
            "the waiters of the finished executions are still remembered: $sizes"
        )
    }

    @Test
    fun `an execution that is still running keeps its records`() {
        val registry = registry()
        registry.markKnown(RUNNING_ID)
        registry.markOwned(RUNNING_ID)

        assertTrue(registry.isKnown(RUNNING_ID), "the identity of a running execution was forgotten")
        assertTrue(registry.isOwned(RUNNING_ID), "the worker of a running execution was forgotten")

        registry.publish(RUNNING_ID, ExecutionOutcome.Succeeded("done"))

        assertFalse(registry.isKnown(RUNNING_ID), "the identity of a finished execution is still known")
        assertFalse(registry.isOwned(RUNNING_ID), "the worker of a finished execution is still owned")
    }

    @Test
    fun `several waiters share the terminal outcome of an execution`() = runTest {
        val registry = registry()
        val first = registry.waiterFor(SHARED_ID)
        val second = registry.waiterFor(SHARED_ID)
        assertSame(first, second, "the waiters of one execution do not share their answer")

        val waiter = async { first.await() }
        val other = async { second.await() }
        yield()

        registry.publish(SHARED_ID, ExecutionOutcome.Failed("the worker failed", null))

        assertEquals(ExecutionOutcome.Failed("the worker failed", null), waiter.await())
        assertEquals(ExecutionOutcome.Failed("the worker failed", null), other.await())
        assertEquals(
            0,
            registry.sizes().getValue("waiters"),
            "the waiter of a finished execution is still remembered"
        )
    }

    @Test
    fun `a derived outcome does not overwrite the report of the worker`() {
        val registry = registry()

        // The state of the work is a fallback: it fills a gap.
        registry.publishDerived(REPORTED_ID, ExecutionOutcome.Failed(null))
        // The report of the worker knows more: it wins.
        registry.publish(REPORTED_ID, ExecutionOutcome.Succeeded("the worker was fine"))
        assertEquals(
            ExecutionOutcome.Succeeded("the worker was fine"),
            registry.outcomeOf(REPORTED_ID),
            "the report of the worker did not win over the state of the work"
        )

        // The other way round: a fallback never overwrites a report.
        registry.publish(REPORTED_ID, ExecutionOutcome.Succeeded("the worker was fine"))
        registry.publishDerived(REPORTED_ID, ExecutionOutcome.Failed(null))
        assertEquals(
            ExecutionOutcome.Succeeded("the worker was fine"),
            registry.outcomeOf(REPORTED_ID),
            "the state of the work overwrote the report of the worker"
        )
    }

    @Test
    fun `an evicted outcome is unknown again`() = runTest {
        val scheduler = NativeTaskScheduler(context)
        val coordinator = requireNotNull(NativeExecutionCoordinatorHolder.current())
        val registry = coordinator.outcomes
        val identifiers = (0 until EXECUTIONS).map { UUID.randomUUID().toString() }
        identifiers.forEach { executionId ->
            registry.markKnown(executionId)
            registry.publish(executionId, ExecutionOutcome.Succeeded("done"))
        }

        // The oldest outcome was pushed out of the retention.
        assertNull(registry.outcomeOf(identifiers.first()), "the oldest outcome was not evicted")

        // The backend answers such an identity with the "unknown" answer - it does not
        // leave the caller waiting for an outcome that will never come.
        val outcome = coordinator.awaitExecution(ExecutionId(identifiers.first()))
        assertEquals(ExecutionOutcome.Unknown, outcome)
        scheduler.closeCoordinator()
    }

    companion object {
        /** How many executions a long-lived process runs in this check. */
        private const val EXECUTIONS = 700

        /** The retention of the outcomes of the registry. */
        private const val OUTCOME_RETENTION = 500

        private const val RUNNING_ID = "a-running-execution"
        private const val SHARED_ID = "a-shared-execution"
        private const val REPORTED_ID = "a-reported-execution"
    }
}
