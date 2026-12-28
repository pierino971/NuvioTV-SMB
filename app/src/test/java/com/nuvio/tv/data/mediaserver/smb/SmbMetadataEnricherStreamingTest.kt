package com.nuvio.tv.data.mediaserver.smb

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbMetadataEnricherStreamingTest {

    @Test
    fun `streaming timeout mid-body propagates TimeoutCancellationException promptly`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = AtomicBoolean(false)
        val serverThread = Thread {
            runCatching {
                server.accept().use { socket ->
                    accepted.set(true)
                    val buf = ByteArray(1024)
                    socket.getInputStream().read(buf)
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: 1024\r\n" +
                                "Connection: close\r\n\r\n" +
                                "{\"partial\":"
                            ).toByteArray(Charsets.US_ASCII)
                    )
                    out.flush()
                    Thread.sleep(5_000L)
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val enricher = SmbMetadataEnricher(
                apiKeyProvider = { "fake" },
                requestTimeoutMs = 250L,
                minRequestIntervalMs = 0L,
            )
            var gotTimeout = false
            val startedMs = System.currentTimeMillis()
            try {
                enricher.performGetStreaming(
                    endpoint = "/test",
                    url = "http://127.0.0.1:${server.localPort}/test"
                ) { stream ->
                    stream.readBytes()
                }
            } catch (_: TimeoutCancellationException) {
                gotTimeout = true
            }
            val elapsedMs = System.currentTimeMillis() - startedMs
            assertTrue("Expected server to receive request", accepted.get())
            assertTrue("Expected TimeoutCancellationException, not TmdbTransientHttpException", gotTimeout)
            assertTrue("Expected prompt timeout cancellation (<2s), took ${elapsedMs}ms", elapsedMs < 2_000L)
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `streaming coroutine cancellation mid-body unblocks read promptly`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val bodyStarted = CompletableDeferred<Unit>()
        val serverThread = Thread {
            runCatching {
                server.accept().use { socket ->
                    val buf = ByteArray(1024)
                    socket.getInputStream().read(buf)
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: 1024\r\n" +
                                "Connection: close\r\n\r\n" +
                                "{\"partial\":"
                            ).toByteArray(Charsets.US_ASCII)
                    )
                    out.flush()
                    Thread.sleep(5_000L)
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val enricher = SmbMetadataEnricher(
                apiKeyProvider = { "fake" },
                requestTimeoutMs = 10_000L,
                minRequestIntervalMs = 0L,
            )
            val job = launch {
                enricher.performGetStreaming(
                    endpoint = "/cancel",
                    url = "http://127.0.0.1:${server.localPort}/cancel"
                ) { stream ->
                    bodyStarted.complete(Unit)
                    stream.readBytes()
                }
            }
            bodyStarted.await()
            val cancelStartedMs = System.currentTimeMillis()
            job.cancel()
            job.join()
            val elapsedMs = System.currentTimeMillis() - cancelStartedMs
            assertTrue("Expected cancelled job", job.isCancelled)
            assertTrue("Expected prompt cancellation (<2s), took ${elapsedMs}ms", elapsedMs < 2_000L)
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `streaming 200 OK decodes body cleanly`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val payload = """{"ok":true}"""
        val serverThread = Thread {
            runCatching {
                server.accept().use { socket ->
                    val buf = ByteArray(1024)
                    socket.getInputStream().read(buf)
                    val bodyBytes = payload.toByteArray(Charsets.UTF_8)
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bodyBytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(Charsets.US_ASCII)
                    )
                    out.write(bodyBytes)
                    out.flush()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val enricher = SmbMetadataEnricher(
                apiKeyProvider = { "fake" },
                requestTimeoutMs = 5_000L,
                minRequestIntervalMs = 0L,
            )
            val result = enricher.performGetStreaming(
                endpoint = "/ok",
                url = "http://127.0.0.1:${server.localPort}/ok"
            ) { stream ->
                stream.readBytes().toString(Charsets.UTF_8)
            }
            assertEquals(payload, result)
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }
}
