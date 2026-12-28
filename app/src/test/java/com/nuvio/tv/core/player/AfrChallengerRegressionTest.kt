package com.nuvio.tv.core.player

import android.content.Context
import com.nuvio.tv.core.device.RootCommandResult
import com.nuvio.tv.core.device.RootShellExecutor
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Gate 2 Challenger boundary, concurrency, differential, and regression probes.
 */
class AfrChallengerRegressionTest {

    private class ProbeBackendOps : AmlogicDisplayModeController.BackendOps {
        val existingFiles = HashSet<String>()
        val writableFiles = HashSet<String>()
        val directFiles = LinkedHashMap<String, String>()

        @Volatile var suPath: String? = null
        @Volatile var verifiedRoot: Boolean = false
        val suCommands = ArrayList<String>()
        var suHandler: ((String) -> RootCommandResult)? = null

        var droidLogicPresent: Boolean = false
        var systemControlPermGranted: Boolean = false
        val droidLogicReads = LinkedHashMap<String, String>()
        var droidLogicWriteInvocation: (String, String) -> AmlogicDisplayModeController.DroidLogicWriteInvocation =
            { _, _ -> AmlogicDisplayModeController.DroidLogicWriteInvocation.Failed }
        var outputModeHandler: (String) -> Boolean = { false }

        override fun fileExists(path: String): Boolean = synchronized(this) { path in existingFiles }
        override fun fileCanWrite(path: String): Boolean = synchronized(this) { path in writableFiles }
        override fun readFileDirect(path: String): String? = synchronized(this) { directFiles[path] }
        override fun writeFileDirect(path: String, value: String): Boolean = synchronized(this) {
            if (path !in writableFiles) return false
            directFiles[path] = value
            true
        }

        override fun resolveSuCommand(): String? = suPath
        override fun hasVerifiedRoot(): Boolean = RootShellExecutor.hasVerifiedRootInternal(
            suResolver = { suPath },
            commandRunner = { cmd, timeoutMs -> execSu(cmd, timeoutMs) }
        )

        override fun recordVerifiedRoot(verified: Boolean) {
            verifiedRoot = verified
            RootShellExecutor.recordVerifiedRoot(verified)
        }

        override fun execSu(command: String, timeoutMs: Long): RootCommandResult {
            synchronized(this) { suCommands += command }
            return suHandler?.invoke(command) ?: RootCommandResult(exitCode = 1, output = "")
        }

        override fun isDroidLogicClassPresent(): Boolean = droidLogicPresent
        override fun hasSystemControlPermission(context: Context): Boolean = systemControlPermGranted
        override fun readViaDroidLogic(context: Context?, path: String): String? =
            synchronized(this) { droidLogicReads[path] }

        override fun invokeDroidLogicWrite(
            context: Context,
            path: String,
            value: String
        ): AmlogicDisplayModeController.DroidLogicWriteInvocation = droidLogicWriteInvocation(path, value)

        override fun invokeOutputModeManager(context: Context, modeName: String): Boolean =
            outputModeHandler(modeName)
    }

    private val fakeContext: Context = mockk(relaxed = true)
    private val film23976 = 24000f / 1001f
    private val ntsc2997 = 30000f / 1001f
    private val ntsc5994 = 60000f / 1001f

    @Before
    fun setUp() {
        AmlogicDisplayModeController.resetForTest()
        RootShellExecutor.resetVerifiedRootCacheForTest()
        FrameRateUtils.clearOriginalDisplayMode()
    }

    @After
    fun tearDown() {
        AmlogicDisplayModeController.resetForTest()
        RootShellExecutor.resetVerifiedRootCacheForTest()
        FrameRateUtils.clearOriginalDisplayMode()
    }

