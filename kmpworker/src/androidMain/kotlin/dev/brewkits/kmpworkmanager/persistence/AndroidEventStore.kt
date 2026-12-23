package dev.brewkits.kmpworkmanager.persistence

import android.content.Context
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Android implementation of EventStore using file-based JSONL storage.
 *
 * Storage Location:
 * {Context.filesDir}/dev.brewkits.kmpworkmanager/events/events.jsonl
 */
class AndroidEventStore(
    context: Context,
    config: EventStoreConfig = EventStoreConfig()
) : EventStore by FileEventStore(
    fileAccess = AndroidEventStoreFileAccess(context),
    config = config,
    idGenerator = { UUID.randomUUID().toString() }
)

internal class AndroidEventStoreFileAccess(
    context: Context
) : EventStoreFileAccess {

    private val appContext: Context = context.applicationContext ?: context

    private val baseDir: File by lazy {
        File(appContext.filesDir, "dev.brewkits.kmpworkmanager/events").apply {
            if (!exists()) {
                mkdirs()
                Logger.d(LogTags.SCHEDULER, "AndroidEventStore: Created directory at $absolutePath")
            }
        }
    }

    private val eventsFile: File by lazy {
        File(baseDir, "events.jsonl").apply {
            if (!exists()) {
                createNewFile()
                Logger.d(LogTags.SCHEDULER, "AndroidEventStore: Created events file at $absolutePath")
            }
        }
    }

    private val fileLock = Any()

    override suspend fun sizeBytes(): Long = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            if (eventsFile.exists()) eventsFile.length() else 0L
        }
    }

    override suspend fun forEachNonBlankLine(action: (String) -> Unit) = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            if (!eventsFile.exists() || eventsFile.length() == 0L) {
                return@withContext
            }

            eventsFile.bufferedReader().use { reader ->
                reader.forEachLine { line ->
                    if (line.isNotBlank()) {
                        action(line)
                    }
                }
            }
        }
    }

    override suspend fun appendLine(line: String, minimumFreeBytes: Long) = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            val usableSpace = eventsFile.parentFile?.usableSpace ?: 0L
            if (usableSpace < minimumFreeBytes) {
                error("AndroidEventStore: disk critically low ($usableSpace bytes) — event not persisted")
            }

            eventsFile.appendText(line + "\n")
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun replaceAtomically(lines: List<String>) = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            val tempFile = File(baseDir, "events.jsonl.tmp")

            try {
                tempFile.bufferedWriter().use { writer ->
                    lines.forEach { eventLine ->
                        writer.write(eventLine)
                        writer.newLine()
                    }
                }

                if (!tempFile.renameTo(eventsFile)) {
                    error("Failed to rename temp file to events file")
                }
            } catch (e: Exception) {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
                throw e
            }
        }
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            if (eventsFile.exists()) {
                eventsFile.delete()
                eventsFile.createNewFile()
            }
        }
    }
}
