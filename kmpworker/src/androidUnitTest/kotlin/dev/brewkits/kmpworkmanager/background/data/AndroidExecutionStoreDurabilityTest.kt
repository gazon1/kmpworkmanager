package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The durable writes of the store of the Android backend.
 *
 * A follow-up that is handed to WorkManager has to be on the disk before WorkManager knows
 * about it: a reservation that is not written is a reservation that the next process does
 * not find, and the follow-up it holds is lost. The caller waits for the writer to report
 * the result even if the diagnostic timeout has elapsed. A false result or exception leaves
 * the published state as it was.
 *
 * The registrations are the other way round: they are written with a delay, because a task
 * that is enqueued in a loop must not pay for a disk write every time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidExecutionStoreDurabilityTest {

    private lateinit var context: Context
    private val transitionLock = Any()

    private val preferences: SharedPreferences
        get() = context.getSharedPreferences("kmp_execution_slots", Context.MODE_PRIVATE)

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    /** A store of its own - the persisted state is the one of the moment. */
    private fun store(): NativeExecutionStore = NativeExecutionStore(context, Any())

    private fun commit(encoded: String): Boolean = preferences.edit().putString("state", encoded).commit()

    /** The reservation of a follow-up, as it is persisted. */
    private fun followUp(executionId: String = EXECUTION_ID) = PersistedFollowUp(
        executionId = executionId,
        waitsFor = null,
        origin = FollowUpOrigin.RUN_NOW,
        task = PersistedTask(workerClassName = "Sync", inputJson = "payload")
    )

    @Test
    fun `a durable write that fails leaves the state of the moment untouched`() {
        val store = store()
        assertEquals(true, store.reserveFollowUp(TASK_ID, followUp()), "the reservation was not stored")

        // The platform refuses to store the state.
        store.durableWrite = { false }

        assertEquals(
            TransferClaim.FAILED,
            store.claimTransfer(TASK_ID, followUp()),
            "the claim was reported as a claim although it was not written"
        )

        // The reservation is still the one that was written: the claim did not happen.
        val reserved = assertNotNull(store.followUp(TASK_ID), "the reservation was lost")
        assertEquals(FollowUpState.RESERVED, reserved.state)
        store.close()
    }

    @Test
    fun `a durable write that throws is a failed write`() {
        val store = store()
        assertEquals(true, store.reserveFollowUp(TASK_ID, followUp()), "the reservation was not stored")

        // The platform fails the write with an exception.
        store.durableWrite = { throw IllegalStateException("the storage is full") }

        assertEquals(
            TransferClaim.FAILED,
            store.claimTransfer(TASK_ID, followUp()),
            "the claim was reported as a claim although the write failed"
        )
        val reserved = assertNotNull(store.followUp(TASK_ID), "the reservation was lost")
        assertEquals(FollowUpState.RESERVED, reserved.state)
        store.close()
    }

    @Test
    fun `a durable write that fails does not remove the reservation`() {
        val store = store()
        assertEquals(true, store.reserveFollowUp(TASK_ID, followUp()), "the reservation was not stored")

        store.durableWrite = { false }

        assertEquals(
            false,
            store.completeTransfer(TASK_ID, EXECUTION_ID),
            "the removal of the reservation was reported although it was not written"
        )
        assertNotNull(store.followUp(TASK_ID), "the reservation was removed although the write failed")
        store.close()
    }

    @Test
    fun `a late durable write cannot replace a newer coalesced registration`() {
        val registrationWritten = CountDownLatch(1)
        val observedPreferences = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }

                    override fun apply() {
                        editor.apply()
                        registrationWritten.countDown()
                    }
                }
            }
        }
        val observedContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) = observedPreferences
        }
        val store = NativeExecutionStore(observedContext, transitionLock)
        val recoveredAtCommit = CompletableFuture<PersistedFollowUp?>()

        try {
            withDelayedReservation(store, write = { encoded ->
                commit(encoded).also {
                    // Reopen before this writer can run any further writes, as after a crash at commit.
                    if (!recoveredAtCommit.isDone) recoveredAtCommit.complete(store().followUp(TASK_ID))
                }
            }) { reservation, releaseWrite ->
                assertNull(store().followUp(TASK_ID), "the reservation appeared before commit")

                val claimStarted = CountDownLatch(1)
                val claim = FutureTask {
                    claimStarted.countDown()
                    store.claimTransfer(TASK_ID, followUp())
                }
                Thread(claim, "claim-follow-up").apply { isDaemon = true; start() }
                assertTrue(claimStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS))
                assertFalse(claim.isDone, "the claim overtook the reservation")

                releaseWrite.countDown()
                assertTrue(reservation.get(AWAIT_SECONDS, TimeUnit.SECONDS).accepted)
                assertEquals(followUp(), recoveredAtCommit.get(AWAIT_SECONDS, TimeUnit.SECONDS))
                assertEquals(TransferClaim.CLAIMED, claim.get(AWAIT_SECONDS, TimeUnit.SECONDS))
            }

            val newer = registration(generation = 2)
            store.register("another-task", newer)
            assertTrue(registrationWritten.await(AWAIT_SECONDS, TimeUnit.SECONDS))

            val restored = store()
            assertEquals(newer, restored.registration("another-task"), "the late write replaced the newer registration")
            assertEquals(newer.generation, restored.generation("another-task"))
            assertEquals(followUp().copy(state = FollowUpState.TRANSFERRING), restored.followUp(TASK_ID))
            assertTrue(store.completeTransfer(TASK_ID, EXECUTION_ID))
            assertNull(store().followUp(TASK_ID))
        } finally {
            store.close()
        }
    }

    @Test
    fun `the diagnostic timeout waits for a failed write and the reservation can be retried`() {
        checkDelayedFailure { false }
    }

    @Test
    fun `the diagnostic timeout waits for a write that throws and the reservation can be retried`() {
        checkDelayedFailure { throw IllegalStateException("the storage is full") }
    }

    private fun checkDelayedFailure(write: (String) -> Boolean) {
        val store = NativeExecutionStore(context, transitionLock)
        try {
            withDelayedReservation(store, write = write) { reservation, releaseWrite ->
                releaseWrite.countDown()
                assertFalse(reservation.get(AWAIT_SECONDS, TimeUnit.SECONDS).accepted)
                assertNull(store.followUp(TASK_ID))
                assertNull(store().followUp(TASK_ID))
            }

            store.durableWrite = null
            assertTrue(store.reserveFollowUp(TASK_ID, followUp()))
            assertEquals(mapOf(TASK_ID to followUp()), store().followUps())
        } finally {
            store.close()
        }
    }

    @Test
    fun `an interrupted caller waits for the commit and retains its interrupt status`() {
        val store = NativeExecutionStore(context, transitionLock)
        try {
            withDelayedReservation(store, interruptCaller = true, write = ::commit) { reservation, releaseWrite ->
                releaseWrite.countDown()
                assertEquals(
                    ReservationResult(accepted = true, interrupted = true),
                    reservation.get(AWAIT_SECONDS, TimeUnit.SECONDS)
                )
                assertEquals(followUp(), store().followUp(TASK_ID))
            }
        } finally {
            store.close()
        }
    }

    private data class ReservationResult(val accepted: Boolean, val interrupted: Boolean)

    private fun withDelayedReservation(
        store: NativeExecutionStore,
        interruptCaller: Boolean = false,
        write: (String) -> Boolean,
        verify: (Future<ReservationResult>, CountDownLatch) -> Unit
    ) {
        val writeStarted = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val waitsForCompletion = CompletableFuture<Boolean>()
        store.durableWrite = { encoded ->
            writeStarted.countDown()
            check(releaseWrite.await(AWAIT_SECONDS, TimeUnit.SECONDS))
            write(encoded)
        }
        store.awaitDurableWrite = { pending, timeoutMs ->
            when {
                timeoutMs == null -> {
                    waitsForCompletion.complete(Thread.holdsLock(transitionLock))
                    pending.get()
                }
                !waitsForCompletion.isDone -> {
                    check(writeStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS))
                    if (interruptCaller) Thread.currentThread().interrupt()
                    pending.get(0, TimeUnit.MILLISECONDS)
                }
                else -> pending.get(timeoutMs, TimeUnit.MILLISECONDS)
            }
        }
        val reservation = FutureTask {
            try {
                ReservationResult(store.reserveFollowUp(TASK_ID, followUp()), Thread.currentThread().isInterrupted)
            } finally {
                waitsForCompletion.complete(false)
            }
        }
        Thread(reservation, "reserve-follow-up").apply { isDaemon = true; start() }
        try {
            assertTrue(
                waitsForCompletion.get(AWAIT_SECONDS, TimeUnit.SECONDS),
                "the reservation must wait for the writer under the transition lock"
            )
            assertFalse(reservation.isDone)
            verify(reservation, releaseWrite)
        } finally {
            releaseWrite.countDown()
        }
    }

    @Test
    fun `the registration of a task is not written durably`() {
        val store = store()
        var durableWrites = 0
        store.durableWrite = { durableWrites++; true }

        // A registration is written with a delay: it must not pay for a disk write every
        // time it happens.
        store.register(TASK_ID, registration())

        assertEquals(
            0,
            durableWrites,
            "the registration was written durably - it must keep its coalesced write"
        )
        store.close()
    }

    private fun registration(generation: Long = 1) = RegisteredTask(
        workerClassName = "Sync",
        inputJson = "payload",
        constraints = Constraints(),
        deadlineMs = null,
        tags = emptySet(),
        generation = generation
    )

    @Test
    fun `a dropped follow-up is gone from the persisted state`() {
        val store = store()
        assertEquals(true, store.reserveFollowUp(TASK_ID, followUp()), "the reservation was not stored")

        assertEquals(listOf(followUp()), store.dropFollowUps(listOf(TASK_ID)))

        assertNull(
            NativeExecutionStore(context, Any()).followUp(TASK_ID),
            "the dropped follow-up is still on the disk"
        )
        store.close()
    }

    @Test
    fun `a failed drop does not report the reservation as removed and can be retried`() {
        val store = store()
        val reservation = followUp()
        assertTrue(store.reserveFollowUp(TASK_ID, reservation))
        store.durableWrite = { false }

        try {
            assertNull(store.dropFollowUps(listOf(TASK_ID)), "an unconfirmed drop was reported as successful")
            assertEquals(reservation, store.followUp(TASK_ID))
            assertEquals(reservation, store().followUp(TASK_ID))

            store.durableWrite = null
            assertEquals(emptyList(), store.dropFollowUps(listOf(TASK_ID), executionId = "another-execution"))
            assertEquals(reservation, store.followUp(TASK_ID))
            assertEquals(listOf(reservation), store.dropFollowUps(listOf(TASK_ID)))
            assertNull(store().followUp(TASK_ID))
        } finally {
            store.close()
        }
    }

    @Test
    fun `a failed cancellation leaves the registration and generation intact even after a coalesced write`() {
        val store = store()
        val task = registration()
        store.register(TASK_ID, task)
        assertTrue(store.reserveFollowUp(TASK_ID, followUp()))
        store.durableWrite = { throw IllegalStateException("the storage is full") }

        try {
            val cancelled = store.cancelRegistrations(listOf(TASK_ID))
            assertEquals(task, store.registration(TASK_ID), "the unconfirmed tombstone was published")
            assertNull(cancelled, "an unconfirmed cancellation was reported as successful")
            assertEquals(task.generation, store.generation(TASK_ID))
            assertEquals(followUp(), store.followUp(TASK_ID))

            store.register("other-task", task)
            store.close()
            val restored = store()
            assertEquals(task, restored.registration(TASK_ID))
            assertEquals(task.generation, restored.generation(TASK_ID))
            assertEquals(task, restored.registration("other-task"))
            assertEquals(followUp(), restored.followUp(TASK_ID))
            restored.close()
        } finally {
            store.close()
        }
    }

    companion object {
        private const val AWAIT_SECONDS = 5L
        private const val TASK_ID = "durability-task"
        private const val EXECUTION_ID = "66666666-6666-6666-6666-666666666666"
    }
}