    @Test
    fun `boundary disp_cap parsing handles blank lines, cvbs, smpte, yuv420, explicit res, invalid rates, and null mode`() {
        val weirdDispCap = """
            
               
            480cvbs
            576cvbs
            null
            4k2ksmpte
            smpte24hz
            2160p60hz420*
            2160p59hz420
            1080p23hz
            3840x2160p23hz
            1920x1080p59.94hz
            1080p15hz
            1080p240hz
            1080p60hz*
        """.trimIndent()

        val modes = AmlogicDisplayModeController.parseDispCap(weirdDispCap)
        val byName = modes.associateBy { it.rawName }

        // Ignored invalid/cvbs/float-in-name/out-of-range modes
        assertFalse(byName.containsKey("480cvbs"))
        assertFalse(byName.containsKey("576cvbs"))
        assertFalse(byName.containsKey("null"))
        assertFalse(byName.containsKey("1920x1080p59.94hz"))
        assertFalse(byName.containsKey("1080p15hz"))
        assertFalse(byName.containsKey("1080p240hz"))

        // Accepted real modes
        assertEquals(4096 to 2160, byName["4k2ksmpte"]?.let { it.width to it.height })
        assertEquals(24f, byName["4k2ksmpte"]?.nominalHz)
        assertEquals(4096 to 2160, byName["smpte24hz"]?.let { it.width to it.height })
        assertTrue(byName["2160p60hz420"]?.isYuv420 == true)
        assertEquals(60f, byName["2160p60hz420"]?.nominalHz)
        assertTrue(byName["2160p59hz420"]?.isYuv420 == true)
        assertEquals(ntsc5994, byName["2160p59hz420"]!!.nominalHz, 0.001f)
        assertEquals(film23976, byName["1080p23hz"]!!.nominalHz, 0.001f)
        assertEquals(3840 to 2160, byName["3840x2160p23hz"]?.let { it.width to it.height })
        assertEquals(film23976, byName["3840x2160p23hz"]!!.nominalHz, 0.001f)

        // Null active mode sanitization
        assertNull(AmlogicDisplayModeController.sanitizeModeName("null"))
        assertNull(AmlogicDisplayModeController.sanitizeModeName("NULL*"))
        assertNull(AmlogicDisplayModeController.sanitizeModeName("   "))
        assertEquals("1080p60hz", AmlogicDisplayModeController.sanitizeModeName(" 1080p60hz*\n "))
    }

    @Test
    fun `same-mode 1080p24hz fractional toggle 24Hz to 23_976Hz and restore preserves originalMode`() {
        var activeMode = "1080p24hz"
        var activeFrac = "0"
        val backend = ProbeBackendOps().apply {
            suPath = "/system/xbin/su"
            suHandler = { cmd ->
                if (cmd.contains("__NUVIO_AML_UID__")) {
                    RootCommandResult(
                        0,
                        """
                        __NUVIO_AML_UID__
                        0
                        __NUVIO_AML_DISPCAP__
                        1080p24hz*
                        1080p60hz
                        __NUVIO_AML_VESACAP__
                        __NUVIO_AML_CUSTOM__
                        __NUVIO_AML_MODE__
                        $activeMode
                        __NUVIO_AML_FRAC__
                        $activeFrac
                        __NUVIO_AML_FRAC_EXISTS__
                        1
                        __NUVIO_AML_END__
                        """.trimIndent()
                    )
                } else {
                    val primary = cmd.substringBefore("||")
                    if (primary.contains("echo null > ${AmlogicDisplayModeController.DISPLAY_MODE_PATH}")) {
                        activeMode = "null"
                    }
                    if (primary.contains("echo 1 > ${AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH}")) {
                        activeFrac = "1"
                    } else if (primary.contains("echo 0 > ${AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH}")) {
                        activeFrac = "0"
                    }
                    if (primary.contains("echo 1080p24hz > ${AmlogicDisplayModeController.DISPLAY_MODE_PATH}")) {
                        activeMode = "1080p24hz"
                    }
                    RootCommandResult(
                        0,
                        """
                        __NUVIO_AML_VERIFY_MODE__
                        $activeMode
                        __NUVIO_AML_VERIFY_FRAC__
                        $activeFrac
                        """.trimIndent()
                    )
                }
            }
        }
        AmlogicDisplayModeController.backendOps = backend

        val plan = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = film23976,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(plan)
        assertTrue(plan!!.switched)
        assertEquals("1080p24hz", plan.modeName)
        assertEquals(1, plan.fracRatePolicy)
        assertEquals("1", activeFrac)
        assertEquals("1080p24hz", activeMode)
        assertTrue(AmlogicDisplayModeController.hasPendingRestore())

        assertTrue(AmlogicDisplayModeController.restoreOriginalMode(fakeContext))
        assertEquals("0", activeFrac)
        assertEquals("1080p24hz", activeMode)
        assertFalse(AmlogicDisplayModeController.hasPendingRestore())
    }

