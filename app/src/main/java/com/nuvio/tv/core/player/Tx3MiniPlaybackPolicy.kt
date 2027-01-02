package com.nuvio.tv.core.player

import android.os.Build

/**
 * Pure-Kotlin hardware & playback hardening policy tailored for TX-3 Mini
 * (Amlogic S905W / Mali-450 / Android 9 API 28 / 2 GB RAM / 224 MB Java heap)
 * and equivalent legacy low-RAM TV boxes.
 */
object Tx3MiniPlaybackPolicy {
    private val LEGACY_MPV_EXTENSIONS = setOf("avi", "divx", "xvid")
    private val LEGACY_MPV_MIME_TYPES = setOf("video/x-msvideo", "video/avi", "video/divx", "video/x-divx")
    private val LEGACY_MPV_NAME_TOKEN = Regex("""(?<![a-z0-9])(xvid|divx|mp4v)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val AMLOGIC_MARKERS = listOf("amlogic", "meson", "gxl", "gxm", "s905", "tx3", "p212", "p281")

    const val LOW_RAM_BYTES_THRESHOLD: Long = 2_300L * 1024L * 1024L
    const val LOW_RAM_SAFE_NATIVE_LIMIT_MB = 64
    const val LOW_RAM_COMPACT_BUFFER_BYTES: Int = 24 * 1024 * 1024
    const val LOW_RAM_NATIVE_COMPACT_BUFFER_BYTES: Int = 32 * 1024 * 1024
    const val STANDARD_LOOPBACK_BUFFER_BYTES: Int = 32 * 1024 * 1024
    const val MPV_LOW_RAM_DEMUXER_MAX_BYTES: Int = 24 * 1024 * 1024
    const val MPV_LOW_RAM_DEMUXER_BACK_BYTES: Int = 8 * 1024 * 1024

    data class CompactLoadControlParams(
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val bufferForPlaybackMs: Int,
        val bufferForPlaybackAfterRebufferMs: Int,
        val targetBufferBytes: Int,
        val backBufferDurationMs: Int,
        val prioritizeTimeOverSizeThresholds: Boolean
    )

    enum class PauseDownAction {
        SHOW_STOP_ACTION,
        IGNORE
    }

    fun isAmlogicDevice(
        hardware: String = Build.HARDWARE.orEmpty(),
        board: String = Build.BOARD.orEmpty(),
        device: String = Build.DEVICE.orEmpty(),
        model: String = Build.MODEL.orEmpty()
    ): Boolean {
        val combined = "$hardware $board $device $model".lowercase()
        return AMLOGIC_MARKERS.any { it in combined }
    }

    fun isAmlogicLegacyDevice(
        sdkInt: Int = Build.VERSION.SDK_INT,
        hardware: String = Build.HARDWARE.orEmpty(),
        board: String = Build.BOARD.orEmpty(),
        device: String = Build.DEVICE.orEmpty(),
        model: String = Build.MODEL.orEmpty()
    ): Boolean = sdkInt <= 28 && isAmlogicDevice(hardware, board, device, model)

    /**
     * Route `.avi`, `.divx`, and Xvid/DivX MPEG-4 Part 2 files proactively to libmpv because
     * the bundled `lib-decoder-ffmpeg-release.aar` is audio-only and Amlogic MediaCodec drops/crashes on them.
     */
    fun shouldRouteProactivelyToMpv(
        url: String?,
        filename: String?,
        mimeType: String?
    ): Boolean {
        val normalizedMime = mimeType?.trim()?.lowercase()?.substringBefore(';').orEmpty()
        if (normalizedMime in LEGACY_MPV_MIME_TYPES) return true
        val candidates = listOfNotNull(filename, url)
        for (raw in candidates) {
            val pathOnly = raw.substringBefore('?').substringBefore('#')
            val ext = pathOnly.substringAfterLast('.', "").lowercase()
            if (ext in LEGACY_MPV_EXTENSIONS) return true
            if (LEGACY_MPV_NAME_TOKEN.containsMatchIn(raw)) return true
        }
        return false
    }

    fun shouldExcludeMpvHwdecMpeg4(
        sdkInt: Int = Build.VERSION.SDK_INT,
        hardware: String = Build.HARDWARE.orEmpty(),
        board: String = Build.BOARD.orEmpty(),
        device: String = Build.DEVICE.orEmpty(),
        model: String = Build.MODEL.orEmpty()
    ): Boolean = sdkInt <= 28 || isAmlogicDevice(hardware, board, device, model)

    fun mpvHwdecCodecs(excludeMpeg4: Boolean): String =
        if (excludeMpeg4) {
            "h264,hevc,mpeg2video,vp8,vp9,av1"
        } else {
            "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1"
        }

    /**
     * On low-RAM / legacy API <= 28 devices, only upgrade direct `"mediacodec"` to
     * `"mediacodec,mediacodec-copy"` fallback so explicit `"no"` (SW), `"mediacodec-copy"`,
     * or `"auto-safe"` user selections are preserved.
     */
    fun effectiveMpvHwdecValue(
        requestedHwdec: String,
        isLowRam: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): String = if ((isLowRam || sdkInt <= 28) && requestedHwdec == "mediacodec") {
        "mediacodec,mediacodec-copy"
    } else {
        requestedHwdec
    }

    fun shouldBlockAudioDecoder(
        decoderName: String,
        mimeType: String,
        isAmlogicLegacy: Boolean
    ): Boolean {
        if (!isAmlogicLegacy) return false
        if (!mimeType.startsWith("audio/", ignoreCase = true)) return false
        val lower = decoderName.lowercase()
        return lower.startsWith("omx.amlogic.") || "dolby" in lower
    }

    fun shouldPreferFfmpegStereoDownmix(
        isAmlogicLegacy: Boolean,
        passthroughEnabled: Boolean
    ): Boolean = isAmlogicLegacy && !passthroughEnabled

    fun isLoopbackOrSmbUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase()
        return lower.startsWith("http://127.0.0.1:") ||
            lower.startsWith("http://localhost:") ||
            lower.startsWith("smb://")
    }

    fun shouldUseCompactLoadControl(
        isLoopbackOrSmb: Boolean,
        isLowRam: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean = isLoopbackOrSmb || isLowRam || sdkInt <= 28

    fun shouldUseNativeCompactAllocator(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.O

    fun effectiveCustomBufferAllocatorNative(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.O

    /**
     * Caps custom Java-heap ExoPlayer buffers (e.g. API 25 without native allocator) to 25% of
     * max heap (minimum 16 MB) so oversized user buffer settings cannot cause GC pauses or OOM.
     */
    fun capJavaHeapBufferBytes(requestedBytes: Int, maxHeapBytes: Long): Int {
        if (requestedBytes <= 0) return requestedBytes
        if (maxHeapBytes <= 0L) return requestedBytes
        val cap = (maxHeapBytes / 4L).coerceAtLeast(16L * 1024L * 1024L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return requestedBytes.coerceAtMost(cap)
    }

    fun compactLoadControlParams(
        isLowRam: Boolean,
        useNativeAllocator: Boolean = false
    ): CompactLoadControlParams =
        CompactLoadControlParams(
            minBufferMs = 15_000,
            maxBufferMs = 30_000,
            bufferForPlaybackMs = 1_500,
            bufferForPlaybackAfterRebufferMs = 2_000,
            targetBufferBytes = when {
                isLowRam && useNativeAllocator -> LOW_RAM_NATIVE_COMPACT_BUFFER_BYTES
                isLowRam -> LOW_RAM_COMPACT_BUFFER_BYTES
                else -> STANDARD_LOOPBACK_BUFFER_BYTES
            },
            backBufferDurationMs = 0,
            prioritizeTimeOverSizeThresholds = false
        )

    fun shouldUseClosestSyncSeek(
        sdkInt: Int = Build.VERSION.SDK_INT,
        isLowRam: Boolean
    ): Boolean = sdkInt <= 28 || isLowRam

    fun shouldBlockTunneling(isAmlogicLegacy: Boolean): Boolean = isAmlogicLegacy

    fun shouldForceLibassOverlay(
        sdkInt: Int = Build.VERSION.SDK_INT,
        glesMajorVersion: Int
    ): Boolean = sdkInt <= 28 || glesMajorVersion < 3

    fun safeNativeMemoryLimitMb(
        physicalRamBytes: Long,
        fallbackMb: Int = 200
    ): Int {
        val gb = 1024L * 1024L * 1024L
        return when {
            physicalRamBytes <= 0L -> fallbackMb
            physicalRamBytes < 2_300L * 1024L * 1024L -> LOW_RAM_SAFE_NATIVE_LIMIT_MB
            physicalRamBytes < (3.2 * gb).toLong() -> 500
            physicalRamBytes < (4.8 * gb).toLong() -> 1000
            physicalRamBytes < (6.8 * gb).toLong() -> 1600
            else -> 2000
        }
    }

    /**
     * Prevents `MIN_PLAYBACK_BUDGET_MB = 100` from allocating ~45% of a 224 MB Java heap.
     */
    fun lowHeapPlaybackBudgetMb(
        heapMb: Long,
        rawBudgetMb: Int,
        reserveMb: Long,
        minBufferMb: Int,
        defaultMinPlaybackBudgetMb: Int
    ): Int {
        if (heapMb < 256L) {
            return (heapMb * 0.35).toInt().coerceIn(minBufferMb, 80)
        }
        val minPlaybackBudgetMb = defaultMinPlaybackBudgetMb.coerceAtMost((heapMb / 2).toInt()).coerceAtLeast(minBufferMb)
        return rawBudgetMb.coerceAtMost((heapMb - reserveMb).toInt()).coerceAtLeast(minPlaybackBudgetMb)
    }

    fun mpvHardeningOptions(
        sdkInt: Int = Build.VERSION.SDK_INT,
        isLowRam: Boolean,
        hardware: String = Build.HARDWARE.orEmpty(),
        board: String = Build.BOARD.orEmpty(),
        device: String = Build.DEVICE.orEmpty(),
        model: String = Build.MODEL.orEmpty()
    ): Map<String, String> = buildMap {
        val legacy = sdkInt <= 28
        val amlogicOrLegacy = shouldExcludeMpvHwdecMpeg4(sdkInt, hardware, board, device, model)
        if (legacy) {
            put("gpu-api", "opengl")
        }
        if (amlogicOrLegacy || isLowRam) {
            put("dither-depth", "no")
            put("tone-mapping", "clip")
            put("scaler-resizes-only", "yes")
            put("framedrop", "decoder+vo")
            put("video-sync", "audio")
            put("ytdl", "no")
            put("audio-fallback-to-null", "true")
        }
        if (isLowRam || legacy) {
            put("demuxer-max-bytes", MPV_LOW_RAM_DEMUXER_MAX_BYTES.toString())
            put("demuxer-max-back-bytes", MPV_LOW_RAM_DEMUXER_BACK_BYTES.toString())
            put("cache", "yes")
            put("cache-secs", "30")
            put("demuxer-readahead-secs", "20")
            put("audio-buffer", "0.2")
        }
    }

    fun onPauseDownPressed(isPaused: Boolean): PauseDownAction =
        if (isPaused) PauseDownAction.SHOW_STOP_ACTION else PauseDownAction.IGNORE
}
