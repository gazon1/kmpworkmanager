package dev.brewkits.kmpworkmanager.jvm.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The coordination between the registration of a work item and the execution it may trigger.
 *
 * The gate is the only place that decides whether an execution may run a worker. Its contract
 * is narrow and strict:
 *
 * - the outcome of a registration belongs to the **payload** that registration wrote - the
 *   failure of one registration of a work id may not decide the fate of another one;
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

        gate.complete(registration, registered, DurableRegistrationOutcome.INCONSISTENT)

        val state = gate.await("work-1", registered)
        assertNotNull(state, "the settled registration was not found")
        assertEquals(
            DurableRegistrationOutcome.INCONSISTENT,
            state.outcome,
            "the outcome of the registration was lost"
        )
    }

    /**
     * Two registrations of one work id are two registrations: the failure of one of them may
     * not decide the fate of the other.
     */
    @Test
    fun `the outcomes of two registrations of one work id are not mixed`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        val first = payload("worker-a")
        val second = payload("worker-b")

        val firstRegistration = gate.begin("work-1")
        gate.complete(firstRegistration, first, DurableRegistrationOutcome.INCONSISTENT)
        val secondRegistration = gate.begin("work-1")
        gate.complete(secondRegistration, second, DurableRegistrationOutcome.CONSISTENT)

        assertEquals(
            DurableRegistrationOutcome.CONSISTENT,
            gate.await("work-1", second)?.outcome,
            "the failure of another registration decided the fate of this one"
        )
        assertEquals(
            DurableRegistrationOutcome.INCONSISTENT,
            gate.await("work-1", first)?.outcome,
            "the outcome of the failed registration was lost"
        )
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
        gate.complete(
            registration,
            replacement,
            DurableRegistrationOutcome.INCONSISTENT,
            DurablePreviousRegistration(previous, 1_234L)
        )

        val failed = gate.await("work-1", replacement)
        assertEquals(DurableRegistrationOutcome.INCONSISTENT, failed?.outcome)
        assertEquals(previous, failed?.previous?.payload, "the previous registration was lost")
        assertEquals(1_234L, failed?.previous?.executionTimeMillis, "the previous next run was lost")
        assertEquals(
            DurableRegistrationOutcome.CONSISTENT,
            gate.await("work-1", previous)?.outcome,
            "the registration that was given back may not run"
        )
    }

    /**
     * One work id has one registration at a time: a registration waits for the previous one of
     * the same work id, so that the compensation of a failed registration cannot touch the row
     * of the registration that follows it.
     */
    @Test
    fun `the registrations of one work id are serialized`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        val registered = payload("worker-a")
        val first = gate.begin("work-1")

        val started = CompletableDeferred<Unit>()
        val second = async(Dispatchers.Default) {
            started.complete(Unit)
            gate.begin("work-1")
        }
        started.await()

        val begun: Any? = withTimeoutOrNull(200) { second.await() }
        assertNull(
            begun,
            "the second registration began while the first one was in flight"
        )

        gate.complete(first, registered, DurableRegistrationOutcome.CONSISTENT)
        val afterSettle: Any? = withTimeoutOrNull(2_000) { second.await() }
        assertNotNull(
            afterSettle,
            "the second registration did not begin after the first one settled"
        )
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
            val waiter = async(Dispatchers.Default) { gate.await("work-1", registered) }

            gate.complete(registration, registered, DurableRegistrationOutcome.INCONSISTENT)

            val state = waiter.await()
            assertEquals(
                DurableRegistrationOutcome.INCONSISTENT,
                state?.outcome,
                "a registration that did not commit was read as one that did"
            )
        }
    }

    /** The wait of an execution is released on every outcome of the registration. */
    @Test
    fun `the wait is released on every outcome`(): Unit = runBlocking {
        val gate = DurableRegistrationGate()
        val registered = payload("worker-a")
        val registration = gate.begin("work-1")
        val waiter = async(Dispatchers.Default) { gate.await("work-1", registered) }

        gate.complete(registration, registered, DurableRegistrationOutcome.CONSISTENT)

        val state = withTimeoutOrNull(2_000) { waiter.await() }
        assertNotNull(state, "the waiter was not released")
        assertEquals(DurableRegistrationOutcome.CONSISTENT, state.outcome)
        awaitCondition(description = "the waiter to leave the gate") { gate.waitingCount() == 0 }
    }
}
