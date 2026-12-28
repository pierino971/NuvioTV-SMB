package com.nuvio.tv.core.player

import android.content.Context
import com.nuvio.tv.core.device.RootCommandResult
import com.nuvio.tv.core.device.RootShellExecutor
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Cross-device black-box acceptance & regression suite for Auto Frame Rate (AFR)
 * across TX3MINI (Android 9, API 28, Amlogic S905W, atvXperience 4) and
 * VS BB2 PRO (Android 7.1.2, API 25, Amlogic S912).
 */
class AfrCrossDeviceAcceptanceTest {

    private class SimulatedAmlogicDevice(
        private val dispCap: String?,
        private val vesaCap: String? = null,
        private val customMode: String? = null,
        initialMode: String? = "1080p60hz",
        initialFrac: String? = "0",
        fracNodeExists: Boolean = true
    ) : AmlogicDisplayModeController.BackendOps {
        val existingFiles = HashSet<String>()
        val writableFiles = HashSet<String>()
        val directFiles = LinkedHashMap<String, String>()

        var activeMode: String? = initialMode
        var fracPolicy: String? = initialFrac
        var hasFracNode: Boolean = fracNodeExists

        var suBinaryPath: String? = null
        var suGrantsRoot: Boolean = false
        var verifiedRootCached: Boolean = false
        val suCommands = ArrayList<String>()
        val suModeWriteHistory = ArrayList<Pair<String, String>>()

        var droidLogicPresent: Boolean = false
        var systemControlGranted: Boolean = false
        var droidLogicReadable: Boolean = false
        var droidLogicWritable: Boolean = false
        val droidLogicWriteCalls = ArrayList<Pair<String, String>>()
        val outputModeCalls = ArrayList<String>()

        override fun fileExists(path: String): Boolean = path in existingFiles
        override fun fileCanWrite(path: String): Boolean = path in writableFiles
        override fun readFileDirect(path: String): String? = directFiles[path]

        override fun writeFileDirect(path: String, value: String): Boolean {
            if (path !in writableFiles) return false
            directFiles[path] = value
            if (path == AmlogicDisplayModeController.DISPLAY_MODE_PATH) activeMode = value
            if (path == AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH) fracPolicy = value
            return true
        }

        override fun resolveSuCommand(): String? = suBinaryPath
        override fun hasVerifiedRoot(): Boolean = verifiedRootCached
        override fun recordVerifiedRoot(verified: Boolean) {
            verifiedRootCached = verified
        }

        override fun execSu(command: String, timeoutMs: Long): RootCommandResult {
            suCommands += command
            if (!suGrantsRoot) {
                return RootCommandResult(exitCode = 1, output = "Permission denied")
            }
            if (command.contains("__NUVIO_AML_UID__")) {
                val out = buildString {
                    appendLine("__NUVIO_AML_UID__")
                    appendLine("0")
                    appendLine("__NUVIO_AML_DISPCAP__")
                    if (!dispCap.isNullOrBlank()) appendLine(dispCap)
                    appendLine("__NUVIO_AML_VESACAP__")
                    if (!vesaCap.isNullOrBlank()) appendLine(vesaCap)
                    appendLine("__NUVIO_AML_CUSTOM__")
                    if (!customMode.isNullOrBlank()) appendLine(customMode)
                    appendLine("__NUVIO_AML_MODE__")
                    if (!activeMode.isNullOrBlank()) appendLine(activeMode)
                    appendLine("__NUVIO_AML_FRAC__")
                    if (!fracPolicy.isNullOrBlank()) appendLine(fracPolicy)
                    appendLine("__NUVIO_AML_FRAC_EXISTS__")
                    appendLine(if (hasFracNode) "1" else "0")
                    append("__NUVIO_AML_END__")
                }
                return RootCommandResult(exitCode = 0, output = out)
            }

            // Parse primary shell sequence before fallback `|| { rollback }`
            val primary = command.substringBefore("||")
            val writePattern = Regex("""echo\s+([^\s>]+)\s*>\s*([^\s;&|]+)""")
            writePattern.findAll(primary).forEach { match ->
                val value = match.groupValues[1]
                val path = match.groupValues[2]
                suModeWriteHistory += path to value
                when (path) {
                    AmlogicDisplayModeController.DISPLAY_MODE_PATH -> activeMode = value
                    AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH -> fracPolicy = value
                }
            }

            val out = buildString {
                appendLine("__NUVIO_AML_VERIFY_MODE__")
                appendLine(activeMode.orEmpty())
                appendLine("__NUVIO_AML_VERIFY_FRAC__")
                append(fracPolicy.orEmpty())
            }
            return RootCommandResult(exitCode = 0, output = out)
        }

        override fun isDroidLogicClassPresent(): Boolean = droidLogicPresent
        override fun hasSystemControlPermission(context: Context): Boolean = systemControlGranted

        override fun readViaDroidLogic(context: Context?, path: String): String? {
            if (!droidLogicPresent || !droidLogicReadable) return null
            return when (path) {
                AmlogicDisplayModeController.DISP_CAP_PATH,
                AmlogicDisplayModeController.VIRTUAL_DISP_CAP_PATH -> dispCap
                AmlogicDisplayModeController.VESA_CAP_PATH -> vesaCap
                AmlogicDisplayModeController.CUSTOM_MODE_PATH -> customMode
                AmlogicDisplayModeController.DISPLAY_MODE_PATH -> activeMode
                AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH -> fracPolicy
                else -> null
            }
        }

        override fun invokeDroidLogicWrite(
            context: Context,
            path: String,
            value: String
        ): AmlogicDisplayModeController.DroidLogicWriteInvocation {
            droidLogicWriteCalls += path to value
            if (!droidLogicPresent || !droidLogicWritable) {
                return AmlogicDisplayModeController.DroidLogicWriteInvocation.Failed
            }
            if (path == AmlogicDisplayModeController.DISPLAY_MODE_PATH) activeMode = value
            if (path == AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH) fracPolicy = value
            return AmlogicDisplayModeController.DroidLogicWriteInvocation.Invoked(explicitTrue = true)
        }

        override fun invokeOutputModeManager(context: Context, modeName: String): Boolean {
            outputModeCalls += modeName
            return false
        }
    }

