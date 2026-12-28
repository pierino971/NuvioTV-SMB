package com.nuvio.tv.core.memory

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMemoryPressureTest {

    @After
    fun tearDown() {
        AppMemoryPressure.resetForTest()
    }

    @Test
    fun `detects constrained heap for legacy API 25 and low max heap`() {
        assertTrue(AppMemoryPressure.isConstrainedHeap(apiLevel = 25, maxHeapBytes = 512L * 1024 * 1024))
        assertTrue(AppMemoryPressure.isConstrainedHeap(apiLevel = 28, maxHeapBytes = 224L * 1024 * 1024))
        assertFalse(AppMemoryPressure.isConstrainedHeap(apiLevel = 28, maxHeapBytes = 512L * 1024 * 1024))
        assertFalse(AppMemoryPressure.isConstrainedHeap(apiLevel = 0, maxHeapBytes = 512L * 1024 * 1024))
    }

    @Test
    fun `applies tighter threshold on constrained heap`() {
        val snap66On224 = AppMemoryPressure.HeapSnapshot(
            usedBytes = 150L * 1024 * 1024,
            maxBytes = 224L * 1024 * 1024
        )
        assertTrue(AppMemoryPressure.shouldTrim(snap66On224, apiLevel = 28))

        val snap70On512 = AppMemoryPressure.HeapSnapshot(
            usedBytes = 358L * 1024 * 1024,
            maxBytes = 512L * 1024 * 1024
        )
        assertFalse(AppMemoryPressure.shouldTrim(snap70On512, apiLevel = 28))
        assertTrue(AppMemoryPressure.shouldTrim(snap70On512, apiLevel = 25))
    }

    @Test
    fun `throttles trims via cooldown and passes excludeConnectionId`() {
        var now = 10_000L
        var calls = 0
        var lastExclude: String? = null
        var lastAggressive = false
        AppMemoryPressure.nowMsProvider = { now }
        AppMemoryPressure.apiLevelProvider = { 25 }
        AppMemoryPressure.heapProvider = {
            AppMemoryPressure.HeapSnapshot(usedBytes = 400L * 1024 * 1024, maxBytes = 512L * 1024 * 1024)
        }
        AppMemoryPressure.registerTrimHook("test") { aggressive, exclude ->
            calls++
            lastAggressive = aggressive
            lastExclude = exclude
        }

        assertTrue(AppMemoryPressure.trimIfPressured(excludeConnectionId = "conn-1"))
        assertEquals(1, calls)
        assertEquals("conn-1", lastExclude)
        assertFalse(lastAggressive)

        now += 1_000L
        assertFalse(AppMemoryPressure.trimIfPressured(excludeConnectionId = "conn-1"))
        assertEquals(1, calls)

        now += 3_000L
        AppMemoryPressure.heapProvider = {
            AppMemoryPressure.HeapSnapshot(usedBytes = 460L * 1024 * 1024, maxBytes = 512L * 1024 * 1024)
        }
        assertTrue(AppMemoryPressure.trimIfPressured(excludeConnectionId = "conn-2"))
        assertEquals(2, calls)
        assertEquals("conn-2", lastExclude)
        assertTrue(lastAggressive)
    }
}
