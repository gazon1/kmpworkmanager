package dev.brewkits.kmpworkmanager.background.domain

import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.coroutineContext

/**
 * Manager for synchronizing missed events on app launch.
 *
 * When the app starts, this manager retrieves all unconsumed events
 * from persistent storage and replays them to the EventBus so the UI
 * can process events that were emitted while the app was not running.
 *
 * Call [syncEvents] with the application's event store to replay missed events.
 */
object EventSyncManager {

    /**
     * Synchronizes missed events from persistent storage to EventBus.
     *
     * Flow:
     * 1. Retrieves all unconsumed events from EventStore
     * 2. Replays them to EventBus in chronological order
     * 3. Logs sync statistics
     *
     * @param eventStore The EventStore instance to sync from
     * @return Number of events synchronized
     */
    suspend fun syncEvents(eventStore: EventStore): Int = syncEventsTo(
        eventStore, coroutineContext[RuntimeEventContext]?.completion ?: TaskEventBus::emit,
        coroutineContext[RuntimeEventContext]?.logger ?: BackendLogger(Logger::log)
    )

    @Suppress("TooGenericExceptionCaught") // Store and event observers are supplied by the caller.
    internal suspend fun syncEventsTo(
        eventStore: EventStore,
        publish: (TaskCompletionEvent) -> Unit,
        logger: BackendLogger
    ): Int {
        return try {
            // Get all unconsumed events (sorted by timestamp, oldest first)
            val missedEvents = eventStore.getUnconsumedEvents()

            if (missedEvents.isEmpty()) {
                logger.log(
                    Logger.Level.DEBUG_LEVEL, LogTags.SCHEDULER, "EventSyncManager: No missed events to sync", null
                )
                return 0
            }

            logger.log(
                Logger.Level.INFO, LogTags.SCHEDULER,
                "EventSyncManager: Syncing ${missedEvents.size} missed events", null
            )

            // Replay events to EventBus
            var successCount = 0
            missedEvents.forEach { storedEvent ->
                try {
                    publish(storedEvent.event)
                    successCount++

                    logger.log(
                        Logger.Level.DEBUG_LEVEL,
                        LogTags.SCHEDULER,
                        "EventSyncManager: Replayed event ${storedEvent.id} for task ${storedEvent.event.taskName}",
                        null
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.log(
                        Logger.Level.ERROR,
                        LogTags.SCHEDULER,
                        "EventSyncManager: Failed to replay event ${storedEvent.id}",
                        e
                    )
                }
            }

            logger.log(
                Logger.Level.INFO,
                LogTags.SCHEDULER,
                "EventSyncManager: Synced $successCount/${missedEvents.size} events",
                null
            )

            successCount
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.log(Logger.Level.ERROR, LogTags.SCHEDULER, "EventSyncManager: Sync failed", e)
            0
        }
    }

    /**
     * Clears old events from storage.
     * Useful for periodic cleanup or manual maintenance.
     *
     * @param eventStore The EventStore instance
     * @param olderThanMs Events older than this timestamp will be deleted
     * @return Number of events deleted
     */
    @Suppress("TooGenericExceptionCaught") // Caller-supplied store.
    suspend fun clearOldEvents(eventStore: EventStore, olderThanMs: Long): Int {
        val logger = coroutineContext[RuntimeEventContext]?.logger ?: BackendLogger(Logger::log)
        return try {
            val deletedCount = eventStore.clearOldEvents(olderThanMs)

            if (deletedCount > 0) {
                logger.log(
                    Logger.Level.INFO, LogTags.SCHEDULER, "EventSyncManager: Cleared $deletedCount old events", null
                )
            }

            deletedCount
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.log(Logger.Level.ERROR, LogTags.SCHEDULER, "EventSyncManager: Failed to clear old events", e)
            0
        }
    }
}
