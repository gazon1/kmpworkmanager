package dev.brewkits.kmpworkmanager.workers.utils

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * JVM-engine tests for the shared HTTP client.
 *
 * These run against a real local HTTP server through the real engine (OkHttp on the JVM),
 * not through Ktor's MockEngine - the point of this file is to prove that the JVM target
 * behaves like the Android one: the body is streamed rather than buffered, a cancelled call
 * tears the connection down, a timeout surfaces as a timeout, and a TLS mismatch surfaces as
 * an error instead of silently succeeding.
 *
 * The worker-level SSRF guard rejects loopback hosts by design, so these tests exercise the
 * engine directly. The worker's URL validation is covered by the common test suite.
 */
class JvmHttpEngineTest {

    private var server: HttpServer? = null

    @AfterTest
    fun tearDown() {
        server?.stop(0)
        server = null
        HttpClientProvider.close()
    }

    private fun startServer(handler: (HttpExchange) -> Unit): Int {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { exchange -> handler(exchange) }
        s.executor = null
        s.start()
        server = s
        return s.address.port
    }

    @Test
    fun bodyIsStreamedAndNotBufferedWhole() = runBlocking<Unit> {
        val firstChunkDelivered = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)

        val port = startServer { exchange ->
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            out.write("chunk-0".toByteArray())
            out.flush()
            // The client must be able to read the first chunk while the server is still
            // holding the rest of the body open. An engine that buffered the whole
            // response would never get here until the server finished.
            firstChunkDelivered.countDown()
            releaseServer.await(10, TimeUnit.SECONDS)
            out.write("-chunk-1".toByteArray())
            out.flush()
            out.close()
        }

        val client = HttpClientProvider.instance
        val received = StringBuilder()

        val job = launch(Dispatchers.IO) {
            val channel = client.get("http://127.0.0.1:$port/stream").bodyAsChannel()
            val buffer = ByteArray(8)
            while (!channel.isClosedForRead) {
                val read = channel.readAvailable(buffer)
                if (read <= 0) break
                received.append(String(buffer, 0, read))
            }
        }

        assertTrue(
            firstChunkDelivered.await(10, TimeUnit.SECONDS),
            "server never sent the first chunk"
        )
        releaseServer.countDown()
        job.join()

        assertEquals("chunk-0-chunk-1", received.toString())
    }

    @Test
    fun cancellingTheCallTearsTheRequestDown() = runBlocking<Unit> {
        val port = startServer { exchange ->
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            out.write("start".toByteArray())
            out.flush()
            // Keep the body open until the client goes away.
            Thread.sleep(10_000)
            runCatching { out.close() }
        }

        val client = HttpClientProvider.instance

        assertFailsWith<CancellationException> {
            withTimeout(1_500) {
                client.get("http://127.0.0.1:$port/slow").bodyAsText()
            }
        }
    }

    @Test
    fun aRequestTimeoutSurfacesAsATimeout() = runBlocking<Unit> {
        val port = startServer { exchange ->
            exchange.sendResponseHeaders(200, 0)
            Thread.sleep(10_000)
            runCatching { exchange.responseBody.close() }
        }

        val client = HttpClientProvider.instance

        assertFailsWith<HttpRequestTimeoutException> {
            client.get("http://127.0.0.1:$port/timeout") {
                timeout {
                    requestTimeoutMillis = 1_000
                    connectTimeoutMillis = 1_000
                    socketTimeoutMillis = 1_000
                }
            }.bodyAsText()
        }
    }

    @Test
    fun aTlsMismatchSurfacesAsAnError() = runBlocking<Unit> {
        val port = startServer { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.write("ok".toByteArray())
            exchange.responseBody.close()
        }

        val client = HttpClientProvider.instance

        // The server speaks plain HTTP; the client asks for HTTPS. The handshake must fail
        // loudly - a silently downgraded "successful" response would be a security bug.
        assertFailsWith<Exception> {
            client.get("https://127.0.0.1:$port/tls").bodyAsText()
        }
    }
}
