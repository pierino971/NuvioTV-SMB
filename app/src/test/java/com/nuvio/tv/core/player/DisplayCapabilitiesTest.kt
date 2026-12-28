package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `detects amlogic hardware across tx3mini s912 markers and probe flags`() {
        assertTrue(
            DisplayCapabilities.isAmlogicHardware(
                amlogicReport = null,
                hardware = "amlogic",
                board = "p281",
                device = "tx3mini",
                model = "TX3 Mini"
            )
        )
        assertTrue(
            DisplayCapabilities.isAmlogicHardware(
                amlogicReport = null,
                hardware = "q201",
                board = "q201",
                device = "bb2pro",
                model = "VS BB2 PRO"
            )
        )
        assertTrue(
            DisplayCapabilities.isAmlogicHardware(
                amlogicReport = null,
                hardware = "s912",
                board = "",
                device = "",
                model = ""
            )
        )
        val unreadableNonAmlogic = AmlogicDisplayModeController.AmlogicProbeReport(
            dispCapReadable = false,
            activeMode = null,
            fracRatePolicy = null,
            availableModes = emptyList(),
            sysfsWritable = false,
            droidLogicAvailable = false,
            suAvailable = false
        )
        assertFalse(
            DisplayCapabilities.isAmlogicHardware(
                amlogicReport = unreadableNonAmlogic,
                hardware = "mt8695",
                board = "mantis",
                device = "mantis",
                model = "AFTMM"
            )
        )
        assertTrue(
            DisplayCapabilities.isAmlogicHardware(
                amlogicReport = unreadableNonAmlogic.copy(dispCapReadable = true),
                hardware = "unknown",
                board = "unknown",
                device = "unknown",
                model = "unknown"
            )
        )
        assertTrue(
            DisplayCapabilities.isAmlogicHardware(
                amlogicReport = unreadableNonAmlogic.copy(droidLogicReadable = true),
                hardware = "unknown",
                board = "unknown",
                device = "unknown",
                model = "unknown"
            )
        )
    }

    @Test
    fun `hasAmlogicMultiRateDispCap distinguishes fractional rates and ignores interlaced-only differences`() {
        val fractionalAndInt = listOf(
            AmlogicDisplayModeController.AmlogicModeSpec("1080p23hz", 1920, 1080, 24000f / 1001f, interlaced = false),
            AmlogicDisplayModeController.AmlogicModeSpec("1080p24hz", 1920, 1080, 24f, interlaced = false)
        )
        assertTrue(DisplayCapabilities.hasAmlogicMultiRateDispCap(fractionalAndInt))

        val singleProgPlusInterlaced = listOf(
            AmlogicDisplayModeController.AmlogicModeSpec("1080p60hz", 1920, 1080, 60f, interlaced = false),
            AmlogicDisplayModeController.AmlogicModeSpec("1080i50hz", 1920, 1080, 50f, interlaced = true)
        )
        assertFalse(DisplayCapabilities.hasAmlogicMultiRateDispCap(singleProgPlusInterlaced))
    }

    @Test
    fun `buildSnapshotFromSpecs sets blocked reason for restricted amlogic boxes without false single-rate claim`() {
        val singleAndroidMode = listOf(DisplayCapabilities.ModeSpec(1, 1920, 1080, 60f))
        val multiRateReadOnlyReport = AmlogicDisplayModeController.AmlogicProbeReport(
            dispCapReadable = true,
            activeMode = "1080p60hz",
            fracRatePolicy = "0",
            availableModes = listOf(
                AmlogicDisplayModeController.AmlogicModeSpec("1080p60hz", 1920, 1080, 60f, false),
                AmlogicDisplayModeController.AmlogicModeSpec("1080p24hz", 1920, 1080, 24f, false)
            ),
            sysfsWritable = false,
            droidLogicAvailable = false,
            suAvailable = false
        )
        val blockedWithEdid = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = multiRateReadOnlyReport,
            hardware = "amlogic",
            board = "p281",
            device = "tx3mini",
            model = "TX3 Mini"
        )
        assertFalse(blockedWithEdid.supportsFrameRateSwitching)
        assertTrue(blockedWithEdid.amlogicHardwareDetected)
        assertTrue(blockedWithEdid.amlogicDispCapMultiRate)
        assertEquals("amlogic_edid_multi_rate_switching_blocked", blockedWithEdid.amlogicSwitchBlockedReason)

        val selinuxRestrictedReport = multiRateReadOnlyReport.copy(
            dispCapReadable = false,
            availableModes = emptyList()
        )
        val blockedBySelinux = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = selinuxRestrictedReport,
            hardware = "q201",
            board = "q201",
            device = "bb2pro",
            model = "VS BB2 PRO"
        )
        assertFalse(blockedBySelinux.supportsFrameRateSwitching)
        assertTrue(blockedBySelinux.amlogicHardwareDetected)
        assertFalse(blockedBySelinux.amlogicDispCapMultiRate)
        assertEquals("amlogic_sysfs_restricted_without_root", blockedBySelinux.amlogicSwitchBlockedReason)

        val writableReport = multiRateReadOnlyReport.copy(sysfsWritable = true)
        val writableSnapshot = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = writableReport,
            hardware = "amlogic"
        )
        assertTrue(writableSnapshot.supportsFrameRateSwitching)
        assertTrue(writableSnapshot.amlogicBackendAvailable)
        assertNull(writableSnapshot.amlogicSwitchBlockedReason)

        val genuineSingleRateReport = multiRateReadOnlyReport.copy(
            availableModes = listOf(
                AmlogicDisplayModeController.AmlogicModeSpec("1080p60hz", 1920, 1080, 60f, false)
            )
        )
        val genuineSingleRate = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = genuineSingleRateReport,
            hardware = "amlogic"
        )
        assertFalse(genuineSingleRate.supportsFrameRateSwitching)
        assertTrue(genuineSingleRate.amlogicHardwareDetected)
        assertFalse(genuineSingleRate.amlogicDispCapMultiRate)
        assertNull(genuineSingleRate.amlogicSwitchBlockedReason)
    }
}
