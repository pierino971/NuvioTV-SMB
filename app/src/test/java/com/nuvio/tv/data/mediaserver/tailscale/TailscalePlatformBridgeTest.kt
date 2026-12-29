package com.nuvio.tv.data.mediaserver.tailscale

import android.content.Context
import com.nuvio.tv.core.memory.AppMemoryPressure
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TailscalePlatformBridgeTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = createTempDirectory("nuvio-ts-bridge-test").toFile()
        TailscalePlatformBridge.resetForTest()
        AppMemoryPressure.resetForTest()
    }

    @After
    fun tearDown() {
        TailscalePlatformBridge.resetForTest()
        AppMemoryPressure.resetForTest()
        tempDir.deleteRecursively()
    }

    @Test
    fun `sets Go runtime env vars strictly before loading native Go library on constrained and default heaps`() = runBlocking {
        val events = mutableListOf<String>()
        val envCalls = linkedMapOf<String, Pair<String, Boolean>>()

        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { filesDir } returns tempDir
        }

        AppMemoryPressure.apiLevelProvider = { 28 }
        AppMemoryPressure.heapProvider = {
            AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 224L * 1024 * 1024)
        }

        TailscalePlatformBridge.initialize(context)
        TailscalePlatformBridge.ioDispatcher = Dispatchers.Unconfined
        TailscalePlatformBridge.envSetter = { key, value, overwrite ->
            events += "env:$key"
            envCalls[key] = value to overwrite
        }
        TailscalePlatformBridge.nativeLoader = {
            events += "loadLibrary"
            true
        }
        TailscalePlatformBridge.nativeStarter = { stateDir ->
            events += "nativeStart:$stateDir"
            "41001|41002|secret-token"
        }

        val endpoint = TailscalePlatformBridge.ensureStarted()

        assertEquals("http://127.0.0.1:41001", endpoint.controlBaseUrl)
        assertEquals(41002, endpoint.socksPort)
        assertEquals("secret-token", endpoint.authToken)

        val loadIndex = events.indexOf("loadLibrary")
        assertTrue("loadLibrary must be invoked", loadIndex > 0)
        assertTrue("GODEBUG must be set before loadLibrary", events.indexOf("env:GODEBUG") in 0 until loadIndex)
        assertTrue("GOMEMLIMIT must be set before loadLibrary", events.indexOf("env:GOMEMLIMIT") in 0 until loadIndex)
        assertTrue("TMPDIR must be set before loadLibrary", events.indexOf("env:TMPDIR") in 0 until loadIndex)
        assertTrue("HOME must be set before loadLibrary", events.indexOf("env:HOME") in 0 until loadIndex)
        assertTrue("nativeStart must run after loadLibrary", events.indexOfFirst { it.startsWith("nativeStart:") } > loadIndex)

        assertEquals(TailscalePlatformBridge.ANDROID_GO_DEBUG to false, envCalls["GODEBUG"])
        assertEquals(TailscalePlatformBridge.CONSTRAINED_GO_MEM_LIMIT to false, envCalls["GOMEMLIMIT"])
        assertEquals(true, envCalls["TMPDIR"]?.second)

        // Verify unconstrained heap uses 64MiB GOMEMLIMIT.
        TailscalePlatformBridge.resetForTest()
        envCalls.clear()
        AppMemoryPressure.heapProvider = {
            AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 512L * 1024 * 1024)
        }
        TailscalePlatformBridge.envSetter = { key, value, overwrite ->
            envCalls[key] = value to overwrite
        }
        TailscalePlatformBridge.ensureAndroidTailscaleEnv(File(tempDir, "ts2"))
        assertEquals(TailscalePlatformBridge.DEFAULT_GO_MEM_LIMIT to false, envCalls["GOMEMLIMIT"])
        assertFalse(envCalls["GODEBUG"]!!.second)
    }
}
