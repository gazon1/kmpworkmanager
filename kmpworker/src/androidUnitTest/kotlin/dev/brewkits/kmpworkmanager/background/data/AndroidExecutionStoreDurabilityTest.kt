package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
    fun `the registration of a task is not written durably`() {
        val store = store()
        var durableWrites = 0
        store.durableWrite = { durableWrites++; true }

        // A registration is written with a delay: it must not pay for a disk write every
        // time it happens.
        store.register(
            TASK_ID,
            RegisteredTask(
                workerClassName = "Sync",
                inputJson = "payload",
                constraints = Constraints(),
                deadlineMs = null,
                tags = emptySet()
            )
        )

        assertEquals(
            0,
            durableWrites,
            "the registration was written durably - it must keep its coalesced write"
        )
        store.close()
    }

    @Test
    fun `a dropped follow-up is gone from the persisted state`() {
        val store = store()
        assertEquals(true, store.reserveFollowUp(TASK_ID, followUp()), "the reservation was not stored")

        store.dropFollowUps(listOf(TASK_ID))

        assertNull(
            NativeExecutionStore(context, Any()).followUp(TASK_ID),
            "the dropped follow-up is still on the disk"
        )
        store.close()
    }

    companion object {
        private const val TASK_ID = "durability-task"
        private const val EXECUTION_ID = "66666666-6666-6666-6666-666666666666"
    }
}
