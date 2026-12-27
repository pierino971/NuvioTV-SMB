package com.nuvio.tv.data.mediaserver.tailscale

import com.nuvio.tv.ui.screens.settings.resolveSmbAddressWithTailscalePeers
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
}
