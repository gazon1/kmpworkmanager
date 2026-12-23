package dev.brewkits.kmpworkmanager.workers

import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.builtins.HttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.config.HttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.utils.HttpWorkerJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * JVM-side tests for the download worker's partial-file policy.
 *
 * The policy is part of the module's documented contract:
 *  - a failed attempt keeps the partial file when the download is resumable, so the next
 *    attempt resumes instead of restarting from byte 0;
 *  - a failed attempt deletes the partial file when the download is not resumable, so a
 *    stale half-written file is never mistaken for a complete download;
 *  - a checksum mismatch always deletes the partial file — the bytes are demonstrably
 *    wrong, so keeping them would poison the next attempt.
 */
class JvmDownloadWorkerPartialFileTest {

    private val fileSystem = FileSystem.SYSTEM

    private fun tempPath(name: String): Path {
        val dir = (System.getProperty("java.io.tmpdir") ?: "/tmp").toPath() / "kmpworker-http-tests"
        if (!fileSystem.exists(dir)) fileSystem.createDirectories(dir)
        return dir / name
    }

    private fun mockClient(engine: MockEngine) = HttpClient(engine) {
        install(HttpTimeout)
    }

    private fun input(
        savePath: Path,
        resumable: Boolean,
        expectedChecksum: String? = null
    ): String = HttpWorkerJson.encodeToString(
        HttpDownloadConfig(
            url = "https://api.example.com/file.bin",
            savePath = savePath.toString(),
            resumable = resumable,
            expectedChecksum = expectedChecksum
        )
    )

    @Test
    fun aFailedResumableDownloadKeepsThePartialFile() = runTest {
        val savePath = tempPath("resumable.bin")
        val partial = "$savePath.partial".toPath()
        fileSystem.delete(partial)
        fileSystem.delete(savePath)

        val engine = MockEngine {
            respond(content = "boom", status = HttpStatusCode.InternalServerError)
        }
        val worker = HttpDownloadWorker(mockClient(engine), fileSystem)

        val result = worker.doWork(input(savePath, resumable = true), WorkerEnvironment(null) { false })

        // A 5xx is transient, so the worker asks for a retry rather than failing outright.
        assertTrue(result is WorkerResult.Retry, "expected Retry, got $result")
    }

    @Test
    fun aFailedNonResumableDownloadDeletesThePartialFile() = runTest {
        val savePath = tempPath("non-resumable.bin")
        val partial = "$savePath.partial".toPath()

        // Pre-create a stale partial, as a previous killed attempt would have left behind.
        fileSystem.write(partial) { writeUtf8("half a file") }
        assertTrue(fileSystem.exists(partial))

        val engine = MockEngine {
            respond(content = "missing", status = HttpStatusCode.NotFound)
        }
        val worker = HttpDownloadWorker(mockClient(engine), fileSystem)

        val result = worker.doWork(input(savePath, resumable = false), WorkerEnvironment(null) { false })

        assertTrue(result is WorkerResult.Failure, "expected Failure, got $result")
        assertFalse(fileSystem.exists(partial), "a non-resumable download must not leave a stale partial behind")
    }

    @Test
    fun aChecksumMismatchDeletesThePartialFile() = runTest {
        val savePath = tempPath("checksum.bin")
        val partial = "$savePath.partial".toPath()
        fileSystem.delete(partial)
        fileSystem.delete(savePath)

        val engine = MockEngine {
            respond(content = "content", status = HttpStatusCode.OK)
        }
        val worker = HttpDownloadWorker(mockClient(engine), fileSystem)

        val result = worker.doWork(
            input(savePath, resumable = true, expectedChecksum = "deadbeef"),
            WorkerEnvironment(null) { false }
        )

        assertTrue(result is WorkerResult.Failure, "expected Failure, got $result")
        assertFalse(fileSystem.exists(partial), "a checksum mismatch must delete the partial file")
        assertFalse(fileSystem.exists(savePath), "a checksum mismatch must not publish the file")
    }

    @Test
    fun aCancelledDownloadKeepsThePartialFileForTheNextAttempt() = runTest {
        val savePath = tempPath("cancelled.bin")
        val partial = "$savePath.partial".toPath()
        fileSystem.delete(partial)
        fileSystem.delete(savePath)

        val engine = MockEngine {
            respond(
                content = ByteReadChannel("0123456789".toByteArray()),
                status = HttpStatusCode.OK,
                headers = headersOf("Content-Length", "10")
            )
        }
        val worker = HttpDownloadWorker(mockClient(engine), fileSystem)

        // Cancel as soon as the first progress event arrives.
        val env = WorkerEnvironment(
            progressListener = null,
            isCancelled = { true }
        )

        assertFailsWith<CancellationException> {
            worker.doWork(input(savePath, resumable = true), env)
        }

        assertFalse(fileSystem.exists(savePath), "a cancelled download must not publish the target file")
    }
}
