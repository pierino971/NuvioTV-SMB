package com.nuvio.tv.data.mediaserver.tailscale

import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.smb.JvmSmbTransport
import com.nuvio.tv.data.mediaserver.smb.SmbByteReader
import com.nuvio.tv.data.mediaserver.smb.SmbConnectionCheck
import com.nuvio.tv.data.mediaserver.smb.SmbCredentials
import com.nuvio.tv.data.mediaserver.smb.SmbDiscoveredShare
import com.nuvio.tv.data.mediaserver.smb.SmbFileEntry
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbRandomAccessSource
import com.nuvio.tv.data.mediaserver.smb.SmbStreamHandle
import com.nuvio.tv.data.mediaserver.smb.SmbTransport
import com.nuvio.tv.data.mediaserver.smb.TailscaleFallbackSmbTransport
import com.nuvio.tv.ui.screens.settings.resolveSmbAddressWithTailscalePeers
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleRoutingTest {

    @Test
    fun detectsTailscaleCidrBoundariesAndMagicDns() {
        assertTrue(TailscaleRepository.isTailscaleOverlayHost("100.64.0.0"))
        assertTrue(TailscaleRepository.isTailscaleOverlayHost("100.100.100.100"))
        assertTrue(TailscaleRepository.isTailscaleOverlayHost("100.127.255.255"))
        assertFalse(TailscaleRepository.isTailscaleOverlayHost("100.63.255.255"))
        assertFalse(TailscaleRepository.isTailscaleOverlayHost("100.128.0.0"))
        assertFalse(TailscaleRepository.isTailscaleOverlayHost("192.168.1.10"))
        assertFalse(TailscaleRepository.isTailscaleOverlayHost("127.0.0.1"))
        assertTrue(TailscaleRepository.isTailscaleOverlayHost("nas.tail12345.ts.net"))
        assertTrue(TailscaleRepository.isTailscaleOverlayHost("fd7a:115c:a1e0::1"))
    }

    @Test
    fun matchesAndResolvesNormalizedTailscalePeerNamesAndSmbAddresses() {
        val offlinePeer = TailscalePeer(
            hostName = "Home Server",
            dnsName = "home-server.tail12345.ts.net.",
            tailscaleIp = "100.64.0.10",
            online = false
        )
        val onlinePeer = TailscalePeer(
            hostName = "Home Server",
            dnsName = "home-server.tail12345.ts.net.",
            tailscaleIp = "100.64.0.20",
            online = true
        )
        val peers = listOf(offlinePeer, onlinePeer)

        assertTrue(isTailscaleOverlayHost("home-server", peers))
        assertTrue(isTailscaleOverlayHost("HOME SERVER", peers))
        assertTrue(isTailscaleOverlayHost("home_server.local", peers))
        assertTrue(isTailscaleOverlayHost("home-server.tail12345.ts.net", peers))
        assertTrue(isTailscaleHost("Home Server.local.", peers))
        assertFalse(isTailscaleOverlayHost("other-nas", peers))

        assertEquals("100.64.0.20", resolveTailscalePeerIp("home-server", peers))
        assertEquals("100.64.0.20", resolveTailscalePeerIp("Home Server", peers))
        assertEquals("100.64.0.20", resolveTailscalePeerIp("home_server.local", peers))
        assertEquals("100.64.0.20", resolveTailscalePeerIp("HOME-SERVER.LOCAL.", peers))
        assertEquals("smb://100.64.0.20", resolveSmbAddressWithTailscalePeers("Home Server", peers))
        assertEquals("smb://100.64.0.20/Media", resolveSmbAddressWithTailscalePeers("smb://home-server.local/Media", peers))
        assertEquals("smb://user@100.64.0.20:4450/Media", resolveSmbAddressWithTailscalePeers("smb://user@Home_Server:4450/Media", peers))
        assertEquals("smb://100.64.0.20/Media", resolveSmbAddressWithTailscalePeers("smb://Home%20Server/Media", peers))
        assertEquals("smb://100.64.0.20/Media", resolveSmbAddressWithTailscalePeers("smb:/home-server/Media", peers))
        assertEquals("smb://100.64.0.20/Media", resolveSmbAddressWithTailscalePeers("smb:\\\\home-server\\Media", peers))
        assertEquals("smb://100.64.0.20/Media", resolveSmbAddressWithTailscalePeers("\\\\Home Server\\Media", peers))
        assertEquals("smb://192.168.1.50/Media", resolveSmbAddressWithTailscalePeers("smb://192.168.1.50/Media", peers))

        val v6Peers = listOf(
            TailscalePeer(
                hostName = "V6 NAS",
                dnsName = "v6-nas.tail12345.ts.net.",
                tailscaleIp = "fd7a:115c:a1e0::1",
                online = true
            )
        )
        assertEquals("smb://[fd7a:115c:a1e0::1]:445/Media", resolveSmbAddressWithTailscalePeers("smb://v6-nas:445/Media", v6Peers))
    }

    @Test
    fun decodesRfc1928Socks5StatusCodes() {
        assertEquals("general failure", TailscaleAwareSocketFactory.describeSocks5Status(0x01))
        assertEquals("network unreachable", TailscaleAwareSocketFactory.describeSocks5Status(0x03))
        assertEquals("host unreachable", TailscaleAwareSocketFactory.describeSocks5Status(0x04))
        assertEquals("connection refused", TailscaleAwareSocketFactory.describeSocks5Status(0x05))
        assertEquals("TTL expired / timeout", TailscaleAwareSocketFactory.describeSocks5Status(0x06))
        assertEquals("status 9", TailscaleAwareSocketFactory.describeSocks5Status(0x09))
    }

    @Test
    fun tailscaleFallbackTransportSwitchesToBridgeOnUnreachableAndRemembersHost() = runBlocking {
        var primaryCalls = 0
        var bridgeCalls = 0
        val primary = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck {
                primaryCalls++
                throw ServerException(ServerFailure.UNREACHABLE, "SOCKS5 timeout")
            }
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) = emptyList<SmbFileEntry>()
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
            override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?) =
                SmbStreamHandle("p", "http://127.0.0.1:1/p")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }
        val bridge = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck {
                bridgeCalls++
                return SmbConnectionCheck("Bridge OK")
            }
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) = emptyList<SmbFileEntry>()
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
            override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?) =
                SmbStreamHandle("b", "http://127.0.0.1:2/b")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }

        val fallback = TailscaleFallbackSmbTransport(
            primary = primary,
            bridgeProvider = { bridge },
            shouldUseFallbackForHost = { it.startsWith("100.") }
        )
        val tsLoc = SmbLocation.parse("smb://100.64.0.20/Media").location
        val lanLoc = SmbLocation.parse("smb://192.168.1.20/Media").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)

        assertEquals("Bridge OK", fallback.testConnection(tsLoc, creds).serverName)
        assertEquals(1, primaryCalls)
        assertEquals(1, bridgeCalls)

        // Second call uses bridge directly without hitting failing primary again.
        assertEquals("Bridge OK", fallback.testConnection(tsLoc, creds).serverName)
        assertEquals(1, primaryCalls)
        assertEquals(2, bridgeCalls)

        // Non-Tailscale host must never fall back to Go bridge.
        val lanFailed = runCatching { fallback.testConnection(lanLoc, creds) }.isFailure
        assertTrue(lanFailed)
        assertEquals(2, primaryCalls)
        assertEquals(2, bridgeCalls)

        // Clearing preferred hosts forces primary to be tried again.
        fallback.clearBridgePreferredHosts()
        assertEquals("Bridge OK", fallback.testConnection(tsLoc, creds).serverName)
        assertEquals(3, primaryCalls)
        assertEquals(3, bridgeCalls)
    }

    @Test
    fun connectViaSocks5StripsIpv6BracketsBeforeEncodingDomain() {
        val capturedHost = AtomicReference<String?>(null)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newSingleThreadExecutor()
        try {
            val done = CountDownLatch(1)
            pool.execute {
                try {
                    server.accept().use { sock ->
                        val input = sock.getInputStream()
                        val out = sock.getOutputStream()
                        // Greeting: [0x05, 0x01, 0x02]
                        val greet = ByteArray(3)
                        input.read(greet)
                        out.write(byteArrayOf(0x05, 0x02))
                        out.flush()
                        // Auth
                        val ver = input.read()
                        val uLen = input.read()
                        input.skip(uLen.toLong())
                        val pLen = input.read()
                        input.skip(pLen.toLong())
                        assertEquals(0x01, ver)
                        out.write(byteArrayOf(0x01, 0x00))
                        out.flush()
                        // CONNECT request
                        val hdr = ByteArray(4)
                        input.read(hdr)
                        assertEquals(0x03, hdr[3].toInt() and 0xFF)
                        val hostLen = input.read()
                        val hostBuf = ByteArray(hostLen)
                        input.read(hostBuf)
                        capturedHost.set(hostBuf.decodeToString())
                        input.skip(2) // port
                        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                        out.flush()
                    }
                } finally {
                    done.countDown()
                }
            }
            TailscaleAwareSocketFactory.connectViaSocks5(
                proxyPort = server.localPort,
                authToken = "tok",
                targetHost = "[fd7a:115c:a1e0::1]",
                targetPort = 445,
                connectTimeoutMs = 3_000
            ).close()
            done.await()
            assertEquals("fd7a:115c:a1e0::1", capturedHost.get())
        } finally {
            pool.shutdownNow()
            server.close()
        }
    }

    @Test
    fun fallbackArtSourceDoesNotLatchNullAndRethrowsCancellationAndDeduplicatesSuccess() {
        val failingPrimary = object : SmbRandomAccessSource {
            override fun sizeBytes(): Long = throw IOException("primary down")
            override fun openReader(): SmbByteReader = throw IOException("primary down")
        }

        // Transient null must NOT latch useFallback = true; next call retries and succeeds once.
        val attempts = AtomicInteger(0)
        val payload = byteArrayOf(1, 2, 3, 4)
        val src = JvmSmbTransport.FallbackArtRandomAccessSource(
            primary = failingPrimary,
            fallbackBytes = {
                if (attempts.incrementAndGet() == 1) null else payload
            }
        )
        assertTrue(runCatching { src.sizeBytes() }.isFailure)
        assertEquals(4L, src.sizeBytes())
        assertEquals(2, attempts.get())
        // Subsequent reader reuses cached bytes without invoking fallback again.
        val buf = ByteArray(4)
        val read = src.openReader().use { it.readAt(0L, buf, 4) }
        assertEquals(4, read)
        assertArrayEquals(payload, buf)
        assertEquals(2, attempts.get())

        // CancellationException must propagate instead of being swallowed.
        val cancellingSrc = JvmSmbTransport.FallbackArtRandomAccessSource(
            primary = failingPrimary,
            fallbackBytes = { throw CancellationException("cancelled") }
        )
        val threwCancel = try {
            cancellingSrc.sizeBytes()
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue("Expected CancellationException to propagate", threwCancel)
    }
}
