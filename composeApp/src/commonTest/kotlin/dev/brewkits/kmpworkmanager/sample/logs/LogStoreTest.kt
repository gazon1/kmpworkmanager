package dev.brewkits.kmpworkmanager.sample.logs

import dev.brewkits.kmpworkmanager.sample.utils.Logger
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Retention/cap behavior for the in-app [LogStore] (issue #15).
 *
 * LogStore is a global singleton, so every test starts from [LogStore.clear]. The one-hour
 * retention is exercised with caller-supplied entry timestamps: the store prunes entries whose
 * age reaches the limit on the next add, so an already-old entry is evicted when it is inserted.
 */
class LogStoreTest {

    private fun entry(
        message: String,
        ageMs: Long = 0L,
        tag: String = "T",
        level: Logger.Level = Logger.Level.INFO,
    ): LogEntry {
        val now = Clock.System.now().toEpochMilliseconds()
        return LogEntry(timestamp = now - ageMs, level = level, tag = tag, message = message)
    }

    @Test
    fun keepsAtMost500Entries() = runTest {
        LogStore.clear()

        repeat(600) { i -> LogStore.add(entry(message = "msg-$i")) }

        val logs = LogStore.logs.value
        assertEquals(500, logs.size, "LogStore must retain at most 500 entries")
        // takeLast(500) over 600 inserts keeps the newest 500 (msg-100 .. msg-599).
        assertEquals("msg-100", logs.first().message)
        assertEquals("msg-599", logs.last().message)
    }

    @Test
    fun entriesOlderThanOneHourArePruned() = runTest {
        LogStore.clear()

        LogStore.add(entry(message = "fresh"))
        // An entry already two hours old is pruned by the retention filter on this same add.
        LogStore.add(entry(message = "ancient", ageMs = 2L * 60 * 60 * 1000))

        val messages = LogStore.logs.value.map { it.message }
        assertTrue("fresh" in messages, "recent entry must be retained")
        assertFalse("ancient" in messages, "entries older than one hour must not be retained")
    }

    @Test
    fun entryJustUnderOneHourIsRetained() = runTest {
        LogStore.clear()

        // 59 minutes old: still inside the one-hour window (60s margin avoids clock-edge flakiness).
        LogStore.add(entry(message = "almost-old", ageMs = 59L * 60 * 1000))

        val messages = LogStore.logs.value.map { it.message }
        assertTrue("almost-old" in messages, "59-minute-old entry should still be retained")
    }

    @Test
    fun clearRemovesAllEntries() = runTest {
        LogStore.clear()

        repeat(10) { i -> LogStore.add(entry(message = "m-$i")) }
        assertEquals(10, LogStore.logs.value.size)

        LogStore.clear()
        assertEquals(0, LogStore.logs.value.size)
    }
}
