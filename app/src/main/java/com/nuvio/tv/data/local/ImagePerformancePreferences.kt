package com.nuvio.tv.data.local

import android.content.Context
import android.os.Build
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.core.player.Tx3MiniPlaybackPolicy
import com.nuvio.tv.ui.components.LaunchAnimationGpu
import dagger.hilt.android.qualifiers.ApplicationContext
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ImagePerformancePreferences @Inject constructor(
    @param:ApplicationContext context: Context
) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val cacheLock = Any()

    @Volatile
    private var cachedRgb565Enabled: Boolean? = null

    @Volatile
    private var cachedHardwareBitmapsEnabled: Boolean? = null

    init {
        lastInstanceRef = WeakReference(this)
    }

    val rgb565Enabled: Boolean
        get() = cachedRgb565Enabled ?: synchronized(cacheLock) {
            cachedRgb565Enabled ?: preferences.getBoolean(KEY_RGB565_ENABLED, true).also {
                cachedRgb565Enabled = it
            }
        }

    fun setRgb565Enabled(enabled: Boolean): Boolean = synchronized(cacheLock) {
        val committed = preferences.edit()
            .putBoolean(KEY_RGB565_ENABLED, enabled)
            .commit()
        if (committed) {
            cachedRgb565Enabled = enabled
        }
        committed
    }

    val hardwareBitmapsEnabled: Boolean
        get() = cachedHardwareBitmapsEnabled ?: synchronized(cacheLock) {
            cachedHardwareBitmapsEnabled ?: run {
                val resolved = if (preferences.contains(KEY_HARDWARE_BITMAPS_ENABLED)) {
                    preferences.getBoolean(KEY_HARDWARE_BITMAPS_ENABLED, false)
                } else {
                    val sdkInt = Build.VERSION.SDK_INT
                    val constrainedHeap = AppMemoryPressure.isConstrainedHeap()
                    val amlogicLegacy = Tx3MiniPlaybackPolicy.isAmlogicLegacyDevice(sdkInt = sdkInt)
                    val gpuRenderer = if (sdkInt in Build.VERSION_CODES.O..Build.VERSION_CODES.P &&
                        !constrainedHeap &&
                        !amlogicLegacy
                    ) {
                        LaunchAnimationGpu.cachedRenderer()
                    } else {
                        null
                    }
                    defaultHardwareBitmapsEnabled(
                        sdkInt = sdkInt,
                        isConstrainedHeap = constrainedHeap,
                        isAmlogicLegacy = amlogicLegacy,
                        gpuRenderer = gpuRenderer
                    )
                }
                cachedHardwareBitmapsEnabled = resolved
                resolved
            }
        }

    fun setHardwareBitmapsEnabled(enabled: Boolean): Boolean = synchronized(cacheLock) {
        val committed = preferences.edit()
            .putBoolean(KEY_HARDWARE_BITMAPS_ENABLED, enabled)
            .commit()
        if (committed) {
            cachedHardwareBitmapsEnabled = enabled
        }
        committed
    }

    internal companion object {
        private const val PREFERENCES_NAME = "image_performance"
        private const val KEY_RGB565_ENABLED = "rgb565_enabled"
        private const val KEY_HARDWARE_BITMAPS_ENABLED = "hardware_bitmaps_enabled"

        @Volatile
        private var lastInstanceRef: WeakReference<ImagePerformancePreferences>? = null

        internal fun isHardwareBitmapsEnabled(context: Context): Boolean {
            val instance = lastInstanceRef?.get() ?: ImagePerformancePreferences(context.applicationContext)
            return instance.hardwareBitmapsEnabled
        }

        internal fun defaultHardwareBitmapsEnabled(
            sdkInt: Int = Build.VERSION.SDK_INT,
            isConstrainedHeap: Boolean = AppMemoryPressure.isConstrainedHeap(),
            isAmlogicLegacy: Boolean = Tx3MiniPlaybackPolicy.isAmlogicLegacyDevice(sdkInt = sdkInt),
            gpuRenderer: String? = null
        ): Boolean {
            // Bitmap.Config.HARDWARE did not exist before Android 8.0 (API 26).
            if (sdkInt < Build.VERSION_CODES.O) return false
            // Keep existing upper bound (auto-enabled only on Android 8..11).
            if (sdkInt > Build.VERSION_CODES.R) return false
            // Disable by default on constrained-heap devices (e.g. TX3MINI 224 MB heap),
            // legacy API <= 28 Amlogic boxes, and API 26-28 Mali Utgard (Mali-200/300/400/450) GPUs
            // to prevent native gralloc/EGLImage SIGSEGV crashes and fd exhaustion.
            if (isConstrainedHeap) return false
            if (isAmlogicLegacy) return false
            if (sdkInt <= Build.VERSION_CODES.P && LaunchAnimationGpu.isUtgardRenderer(gpuRenderer)) {
                return false
            }
            return true
        }
    }
}
