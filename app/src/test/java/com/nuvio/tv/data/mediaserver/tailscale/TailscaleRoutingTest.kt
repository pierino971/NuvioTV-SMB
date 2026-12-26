package com.nuvio.tv.data.mediaserver.tailscale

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
}
