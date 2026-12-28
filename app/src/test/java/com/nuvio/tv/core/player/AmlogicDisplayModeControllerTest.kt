package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmlogicDisplayModeControllerTest {

    private val sampleDispCap = """
        480p60hz
        576p50hz
        720p50hz
        720p60hz
        1080i50hz
        1080i60hz
        1080p24hz
        1080p25hz
        1080p30hz
        1080p50hz
        1080p60hz*
        2160p24hz
        2160p50hz
        2160p60hz
        smpte24hz
    """.trimIndent()

    @Test
    fun `parses disp_cap including current marker, interlaced flag, and smpte24hz`() {
        val modes = AmlogicDisplayModeController.parseDispCap(sampleDispCap)
        assertTrue(modes.any { it.rawName == "1080p60hz" && !it.interlaced && it.width == 1920 && it.height == 1080 })
        assertTrue(modes.any { it.rawName == "1080i60hz" && it.interlaced })
        assertTrue(modes.any { it.rawName == "2160p24hz" && it.width == 3840 && it.height == 2160 && it.nominalHz == 24f })
        assertTrue(modes.any { it.rawName == "smpte24hz" && it.width == 4096 && it.height == 2160 && it.nominalHz == 24f })
    }

    @Test
    fun `selects 1080p24hz with fractional policy for 23_976 and integer policy for 24`() {
        val modes = AmlogicDisplayModeController.parseDispCap(sampleDispCap)
        val ntscFilm = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modes,
            activeModeName = "1080p60hz",
            targetFps = 23.976f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(ntscFilm)
        assertEquals("1080p24hz", ntscFilm!!.modeName)
        assertEquals(1, ntscFilm.fracRatePolicy)
        assertEquals(24000f / 1001f, ntscFilm.effectiveRefreshRate, 0.01f)

        val trueCinema = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modes,
            activeModeName = "1080p60hz",
            targetFps = 24f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(trueCinema)
        assertEquals("1080p24hz", trueCinema!!.modeName)
        assertEquals(0, trueCinema.fracRatePolicy)
        assertEquals(24f, trueCinema.effectiveRefreshRate, 0.01f)
    }

    @Test
    fun `uses resolution matching and 1080p+ cross-res fallback cleanly`() {
        val modes = AmlogicDisplayModeController.parseDispCap(sampleDispCap)
        val matched4k = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modes,
            activeModeName = "1080p60hz",
            targetFps = 23.976f,
            videoWidth = 3840,
            videoHeight = 2160,
            resolutionMatchingEnabled = true
        )
        assertEquals("2160p24hz", matched4k?.modeName)

        val sparseModes = AmlogicDisplayModeController.parseDispCap("1080p60hz\n2160p24hz\n720p50hz")
        val crossRes = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = sparseModes,
            activeModeName = "1080p60hz",
            targetFps = 23.976f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertEquals("2160p24hz", crossRes?.modeName)
        assertEquals(1, crossRes?.fracRatePolicy)
        assertFalse(AmlogicDisplayModeController.isFractionalRate(25f))
    }

    @Test
    fun `normalizes frac_rate_policy output and picks exact rate across fitting resolution groups`() {
        assertEquals("1", AmlogicDisplayModeController.normalizeFracPolicy("frac_rate_policy: 1"))
        assertEquals("0", AmlogicDisplayModeController.normalizeFracPolicy("0\n"))
        assertEquals(null, AmlogicDisplayModeController.normalizeFracPolicy("unknown"))

        val modes = AmlogicDisplayModeController.parseDispCap("1080p60hz\n2160p24hz")
        val plan = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modes,
            activeModeName = "1080p60hz",
            targetFps = 23.976f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = true
        )
        assertEquals("2160p24hz", plan?.modeName)
        assertEquals(1, plan?.fracRatePolicy)
    }
}
