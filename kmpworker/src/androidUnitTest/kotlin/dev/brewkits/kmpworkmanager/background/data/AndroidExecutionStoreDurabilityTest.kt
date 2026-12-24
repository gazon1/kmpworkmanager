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
import java.util.concurrent.CountDownLatch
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
 * not find, and the follow-up it holds is lost. A write that fails - with a false, with an
 * exception or with a timeout - therefore has to stop the transition it belongs to: the
 * state of the moment stays as it was, and the caller learns that the transition did not
 * happen.
 *
 * The registrations are the other way round: they are written with a delay, because a task
 * that is enqueued in a loop must not pay for a disk write every time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidExecutionStoreDurabilityTest {

    private lateinit var context: Context

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    /** A store of its own - the persisted state is the one of the moment. */
    private fun store(): NativeExecutionStore = NativeExecutionStore(context, Any())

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
        val preferences = context.getSharedPreferences("kmp_execution_slots", Context.MODE_PRIVATE)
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
        val store = NativeExecutionStore(observedContext, Any())
        val transferring = followUp("another-execution").copy(state = FollowUpState.TRANSFERRING)
        assertTrue(store.reserveFollowUp("another-task", transferring))
        val writeStarted = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        store.durableWrite = { encoded ->
            writeStarted.countDown()
            check(releaseWrite.await(5, TimeUnit.SECONDS))
            preferences.edit().putString("state", encoded).commit()
        }
        store.awaitDurableWrite = { write ->
            check(writeStarted.await(5, TimeUnit.SECONDS))
            write.get(0, TimeUnit.MILLISECONDS)
        }

        try {
            assertFalse(store.reserveFollowUp(TASK_ID, followUp()))
            assertEquals(0L, writeStarted.count)
            assertNull(store.followUp(TASK_ID))
            assertEquals(TransferClaim.FAILED, store.claimTransfer("another-task", transferring, takeOver = true))

            val newer = registration(generation = 2)
            store.register(TASK_ID, newer)
            releaseWrite.countDown()
            assertTrue(registrationWritten.await(5, TimeUnit.SECONDS))

            val restored = store()
            assertEquals(newer, restored.registration(TASK_ID), "the late write replaced the newer registration")
            assertEquals(newer.generation, restored.generation(TASK_ID))
            assertNull(restored.followUp(TASK_ID), "the coalesced write kept the timed-out reservation")
            assertEquals(transferring, restored.followUp("another-task"))
            restored.close()

            store.durableWrite = null
            store.awaitDurableWrite = { it.get(5, TimeUnit.SECONDS) }
            assertEquals(TransferClaim.CLAIMED, store.claimTransfer("another-task", transferring, takeOver = true))
        } finally {
            releaseWrite.countDown()
            store.close()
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
        private const val TASK_ID = "durability-task"
        private const val EXECUTION_ID = "66666666-6666-6666-6666-666666666666"
    }
}
