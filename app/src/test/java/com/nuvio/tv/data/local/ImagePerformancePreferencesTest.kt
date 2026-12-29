package com.nuvio.tv.data.local

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImagePerformancePreferencesTest {

    @Test
    fun `disables hardware bitmaps by default on TX3MINI, BB2 PRO, constrained heaps, and API 26-28 Mali Utgard`() {
        // TX3MINI: API 28, 224 MB constrained heap, Amlogic S905W, Mali-450 MP
        assertFalse(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.P,
                isConstrainedHeap = true,
                isAmlogicLegacy = true,
                gpuRenderer = "Mali-450 MP"
            )
        )

        // VS BB2 PRO: API 25 (pre-Oreo, no HARDWARE config), Amlogic S912
        assertFalse(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.N_MR1,
                isConstrainedHeap = true,
                isAmlogicLegacy = true,
                gpuRenderer = "Mali-T820"
            )
        )

        // Non-Amlogic, non-constrained API 28 box with Mali Utgard (Mali-450 / Mali-400 / Mali-300 / Mali-200)
        assertFalse(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.P,
                isConstrainedHeap = false,
                isAmlogicLegacy = false,
                gpuRenderer = "Mali-450 MP"
            )
        )
        assertFalse(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.O,
                isConstrainedHeap = false,
                isAmlogicLegacy = false,
                gpuRenderer = "Mali-400 MP2"
            )
        )

        // Constrained heap on Android 10 (API 29) still disables hardware bitmaps by default
        assertFalse(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.Q,
                isConstrainedHeap = true,
                isAmlogicLegacy = false,
                gpuRenderer = "Mali-G31"
            )
        )
    }

    @Test
    fun `enables hardware bitmaps by default on unconstrained API 26-30 non-Utgard devices and disables on API 31+`() {
        assertTrue(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.P,
                isConstrainedHeap = false,
                isAmlogicLegacy = false,
                gpuRenderer = "Mali-G52"
            )
        )
        assertTrue(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.Q,
                isConstrainedHeap = false,
                isAmlogicLegacy = false,
                gpuRenderer = "Adreno (TM) 640"
            )
        )
        assertTrue(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.R,
                isConstrainedHeap = false,
                isAmlogicLegacy = false,
                gpuRenderer = "NVIDIA Tegra"
            )
        )
        assertFalse(
            ImagePerformancePreferences.defaultHardwareBitmapsEnabled(
                sdkInt = Build.VERSION_CODES.S,
                isConstrainedHeap = false,
                isAmlogicLegacy = false,
                gpuRenderer = "NVIDIA Tegra"
            )
        )
    }

    @Test
    fun `preserves explicit user override for hardwareBitmapsEnabled`() {
        val backing = mutableMapOf<String, Boolean>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true) {
            every { putBoolean(any(), any()) } answers {
                backing[firstArg()] = secondArg()
                this@mockk
            }
            every { commit() } returns true
        }
        val sharedPrefs = mockk<SharedPreferences>(relaxed = true) {
            every { contains(any()) } answers { backing.containsKey(firstArg()) }
            every { getBoolean(any(), any()) } answers { backing[firstArg()] ?: secondArg() }
            every { edit() } returns editor
        }
        val context = mockk<Context>(relaxed = true) {
            every { getSharedPreferences(any(), any()) } returns sharedPrefs
            every { applicationContext } returns this
        }

        val prefs = ImagePerformancePreferences(context)
        assertTrue(prefs.setHardwareBitmapsEnabled(true))
        assertTrue(prefs.hardwareBitmapsEnabled)

        assertTrue(prefs.setHardwareBitmapsEnabled(false))
        assertFalse(prefs.hardwareBitmapsEnabled)
    }
}
