package com.nuvio.tv.core.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayCapabilitiesTest {

    @Test
    fun `detects same-res and 1080p+ cross-res AFR support without false-positive on 720p`() {
        val sameRes = listOf(
            DisplayCapabilities.ModeSpec(1, 1920, 1080, 60f),
            DisplayCapabilities.ModeSpec(2, 1920, 1080, 23.976f)
        )
        val (sameAfr, hdAfr, res) = DisplayCapabilities.deriveSupportDetails(sameRes, currentModeId = 1)
        assertTrue(sameAfr)
        assertTrue(hdAfr)
        assertFalse(res)

        val only4kHas24 = listOf(
            DisplayCapabilities.ModeSpec(1, 1920, 1080, 60f),
            DisplayCapabilities.ModeSpec(2, 3840, 2160, 23.976f)
        )
        val (same2, hd2, res2) = DisplayCapabilities.deriveSupportDetails(only4kHas24, currentModeId = 1)
        assertFalse(same2)
        assertTrue(hd2)
        assertTrue(res2)

        val only720Diff = listOf(
            DisplayCapabilities.ModeSpec(1, 1920, 1080, 60f),
            DisplayCapabilities.ModeSpec(2, 1280, 720, 50f)
        )
        val (same3, hd3, res3) = DisplayCapabilities.deriveSupportDetails(only720Diff, currentModeId = 1)
        assertFalse(same3)
        assertFalse(hd3)
        assertTrue(res3)
    }

    @Test
    fun `dedupes millihertz float noise`() {
        val noisy = listOf(
            DisplayCapabilities.ModeSpec(1, 1920, 1080, 59.9400f),
            DisplayCapabilities.ModeSpec(2, 1920, 1080, 59.9402f)
        )
        val (sameAfr, hdAfr, _) = DisplayCapabilities.deriveSupportDetails(noisy, currentModeId = 1)
        assertFalse(sameAfr)
        assertFalse(hdAfr)
    }
}
