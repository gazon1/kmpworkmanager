@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.brewkits.kmpworkmanager.sample.logs

import co.touchlab.kermit.Severity
import dev.brewkits.kmpworkmanager.sample.utils.Logger
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for the Kermit -> [LogStore] bridge (issue #15): field forwarding, ordered delivery,
 * bounded pending work, and explicit shutdown/lifecycle semantics.
 *
 * A [StandardTestDispatcher] pauses the bridge's single consumer until [advanceUntilIdle], which
 * lets the burst/ordering tests deterministically control when the queue is drained.
 */
class LogStoreBridgeTest {

    @Test
    fun forwardsSeverityTagMessageTimestampAndThrowable() = runTest {
        LogStore.clear()
        val bridge = LogStoreBridge(dispatcher = StandardTestDispatcher(testScheduler))
        try {
            val failure = RuntimeException("bridge-boom")
            bridge.log(Severity.Error, "hello world", "TAG_X", failure)
            advanceUntilIdle()

            val logs = LogStore.logs.value
            assertEquals(1, logs.size)
            val record = logs.single()
            assertEquals(Logger.Level.ERROR, record.level)
            assertEquals("TAG_X", record.tag)
            assertTrue(record.message.contains("hello world"), "message should be forwarded")
            assertTrue(
                record.message.contains("bridge-boom"),
                "throwable stack trace should be forwarded without losing detail",
            )
            assertTrue(record.timestamp > 0, "timestamp should be populated")
        } finally {
            bridge.shutdown()
            advanceUntilIdle()
        }
    }

    @Test
    fun deliversEntriesToLogStoreInSendOrder() = runTest {
        LogStore.clear()
        val bridge = LogStoreBridge(
            dispatcher = StandardTestDispatcher(testScheduler),
            capacity = 64,
        )
        try {
            // Consumer is paused until advanceUntilIdle; send a sequential burst into the buffer.
            repeat(10) { i -> bridge.log(Severity.Info, "msg-$i", "ORD", null) }
            advanceUntilIdle()

            val messages = LogStore.logs.value.map { it.message }
            assertEquals((0 until 10).map { "msg-$it" }, messages, "single-consumer FIFO order")
        } finally {
            bridge.shutdown()
            advanceUntilIdle()
        }
    }

    @Test
    fun boundedQueueDoesNotCreateUnboundedPendingWorkAndDropsOldest() = runTest {
        LogStore.clear()
        val capacity = 4
        val bridge = LogStoreBridge(
            dispatcher = StandardTestDispatcher(testScheduler),
            capacity = capacity,
        )
        try {
            // Overflow a tiny, paused queue. trySend must not block and there is no per-log
            // coroutine; DROP_OLDEST keeps only the newest `capacity` pending records.
            repeat(1000) { i -> bridge.log(Severity.Info, "burst-$i", "B", null) }
            advanceUntilIdle()

            val logs = LogStore.logs.value
            assertTrue(logs.size <= capacity, "pending work must be bounded, was ${logs.size}")

            val messages = logs.map { it.message }
            assertTrue("burst-999" in messages, "newest records survive drop-oldest overflow")
            assertFalse("burst-0" in messages, "oldest pending records are evicted under burst")
        } finally {
            bridge.shutdown()
            advanceUntilIdle()
        }
    }

    @Test
    fun shutdownStopsConsumerAndPostShutdownLogDoesNotDeliverOrThrow() = runTest {
        LogStore.clear()
        val bridge = LogStoreBridge(dispatcher = StandardTestDispatcher(testScheduler))

        bridge.log(Severity.Info, "before-shutdown", "LIFE", null)
        advanceUntilIdle()
        assertEquals(1, LogStore.logs.value.size)

        bridge.shutdown()
        advanceUntilIdle()
        assertFalse(bridge.isConsumerActive, "consumer scope should be stopped after shutdown")

        // A closed channel makes trySend return a failed result (not throw); nothing is delivered.
        bridge.log(Severity.Info, "after-shutdown", "LIFE", null)
        advanceUntilIdle()
        assertEquals(1, LogStore.logs.value.size, "no entries should be delivered after shutdown")
    }

    @Test
    fun severityMappingCoversAllKermitLevels() {
        assertEquals(Logger.Level.DEBUG_LEVEL, Severity.Verbose.toSampleLogLevel())
        assertEquals(Logger.Level.DEBUG_LEVEL, Severity.Debug.toSampleLogLevel())
        assertEquals(Logger.Level.INFO, Severity.Info.toSampleLogLevel())
        assertEquals(Logger.Level.WARN, Severity.Warn.toSampleLogLevel())
        assertEquals(Logger.Level.ERROR, Severity.Error.toSampleLogLevel())
        // Assert is not logged by the sample; fold it into error rather than dropping.
        assertEquals(Logger.Level.ERROR, Severity.Assert.toSampleLogLevel())
    }
}
