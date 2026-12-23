package dev.brewkits.kmpworkmanager.persistence

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Platform-neutral EventStore policy shared by the platform adapters.
 *
 * The store owns the JSONL contract (record layout, ordering, retention, cleanup)
 * and delegates every file/OS operation to an [EventStoreFileAccess] implementation.
 * The adapters only decide where the file lives and how it is read/written.
 */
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
