package dev.brewkits.kmpworkmanager.jvm.durable

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The coordination between the registration of a work item and the execution it may trigger.
 *
 * The gate is the only place that decides whether an execution may run a worker. Its contract
 * is narrow and strict:
 *
 * - the outcome of a registration belongs to the **payload** that registration wrote - the
 *   failure of one registration of a work id may not decide the fate of another one;
 * - an operation that changed nothing publishes **no** outcome: it may not overwrite the
 *   outcome of the registration that wrote the row, and it may not lose the information about
 *   the registration that has to be given back;
 * - the outcome is published before the registration becomes invisible to a waiter, so that a
 *   waiter can never mistake "no registration" for "a registration that committed";
 * - the registrations of one work id are serialized, the registrations of different work ids
 *   never wait for each other.
 */
class DurableRegistrationGateTest {

    /** A payload of a registration. */
    private fun payload(workerKey: String, workId: String = "work-1"): DurableWorkPayload =
        DurableWorkPayload(
            workId = workId,
            workerKey = workerKey,
            trigger = DurableTrigger.OneTime(delayMs = 0)
        )

    private fun DurableRegistrationGate.settle(
        registration: DurableRegistrationGate.Registration,
        payload: DurableWorkPayload,
        effect: DurableRegistrationEffect,
        previous: DurablePreviousRegistration? = null,
        claimVersion: Long = 2L
    ) {
        val outcome = if (effect == DurableRegistrationEffect.COMMITTED) {
            DurableRegistrationOutcome.CONSISTENT
        } else {
            DurableRegistrationOutcome.INCONSISTENT
        }
        publish(registration, effect, DurableRegistrationState(outcome, payload, claimVersion, previous))
        complete(registration)
    }

    /**
     * The outcome of a registration is published before the registration becomes invisible.
     *
     * A waiter that finds no registration in flight must still find the published outcome of
     * the registration it waited for - otherwise it would read a registration that did not
     * commit as one that did.
     */
    @Test
    fun `the outcome of a registration is published before it disappears`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        val registered = payload("worker-a")
        val registration = gate.begin("work-1")

        gate.settle(registration, registered, DurableRegistrationEffect.FAILED)