    private class FakeApi25Process(private val finishAfterMs: Long?) : Process() {
        private val startNanos = System.nanoTime()
        var destroyed = false

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            throw NoSuchMethodError("API 26+ waitFor must not be called on API 25 BB2 PRO")
        }

        override fun exitValue(): Int {
            val target = finishAfterMs ?: throw IllegalThreadStateException("running")
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            if (elapsed < target) throw IllegalThreadStateException("running")
            return 0
        }

        override fun destroy() {
            destroyed = true
        }

        override fun destroyForcibly(): Process {
            throw NoSuchMethodError("API 26+ destroyForcibly must not be called on API 25 BB2 PRO")
        }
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

    // -------------------------------------------------------------------------
    // 1. TX3MINI (Android 9, API 28, Amlogic S905W, atvXperience 4)
    // -------------------------------------------------------------------------

    @Test
    fun `tx3mini rooted SELinux-restricted flow probes in single su call, prefers non-420, switches, and restores`() {
        val tx3DispCap = """
            480p60hz
            720p50hz
            720p60hz
            1080i50hz
            1080i60hz
            1080p24hz
            1080p50hz
            1080p60hz*
            2160p24hz
            2160p50hz420
            2160p60hz420
            2160p60hz
            smpte24hz
        """.trimIndent()
        val device = SimulatedAmlogicDevice(
            dispCap = tx3DispCap,
            vesaCap = "1920x1080p60hz",
            initialMode = "1080p60hz",
            initialFrac = "0"
        ).apply {
            // SELinux hides sysfs from untrusted_app; DroidLogic class is present but denied.
            droidLogicPresent = true
            droidLogicReadable = false
            droidLogicWritable = false
            suBinaryPath = "/sbin/.magisk/bin/su"
            suGrantsRoot = true
        }
        AmlogicDisplayModeController.backendOps = device

        // Probe must execute exactly 1 batched su invocation and confirm suVerified.
        val report = AmlogicDisplayModeController.probe(fakeContext)
        assertEquals(1, device.suCommands.size)
        assertTrue(report.suAvailable)
        assertTrue(report.suVerified)
        assertFalse(report.droidLogicReadable)
        assertFalse(report.droidLogicWritable)
        assertFalse(report.droidLogicAvailable)
        assertTrue(report.dispCapReadable)
        assertEquals("1080p60hz", report.activeMode)
        assertEquals("0", report.fracRatePolicy)
        assertTrue(report.canSwitch())

        // Play 23.976fps with resolution matching off -> 1080p24hz with frac_rate_policy = 1.
        val plan23 = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = film23976,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false,
            requireCleanMatch = true
        )
        assertNotNull(plan23)
        assertTrue(plan23!!.switched)
        assertEquals("1080p24hz", plan23.modeName)
        assertEquals(1, plan23.fracRatePolicy)
        assertEquals(film23976, plan23.effectiveRefreshRate, 0.01f)
        assertTrue(AmlogicDisplayModeController.hasPendingRestore())

