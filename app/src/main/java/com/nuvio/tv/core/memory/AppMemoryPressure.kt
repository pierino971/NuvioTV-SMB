package com.nuvio.tv.core.memory

import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks JVM/ART heap pressure during foreground background-heavy operations (e.g. SMB library
 * scans) because Android does not dispatch onTrimMemory/onLowMemory while OS RAM is abundant.
 */
object AppMemoryPressure {
    internal const val CONSTRAINED_HEAP_MAX_BYTES = 280L * 1024L * 1024L
    internal const val CONSTRAINED_TRIM_RATIO = 0.65f
    internal const val DEFAULT_TRIM_RATIO = 0.75f
    internal const val DEFAULT_TRIM_COOLDOWN_MS = 3_000L

    data class HeapSnapshot(
        val usedBytes: Long,
        val maxBytes: Long
    ) {
        val usedRatio: Float
            get() = usedBytes.coerceAtLeast(0L).toFloat() / maxBytes.coerceAtLeast(1L).toFloat()
    }

    private val trimHooks = ConcurrentHashMap<String, (aggressive: Boolean, excludeConnectionId: String?) -> Unit>()
    private val lastTrimAtMs = AtomicLong(0L)

    internal var nowMsProvider: () -> Long = System::currentTimeMillis
    internal var heapProvider: () -> HeapSnapshot = {
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        HeapSnapshot(usedBytes = used, maxBytes = rt.maxMemory())
    }
    internal var apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT }

    fun currentHeap(): HeapSnapshot = heapProvider()

    fun isConstrainedHeap(
        apiLevel: Int = apiLevelProvider(),
        maxHeapBytes: Long = currentHeap().maxBytes
    ): Boolean {
        // JVM unit tests run with Build.VERSION.SDK_INT == 0; treat only real Android API 1..25 as Java-heap bitmap constrained.
        val isLegacyJavaBitmapApi = apiLevel in 1..25
        return isLegacyJavaBitmapApi || maxHeapBytes <= CONSTRAINED_HEAP_MAX_BYTES
    }

    fun shouldTrim(
        snapshot: HeapSnapshot,
        apiLevel: Int = apiLevelProvider()
    ): Boolean {
        val threshold = if (isConstrainedHeap(apiLevel = apiLevel, maxHeapBytes = snapshot.maxBytes)) {
            CONSTRAINED_TRIM_RATIO
        } else {
            DEFAULT_TRIM_RATIO
        }
        return snapshot.usedRatio >= threshold
    }

    fun registerTrimHook(
        key: String,
        hook: (aggressive: Boolean, excludeConnectionId: String?) -> Unit
    ) {
        trimHooks[key] = hook
    }

    fun unregisterTrimHook(key: String) {
        trimHooks.remove(key)
    }

    fun trimNow(
        aggressive: Boolean = false,
        excludeConnectionId: String? = null
    ) {
        lastTrimAtMs.set(nowMsProvider())
        trimHooks.values.forEach { hook ->
            runCatching { hook(aggressive, excludeConnectionId) }
        }
    }

    fun trimIfPressured(
        excludeConnectionId: String? = null,
        cooldownMs: Long = DEFAULT_TRIM_COOLDOWN_MS
    ): Boolean {
        val snapshot = currentHeap()
        if (!shouldTrim(snapshot)) return false
        val now = nowMsProvider()
        val previous = lastTrimAtMs.get()
        if (previous > 0L && now - previous < cooldownMs) return false
        if (!lastTrimAtMs.compareAndSet(previous, now)) return false
        val aggressive = snapshot.usedRatio >= 0.85f
        trimHooks.values.forEach { hook ->
            runCatching { hook(aggressive, excludeConnectionId) }
        }
        return true
    }

    internal fun resetForTest() {
        trimHooks.clear()
        lastTrimAtMs.set(0L)
        nowMsProvider = System::currentTimeMillis
        heapProvider = {
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            HeapSnapshot(usedBytes = used, maxBytes = rt.maxMemory())
        }
        apiLevelProvider = { Build.VERSION.SDK_INT }
    }
}
