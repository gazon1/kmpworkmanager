package dev.brewkits.kmpworkmanager.persistence

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistent storage for task completion events.
 *
 * Events are stored to survive app restarts and force-quits,
 * ensuring no event loss when UI is not actively listening.
 *
 * Implementation Strategy:
 * - Android: SQLDelight with SQLite database
 * - iOS: File-based storage (IosFileStorage) for consistency
 *
 * Lifecycle:
 * 1. Worker completes task → emit to EventBus + saveEvent()
 * 2. App launches → getUnconsumedEvents() + replay to EventBus
 * 3. UI processes event → markEventConsumed()
 * 4. Periodic cleanup → clearOldEvents()
 *
 * Performance:
 * - Target: <100ms for getUnconsumedEvents()
 * - Auto-cleanup events older than 7 days
 * - Maximum 1000 events stored
 */
interface EventStore {

    /**
     * Saves an event to persistent storage.
     *
     * Implementations must return an id **only** when the event actually reached storage. A
     * path that declines to write (a disk-space guard, an unwritable file) has to throw, not
     * return a freshly minted id: the caller cannot tell the two apart, and a fabricated id
     * turns a silent data loss into a logged success that no later lookup can resolve.
     *
     * [dev.brewkits.kmpworkmanager.background.domain.TaskEventManager.emit] catches, logs, still
     * publishes to `TaskEventBus` so live UI is unaffected, and returns `null` — persistence is
     * best-effort by design, but it reports honestly.
     *
     * @param event The event to save
     * @return Unique event ID for tracking
     * @throws Exception if the event could not be persisted
     */
    suspend fun saveEvent(event: TaskCompletionEvent): String

    /**
     * Retrieves all events that have not been consumed by the UI.
     *
     * Events are ordered by timestamp (oldest first).
     *
     * @return List of unconsumed events
     */
    suspend fun getUnconsumedEvents(): List<StoredEvent>

    /**
     * Marks an event as consumed by the UI.
     *
     * Consumed events are eligible for cleanup but remain in storage
     * for a grace period (configurable, default 1 hour).
     *
     * @param eventId The ID of the event to mark as consumed
     */
    suspend fun markEventConsumed(eventId: String)

    /**
     * Removes events older than the specified time.
     *
     * @param olderThanMs Maximum age in milliseconds — events older than this duration are deleted
     *   (e.g., pass 86_400_000 to delete events older than 24 hours)
     * @return Number of events deleted
     */
    suspend fun clearOldEvents(olderThanMs: Long): Int

    /**
     * Deletes all events from storage.
     * Use with caution - primarily for testing.
     */
    suspend fun clearAll()

    /**
     * Returns the total number of events in storage.
     * Useful for monitoring and debugging.
     */
    suspend fun getEventCount(): Int
}

/**
 * Event with additional metadata for persistence.
 *
 * @property id Unique identifier for this event
 * @property event The actual task completion event
 * @property timestamp When the event was created (milliseconds since epoch)
 * @property consumed Whether the UI has processed this event
 */
@Serializable
data class StoredEvent(
    val id: String,
    val event: TaskCompletionEvent,
    val timestamp: Long,
    val consumed: Boolean = false
)

/**
 * Configuration for event storage behavior.
 */
data class EventStoreConfig(
    /**
     * Maximum number of events to keep in storage.
     * Oldest events are deleted when limit is exceeded.
     */
    val maxEvents: Int = 1000,

    /**
     * How long to keep consumed events (in milliseconds).
     * Default: 1 hour
     */
    val consumedEventRetentionMs: Long = 3_600_000L, // 1 hour

    /**
     * How long to keep unconsumed events (in milliseconds).
     * Default: 7 days
     */
    val unconsumedEventRetentionMs: Long = 7 * 24 * 3_600_000L, // 7 days

    /**
     * Whether to auto-cleanup on each write operation.
     * If false, cleanup must be triggered manually.
     */
    val autoCleanup: Boolean = true,

    /**
     * Minimum time between cleanup runs (in milliseconds).
     * Default: 5 minutes (300000ms)
     * Replaces probabilistic 10% cleanup with time-based strategy.
     */
    val cleanupIntervalMs: Long = 300_000L, // 5 minutes

    /**
     * Trigger cleanup when file size exceeds this threshold (in bytes).
     * Default: 1MB (1048576 bytes)
     */
    val cleanupFileSizeThresholdBytes: Long = 1_048_576L // 1MB
)