        // Verify "null" -> frac_rate_policy -> mode ordering on switch.
        assertEquals(
            listOf(
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "null",
                AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH to "1",
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "1080p24hz"
            ),
            device.suModeWriteHistory
        )

        // Play 4K 59.94fps with resolution matching on -> prefers non-420 2160p60hz over 2160p60hz420.
        device.suModeWriteHistory.clear()
        val plan4k59 = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = ntsc5994,
            videoWidth = 3840,
            videoHeight = 2160,
            resolutionMatchingEnabled = true
        )
        assertNotNull(plan4k59)
        assertEquals("2160p60hz", plan4k59!!.modeName)
        assertEquals(1, plan4k59.fracRatePolicy)
        assertEquals(ntsc5994, plan4k59.effectiveRefreshRate, 0.01f)

        // Restore must return to original 1080p60hz + frac=0 with "null" -> 0 -> 1080p60hz sequence.
        device.suModeWriteHistory.clear()
        assertTrue(AmlogicDisplayModeController.restoreOriginalMode(fakeContext))
        assertFalse(AmlogicDisplayModeController.hasPendingRestore())
        assertEquals("1080p60hz", device.activeMode)
        assertEquals("0", device.fracPolicy)
        assertEquals(
            listOf(
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "null",
                AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH to "0",
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "1080p60hz"
            ),
            device.suModeWriteHistory
        )
    }

    // -------------------------------------------------------------------------
    // 2. VS BB2 PRO (Android 7.1.2, API 25, Amlogic S912)
    // -------------------------------------------------------------------------

    @Test
    fun `bb2 pro s912 modes parse cleanly without double 1_001 division and same-mode frac switch resets via null`() {
        val bb2DispCap = """
            4k2k24hz
            4k2k25hz
            4k2k30hz
            4k2k50hz
            4k2k60hz
            4k2ksmpte
            1080p23hz
            1080p24hz
            1080p50hz
            1080p59hz
            1080p60hz*
            1080i60hz
        """.trimIndent()
        val parsed = AmlogicDisplayModeController.parseDispCap("$bb2DispCap\n1280x1024p60hz")
        val byName = parsed.associateBy { it.rawName }

        assertEquals(3840 to 2160, byName["4k2k24hz"]?.let { it.width to it.height })
        assertEquals(4096 to 2160, byName["4k2ksmpte"]?.let { it.width to it.height })
        assertEquals(1280 to 1024, byName["1280x1024p60hz"]?.let { it.width to it.height })
        assertEquals(film23976, byName["1080p23hz"]!!.nominalHz, 0.001f)
        assertEquals(ntsc5994, byName["1080p59hz"]!!.nominalHz, 0.001f)

        // When 1080p23hz / 1080p59hz are selected (e.g. box exposing nominal fractional tags without integer 24/60),
        // fracRatePolicy must stay 0 (no double 1.001 division).
        val fractionalTagOnlyModes = AmlogicDisplayModeController.parseDispCap("1080p23hz\n1080p50hz\n1080p59hz")
        val plan23 = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = fractionalTagOnlyModes,
            activeModeName = "1080p59hz",
            targetFps = film23976,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(plan23)
        assertEquals("1080p23hz", plan23!!.modeName)
        assertEquals(0, plan23.fracRatePolicy)
        assertEquals(film23976, plan23.effectiveRefreshRate, 0.001f)

        val plan59 = AmlogicDisplayModeController.selectAmlogicMode(
            availableModes = fractionalTagOnlyModes,
            activeModeName = "1080p23hz",
            targetFps = ntsc5994,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(plan59)
        assertEquals("1080p59hz", plan59!!.modeName)
        assertEquals(0, plan59.fracRatePolicy)
        assertEquals(ntsc5994, plan59.effectiveRefreshRate, 0.001f)

        // Same-mode fractional transition (1080p60hz frac=0 -> 59.94fps) when 1080p59hz is absent.
        val device = SimulatedAmlogicDevice(
            dispCap = "1080p24hz\n1080p50hz\n1080p60hz*",
            initialMode = "1080p60hz",
            initialFrac = "0"
        ).apply {
            suBinaryPath = "/system/xbin/su"
            suGrantsRoot = true
        }
        AmlogicDisplayModeController.backendOps = device

        val sameModePlan = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = ntsc5994,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(sameModePlan)
        assertTrue(sameModePlan!!.switched)
        assertEquals("1080p60hz", sameModePlan.modeName)
        assertEquals(1, sameModePlan.fracRatePolicy)
        assertEquals(
            listOf(
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "null",
                AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH to "1",
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "1080p60hz"
            ),
            device.suModeWriteHistory
        )

        device.suModeWriteHistory.clear()
        assertTrue(AmlogicDisplayModeController.restoreOriginalMode(fakeContext))
        assertEquals("0", device.fracPolicy)
        assertEquals("1080p60hz", device.activeMode)
        assertEquals(
            listOf(
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "null",
                AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH to "0",
                AmlogicDisplayModeController.DISPLAY_MODE_PATH to "1080p60hz"
            ),
            device.suModeWriteHistory
        )
    }

    @Test
    fun `root shell executor supports api 25 process compat, extended su paths, and negative cache TTL`() {
        // API 25 process compat (no API 26 waitFor/destroyForcibly calls).
        val quick = FakeApi25Process(finishAfterMs = 20L)
        assertTrue(RootShellExecutor.awaitProcess(quick, timeoutMs = 500L, apiLevel = 25))
        assertFalse(quick.destroyed)

        val stuck = FakeApi25Process(finishAfterMs = null)
        assertFalse(RootShellExecutor.awaitProcess(stuck, timeoutMs = 50L, apiLevel = 25))
        RootShellExecutor.destroyProcess(stuck, apiLevel = 25)
        assertTrue(stuck.destroyed)

        // PATH + candidate su resolution.
        val tmpDir = Files.createTempDirectory("afr-su-accept").toFile()
        try {
            val pathDir = File(tmpDir, "bin").apply { mkdirs() }
            val pathSu = File(pathDir, "su").apply {
                writeText("#!/system/bin/sh\n")
                setExecutable(true)
            }
            assertEquals(
                pathSu.absolutePath,
                RootShellExecutor.resolveSuCommandWithCandidates(
                    pathEnv = pathDir.absolutePath,
                    candidatePaths = listOf(File(tmpDir, "nonexistent/su").absolutePath)
                )
            )
            assertTrue(RootShellExecutor.SU_CANDIDATE_PATHS.contains("/vendor/bin/su"))
            assertTrue(RootShellExecutor.SU_CANDIDATE_PATHS.contains("/sbin/.magisk/bin/su"))
        } finally {
            tmpDir.deleteRecursively()
        }

        // Negative root cache TTL expires after 15s so delayed Magisk grants can recover.
        var clockMs = 1_000L
        var grant = false
        var calls = 0
        val runner: (String, Long) -> RootCommandResult = { cmd, _ ->
            calls++
            if (grant) {
                RootCommandResult(0, if (cmd == "id -u") "0" else "uid=0(root)")
            } else {
                RootCommandResult(1, "Permission denied")
            }
        }
        assertFalse(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = false,
                nowMsProvider = { clockMs },
                suResolver = { "/sbin/.magisk/bin/su" },
                commandRunner = runner
            )
        )
        val initialCalls = calls
        clockMs += 5_000L
        grant = true
        assertFalse(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = false,
                nowMsProvider = { clockMs },
                suResolver = { "/sbin/.magisk/bin/su" },
                commandRunner = runner
            )
        )
        assertEquals(initialCalls, calls)

        clockMs += RootShellExecutor.NEGATIVE_CACHE_TTL_MS
        assertTrue(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = false,
                nowMsProvider = { clockMs },
                suResolver = { "/sbin/.magisk/bin/su" },
                commandRunner = runner
            )
        )
        assertTrue(calls > initialCalls)
    }

    // -------------------------------------------------------------------------
    // 3. Guardrails: canSwitch precision, denied su/DroidLogic, "null" originalMode
    // -------------------------------------------------------------------------

    @Test
    fun `canSwitch enforces millihertz precision and blocks false positives on denied su or read-only DroidLogic`() {
        val device = SimulatedAmlogicDevice(
            dispCap = "1080p23hz\n1080p24hz",
            initialMode = "1080p24hz",
            initialFrac = "0"
        ).apply {
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p23hz\n1080p24hz"
            droidLogicPresent = true
            droidLogicReadable = true
            droidLogicWritable = false
            suBinaryPath = "/system/xbin/su"
            suGrantsRoot = false
        }
        AmlogicDisplayModeController.backendOps = device

        val report = AmlogicDisplayModeController.probe(fakeContext)
        assertTrue(report.dispCapReadable)
        assertTrue(report.droidLogicReadable)
        assertFalse(report.droidLogicWritable)
        assertTrue(report.suAvailable)
        assertFalse(report.suVerified)
        assertFalse("Read-only DroidLogic + unverified su must not report canSwitch=true", report.canSwitch())
        assertFalse(
            "Probe must never write DISPLAY_MODE_PATH during capability check",
            device.droidLogicWriteCalls.any { it.first == AmlogicDisplayModeController.DISPLAY_MODE_PATH }
        )

        // Switching must refuse to run when canSwitch() is false.
        assertNull(
            AmlogicDisplayModeController.switchForFrameRate(
                context = fakeContext,
                targetFps = film23976,
                videoWidth = 1920,
                videoHeight = 1080,
                resolutionMatchingEnabled = false
            )
        )

        // When suVerified flips true, 1080p23hz (23976 mHz) vs 1080p24hz (24000 mHz) enables canSwitch().
        val verifiedReport = report.copy(suVerified = true)
        assertTrue(verifiedReport.canSwitch())

        // Interlaced + single progressive mode must NOT enable canSwitch() even when sysfs is writable.
        val interlacedOnlyReport = report.copy(
            availableModes = AmlogicDisplayModeController.parseDispCap("1080p60hz\n1080i50hz"),
            sysfsWritable = true
        )
        assertFalse(interlacedOnlyReport.canSwitch())
    }

    @Test
    fun `null active mode is never recorded as originalMode for restore`() {
        val device = SimulatedAmlogicDevice(
            dispCap = "1080p24hz\n1080p60hz",
            initialMode = "null",
            initialFrac = "0"
        ).apply {
            existingFiles += AmlogicDisplayModeController.DISP_CAP_PATH
            existingFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            existingFiles += AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH
            writableFiles += AmlogicDisplayModeController.DISPLAY_MODE_PATH
            writableFiles += AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH
            directFiles[AmlogicDisplayModeController.DISP_CAP_PATH] = "1080p24hz\n1080p60hz"
            directFiles[AmlogicDisplayModeController.DISPLAY_MODE_PATH] = "null"
            directFiles[AmlogicDisplayModeController.FRAC_RATE_POLICY_PATH] = "0"
        }
        AmlogicDisplayModeController.backendOps = device

        val plan = AmlogicDisplayModeController.switchForFrameRate(
            context = fakeContext,
            targetFps = 24f,
            videoWidth = 1920,
            videoHeight = 1080,
            resolutionMatchingEnabled = false
        )
        assertNotNull(plan)
        assertEquals("1080p24hz", plan!!.modeName)
        assertFalse(AmlogicDisplayModeController.hasPendingRestore())
        assertFalse(AmlogicDisplayModeController.restoreOriginalMode(fakeContext))
    }

    // -------------------------------------------------------------------------
    // 4. Non-root DisplayCapabilities diagnostics on TX3MINI & VS BB2 PRO
    // -------------------------------------------------------------------------

    @Test
    fun `non-root DisplayCapabilities reports blocked reason instead of false single-rate TV on TX3MINI and BB2 PRO`() {
        val singleAndroidMode = listOf(DisplayCapabilities.ModeSpec(1, 1920, 1080, 60f))

        // TX3MINI: disp_cap is readable with 1080p+2160p @ 24/50/60Hz, but sysfs & DroidLogic write are blocked and su is absent.
        val tx3ReadOnlyReport = AmlogicDisplayModeController.AmlogicProbeReport(
            dispCapReadable = true,
            activeMode = "1080p60hz",
            fracRatePolicy = "0",
            availableModes = AmlogicDisplayModeController.parseDispCap("1080p24hz\n1080p50hz\n1080p60hz*\n2160p24hz\n2160p60hz"),
            sysfsWritable = false,
            droidLogicAvailable = false,
            suAvailable = false,
            droidLogicReadable = false,
            droidLogicWritable = false,
            suVerified = false
        )
        val tx3Blocked = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = tx3ReadOnlyReport,
            hardware = "amlogic",
            board = "p281",
            device = "tx3mini",
            model = "TX3 Mini"
        )
        assertFalse(tx3Blocked.supportsFrameRateSwitching)
        assertTrue(tx3Blocked.supportsResolutionSwitching)
        assertTrue(tx3Blocked.amlogicHardwareDetected)
        assertTrue(tx3Blocked.amlogicDispCapMultiRate)
        assertEquals("amlogic_edid_multi_rate_switching_blocked", tx3Blocked.amlogicSwitchBlockedReason)

        // VS BB2 PRO: SELinux denies even disp_cap without root, Android exposes only 1080p@60Hz.
        val bb2SelinuxReport = AmlogicDisplayModeController.AmlogicProbeReport(
            dispCapReadable = false,
            activeMode = null,
            fracRatePolicy = null,
            availableModes = emptyList(),
            sysfsWritable = false,
            droidLogicAvailable = false,
            suAvailable = false
        )
        val bb2Blocked = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = bb2SelinuxReport,
            hardware = "q201",
            board = "q201",
            device = "bb2pro",
            model = "VS BB2 PRO"
        )
        assertFalse(bb2Blocked.supportsFrameRateSwitching)
        assertFalse(bb2Blocked.supportsResolutionSwitching)
        assertTrue(bb2Blocked.amlogicHardwareDetected)
        assertFalse(bb2Blocked.amlogicDispCapMultiRate)
        assertEquals("amlogic_sysfs_restricted_without_root", bb2Blocked.amlogicSwitchBlockedReason)

        // Rooted TX3MINI / BB2 PRO unlocks switching and clears blocked reason.
        val rootedSnapshot = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = tx3ReadOnlyReport.copy(suAvailable = true, suVerified = true),
            hardware = "amlogic",
            board = "p281",
            device = "tx3mini",
            model = "TX3 Mini"
        )
        assertTrue(rootedSnapshot.supportsFrameRateSwitching)
        assertTrue(rootedSnapshot.amlogicBackendAvailable)
        assertNull(rootedSnapshot.amlogicSwitchBlockedReason)

        // Non-Amlogic device with single mode must remain unflagged.
        val nonAmlogic = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = bb2SelinuxReport,
            hardware = "mt8695",
            board = "mantis",
            device = "mantis",
            model = "AFTMM"
        )
        assertFalse(nonAmlogic.supportsFrameRateSwitching)
        assertFalse(nonAmlogic.amlogicHardwareDetected)
        assertNull(nonAmlogic.amlogicSwitchBlockedReason)
    }

    @Test
    fun `tx3mini 1080p-only disp_cap keeps supportsResolutionSwitching false and flags blocked AFR`() {
        val singleAndroidMode = listOf(DisplayCapabilities.ModeSpec(1, 1920, 1080, 60f))
        val sameResOnlyDispCap = AmlogicDisplayModeController.AmlogicProbeReport(
            dispCapReadable = true,
            activeMode = "1080p60hz",
            fracRatePolicy = "0",
            availableModes = AmlogicDisplayModeController.parseDispCap("1080p24hz\n1080p60hz*"),
            sysfsWritable = false,
            droidLogicAvailable = false,
            suAvailable = false
        )
        val snapshot = DisplayCapabilities.buildSnapshotFromSpecs(
            specs = singleAndroidMode,
            currentModeId = 1,
            amlogicReport = sameResOnlyDispCap,
            hardware = "amlogic",
            board = "p281",
            device = "tx3mini",
            model = "TX3 Mini"
        )
        assertFalse(snapshot.supportsFrameRateSwitching)
        assertFalse(snapshot.supportsResolutionSwitching)
        assertTrue(snapshot.amlogicHardwareDetected)
        assertTrue(snapshot.amlogicDispCapMultiRate)
        assertEquals("amlogic_edid_multi_rate_switching_blocked", snapshot.amlogicSwitchBlockedReason)
    }

    // -------------------------------------------------------------------------
    // 5. FrameRateUtils fractional priority over integer Android modes
    // -------------------------------------------------------------------------

    @Test
    fun `FrameRateUtils prioritizes Amlogic fractional precision over integer 24Hz 30Hz 60Hz Android modes`() {
        // Android exposes 24.000Hz / 30.000Hz / 60.000Hz; video is 23.976 / 29.97 / 59.94.
        assertTrue(FrameRateUtils.shouldTryVendorBeforeAndroidMode(24f, film23976))
        assertTrue(FrameRateUtils.shouldTryVendorBeforeAndroidMode(30f, ntsc2997))
        assertTrue(FrameRateUtils.shouldTryVendorBeforeAndroidMode(60f, ntsc5994))

        // Vendor 23.976Hz / 29.97Hz / 59.94Hz (via frac_rate_policy=1) beats Android integer modes.
        assertTrue(FrameRateUtils.shouldAcceptVendorPlanOverAndroid(24f, film23976, film23976))
        assertTrue(FrameRateUtils.shouldAcceptVendorPlanOverAndroid(30f, ntsc2997, ntsc2997))
        assertTrue(FrameRateUtils.shouldAcceptVendorPlanOverAndroid(60f, ntsc5994, ntsc5994))

        // Vendor returning unimproved integer 24.000Hz / 60.000Hz is rejected so Android mode is kept.
        assertFalse(FrameRateUtils.shouldAcceptVendorPlanOverAndroid(24f, film23976, 24f))
        assertFalse(FrameRateUtils.shouldAcceptVendorPlanOverAndroid(60f, ntsc5994, 60f))

        // Exact fractional Android modes and exact integer matches do not invoke vendor override.
        assertFalse(FrameRateUtils.shouldTryVendorBeforeAndroidMode(23.976f, film23976))
        assertFalse(FrameRateUtils.shouldTryVendorBeforeAndroidMode(59.94f, ntsc5994))
        assertFalse(FrameRateUtils.shouldTryVendorBeforeAndroidMode(24f, 24f))
        assertFalse(FrameRateUtils.shouldTryVendorBeforeAndroidMode(50f, 25f))
        assertFalse(FrameRateUtils.shouldTryVendorBeforeAndroidMode(60f, 60f))
    }
}
