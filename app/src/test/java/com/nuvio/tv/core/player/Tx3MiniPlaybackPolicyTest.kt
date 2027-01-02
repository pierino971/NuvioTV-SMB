package com.nuvio.tv.core.player

import com.nuvio.tv.ui.screens.settings.MemoryBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Tx3MiniPlaybackPolicyTest {

    @Test
    fun routesAviDivxXvidProactivelyToMpv() {
        assertTrue(Tx3MiniPlaybackPolicy.shouldRouteProactivelyToMpv("http://127.0.0.1:9999/movie.avi", "movie.avi", null))
        assertTrue(Tx3MiniPlaybackPolicy.shouldRouteProactivelyToMpv("http://127.0.0.1:9999/stream", "Show.XviD.mkv", null))
        assertTrue(Tx3MiniPlaybackPolicy.shouldRouteProactivelyToMpv("http://127.0.0.1:9999/stream", "clip.divx", "video/x-msvideo"))
        assertFalse(Tx3MiniPlaybackPolicy.shouldRouteProactivelyToMpv("http://127.0.0.1:9999/movie.mkv", "Movie.2024.1080p.HEVC.mkv", "video/x-matroska"))
    }

    @Test
    fun appliesAmlogicLegacyDecoderAndMpvHardening() {
        assertTrue(Tx3MiniPlaybackPolicy.isAmlogicLegacyDevice(sdkInt = 28, hardware = "amlogic", board = "p281", device = "tx3mini", model = "TX3 Mini"))
        assertFalse(Tx3MiniPlaybackPolicy.isAmlogicLegacyDevice(sdkInt = 31, hardware = "amlogic", board = "s905x4", device = "box", model = "Box"))
        assertTrue(Tx3MiniPlaybackPolicy.shouldBlockAudioDecoder("OMX.amlogic.audio.decoder.ac3", "audio/ac3", isAmlogicLegacy = true))
        assertTrue(Tx3MiniPlaybackPolicy.shouldBlockAudioDecoder("c2.dolby.eac3.decoder", "audio/eac3", isAmlogicLegacy = true))
        assertFalse(Tx3MiniPlaybackPolicy.shouldBlockAudioDecoder("OMX.amlogic.hevc.decoder.awesome", "video/hevc", isAmlogicLegacy = true))
        assertTrue(Tx3MiniPlaybackPolicy.shouldPreferFfmpegStereoDownmix(isAmlogicLegacy = true, passthroughEnabled = false))
        assertFalse(Tx3MiniPlaybackPolicy.shouldPreferFfmpegStereoDownmix(isAmlogicLegacy = true, passthroughEnabled = true))

        assertFalse(Tx3MiniPlaybackPolicy.mpvHwdecCodecs(excludeMpeg4 = true).contains("mpeg4"))
        assertEquals(
            "mediacodec,mediacodec-copy",
            Tx3MiniPlaybackPolicy.effectiveMpvHwdecValue("mediacodec", isLowRam = true, sdkInt = 28)
        )
        assertEquals(
            "no",
            Tx3MiniPlaybackPolicy.effectiveMpvHwdecValue("no", isLowRam = true, sdkInt = 28)
        )
        assertEquals(
            "mediacodec-copy",
            Tx3MiniPlaybackPolicy.effectiveMpvHwdecValue("mediacodec-copy", isLowRam = true, sdkInt = 28)
        )
        assertEquals(
            "auto-safe",
            Tx3MiniPlaybackPolicy.effectiveMpvHwdecValue("auto-safe", isLowRam = true, sdkInt = 28)
        )
        assertEquals(
            "mediacodec",
            Tx3MiniPlaybackPolicy.effectiveMpvHwdecValue("mediacodec", isLowRam = false, sdkInt = 31)
        )
        val mpvOpts = Tx3MiniPlaybackPolicy.mpvHardeningOptions(sdkInt = 28, isLowRam = true, hardware = "amlogic")
        assertEquals("opengl", mpvOpts["gpu-api"])
        assertEquals("no", mpvOpts["dither-depth"])
        assertEquals("clip", mpvOpts["tone-mapping"])
        assertEquals("yes", mpvOpts["scaler-resizes-only"])
        assertEquals("decoder+vo", mpvOpts["framedrop"])
        assertEquals("audio", mpvOpts["video-sync"])
        assertEquals("no", mpvOpts["ytdl"])
        assertEquals("true", mpvOpts["audio-fallback-to-null"])
        assertEquals((24 * 1024 * 1024).toString(), mpvOpts["demuxer-max-bytes"])
        assertEquals((8 * 1024 * 1024).toString(), mpvOpts["demuxer-max-back-bytes"])
        assertEquals("yes", mpvOpts["cache"])
        assertEquals("30", mpvOpts["cache-secs"])
        assertEquals("20", mpvOpts["demuxer-readahead-secs"])
        assertEquals("0.2", mpvOpts["audio-buffer"])
    }

    @Test
    fun capsCustomJavaHeapBuffersAndDetectsNativeAllocatorAvailability() {
        assertTrue(Tx3MiniPlaybackPolicy.effectiveCustomBufferAllocatorNative(sdkInt = 28))
        assertTrue(Tx3MiniPlaybackPolicy.effectiveCustomBufferAllocatorNative(sdkInt = 26))
        assertFalse(Tx3MiniPlaybackPolicy.effectiveCustomBufferAllocatorNative(sdkInt = 25))

        // 512 MB heap -> max 128 MB Java-heap custom buffer
        assertEquals(
            128 * 1024 * 1024,
            Tx3MiniPlaybackPolicy.capJavaHeapBufferBytes(requestedBytes = 300 * 1024 * 1024, maxHeapBytes = 512L * 1024 * 1024)
        )
        // Smaller requested buffer passes through untouched
        assertEquals(
            48 * 1024 * 1024,
            Tx3MiniPlaybackPolicy.capJavaHeapBufferBytes(requestedBytes = 48 * 1024 * 1024, maxHeapBytes = 512L * 1024 * 1024)
        )
        // Minimum 16 MB floor even on tiny heap
        assertEquals(
            16 * 1024 * 1024,
            Tx3MiniPlaybackPolicy.capJavaHeapBufferBytes(requestedBytes = 64 * 1024 * 1024, maxHeapBytes = 40L * 1024 * 1024)
        )
    }

    @Test
    fun enforcesCompactBuffersLowRamLimitsAnd224MbHeapBudget() {
        val compact = Tx3MiniPlaybackPolicy.compactLoadControlParams(isLowRam = true)
        assertEquals(24 * 1024 * 1024, compact.targetBufferBytes)
        assertEquals(2_000, compact.bufferForPlaybackAfterRebufferMs)
        assertEquals(0, compact.backBufferDurationMs)
        assertFalse(compact.prioritizeTimeOverSizeThresholds)

        val compactNative = Tx3MiniPlaybackPolicy.compactLoadControlParams(isLowRam = true, useNativeAllocator = true)
        assertEquals(32 * 1024 * 1024, compactNative.targetBufferBytes)
        assertEquals(2_000, compactNative.bufferForPlaybackAfterRebufferMs)
        assertEquals(0, compactNative.backBufferDurationMs)
        assertFalse(compactNative.prioritizeTimeOverSizeThresholds)

        assertTrue(Tx3MiniPlaybackPolicy.shouldUseNativeCompactAllocator(sdkInt = 28))
        assertTrue(Tx3MiniPlaybackPolicy.shouldUseNativeCompactAllocator(sdkInt = 26))
        assertFalse(Tx3MiniPlaybackPolicy.shouldUseNativeCompactAllocator(sdkInt = 25))

        val ram2Gb = 2L * 1024 * 1024 * 1024
        assertEquals(64, Tx3MiniPlaybackPolicy.safeNativeMemoryLimitMb(ram2Gb))
        assertTrue(Tx3MiniPlaybackPolicy.shouldBlockTunneling(isAmlogicLegacy = true))
        assertTrue(Tx3MiniPlaybackPolicy.shouldForceLibassOverlay(sdkInt = 28, glesMajorVersion = 3))
        assertTrue(Tx3MiniPlaybackPolicy.shouldForceLibassOverlay(sdkInt = 31, glesMajorVersion = 2))
        assertFalse(Tx3MiniPlaybackPolicy.shouldForceLibassOverlay(sdkInt = 31, glesMajorVersion = 3))

        val snap = MemoryBudget.snapshotFor(maxHeapMb = 224L, physicalRamBytes = ram2Gb)
        assertTrue("Expected budget < 100 MB on 224 MB heap, got ${snap.budgetMb}", snap.budgetMb < 100)
        assertEquals(78, snap.budgetMb)
    }

    @Test
    fun pauseDownShowsStopAction() {
        assertEquals(Tx3MiniPlaybackPolicy.PauseDownAction.SHOW_STOP_ACTION, Tx3MiniPlaybackPolicy.onPauseDownPressed(isPaused = true))
        assertEquals(Tx3MiniPlaybackPolicy.PauseDownAction.IGNORE, Tx3MiniPlaybackPolicy.onPauseDownPressed(isPaused = false))
    }
}