    @Test
    fun `su failure or timeout after appearing on disk never enables switching or records originalMode`() {
        val backend = ProbeBackendOps().apply {
            suPath = "/sbin/.magisk/bin/su"
            suHandler = {
                RootCommandResult(exitCode = -1, output = "", timedOut = true)
            }
        }
        AmlogicDisplayModeController.backendOps = backend

        val report = AmlogicDisplayModeController.probe(fakeContext)
        assertTrue(report.suAvailable)
        assertFalse(report.suVerified)
        assertFalse(report.canSwitch())
        assertNull(
            AmlogicDisplayModeController.switchForFrameRate(
                context = fakeContext,
                targetFps = 24f,
                videoWidth = 1920,
                videoHeight = 1080,
                resolutionMatchingEnabled = false
            )
        )
        assertFalse(AmlogicDisplayModeController.hasPendingRestore())
    }

    @Test
    fun `OutputModeManager only without sysfs write or su never claims canSwitch and fails safely`() {
        val backend = ProbeBackendOps().apply {
            droidLogicPresent = true
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz*"
            droidLogicReads[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
            droidLogicReads[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH] = "0"
            droidLogicWriteInvocation = { _, _ -> AmlogicDisplayModeController.DroidLogicWriteInvocation.Failed }
            outputModeHandler = { true }
        }
        AmlogicDisplayModeController.backendOps = backend

        val report = AmlogicDisplayModeController.probe(fakeContext)
        assertTrue(report.droidLogicReadable)
        assertFalse(report.droidLogicWritable)
        assertFalse(report.canSwitch())
        assertNull(
            AmlogicDisplayModeController.switchForFrameRate(
                context = fakeContext,
                targetFps = 24f,
                videoWidth = 1920,
                videoHeight = 1080,
                resolutionMatchingEnabled = false
            )
        )
    }

    @Test
    fun `concurrency stress on probe switch and restore never stores null originalMode or throws`() {
        val activeModeRef = AtomicReference("1080p60hz")
        val activeFracRef = AtomicReference("0")
        val writeFailure = AtomicReference<Throwable?>(null)
        val backend = ProbeBackendOps().apply {
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            existingFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            existingFiles += AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH
            writableFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            writableFiles += AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz*"
            directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
            directFiles[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH] = "0"
        }
        AmlogicDisplayModeController.backendOps = backend

        val threads = 6
        val iterations = 40
        val pool = Executors.newFixedThreadPool(threads)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val errors = AtomicInteger(0)

        for (t in 0 until threads) {
            pool.execute {
                try {
                    startLatch.await()
                    for (i in 0 until iterations) {
                        when ((t + i) % 3) {
                            0 -> {
                                val r = AmlogicDisplayModeController.probe(fakeContext)
                                assertTrue(r.canSwitch())
                            }
                            1 -> {
                                val fps = if (i % 2 == 0) film23976 else ntsc5994
                                val p = AmlogicDisplayModeController.switchForFrameRate(
                                    context = fakeContext,
                                    targetFps = fps,
                                    videoWidth = 1920,
                                    videoHeight = 1080,
                                    resolutionMatchingEnabled = false
                                )
                                assertNotNull(p)
                                // Active mode after switch must never remain "null"
                                assertFalse(
                                    "null".equals(
                                        backend.readFileDirect(AmlogicDisplayModeController.DISPLAY_MODE_PATH),
                                        ignoreCase = true
                                    )
                                )
                            }
                            2 -> {
                                AmlogicDisplayModeController.restoreOriginalMode(fakeContext)
                                assertFalse(
                                    "null".equals(
                                        backend.readFileDirect(AmlogicDisplayModeController.DISPLAY_MODE_PATH),
                                        ignoreCase = true
                                    )
                                )
                            }
                        }
                    }
                } catch (tErr: Throwable) {
                    writeFailure.compareAndSet(null, tErr)
                    errors.incrementAndGet()
                } finally {
                    doneLatch.countDown()
                }
            }
        }
        startLatch.countDown()
        assertTrue(doneLatch.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertNull(writeFailure.get()?.stackTraceToString(), writeFailure.get())
        assertEquals(0, errors.get())

        // Final restore returns cleanly to original 1080p60hz frac=0 if pending.
        if (AmlogicDisplayModeController.hasPendingRestore()) {
            assertTrue(AmlogicDisplayModeController.restoreOriginalMode(fakeContext))
        }
        assertEquals("1080p60hz", backend.readFileDirect(AmlogicDisplayModeController.DISPLAY_MODE_PATH))
        assertEquals("0", backend.readFileDirect(AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH))
        activeModeRef.set(backend.readFileDirect(AmlogicDisplayModeController.DISPLAY_MODE_PATH))
        activeFracRef.set(backend.readFileDirect(AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH))
    }

    // -------------------------------------------------------------------------
    // Reproducible Bugs Found by Empirical Probing
    // -------------------------------------------------------------------------

    @Test
    fun `BUG_1 shouldAcceptVendorPlanOverAndroid must accept exact 2x vendor 59_94Hz for 29_97fps over Android 60Hz`() {
        // shouldTryVendorBeforeAndroidMode(60f, 29.97f) returns true because 60f is not within 0.01Hz of 59.94Hz.
        assertTrue(FrameRateUtils.shouldTryVendorBeforeAndroidMode(60f, ntsc2997))
        // Amlogic on TVs without 1080p30hz switches to 1080p60hz + frac_rate_policy=1 (effectiveRefreshRate = 59.94Hz).
        // BUG: shouldAcceptVendorPlanOverAndroid currently only checks 1x (abs(vendor - frameRate) <= 0.01f)
        // and rejects 59.94Hz for 29.97fps even though 59.94Hz == 2 * 29.97fps!
        assertTrue(
            "Exact 2x fractional vendor rate 59.94Hz must be accepted for 29.97fps over Android 60.000Hz",
            FrameRateUtils.shouldAcceptVendorPlanOverAndroid(60f, ntsc2997, ntsc5994)
        )
    }

    @Test
    fun `BUG_2 switchForFrameRate without frac_rate_policy node must not report fracRatePolicy=1 or 23_976Hz when hardware runs at 24Hz`() {
        val backend = ProbeBackendOps().apply {
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            existingFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            writableFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            // Note: FRAC_RATE_POLICY_PATH intentionally does NOT exist.
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz*"
            directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
        }
        AmlogicDisplayModeController.backendOps = backend

        // Because frac_rate_policy does not exist, hardware runs at 24.000Hz, NOT 23.976Hz.
        // With requireCleanMatch = true, returning effectiveRefreshRate = 23.976f and fracRatePolicy = 1
        // falsely claims an exact fractional match when no frac_rate_policy node exists!
        val plan = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = film23976,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false,
            requireCleanMatch = false
        )
        assertNotNull(plan)
        assertEquals("Actual hardware fracRatePolicy cannot be 1 when frac_rate_policy node is absent", 0, plan!!.fracRatePolicy)
        assertEquals("Actual effectiveRefreshRate must be 24.0Hz when frac_rate_policy node is absent", 24f, plan.effectiveRefreshRate, 0.01f)
    }

    @Test
    fun `BUG_3 su failure during switch when sysfs is world-readable must invalidate cached verified root`() {
        var suStillWorks = true
        val backend = ProbeBackendOps().apply {
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            existingFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            existingFiles += AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH
            // World-readable sysfs (0444) -> needSuRead in probe() is FALSE, so probe() relies on hasVerifiedRoot() cache!
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz*"
            directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
            directFiles[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH] = "0"
            suPath = "/sbin/.magisk/bin/su"
            suHandler = {
                if (suStillWorks) {
                    RootCommandResult(0, "0")
                } else {
                    RootCommandResult(1, "Permission denied")
                }
            }
        }
        AmlogicDisplayModeController.backendOps = backend

        val initialProbe = AmlogicDisplayModeController.probe(fakeContext)
        assertTrue(initialProbe.suVerified)
        assertTrue(initialProbe.canSwitch())

        // Now root is revoked / su fails during applyViaSuBatched.
        suStillWorks = false
        val failedSwitch = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = 24f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNull(failedSwitch)

        // Subsequent probe must NOT report suVerified=true / canSwitch=true from stale cache.
        val postFailureProbe = AmlogicDisplayModeController.probe(fakeContext)
        assertFalse(
            "Failed su switch must invalidate verifiedRoot cache so subsequent probe() does not stay suVerified=true",
            postFailureProbe.suVerified
        )
        assertFalse(postFailureProbe.canSwitch())
    }

    @Test
    fun `BUG_4 normalizeFracPolicy must reject negative error values like -1 instead of parsing 1`() {
        assertNull(AmlogicDisplayModeController.normalizeFracPolicy("-1"))
        assertNull(AmlogicDisplayModeController.normalizeFracPolicy("error: -1"))
        assertNull(AmlogicDisplayModeController.normalizeFracPolicy("exit=1"))
        assertEquals("0", AmlogicDisplayModeController.normalizeFracPolicy("frac_rate_policy: 0"))
        assertEquals("1", AmlogicDisplayModeController.normalizeFracPolicy("1\n"))
    }
}
