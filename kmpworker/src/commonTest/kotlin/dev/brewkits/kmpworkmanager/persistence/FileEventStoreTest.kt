package dev.brewkits.kmpworkmanager.persistence

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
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
    fun malformedAndTruncatedLines_areSkippedAndDroppedOnRewrite() = runTest {
        seedEvent(id = "good-1", taskName = "Good1", timestamp = 1_000L)
        file.lines.add("{broken json")
        file.lines.add("")
        file.lines.add("{\"id\":\"truncated\"")
        seedEvent(id = "good-2", taskName = "Good2", timestamp = 2_000L)

        val eventStore = createStore()

        assertEquals(listOf("good-1", "good-2"), eventStore.getUnconsumedEvents().map { it.id })
        assertEquals(4, eventStore.getEventCount())

        eventStore.markEventConsumed("good-1")

        assertEquals(2, file.lines.size)
        val rewritten = file.lines.map { json.decodeFromString<StoredEvent>(it) }
        assertTrue(rewritten.single { it.id == "good-1" }.consumed)
        assertFalse(rewritten.single { it.id == "good-2" }.consumed)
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
    ) {
        val storedEvent = StoredEvent(
            id = id,
            event = TaskCompletionEvent(taskName, true, "message-$taskName"),
            timestamp = timestamp,
            consumed = consumed
        )
        file.lines.add(json.encodeToString(storedEvent))
    }

    private class InMemoryEventFileAccess : EventStoreFileAccess {
        val lines = mutableListOf<String>()
        var appendMinimumFreeBytes: Long? = null
        var replaceCount = 0
        var clearCount = 0
        var failAppend = false

        override suspend fun sizeBytes(): Long = lines.sumOf { it.length.toLong() + 1L }

        override suspend fun forEachNonBlankLine(action: (String) -> Unit) {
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
            this.lines.clear()
            this.lines.addAll(lines)
        }

        override suspend fun clear() {
            clearCount++
            lines.clear()
        }
    }
}
