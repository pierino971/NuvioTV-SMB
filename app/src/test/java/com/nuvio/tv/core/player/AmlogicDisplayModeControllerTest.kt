package com.nuvio.tv.core.player

import android.content.Context
import com.nuvio.tv.core.device.RootCommandResult
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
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

    private class FakeBackendOps : AmlogicDisplayModeController.BackendOps {
        val existingFiles = HashSet<String>()
        val writableFiles = HashSet<String>()
        val directFiles = LinkedHashMap<String, String>()
        val directWriteLog = ArrayList<Pair<String, String>>()

        var suPath: String? = null
        var verifiedRoot: Boolean = false
        val suCommands = ArrayList<String>()
        var suHandler: ((String) -> RootCommandResult)? = null

        var droidLogicClassPresent: Boolean = false
        var systemControlPermGranted: Boolean = false
        val droidLogicReads = LinkedHashMap<String, String>()
        val droidLogicWriteLog = ArrayList<Pair<String, String>>()
        var droidLogicWriteInvocation: (String, String) -> AmlogicDisplayModeController.DroidLogicWriteInvocation =
            { _, _ -> AmlogicDisplayModeController.DroidLogicWriteInvocation.Failed }
        val outputModeCalls = ArrayList<String>()
        var outputModeSuccess: Boolean = false

        override fun fileExists(path: String): Boolean = path in existingFiles
        override fun fileCanWrite(path: String): Boolean = path in writableFiles
        override fun readFileDirect(path: String): String? = directFiles[path]
        override fun writeFileDirect(path: String, value: String): Boolean {
            if (path !in writableFiles) return false
            directWriteLog += path to value
            directFiles[path] = value
            return true
        }

        override fun resolveSuCommand(): String? = suPath
        override fun hasVerifiedRoot(): Boolean = verifiedRoot
        override fun recordVerifiedRoot(verified: Boolean) {
            verifiedRoot = verified
        }

        override fun execSu(command: String, timeoutMs: Long): RootCommandResult {
            suCommands += command
            return suHandler?.invoke(command) ?: RootCommandResult(exitCode = 1, output = "")
        }

        override fun isDroidLogicClassPresent(): Boolean = droidLogicClassPresent
        override fun hasSystemControlPermission(context: Context): Boolean = systemControlPermGranted
        override fun readViaDroidLogic(context: Context?, path: String): String? = droidLogicReads[path]
        override fun invokeDroidLogicWrite(
            context: Context,
            path: String,
            value: String
        ): AmlogicDisplayModeController.DroidLogicWriteInvocation {
            droidLogicWriteLog += path to value
            return droidLogicWriteInvocation(path, value)
        }

        override fun invokeOutputModeManager(context: Context, modeName: String): Boolean {
            outputModeCalls += modeName
            if (outputModeSuccess) {
                droidLogicReads[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = modeName
            }
            return outputModeSuccess
        }
    }

    private val fakeContext: Context = mockk(relaxed = true)

    @Before
    fun setUp() {
        AmlogicDisplayModeController.resetForTest()
    }

    @After
    fun tearDown() {
        AmlogicDisplayModeController.resetForTest()
    }

    @Test
    fun `parses disp_cap including current marker, interlaced flag, and smpte24hz`() {
        val modes = AmlogicDisplayModeController.parseDispCap(sampleDispCap)
        assertTrue(modes.any { it.rawName == "1080p60hz" && !it.interlaced && it.width == 1920 && it.height == 1080 })
        assertTrue(modes.any { it.rawName == "1080i60hz" && it.interlaced })
        assertTrue(modes.any { it.rawName == "2160p24hz" && it.width == 3840 && it.height == 2160 && it.nominalHz == 24f })
        assertTrue(modes.any { it.rawName == "smpte24hz" && it.width == 4096 && it.height == 2160 && it.nominalHz == 24f })
    }

    @Test
    fun `parses 4k2k, yuv420, explicit WxHpHz, and fractional 23 29 59hz modes`() {
        val raw = """
            4k2k24hz
            4k2k25hz
            4k2k30hz
            4k2k50hz
            4k2k60hz
            4k2ksmpte
            2160p60hz420
            2160p50hz420
            1920x1080p60hz
            3840x2160p24hz
            1280x1024p60hz
            1080p23hz
            1080p29hz
            1080p59hz
            2160p23hz
        """.trimIndent()

        val modes = AmlogicDisplayModeController.parseDispCap(raw)
        val byName = modes.associateBy { it.rawName }

        assertEquals(3840 to 2160, byName["4k2k24hz"]?.let { it.width to it.height })
        assertEquals(60f, byName["4k2k60hz"]?.nominalHz)
        assertEquals(4096 to 2160, byName["4k2ksmpte"]?.let { it.width to it.height })
        assertEquals(24f, byName["4k2ksmpte"]?.nominalHz)

        val yuv420 = byName["2160p60hz420"]
        assertNotNull(yuv420)
        assertTrue(yuv420!!.isYuv420)
        assertEquals(3840, yuv420.width)
        assertEquals(2160, yuv420.height)
        assertEquals(60f, yuv420.nominalHz)

        assertEquals(1920 to 1080, byName["1920x1080p60hz"]?.let { it.width to it.height })
        assertEquals(1280 to 1024, byName["1280x1024p60hz"]?.let { it.width to it.height })

        assertEquals(24000f / 1001f, byName["1080p23hz"]!!.nominalHz, 0.001f)
        assertEquals(30000f / 1001f, byName["1080p29hz"]!!.nominalHz, 0.001f)
        assertEquals(60000f / 1001f, byName["1080p59hz"]!!.nominalHz, 0.001f)
        assertEquals(24000f / 1001f, byName["2160p23hz"]!!.nominalHz, 0.001f)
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
    fun `prefers non-420 over 420 on tie and avoids double 1_001 division on 23hz 59hz modes`() {
        val modesWith420First = AmlogicDisplayModeController.parseDispCap(
            """
            2160p60hz420
            2160p60hz
            2160p50hz420
            2160p23hz
            """.trimIndent()
        )
        val non420Plan = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modesWith420First,
            activeModeName = "2160p60hz420",
            targetFps = 59.94f,
            videoWidth = 3840,
            videoHeight = 2160,
            resolutionMatchingEnabled = true
        )
        assertEquals("2160p60hz", non420Plan?.modeName)
        assertEquals(1, non420Plan?.fracRatePolicy)

        val fallback420Plan = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modesWith420First,
            activeModeName = "2160p60hz",
            targetFps = 50f,
            videoWidth = 3840,
            videoHeight = 2160,
            resolutionMatchingEnabled = true
        )
        assertEquals("2160p50hz420", fallback420Plan?.modeName)
        assertEquals(0, fallback420Plan?.fracRatePolicy)

        val already23Plan = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modesWith420First,
            activeModeName = "2160p60hz",
            targetFps = 23.976f,
            videoWidth = 3840,
            videoHeight = 2160,
            resolutionMatchingEnabled = true
        )
        assertEquals("2160p23hz", already23Plan?.modeName)
        assertEquals(0, already23Plan?.fracRatePolicy)
        assertEquals(24000f / 1001f, already23Plan!!.effectiveRefreshRate, 0.001f)

        val modes59 = AmlogicDisplayModeController.parseDispCap("1080p59hz\n1080p24hz")
        val already59Plan = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = modes59,
            activeModeName = "1080p24hz",
            targetFps = 59.94f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertEquals("1080p59hz", already59Plan?.modeName)
        assertEquals(0, already59Plan?.fracRatePolicy)
        assertEquals(60000f / 1001f, already59Plan!!.effectiveRefreshRate, 0.001f)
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

    @Test
    fun `canSwitch uses millihertz precision and never false-positives without verified write capability`() {
        val modes23And24 = AmlogicDisplayModeController.parseDispCap("1080p23hz\n1080p24hz")
        val readOnlyReport = AmlogicDisplayModeController.AmlogicProbeReport(
            dispCapReadable = true,
            activeMode = "1080p24hz",
            fracRatePolicy = "0",
            availableModes = modes23And24,
            sysfsWritable = false,
            droidLogicAvailable = false,
            suAvailable = true,
            droidLogicReadable = true,
            droidLogicWritable = false,
            suVerified = false
        )
        assertFalse(readOnlyReport.canSwitch())

        val rootedReport = readOnlyReport.copy(suVerified = true)
        assertTrue(rootedReport.canSwitch())

        val singleRateReport = AmlogicDisplayModeController.AmlogicProbeReport(
            dispCapReadable = true,
            activeMode = "1080p60hz",
            fracRatePolicy = "0",
            availableModes = AmlogicDisplayModeController.parseDispCap("1080p60hz\n1080i50hz"),
            sysfsWritable = true,
            droidLogicAvailable = false,
            suAvailable = false
        )
        assertFalse(singleRateReport.canSwitch())
    }

    @Test
    fun `probe bypasses SELinux file exists restriction via single batched su call and reads virtual and vesa caps`() {
        val fake = FakeBackendOps().apply {
            // SELinux hides /sys/class/amhdmitx and /sys/class/display/mode from untrusted_app.
            suPath = "/sbin/.magisk/bin/su"
            suHandler = {
                RootCommandResult(
                    exitCode = 0,
                    output = """
                        __NUVIO_AML_UID__
                        0
                        __NUVIO_AML_DISPCAP__
                        4k2k24hz
                        4k2k60hz*
                        __NUVIO_AML_VESACAP__
                        1280x1024p60hz
                        __NUVIO_AML_CUSTOM__
                        1080p23hz
                        __NUVIO_AML_MODE__
                        4k2k60hz
                        __NUVIO_AML_FRAC__
                        0
                        __NUVIO_AML_FRAC_EXISTS__
                        1
                        __NUVIO_AML_END__
                    """.trimIndent()
                )
            }
        }
        AmlogicDisplayModeController.backendOps = fake

        val report = AmlogicDisplayModeController.probe(fakeContext)
        assertEquals(1, fake.suCommands.size)
        assertTrue(report.suAvailable)
        assertTrue(report.suVerified)
        assertTrue(report.dispCapReadable)
        assertEquals("4k2k60hz", report.activeMode)
        assertEquals("0", report.fracRatePolicy)
        assertTrue(report.canSwitch())
        assertTrue(report.availableModes.any { it.rawName == "4k2k24hz" })
        assertTrue(report.availableModes.any { it.rawName == "1280x1024p60hz" })
        assertTrue(report.availableModes.any { it.rawName == "1080p23hz" })
    }

    @Test
    fun `probe reads virtual disp_cap without su when primary disp_cap is absent`() {
        val fake = FakeBackendOps().apply {
            existingFiles += AmlogicDisplayModeController.VIRTUAL_DISP_CAP_PATH
            existingFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            writableFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            directFiles[AmlogicDisplayModeController.VIRTUAL_DISP_CAP_PATH] = "1080p24hz\n1080p60hz*"
            directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
            directFiles[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH] = "0"
        }
        AmlogicDisplayModeController.backendOps = fake

        val report = AmlogicDisplayModeController.probe(fakeContext)
        assertEquals(0, fake.suCommands.size)
        assertTrue(report.dispCapReadable)
        assertTrue(report.sysfsWritable)
        assertTrue(report.canSwitch())
        assertEquals(2, report.availableModes.size)
    }

    @Test
    fun `probe handles DroidLogic permission denial without false-positive or display mode write`() {
        val fake = FakeBackendOps().apply {
            droidLogicClassPresent = true
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz*"
            // untrusted_app: SystemControl.readSysFs returns null, writeSysFs returns false
            droidLogicWriteInvocation = { _, _ -> AmlogicDisplayModeController.DroidLogicWriteInvocation.Failed }
        }
        AmlogicDisplayModeController.backendOps = fake

        val report = AmlogicDisplayModeController.probe(fakeContext)
        assertTrue(report.dispCapReadable)
        assertFalse(report.droidLogicReadable)
        assertFalse(report.droidLogicWritable)
        assertFalse(report.droidLogicAvailable)
        assertFalse(report.canSwitch())
        assertTrue(fake.droidLogicWriteLog.isEmpty())

        // Now simulate read-only DroidLogic (readSysFs succeeds, writeSysFs denied):
        // probe may test idempotent frac_rate_policy write, NEVER DISPLAY_MODE_PATH.
        fake.droidLogicReads[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
        fake.droidLogicReads[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH] = "0"
        val readOnlyDlReport = AmlogicDisplayModeController.probe(fakeContext)
        assertTrue(readOnlyDlReport.droidLogicReadable)
        assertFalse(readOnlyDlReport.droidLogicWritable)
        assertFalse(readOnlyDlReport.droidLogicAvailable)
        assertFalse(readOnlyDlReport.canSwitch())
        assertFalse(fake.droidLogicWriteLog.any { it.first == AmlogicDisplayModeController.DISPLAY_MODE_PATH })
    }

    @Test
    fun `writeViaDroidLogic and setOutputModeViaDroidLogic fail safely on null readBack or null mode`() {
        val fake = FakeBackendOps().apply {
            droidLogicClassPresent = true
        }
        AmlogicDisplayModeController.backendOps = fake

        // If writeSysFs returns void/null (explicitTrue = false) and readBack == null -> must return false.
        fake.droidLogicWriteInvocation = { _, _ -> AmlogicDisplayModeController.DroidLogicWriteInvocation.Invoked(explicitTrue = false) }
        assertFalse(
            AmlogicDisplayModeController.writeViaDroidLogic(
                fakeContext,
                AmlogicDisplayModeController.DISPLAY_MODE_PATH,
                "1080p24hz"
            )
        )

        // If writeSysFs explicitly returned true -> allowed even when readBack == null.
        fake.droidLogicWriteInvocation = { _, _ -> AmlogicDisplayModeController.DroidLogicWriteInvocation.Invoked(explicitTrue = true) }
        assertTrue(
            AmlogicDisplayModeController.writeViaDroidLogic(
                fakeContext,
                AmlogicDisplayModeController.DISPLAY_MODE_PATH,
                "1080p24hz"
            )
        )

        // setOutputModeViaDroidLogic must reject "null" and blank strings without invoking OutputModeManager.
        fake.outputModeSuccess = true
        assertFalse(AmlogicDisplayModeController.setOutputModeViaDroidLogic(fakeContext, "null"))
        assertFalse(AmlogicDisplayModeController.setOutputModeViaDroidLogic(fakeContext, "  "))
        assertTrue(fake.outputModeCalls.isEmpty())

        // Read-back mismatch must return false.
        fake.outputModeSuccess = false
        fake.droidLogicReads[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
        assertFalse(AmlogicDisplayModeController.setOutputModeViaDroidLogic(fakeContext, "1080p24hz"))

        // Read-back match succeeds.
        fake.outputModeSuccess = true
        assertTrue(AmlogicDisplayModeController.setOutputModeViaDroidLogic(fakeContext, "1080p24hz"))
    }

    @Test
    fun `same-mode fractional switch and restore execute null reset before frac_rate_policy in single batched su`() {
        var currentActiveMode = "1080p60hz"
        var currentFrac = "0"
        val fake = FakeBackendOps().apply {
            suPath = "/system/xbin/su"
            suHandler = { cmd ->
                if (cmd.contains("__NUVIO_AML_UID__")) {
                    RootCommandResult(
                        exitCode = 0,
                        output = """
                            __NUVIO_AML_UID__
                            0
                            __NUVIO_AML_DISPCAP__
                            1080p24hz
                            1080p60hz
                            __NUVIO_AML_VESACAP__
                            __NUVIO_AML_CUSTOM__
                            __NUVIO_AML_MODE__
                            $currentActiveMode
                            __NUVIO_AML_FRAC__
                            $currentFrac
                            __NUVIO_AML_FRAC_EXISTS__
                            1
                            __NUVIO_AML_END__
                        """.trimIndent()
                    )
                } else {
                    // Simulate kernel honoring primary "null" -> frac -> mode command (ignore || rollback block)
                    val primaryPart = cmd.substringBefore("||")
                    if (primaryPart.contains("echo 1 > ${AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH}")) {
                        currentFrac = "1"
                    } else if (primaryPart.contains("echo 0 > ${AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH}")) {
                        currentFrac = "0"
                    }
                    RootCommandResult(
                        exitCode = 0,
                        output = """
                            __NUVIO_AML_VERIFY_MODE__
                            $currentActiveMode
                            __NUVIO_AML_VERIFY_FRAC__
                            $currentFrac
                        """.trimIndent()
                    )
                }
            }
        }
        AmlogicDisplayModeController.backendOps = fake

        // Switch 1080p60hz (frac=0) -> 59.94fps (same mode 1080p60hz, frac=1).
        val plan = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = 59.94f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(plan)
        assertTrue(plan!!.switched)
        assertEquals("1080p60hz", plan.modeName)
        assertEquals(1, plan.fracRatePolicy)
        assertTrue(AmlogicDisplayModeController.hasPendingRestore())

        // 1 probe su + 1 switch su = 2 su invocations total.
        assertEquals(2, fake.suCommands.size)
        val switchCmd = fake.suCommands[1]
        val nullIdx = switchCmd.indexOf("echo null > ${AmlogicDisplayModeController.DISPLAY_MODE_PATH}")
        val fracIdx = switchCmd.indexOf("echo 1 > ${AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH}")
        val modeIdx = switchCmd.indexOf("echo 1080p60hz > ${AmlogicDisplayModeController.DISPLAY_MODE_PATH}")
        assertTrue(nullIdx >= 0 && fracIdx > nullIdx && modeIdx > fracIdx)

        // Restore back to 1080p60hz (frac=0) must also use "null" -> frac=0 -> mode.
        assertTrue(AmlogicDisplayModeController.restoreOriginalMode(fakeContext))
        assertFalse(AmlogicDisplayModeController.hasPendingRestore())
        assertEquals(4, fake.suCommands.size)
        val restoreCmd = fake.suCommands[3]
        val rNullIdx = restoreCmd.indexOf("echo null > ${AmlogicDisplayModeController.DISPLAY_MODE_PATH}")
        val rFracIdx = restoreCmd.indexOf("echo 0 > ${AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH}")
        val rModeIdx = restoreCmd.indexOf("echo 1080p60hz > ${AmlogicDisplayModeController.DISPLAY_MODE_PATH}")
        assertTrue(rNullIdx >= 0 && rFracIdx > rNullIdx && rModeIdx > rFracIdx)
    }

    @Test
    fun `never records null into originalMode and validates mode names against safe regex`() {
        val fake = FakeBackendOps().apply {
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            existingFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            writableFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz"
            directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "null"
        }
        AmlogicDisplayModeController.backendOps = fake

        val plan = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = 24f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(plan)
        assertEquals("1080p24hz", plan?.modeName)
        assertFalse(AmlogicDisplayModeController.hasPendingRestore())

        assertFalse(AmlogicDisplayModeController.MODE_NAME_SAFE_REGEX.matches("1080p60hz; rm -rf /"))
        assertFalse(AmlogicDisplayModeController.MODE_NAME_SAFE_REGEX.matches("1080p60hz\nid"))
        assertTrue(AmlogicDisplayModeController.MODE_NAME_SAFE_REGEX.matches("2160p60hz420"))
    }

    @Test
    fun `prefers exact non-420 fractional modes over integer modes and honors fracRatePolicySupported=false`() {
        val mixedModes = AmlogicDisplayModeController.parseDispCap(
            """
            1080p23hz
            1080p24hz
            2160p60hz420
            2160p59hz
            """.trimIndent()
        )
        val prefer23 = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = mixedModes,
            activeModeName = "2160p60hz420",
            targetFps = 23.976f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = true
        )
        assertEquals("1080p23hz", prefer23?.modeName)
        assertEquals(0, prefer23?.fracRatePolicy)

        val prefer59 = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = mixedModes,
            activeModeName = "1080p24hz",
            targetFps = 59.94f,
            videoWidth = 3840,
            videoHeight = 2160,
            resolutionMatchingEnabled = true
        )
        assertEquals("2160p59hz", prefer59?.modeName)
        assertEquals(0, prefer59?.fracRatePolicy)

        val integerOnly = AmlogicDisplayModeController.parseDispCap("1080p24hz\n1080p60hz")
        val noFracSupport = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = integerOnly,
            activeModeName = "1080p60hz",
            targetFps = 23.976f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false,
            fracRatePolicySupported = false
        )
        assertEquals("1080p24hz", noFracSupport?.modeName)
        assertEquals(0, noFracSupport?.fracRatePolicy)
        assertEquals(24f, noFracSupport!!.effectiveRefreshRate, 0.001f)
    }

    @Test
    fun `normalizeFracPolicy rejects negative or exit error strings and accepts valid formats`() {
        assertNull(AmlogicDisplayModeController.normalizeFracPolicy("-1"))
        assertNull(AmlogicDisplayModeController.normalizeFracPolicy("error: -1"))
        assertNull(AmlogicDisplayModeController.normalizeFracPolicy("exit=1"))
        assertEquals("1", AmlogicDisplayModeController.normalizeFracPolicy("frac_rate_policy=1"))
        assertEquals("0", AmlogicDisplayModeController.normalizeFracPolicy("FRAC_RATE_POLICY: 0\n"))
    }

    @Test
    fun `restoreOriginalMode honors expectedGeneration and skips stale async restore`() {
        val fake = FakeBackendOps().apply {
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            existingFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            existingFiles += AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH
            writableFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            writableFiles += AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz"
            directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "1080p60hz"
            directFiles[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH] = "0"
        }
        AmlogicDisplayModeController.backendOps = fake

        val gen0 = AmlogicDisplayModeController.currentSwitchGeneration()
        val plan1 = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = 23.976f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(plan1)
        val gen1 = AmlogicDisplayModeController.currentSwitchGeneration()
        assertTrue(gen1 > gen0)

        // Stale generation must NOT restore or touch sysfs.
        val writesBeforeStale = fake.directWriteLog.size
        assertFalse(AmlogicDisplayModeController.restoreOriginalMode(fakeContext, expectedGeneration = gen0))
        assertEquals(writesBeforeStale, fake.directWriteLog.size)
        assertTrue(AmlogicDisplayModeController.hasPendingRestore())

        // Matching generation restores cleanly.
        assertTrue(AmlogicDisplayModeController.restoreOriginalMode(fakeContext, expectedGeneration = gen1))
        assertFalse(AmlogicDisplayModeController.hasPendingRestore())
        assertEquals("1080p60hz", fake.directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH])
        assertEquals("0", fake.directFiles[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH])
    }
}
