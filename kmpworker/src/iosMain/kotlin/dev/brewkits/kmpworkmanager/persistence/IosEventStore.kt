@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class
)

package dev.brewkits.kmpworkmanager.persistence

import dev.brewkits.kmpworkmanager.background.data.IosDispatchers
import dev.brewkits.kmpworkmanager.background.data.IosFileCoordinator
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.withContext
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.Foundation.NSUUID
import platform.Foundation.NSUTF8StringEncoding

/**
 * iOS implementation of EventStore using coordinated JSONL file storage.
 */
class IosEventStore(
    config: EventStoreConfig = EventStoreConfig()
) : EventStore by FileEventStore(
    fileAccess = IosEventStoreFileAccess(),
    config = config,
    idGenerator = { NSUUID.UUID().UUIDString }
)

internal class IosEventStoreFileAccess : EventStoreFileAccess {

    private val fileManager = NSFileManager.defaultManager

    private val baseDir: NSURL by lazy {
        val urls = fileManager.URLsForDirectory(
            NSApplicationSupportDirectory,
            NSUserDomainMask
        ) as List<*>
        val appSupportDir = urls.firstOrNull() as? NSURL
            ?: throw IllegalStateException("Could not locate Application Support directory")

        val eventsDirURL = appSupportDir
            .URLByAppendingPathComponent("dev.brewkits.kmpworkmanager", isDirectory = true)
            ?.URLByAppendingPathComponent("events", isDirectory = true)
            ?: throw IllegalStateException("Failed to construct events directory URL")

        ensureDirectoryExists(eventsDirURL)
        eventsDirURL
    }

    private val eventsFileURL: NSURL by lazy {
        val url = baseDir.URLByAppendingPathComponent("events.jsonl")
            ?: throw IllegalStateException("Failed to construct events.jsonl URL")
        if (!fileManager.fileExistsAtPath(url.path ?: "")) {
            fileManager.createFileAtPath(url.path ?: "", null, null)
        }
        url
    }

    override suspend fun sizeBytes(): Long = withContext(IosDispatchers.IO) {
        val path = eventsFileURL.path ?: return@withContext 0L
        if (!fileManager.fileExistsAtPath(path)) return@withContext 0L

        val attributes = fileManager.attributesOfItemAtPath(path, error = null)
            ?: return@withContext 0L
        (attributes[NSFileSize] as? NSNumber)?.longValue ?: 0L
    }

    override suspend fun forEachNonBlankLine(action: (String) -> Unit) {
        withContext(IosDispatchers.IO) {
            val path = eventsFileURL.path ?: return@withContext
            if (!fileManager.fileExistsAtPath(path)) return@withContext

            streamLinesCoordinated(eventsFileURL) { line ->
                action(line)
            }
        }
    }

    override suspend fun appendLine(line: String, minimumFreeBytes: Long) {
        withContext(IosDispatchers.IO) {
            var skipReason: String? = null

            IosFileCoordinator.coordinateSync(eventsFileURL, write = true) { safeUrl ->
                val usableSpace = checkFreeSpace(safeUrl)
                if (usableSpace < minimumFreeBytes) {
                    skipReason = "disk critically low ($usableSpace bytes free)"
                    return@coordinateSync
                }

                val path = safeUrl.path
                if (path == null) {
                    skipReason = "coordinated URL has no filesystem path"
                    return@coordinateSync
                }

                memScoped {
                    val nsLine = (line + "\n") as NSString
                    val data = nsLine.dataUsingEncoding(NSUTF8StringEncoding)
                    if (data == null) {
                        skipReason = "event JSON is not representable as UTF-8"
                        return@memScoped
                    }

                    val handle = NSFileHandle.fileHandleForWritingAtPath(path)
                    if (handle != null) {
                        try {
                            handle.seekToEndOfFile()
                            handle.writeData(data)
                        } finally {
                            handle.closeFile()
                        }
                    } else if (!fileManager.createFileAtPath(path, data, null)) {
                        skipReason = "createFileAtPath failed"
                    }
                }
            }

            skipReason?.let { reason ->
                error("IosEventStore: event not persisted — $reason")
            }
        }
    }

    override suspend fun replaceAtomically(lines: List<String>) {
        withContext(IosDispatchers.IO) {
            val content = if (lines.isEmpty()) {
                ""
            } else {
                lines.joinToString("\n") + "\n"
            }
            writeFileAtomic(eventsFileURL, content)
        }
    }

    override suspend fun clear() {
        withContext(IosDispatchers.IO) {
            writeFileAtomic(eventsFileURL, "")
        }
    }

    private fun writeFileAtomic(url: NSURL, content: String) {
        IosFileCoordinator.coordinateSync(url, write = true) { safeUrl ->
            memScoped {
                val errorPtr = alloc<ObjCObjectVar<NSError?>>()
                (content as NSString).writeToURL(
                    safeUrl,
                    atomically = true,
                    encoding = NSUTF8StringEncoding,
                    error = errorPtr.ptr
                )
            }
        }
    }

    private fun checkFreeSpace(url: NSURL): Long {
        val path = url.path ?: return 0L
        val attributes = fileManager.attributesOfFileSystemForPath(path, error = null)
            ?: return 0L
        return (attributes[NSFileSystemFreeSize] as? NSNumber)?.longValue ?: 0L
    }

    private fun ensureDirectoryExists(url: NSURL) {
        if (!fileManager.fileExistsAtPath(url.path ?: "")) {
            val attributes = mapOf<Any?, Any?>(
                NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication
            )
            val created = fileManager.createDirectoryAtURL(
                url,
                withIntermediateDirectories = true,
                attributes = attributes,
                error = null
            )
            if (!created) {
                fileManager.createDirectoryAtURL(
                    url,
                    withIntermediateDirectories = true,
                    attributes = null,
                    error = null
                )
            }
        }
    }
}