internal interface EventStoreFileAccess {
    suspend fun sizeBytes(): Long
    suspend fun forEachNonBlankLine(action: (String) -> Unit)
    suspend fun appendLine(line: String, minimumFreeBytes: Long)
    suspend fun replaceAtomically(lines: List<String>)
    suspend fun clear()
}

@Suppress("TooGenericExceptionCaught")
internal class FileEventStore(
    private val fileAccess: EventStoreFileAccess,
    private val config: EventStoreConfig = EventStoreConfig(),
    private val idGenerator: () -> String,
    private val now: () -> Long = { currentTimeMillis() },
    private val json: Json = KmpWorkManagerRuntime.json,
    /**
     * Guards the read-modify-write sequences of this store (read the file, decide,
     * write the file back) and protects [lastCleanupTimeMs].
     *
     * A platform whose storage file is shared by several store instances passes a
     * process-wide mutex here: with a per-instance mutex two instances would read the
     * same file, decide based on that stale snapshot and write it back, losing each
     * other's updates.
     */
    private val mutex: Mutex = Mutex()
) : EventStore {

    private var lastCleanupTimeMs: Long = 0L

    private data class StoredRecord(val raw: String, val event: StoredEvent?)

    override suspend fun saveEvent(event: TaskCompletionEvent): String = mutex.withLock {
        try {
            val eventId = idGenerator()
            val storedEvent = StoredEvent(
                id = eventId,
                event = event,
                timestamp = now(),
                consumed = false
            )
            val line = json.encodeToString(storedEvent)
            fileAccess.appendLine(line, MIN_FREE_SPACE_BYTES)

            if (config.autoCleanup) {
                var cleanupRan = false
                var cleanupSucceeded = false
                try {
                    if (shouldPerformCleanup(storedEvent.timestamp)) {
                        cleanupRan = true
                        performCleanup(storedEvent.timestamp)
                        cleanupSucceeded = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(LogTags.SCHEDULER, "EventStore: Cleanup failed", e)
                }

                if (cleanupRan && cleanupSucceeded) {
                    lastCleanupTimeMs = storedEvent.timestamp
                }
            }

            eventId
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "EventStore: Failed to save event", e)
            throw e
        }
    }

    override suspend fun getUnconsumedEvents(): List<StoredEvent> = mutex.withLock {
        try {
            val unconsumed = mutableListOf<StoredEvent>()
            fileAccess.forEachNonBlankLine { line ->
                val storedEvent = decodeEventOrNull(line)
                if (storedEvent != null && !storedEvent.consumed) {
                    unconsumed.add(storedEvent)
                }
            }
            unconsumed.sortBy { it.timestamp }
            unconsumed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "EventStore: Failed to read events", e)
            emptyList()
        }
    }

    override suspend fun markEventConsumed(eventId: String) {
        mutex.withLock {
            try {
                val records = readRecords()
                var changed = false
                val output = records.map { record ->
                    val storedEvent = record.event
                    if (storedEvent != null &&
                        storedEvent.id == eventId &&
                        !storedEvent.consumed
                    ) {
                        changed = true
                        json.encodeToString(storedEvent.copy(consumed = true))
                    } else {
                        record.raw
                    }
                }

                if (changed) {
                    fileAccess.replaceAtomically(output)
                    Logger.d(LogTags.SCHEDULER, "EventStore: Marked event $eventId as consumed")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "EventStore: Failed to mark event consumed", e)
            }
        }
    }

    override suspend fun clearOldEvents(olderThanMs: Long): Int = mutex.withLock {
        try {
            val records = readRecords()
            val cutoffTime = now() - olderThanMs
            var deletedCount = 0

            val eventsToKeep = records.mapNotNull { record ->
                val storedEvent = record.event
                if (storedEvent == null) {
                    record.raw
                } else if (storedEvent.timestamp <= cutoffTime) {
                    deletedCount += 1
                    null
                } else {
                    record.raw
                }
            }

            if (deletedCount > 0) {
                fileAccess.replaceAtomically(eventsToKeep)
                Logger.i(LogTags.SCHEDULER, "EventStore: Deleted $deletedCount old events")
            }

            deletedCount
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "EventStore: Failed to clear old events", e)
            0
        }
    }

    override suspend fun clearAll() {
        mutex.withLock {
            try {
                fileAccess.clear()
                Logger.i(LogTags.SCHEDULER, "EventStore: Cleared all events")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "EventStore: Failed to clear all events", e)
            }
        }
    }

    override suspend fun getEventCount(): Int = mutex.withLock {
        try {
            var count = 0
            fileAccess.forEachNonBlankLine { count++ }
            count
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "EventStore: Failed to get event count", e)
            0
        }
    }

    private suspend fun shouldPerformCleanup(nowMs: Long): Boolean {
        val timeSinceLastCleanup = nowMs - lastCleanupTimeMs
        if (timeSinceLastCleanup >= config.cleanupIntervalMs) {
            Logger.d(
                LogTags.SCHEDULER,
                "EventStore: Cleanup triggered by time (${timeSinceLastCleanup}ms since last cleanup)"
            )
            return true
        }

        val fileSize = fileAccess.sizeBytes()
        if (fileSize >= config.cleanupFileSizeThresholdBytes) {
            Logger.d(LogTags.SCHEDULER, "EventStore: Cleanup triggered by file size (${fileSize / 1024}KB)")
            return true
        }

        return false
    }

    private suspend fun performCleanup(nowMs: Long) {
        val records = readRecords()

        val retainedEvents = records.mapIndexedNotNull { index, record ->
            val event = record.event ?: return@mapIndexedNotNull null
            val retentionMs = if (event.consumed) {
                config.consumedEventRetentionMs
            } else {
                config.unconsumedEventRetentionMs
            }

            if (nowMs - event.timestamp <= retentionMs) {
                index to event
            } else {
                null
            }
        }

        val keptIndices = if (retainedEvents.size > config.maxEvents) {
            retainedEvents
                .sortedByDescending { it.second.timestamp }
                .take(config.maxEvents)
                .map { it.first }
                .toSet()
        } else {
            retainedEvents.map { it.first }.toSet()
        }

        var keptValidEvents = 0
        val output = records.mapIndexedNotNull { index, record ->
            if (record.event == null) {
                record.raw
            } else if (index in keptIndices) {
                keptValidEvents += 1
                record.raw
            } else {
                null
            }
        }

        val validEventCount = records.count { it.event != null }
        val removedCount = validEventCount - keptValidEvents

        if (removedCount > 0) {
            fileAccess.replaceAtomically(output)
            Logger.d(LogTags.SCHEDULER, "EventStore: Cleanup removed $removedCount events")
        }
    }

    private suspend fun readRecords(): List<StoredRecord> {
        val records = mutableListOf<StoredRecord>()
        fileAccess.forEachNonBlankLine { line ->
            records.add(StoredRecord(line, decodeEventOrNull(line)))
        }
        return records
    }

    private fun decodeEventOrNull(line: String): StoredEvent? {
        return try {
            json.decodeFromString<StoredEvent>(line)
        } catch (e: Exception) {
            Logger.w(LogTags.SCHEDULER, "EventStore: Failed to parse event, skipping: ${e.message}")
            null
        }
    }

    private companion object {
        const val MIN_FREE_SPACE_BYTES: Long = 1024L * 1024L
    }
}