        val state = gate.await("work-1", 2L)
        assertNotNull(state, "the settled registration was not found")
        assertEquals(
            DurableRegistrationOutcome.INCONSISTENT,
            state.outcome,
            "the outcome of the registration was lost"
        )
    }

    /**
     * An operation that changed nothing publishes no outcome.
     *
     * A refused operation of the same work id reads the payload of the registration that is in
     * the database - the one of the operation that failed - and it may not overwrite its
     * outcome, and it may not lose the information about the registration that has to be given
     * back.
     */
    @Test
    fun `a rejected operation does not overwrite the outcome of the previous registration`():
        Unit = runBlocking {
            val gate = DurableRegistrationGate()
            val failed = payload("worker-b")
            val previous = payload("worker-a")

            val first = gate.begin("work-1")
            gate.settle(
                first,
                failed,
                DurableRegistrationEffect.FAILED,
                DurablePreviousRegistration(previous, 1_234L, canRun = true)
            )
            // The second operation is refused: it changes nothing, so it has nothing to say
            // about the registration that is in the database.
            val second = gate.begin("work-1")
            gate.settle(second, failed, DurableRegistrationEffect.REJECTED)

            val state = gate.await("work-1", 2L)
            assertNotNull(state, "the outcome of the failed registration was lost")
            assertEquals(
                DurableRegistrationOutcome.INCONSISTENT,
                state.outcome,
                "a refused operation overwrote the outcome of the failed registration"
            )
            assertEquals(
                previous,
                state.previous?.payload,
                "a refused operation lost the registration that had to be given back"
            )
            assertEquals(
                1_234L,
                state.previous?.executionTimeMillis,
                "a refused operation lost the next run of the registration that had to be given back"
            )
        }

    /**
     * An operation that left the registration as it was publishes no outcome either.
     *
     * The registration that is in the database is the one that failed: it is not consistent,
     * and the operation that kept it says nothing about it.
     */
    @Test
    fun `an unchanged operation does not overwrite the outcome of a failed registration`():
        Unit = runBlocking {
            val gate = DurableRegistrationGate()
            val failed = payload("worker-b")

            val first = gate.begin("work-1")
            gate.settle(first, failed, DurableRegistrationEffect.FAILED)
            val second = gate.begin("work-1")
            gate.settle(second, failed, DurableRegistrationEffect.UNCHANGED)

            assertEquals(
                DurableRegistrationOutcome.INCONSISTENT,
                gate.await("work-1", 2L)?.outcome,
                "an unchanged operation overwrote the outcome of the failed registration"
            )
        }

    /**
     * Two registrations of one work id are two registrations: the failure of one of them may
     * not decide the fate of the other.
     */
    @Test
    fun `the outcome of one registration does not decide the callback of another`(): Unit =
        runBlocking {
            val gate = DurableRegistrationGate()
            val first = payload("worker-a")
            val second = first.copy()

            val firstRegistration = gate.begin("work-1")
            gate.settle(firstRegistration, first, DurableRegistrationEffect.FAILED)
            val secondRegistration = gate.begin("work-1")
            gate.settle(secondRegistration, second, DurableRegistrationEffect.COMMITTED, claimVersion = 3L)

            assertEquals(
                DurableRegistrationOutcome.CONSISTENT,
                gate.await("work-1", 3L)?.outcome,
                "the failure of another registration decided the fate of this one"
            )
            assertNull(gate.await("work-1", 2L), "the old claim got the new row's outcome")
        }

    /**
     * A registration that replaced another one and failed gives the previous registration
     * back: the previous one may run, the failed one may not.
     */
    @Test
    fun `the previous registration of a failed replacement is given back`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        val previous = payload("worker-a")
        val replacement = payload("worker-b")

        val registration = gate.begin("work-1")
        gate.settle(
            registration,
            replacement,
            DurableRegistrationEffect.FAILED,
            DurablePreviousRegistration(previous, 1_234L, canRun = true)
        )

        val failed = gate.await("work-1", 2L)
        assertEquals(DurableRegistrationOutcome.INCONSISTENT, failed?.outcome)
        assertEquals(previous, failed?.previous?.payload, "the previous registration was lost")
        assertEquals(1_234L, failed?.previous?.executionTimeMillis, "the previous next run was lost")
    }

    @Test
    fun `a callback keeps its failed registration and compensation across unrelated work`(): Unit =
        runBlocking {
            val gate = DurableRegistrationGate()
            val failed = payload("worker-b")
            val previous = DurablePreviousRegistration(payload("worker-a"), 1_234L, canRun = true)
            gate.settle(gate.begin(failed.workId), failed, DurableRegistrationEffect.FAILED, previous)

            repeat(65) { index ->
                val other = payload("worker", "other-$index")
                gate.settle(gate.begin(other.workId), other, DurableRegistrationEffect.COMMITTED)
            }

            val state = assertNotNull(gate.await(failed.workId, 2L), "the failed result was evicted")
            assertEquals(DurableRegistrationOutcome.INCONSISTENT, state.outcome)
            assertEquals(previous.payload, state.previous?.payload)
            assertEquals(previous.executionTimeMillis, state.previous?.executionTimeMillis)
        }

    /**
     * One work id has one registration at a time: a registration waits for the previous one of
     * the same work id, so that the compensation of a failed registration cannot touch the row
     * of the registration that follows it.
     *
     * The second registration is started **undispatched**: it runs until its first suspension,
     * which is the wait for the first registration. The test therefore knows that the second
     * registration tried to begin - without a timer and without a sleep.
     */
    @Test
    fun `the registrations of one work id are serialized`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        val registered = payload("worker-a")
        val first = gate.begin("work-1")

        var secondBegan = false
        val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            gate.begin("work-1")
            secondBegan = true
        }

        assertFalse(
            secondBegan,
            "the second registration began while the first one was in flight"
        )

        gate.settle(first, registered, DurableRegistrationEffect.COMMITTED)
        val afterSettle: Any? = withTimeoutOrNull(2_000) { second.await() }
        assertNotNull(
            afterSettle,
            "the second registration did not begin after the first one settled"
        )
        assertTrue(secondBegan, "the second registration did not begin")
    }

    /** The registration of one work item never holds the registration of another one. */
    @Test
    fun `the registrations of different work ids do not wait for each other`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        gate.begin("work-1")

        val other: Any? = withTimeoutOrNull(2_000) { gate.begin("work-2") }
        assertNotNull(
            other,
            "the registration of another work id was blocked"
        )
    }

    /** The wait of an execution is released on every outcome of the registration. */
    @Test
    fun `the wait is released on every outcome`(): Unit = runBlocking {
        for (effect in DurableRegistrationEffect.entries) {
            val gate = DurableRegistrationGate()
            val registered = payload("worker-a")
            val registration = gate.begin("work-1")
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { gate.await("work-1", 2L) }

            gate.settle(registration, registered, effect)

            val state = kotlinx.coroutines.withTimeout(2_000) { waiter.await() }
            val expected = when (effect) {
                DurableRegistrationEffect.COMMITTED -> DurableRegistrationOutcome.CONSISTENT
                DurableRegistrationEffect.FAILED -> DurableRegistrationOutcome.INCONSISTENT
                DurableRegistrationEffect.REJECTED, DurableRegistrationEffect.UNCHANGED -> null
            }
            assertEquals(expected, state?.outcome)
        }
    }

    /**
     * A waiter never reads a registration that did not commit as one that did.
     *
     * The waiter and the registration race with each other: the waiter may look before the
     * registration is announced, while it is in flight, or after it settled. In every one of
     * those windows the outcome of **that** registration is the one that the waiter gets -
     * never the absence of a registration.
     */
    @Test
    fun `a waiter never reads a failed registration as a committed one`(): Unit = runBlocking {
        repeat(500) {
            val gate = DurableRegistrationGate()
            val registered = payload("worker-a")
            val registration = gate.begin("work-1")
            val waiter = async(Dispatchers.Default) { gate.await("work-1", 2L) }

            gate.settle(registration, registered, DurableRegistrationEffect.FAILED)

            val state = waiter.await()
            assertEquals(
                DurableRegistrationOutcome.INCONSISTENT,
                state?.outcome,
                "a registration that did not commit was read as one that did"
            )
        }
    }

    /**
     * The mutation lock of one work id does not hold the operations of another one.
     *
     * The lock keeps the two writes of a work item together against the cancellation of the
     * same work item. It is per work id: the operations of other work items never wait for it.
     */
    @Test
    fun `the mutation lock of one work id does not hold the other`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = async(Dispatchers.Default) {
            gate.withMutationLock("work-1") {
                held.countDown()
                release.await()
            }
        }
        assertTrue(held.await(2, TimeUnit.SECONDS), "the mutation lock was not taken")

        val other: Any? = withTimeoutOrNull(2_000) {
            gate.withMutationLock("work-2") { "other" }
        }
        assertNotNull(other, "the mutation lock of another work id was blocked")

        release.countDown()
        holder.await()
    }
}
