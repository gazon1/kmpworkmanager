package dev.brewkits.kmpworkmanager.persistence

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileEventStoreTest {

    private val json = KmpWorkManagerRuntime.json
    private lateinit var file: InMemoryEventFileAccess
    private var nowMs = 1_000_000L
    private var idCounter = 0

    @BeforeTest
    fun setUp() {
        file = InMemoryEventFileAccess()
        nowMs = 1_000_000L
        idCounter = 0
    }

    @Test
    fun saveEvent_appendsSerializedEventAndReturnsGeneratedId() = runTest {
        val eventStore = createStore()

        val id = eventStore.saveEvent(TaskCompletionEvent("Task1", true, "Done"))

        assertEquals("id-0", id)
        assertEquals(1, file.lines.size)
        assertEquals(1_048_576L, file.appendMinimumFreeBytes)

        val stored = json.decodeFromString<StoredEvent>(file.lines.single())
        assertEquals(id, stored.id)
        assertEquals("Task1", stored.event.taskName)
        assertTrue(stored.event.success)
        assertFalse(stored.consumed)
        assertEquals(nowMs, stored.timestamp)
    }

    @Test
    fun saveEvent_whenFileAccessRejectsWrite_throwsInsteadOfReturningId() = runTest {
        file.failAppend = true
        val eventStore = createStore()

        assertFailsWith<IllegalStateException> {
            eventStore.saveEvent(TaskCompletionEvent("Task1", true, "Done"))
        }
        assertEquals(0, file.lines.size)
    }

    @Test
    fun getUnconsumedEvents_filtersConsumedAndSortsByTimestamp() = runTest {
        seedEvent(id = "3", taskName = "Three", timestamp = 3_000L)
        seedEvent(id = "1", taskName = "One", timestamp = 1_000L)
        seedEvent(id = "2", taskName = "Two", timestamp = 2_000L, consumed = true)
        seedEvent(id = "4", taskName = "Four", timestamp = 4_000L)

        val events = createStore().getUnconsumedEvents()

        assertEquals(listOf("1", "3", "4"), events.map { it.id })
    }

    @Test
    fun malformedAndTruncatedLines_arePreservedWhenMarkingConsumed() = runTest {
        seedEvent(id = "good-1", taskName = "Good1", timestamp = 1_000L)
        val broken = "{broken json"
        file.lines.add(broken)
        file.lines.add("")
        val truncated = "{\"id\":\"truncated\""
        file.lines.add(truncated)
        val good2Line = seedEvent(id = "good-2", taskName = "Good2", timestamp = 2_000L)

        val eventStore = createStore()

        assertEquals(listOf("good-1", "good-2"), eventStore.getUnconsumedEvents().map { it.id })
        assertEquals(4, eventStore.getEventCount())

        eventStore.markEventConsumed("good-1")

        assertEquals(1, file.replaceCount)
        assertEquals(4, file.lines.size)
        assertEquals(broken, file.lines[1])
        assertEquals(truncated, file.lines[2])
        assertEquals(good2Line, file.lines[3])

        val good1 = json.decodeFromString<StoredEvent>(file.lines[0])
        val good2 = json.decodeFromString<StoredEvent>(file.lines[3])
        assertEquals("good-1", good1.id)
        assertTrue(good1.consumed)
        assertEquals("good-2", good2.id)
        assertFalse(good2.consumed)
    }

    @Test
    fun markEventConsumed_marksEveryEventWithDuplicateId() = runTest {
        seedEvent(id = "dup", taskName = "First", timestamp = 1_000L)
        seedEvent(id = "other", taskName = "Second", timestamp = 2_000L)
        seedEvent(id = "dup", taskName = "Third", timestamp = 3_000L)

        val eventStore = createStore()
        eventStore.markEventConsumed("dup")

        assertEquals(listOf("other"), eventStore.getUnconsumedEvents().map { it.id })
        val stored = file.lines.map { json.decodeFromString<StoredEvent>(it) }
        assertEquals(2, stored.count { it.id == "dup" && it.consumed })
    }

    @Test
    fun markEventConsumed_isIdempotentAndDoesNotRewriteUnknownId() = runTest {
        seedEvent(id = "e1", taskName = "E1", timestamp = 1_000L)
        val eventStore = createStore()

        eventStore.markEventConsumed("e1")
        assertEquals(1, file.replaceCount)
        val afterFirstWrite = file.lines.toList()

        eventStore.markEventConsumed("e1")
        assertEquals(1, file.replaceCount)
        assertEquals(afterFirstWrite, file.lines)

        eventStore.markEventConsumed("missing-id")
        assertEquals(1, file.replaceCount)
        assertEquals(afterFirstWrite, file.lines)
    }

    @Test
    fun clearOldEvents_deletesEventsAtOrBeforeCutoffAndKeepsNewerEvents() = runTest {
        nowMs = 10_000L
        seedEvent(id = "old", taskName = "Old", timestamp = nowMs - 2_000L)
        seedEvent(id = "boundary", taskName = "Boundary", timestamp = nowMs - 1_000L)
        seedEvent(id = "recent", taskName = "Recent", timestamp = nowMs - 500L)

        val eventStore = createStore()
        val deleted = eventStore.clearOldEvents(olderThanMs = 1_000L)

        assertEquals(2, deleted)
        assertEquals(listOf("recent"), eventStore.getUnconsumedEvents().map { it.id })
        assertEquals(1, file.replaceCount)
    }

    @Test
    fun clearOldEvents_withoutDeletions_doesNotRewriteFile() = runTest {
        nowMs = 10_000L
        seedEvent(id = "recent", taskName = "Recent", timestamp = nowMs - 1L)

        val eventStore = createStore()
        val deleted = eventStore.clearOldEvents(olderThanMs = 7L * 24L * 3_600_000L)

        assertEquals(0, deleted)
        assertEquals(0, file.replaceCount)
        assertEquals(1, file.lines.size)
    }

    @Test
    fun clearOldEvents_preservesMalformedLinesWhileDeletingOnlyValidOldEvents() = runTest {
        nowMs = 10_000L
        seedEvent(id = "old", taskName = "Old", timestamp = nowMs - 2_000L)
        val broken = "{broken-old"
        file.lines.add(broken)
        val recentLine = seedEvent(id = "recent", taskName = "Recent", timestamp = nowMs - 500L)
        val truncated = "{truncated-old"
        file.lines.add(truncated)

        val eventStore = createStore()
        val deleted = eventStore.clearOldEvents(olderThanMs = 1_000L)

        assertEquals(1, deleted)
        assertEquals(1, file.replaceCount)
        assertEquals(listOf(broken, recentLine, truncated), file.lines)
        assertEquals(listOf("recent"), eventStore.getUnconsumedEvents().map { it.id })
    }

    @Test
    fun saveEvent_autoCleanupAppliesConsumedAndUnconsumedRetention() = runTest {
        nowMs = 10_000L
        val config = EventStoreConfig(
            maxEvents = 100,
            consumedEventRetentionMs = 1_000L,
            unconsumedEventRetentionMs = 5_000L,
            autoCleanup = true,
            cleanupIntervalMs = 0L
        )

        seedEvent(id = "consumed-old", taskName = "ConsumedOld", timestamp = nowMs - 2_000L, consumed = true)
        seedEvent(id = "consumed-recent", taskName = "ConsumedRecent", timestamp = nowMs - 500L, consumed = true)
        seedEvent(id = "unconsumed-old", taskName = "UnconsumedOld", timestamp = nowMs - 6_000L)
        seedEvent(id = "unconsumed-recent", taskName = "UnconsumedRecent", timestamp = nowMs - 1_000L)

        val eventStore = createStore(config)
        val newId = eventStore.saveEvent(TaskCompletionEvent("New", true, "new"))

        val stored = file.lines.map { json.decodeFromString<StoredEvent>(it) }
        assertEquals(
            setOf("consumed-recent", "unconsumed-recent", newId),
            stored.map { it.id }.toSet()
        )
        assertEquals(1, file.replaceCount)
    }

    @Test
    fun saveEvent_autoCleanupEnforcesMaxEventsByKeepingNewestEvents() = runTest {
        nowMs = 10_000L
        val config = EventStoreConfig(
            maxEvents = 2,
            consumedEventRetentionMs = Long.MAX_VALUE,
            unconsumedEventRetentionMs = Long.MAX_VALUE,
            autoCleanup = true,
            cleanupIntervalMs = 0L
        )

        seedEvent(id = "e1", taskName = "E1", timestamp = 1_000L)
        seedEvent(id = "e2", taskName = "E2", timestamp = 2_000L)
        seedEvent(id = "e3", taskName = "E3", timestamp = 3_000L)

        val eventStore = createStore(config)
        val newId = eventStore.saveEvent(TaskCompletionEvent("E4", true, "e4"))

        val stored = file.lines.map { json.decodeFromString<StoredEvent>(it) }
        assertEquals(setOf("e3", newId), stored.map { it.id }.toSet())
        assertEquals(listOf("e3", newId), eventStore.getUnconsumedEvents().map { it.id })
    }

    @Test
    fun autoCleanup_preservesMalformedLinesDuringRetentionCleanup() = runTest {
        nowMs = 10_000L
        val config = EventStoreConfig(
            maxEvents = 100,
            consumedEventRetentionMs = 1_000L,
            unconsumedEventRetentionMs = 10_000L,
            autoCleanup = true,
            cleanupIntervalMs = 0L
        )

        val brokenBefore = "{broken-before"
        file.lines.add(brokenBefore)
        seedEvent(id = "consumed-old", taskName = "Old", timestamp = nowMs - 2_000L, consumed = true)
        val brokenMiddle = "{broken-middle"
        file.lines.add(brokenMiddle)
        val recentLine = seedEvent(id = "consumed-recent", taskName = "Recent", timestamp = nowMs - 500L, consumed = true)
        val brokenAfter = "{broken-after"
        file.lines.add(brokenAfter)

        val eventStore = createStore(config)
        val newId = eventStore.saveEvent(TaskCompletionEvent("New", true, "new"))

        assertEquals(1, file.replaceCount)
        assertEquals(listOf(brokenBefore, brokenMiddle, recentLine, brokenAfter), file.lines.dropLast(1))
        val newLine = file.lines.last()
        assertTrue(newLine.contains(newId))
        assertFalse(file.lines.any { it.contains("consumed-old") })

        val stored = file.lines.mapNotNull { runCatching { json.decodeFromString<StoredEvent>(it) }.getOrNull() }
        assertEquals(setOf("consumed-recent", newId), stored.map { it.id }.toSet())
    }

    @Test
    fun autoCleanup_maxEventsKeepsNewestValidEventsAndPreservesMalformedLines() = runTest {
        nowMs = 10_000L
        val config = EventStoreConfig(
            maxEvents = 2,
            consumedEventRetentionMs = Long.MAX_VALUE,
            unconsumedEventRetentionMs = Long.MAX_VALUE,
            autoCleanup = true,
            cleanupIntervalMs = 0L
        )

        val broken1 = "{broken-1"
        file.lines.add(broken1)
        seedEvent(id = "e1", taskName = "E1", timestamp = 1_000L)
        val broken2 = "{broken-2"
        file.lines.add(broken2)
        seedEvent(id = "e2", taskName = "E2", timestamp = 2_000L)
        val e3Line = seedEvent(id = "e3", taskName = "E3", timestamp = 3_000L)
        val broken3 = "{broken-3"
        file.lines.add(broken3)

        val eventStore = createStore(config)
        val newId = eventStore.saveEvent(TaskCompletionEvent("E4", true, "e4"))

        assertEquals(1, file.replaceCount)
        assertEquals(listOf(broken1, broken2, e3Line, broken3), file.lines.dropLast(1))
        val newLine = file.lines.last()
        assertTrue(newLine.contains(newId))

        val stored = file.lines.mapNotNull { runCatching { json.decodeFromString<StoredEvent>(it) }.getOrNull() }
        assertEquals(listOf("e3", newId), stored.sortedBy { it.timestamp }.map { it.id })
        assertEquals(listOf("e3", newId), eventStore.getUnconsumedEvents().map { it.id })
    }

    @Test
    fun cancellationDuringCleanupReplace_propagatesToCaller() = runTest {
        nowMs = 10_000L
        val config = EventStoreConfig(
            maxEvents = 100,
            consumedEventRetentionMs = 1_000L,
            unconsumedEventRetentionMs = 10_000L,
            autoCleanup = true,
            cleanupIntervalMs = 0L
        )
        seedEvent(id = "old-consumed", taskName = "Old", timestamp = nowMs - 2_000L, consumed = true)

        val replaceEntered = CompletableDeferred<Unit>()
        val replaceGate = CompletableDeferred<Unit>()
        file.replaceEntered = replaceEntered
        file.replaceGate = replaceGate

        val eventStore = createStore(config)
        val deferred = async { eventStore.saveEvent(TaskCompletionEvent("New", true, "new")) }

        replaceEntered.await()
        deferred.cancel()

        assertFailsWith<CancellationException> {
            deferred.await()
        }
        replaceGate.complete(Unit)
    }

    @Test
    fun cleanupFailureDoesNotFailSuccessfulSaveAndAllowsRetry() = runTest {
        nowMs = 1_000_000_000_000L
        val config = EventStoreConfig(
            maxEvents = 100,
            consumedEventRetentionMs = 1_000L,
            unconsumedEventRetentionMs = 10_000L,
            autoCleanup = true,
            cleanupIntervalMs = 300_000L
        )
        seedEvent(id = "old-consumed", taskName = "Old", timestamp = nowMs - 2_000L, consumed = true)

        val eventStore = createStore(config)

        file.replaceError = IllegalStateException("atomic replace failed")
        val firstId = eventStore.saveEvent(TaskCompletionEvent("New1", true, "new1"))
        assertEquals("id-0", firstId)
        assertEquals(1, file.replaceCount)

        file.replaceError = null
        val secondId = eventStore.saveEvent(TaskCompletionEvent("New2", true, "new2"))
        assertEquals("id-1", secondId)
        assertEquals(2, file.replaceCount)

        val stored = file.lines.map { json.decodeFromString<StoredEvent>(it) }
        assertEquals(setOf(firstId, secondId), stored.map { it.id }.toSet())
        assertFalse(file.lines.any { it.contains("old-consumed") })
        assertEquals(2, eventStore.getUnconsumedEvents().size)
    }

    @Test
    fun cancellationDuringUnconsumedRead_propagatesToCaller() = runTest {
        seedEvent(id = "e1", taskName = "E1", timestamp = 1_000L)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        file.readEntered = entered
        file.readGate = gate
        val eventStore = createStore()

        val deferred = async { eventStore.getUnconsumedEvents() }
        entered.await()
        deferred.cancel()

        assertFailsWith<CancellationException> { deferred.await() }
        gate.complete(Unit)
    }

    @Test
    fun cancellationDuringCountRead_propagatesToCaller() = runTest {
        seedEvent(id = "e1", taskName = "E1", timestamp = 1_000L)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        file.readEntered = entered
        file.readGate = gate
        val eventStore = createStore()

        val deferred = async { eventStore.getEventCount() }
        entered.await()
        deferred.cancel()

        assertFailsWith<CancellationException> { deferred.await() }
        gate.complete(Unit)
    }

    @Test
    fun cancellationDuringMarkReplace_propagatesToCaller() = runTest {
        seedEvent(id = "e1", taskName = "E1", timestamp = 1_000L)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        file.replaceEntered = entered
        file.replaceGate = gate
        val eventStore = createStore()

        val deferred = async { eventStore.markEventConsumed("e1") }
        entered.await()
        deferred.cancel()

        assertFailsWith<CancellationException> { deferred.await() }
        gate.complete(Unit)
    }

    @Test
    fun cancellationDuringClearOldReplace_propagatesToCaller() = runTest {
        nowMs = 10_000L
        seedEvent(id = "old", taskName = "Old", timestamp = nowMs - 2_000L)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        file.replaceEntered = entered
        file.replaceGate = gate
        val eventStore = createStore()

        val deferred = async { eventStore.clearOldEvents(olderThanMs = 1_000L) }
        entered.await()
        deferred.cancel()

        assertFailsWith<CancellationException> { deferred.await() }
        gate.complete(Unit)
    }

    @Test
    fun cancellationDuringClearAll_propagatesToCaller() = runTest {
        seedEvent(id = "e1", taskName = "E1", timestamp = 1_000L)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        file.clearEntered = entered
        file.clearGate = gate
        val eventStore = createStore()

        val deferred = async { eventStore.clearAll() }
        entered.await()
        deferred.cancel()

        assertFailsWith<CancellationException> { deferred.await() }
        gate.complete(Unit)
    }

    @Test
    fun successfulCleanupUpdatesTimestampAndSkipsNextRunBeforeInterval() = runTest {
        nowMs = 1_000_000_000_000L
        val config = EventStoreConfig(
            maxEvents = 100,
            consumedEventRetentionMs = 1_000L,
            unconsumedEventRetentionMs = Long.MAX_VALUE,
            autoCleanup = true,
            cleanupIntervalMs = 60_000L
        )
        seedEvent(id = "old-consumed", taskName = "Old", timestamp = nowMs - 2_000L, consumed = true)
        val eventStore = createStore(config)

        val firstId = eventStore.saveEvent(TaskCompletionEvent("New1", true, "new1"))
        assertEquals(1, file.replaceCount)
        val readsAfterFirstCleanup = file.readCount

        nowMs += 1_000L
        val secondId = eventStore.saveEvent(TaskCompletionEvent("New2", true, "new2"))
        assertEquals(1, file.replaceCount)
        assertEquals(readsAfterFirstCleanup, file.readCount)

        nowMs += 61_000L
        val thirdId = eventStore.saveEvent(TaskCompletionEvent("New3", true, "new3"))
        assertEquals(readsAfterFirstCleanup + 1, file.readCount)
        assertEquals(1, file.replaceCount)

        val stored = file.lines.map { json.decodeFromString<StoredEvent>(it) }
        assertEquals(setOf(firstId, secondId, thirdId), stored.map { it.id }.toSet())
    }

    private fun createStore(
        config: EventStoreConfig = EventStoreConfig(autoCleanup = false)
    ): FileEventStore {
        return FileEventStore(
            fileAccess = file,
            config = config,
            idGenerator = { "id-${idCounter++}" },
            now = { nowMs },
            json = json
        )
    }

    private fun seedEvent(
        id: String,
        taskName: String,
        timestamp: Long,
        consumed: Boolean = false
    ): String {
        val storedEvent = StoredEvent(
            id = id,
            event = TaskCompletionEvent(taskName, true, "message-$taskName"),
            timestamp = timestamp,
            consumed = consumed
        )
        val line = json.encodeToString(storedEvent)
        file.lines.add(line)
        return line
    }

    private class InMemoryEventFileAccess : EventStoreFileAccess {
        val lines = mutableListOf<String>()
        var appendMinimumFreeBytes: Long? = null
        var replaceCount = 0
        var clearCount = 0
        var failAppend = false
        var replaceEntered: CompletableDeferred<Unit>? = null
        var replaceGate: CompletableDeferred<Unit>? = null
        var replaceError: Throwable? = null
        var readCount = 0
        var readEntered: CompletableDeferred<Unit>? = null
        var readGate: CompletableDeferred<Unit>? = null
        var clearEntered: CompletableDeferred<Unit>? = null
        var clearGate: CompletableDeferred<Unit>? = null

        override suspend fun sizeBytes(): Long = lines.sumOf { it.length.toLong() + 1L }

        override suspend fun forEachNonBlankLine(action: (String) -> Unit) {
            readCount += 1
            readEntered?.complete(Unit)
            readGate?.await()
            lines.filter { it.isNotBlank() }.forEach(action)
        }

        override suspend fun appendLine(line: String, minimumFreeBytes: Long) {
            appendMinimumFreeBytes = minimumFreeBytes
            if (failAppend) {
                throw IllegalStateException("disk critically low (0 bytes) — event not persisted")
            }
            lines.add(line)
        }

        override suspend fun replaceAtomically(lines: List<String>) {
            replaceCount++
            replaceEntered?.complete(Unit)
            replaceGate?.await()
            replaceError?.let { throw it }
            this.lines.clear()
            this.lines.addAll(lines)
        }

        override suspend fun clear() {
            clearCount++
            clearEntered?.complete(Unit)
            clearGate?.await()
            lines.clear()
        }
    }
}
