package com.nuvio.tv.core.player

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.nuvio.tv.core.device.RootCommandResult
import com.nuvio.tv.core.device.RootShellExecutor
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Vendor-level display mode controller for Amlogic TV boxes (e.g. TX3MINI / S905W, BB2 PRO / S912)
 * whose Android Display.getSupportedModes() often exposes only a single synthetic mode while
 * real HDMI EDID modes live in Amlogic sysfs and DroidLogic APIs.
 */
object AmlogicDisplayModeController {
    private const val TAG = "AmlogicDisplayMode"
    internal const val AMHDMITX_DIR_PATH = "/sys/class/amhdmitx"
    internal const val DISP_CAP_PATH = "/sys/class/amhdmitx/amhdmitx0/disp_cap"
    internal const val VIRTUAL_DISP_CAP_PATH = "/sys/devices/virtual/amhdmitx/amhdmitx0/disp_cap"
    internal const val VESA_CAP_PATH = "/sys/class/amhdmitx/amhdmitx0/vesa_cap"
    internal const val CUSTOM_MODE_PATH = "/sys/class/amhdmitx/amhdmitx0/custom_mode"
    internal const val DISPLAY_MODE_PATH = "/sys/class/display/mode"
    internal const val FRAC_RATE_POLICY_PATH = "/sys/class/amhdmitx/amhdmitx0/frac_rate_policy"
    private const val SYSTEM_CONTROL_PERMISSION = "droidlogic.permission.SYSTEM_CONTROL"
    private const val SU_TIMEOUT_MS = 2_000L

    private const val DELIM_UID = "__NUVIO_AML_UID__"
    private const val DELIM_DISPCAP = "__NUVIO_AML_DISPCAP__"
    private const val DELIM_VESACAP = "__NUVIO_AML_VESACAP__"
    private const val DELIM_CUSTOM = "__NUVIO_AML_CUSTOM__"
    private const val DELIM_MODE = "__NUVIO_AML_MODE__"
    private const val DELIM_FRAC = "__NUVIO_AML_FRAC__"
    private const val DELIM_FRAC_EXISTS = "__NUVIO_AML_FRAC_EXISTS__"
    private const val DELIM_END = "__NUVIO_AML_END__"

    private const val DELIM_VERIFY_MODE = "__NUVIO_AML_VERIFY_MODE__"
    private const val DELIM_VERIFY_FRAC = "__NUVIO_AML_VERIFY_FRAC__"

    private val FRAC_POLICY_LINE_REGEX = Regex(
        """^(?:frac_rate_policy\s*[:=]\s*)?([01])$""",
        RegexOption.IGNORE_CASE
    )
    private val FRAC_SAFE_REGEX = Regex("""^[01]$""")
    internal val MODE_NAME_SAFE_REGEX = Regex("""^[a-z0-9]+$""")
    private val UID_ZERO_REGEX = Regex("""\buid=0\b""")

    private val SMPTE_MODE_REGEX = Regex("""^smpte(\d{2,3})hz([a-z0-9]*)$""")
    private val FOURK2K_SMPTE_REGEX = Regex("""^4k2ksmpte([a-z0-9]*)$""")
    private val FOURK2K_MODE_REGEX = Regex("""^4k2k(\d{2,3})hz([a-z0-9]*)$""")
    private val EXPLICIT_RES_MODE_REGEX = Regex("""^(\d{3,4})x(\d{3,4})([pi]?)(\d{2,3})hz([a-z0-9]*)$""")
    private val STANDARD_MODE_REGEX = Regex("""^(2160|1080|720|576|480)([pi]?)(\d{2,3})hz([a-z0-9]*)$""")

    data class AmlogicModeSpec(
        val rawName: String,
        val width: Int,
        val height: Int,
        val nominalHz: Float,
        val interlaced: Boolean,
        val isYuv420: Boolean = false
    )

    data class AmlogicSwitchPlan(
        val modeName: String,
        val fracRatePolicy: Int,
        val width: Int,
        val height: Int,
        val effectiveRefreshRate: Float,
        val switched: Boolean = true
    )

    data class AmlogicProbeReport(
        val dispCapReadable: Boolean,
        val activeMode: String?,
        val fracRatePolicy: String?,
        val availableModes: List<AmlogicModeSpec>,
        val sysfsWritable: Boolean,
        val droidLogicAvailable: Boolean,
        val suAvailable: Boolean,
        val droidLogicReadable: Boolean = false,
        val droidLogicWritable: Boolean = false,
        val suVerified: Boolean = false,
        val fracRatePolicySupported: Boolean = true
    ) {
        fun canSwitch(): Boolean {
            val distinctRates = availableModes
                .filter { !it.interlaced }
                .map { (it.nominalHz * 1000f).roundToInt() }
                .toSet()
            return distinctRates.size >= 2 && (sysfsWritable || droidLogicWritable || suVerified)
        }
    }

    internal sealed interface DroidLogicWriteInvocation {
        data object Failed : DroidLogicWriteInvocation
        data class Invoked(val explicitTrue: Boolean) : DroidLogicWriteInvocation
    }

    internal interface BackendOps {
        fun fileExists(path: String): Boolean
        fun fileCanWrite(path: String): Boolean
        fun readFileDirect(path: String): String?
        fun writeFileDirect(path: String, value: String): Boolean
        fun resolveSuCommand(): String?
        fun hasVerifiedRoot(): Boolean
        fun recordVerifiedRoot(verified: Boolean)
        fun execSu(command: String, timeoutMs: Long): RootCommandResult
        fun isDroidLogicClassPresent(): Boolean
        fun hasSystemControlPermission(context: Context): Boolean
        fun readViaDroidLogic(context: Context?, path: String): String?
        fun invokeDroidLogicWrite(context: Context, path: String, value: String): DroidLogicWriteInvocation
        fun invokeOutputModeManager(context: Context, modeName: String): Boolean
    }

    private object DefaultBackendOps : BackendOps {
        override fun fileExists(path: String): Boolean =
            runCatching { File(path).exists() }.getOrDefault(false)

        override fun fileCanWrite(path: String): Boolean =
            runCatching { File(path).canWrite() }.getOrDefault(false)

        override fun readFileDirect(path: String): String? = runCatching {
            val file = File(path)
            if (file.exists() && file.canRead()) {
                file.readText().trim()
            } else {
                null
            }
        }.getOrNull()

        override fun writeFileDirect(path: String, value: String): Boolean = runCatching {
            val file = File(path)
            if (file.exists() && file.canWrite()) {
                file.writeText(value)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        override fun resolveSuCommand(): String? = RootShellExecutor.resolveSuCommand()

        override fun hasVerifiedRoot(): Boolean = RootShellExecutor.hasVerifiedRoot()

        override fun recordVerifiedRoot(verified: Boolean) {
            RootShellExecutor.recordVerifiedRoot(verified)
        }

        override fun execSu(command: String, timeoutMs: Long): RootCommandResult =
            RootShellExecutor.exec(command, timeoutMs)

        override fun isDroidLogicClassPresent(): Boolean =
            runCatching { Class.forName("com.droidlogic.app.SystemControlManager") }.isSuccess ||
                runCatching { Class.forName("com.droidlogic.app.OutputModeManager") }.isSuccess

        override fun hasSystemControlPermission(context: Context): Boolean = runCatching {
            context.checkCallingOrSelfPermission(SYSTEM_CONTROL_PERMISSION) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        override fun readViaDroidLogic(context: Context?, path: String): String? {
            val mgr = resolveSystemControl(context) ?: return null
            return runCatching {
                val method = mgr.javaClass.getMethod("readSysFs", String::class.java)
                (method.invoke(mgr, path) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()
        }

        override fun invokeDroidLogicWrite(
            context: Context,
            path: String,
            value: String
        ): DroidLogicWriteInvocation {
            val mgr = resolveSystemControl(context) ?: return DroidLogicWriteInvocation.Failed
            return runCatching {
                val method = mgr.javaClass.getMethod("writeSysFs", String::class.java, String::class.java)
                val result = method.invoke(mgr, path, value)
                if (result == false) {
                    DroidLogicWriteInvocation.Failed
                } else {
                    DroidLogicWriteInvocation.Invoked(explicitTrue = result == true)
                }
            }.getOrDefault(DroidLogicWriteInvocation.Failed)
        }

        override fun invokeOutputModeManager(context: Context, modeName: String): Boolean {
            return runCatching {
                val cls = Class.forName("com.droidlogic.app.OutputModeManager")
                val mgr = cls.getConstructor(Context::class.java).newInstance(context.applicationContext)
                val setNow = runCatching {
                    cls.getMethod("setOutputModeNowLocked", String::class.java)
                }.getOrNull()
                val setBest = runCatching {
                    cls.getMethod("setBestMode", String::class.java)
                }.getOrNull()
                when {
                    setNow != null -> {
                        setNow.invoke(mgr, modeName)
                        true
                    }
                    setBest != null -> {
                        setBest.invoke(mgr, modeName)
                        true
                    }
                    else -> false
                }
            }.getOrDefault(false)
        }
    }

    internal data class BatchedSuProbeResult(
        val suVerified: Boolean,
        val dispCap: String?,
        val vesaCap: String?,
        val customMode: String?,
        val activeMode: String?,
        val fracPolicyRaw: String?,
        val fracNodeExists: Boolean
    )

    private val modeLock = Any()

    @Volatile
    internal var backendOps: BackendOps = DefaultBackendOps

    @Volatile
    private var originalMode: String? = null

    @Volatile
    private var originalFracRatePolicy: String? = null

    @Volatile
    private var lastFracNodeExists: Boolean = false

    @Volatile
    private var lastProbeSummary: String? = null

    @Volatile
    private var lastProbeReport: AmlogicProbeReport? = null

    @Volatile
    private var switchGeneration: Long = 0L

    fun hasPendingRestore(): Boolean = originalMode != null

    fun currentSwitchGeneration(): Long = synchronized(modeLock) { switchGeneration }

    internal fun cachedProbeReport(): AmlogicProbeReport? = lastProbeReport

    internal fun normalizeFracPolicy(raw: String?): String? =
        raw?.lineSequence()
            ?.map { it.trim() }
            ?.firstNotNullOfOrNull { line ->
                FRAC_POLICY_LINE_REGEX.matchEntire(line)?.groupValues?.get(1)
            }

    internal fun sanitizeModeName(raw: String?): String? {
        val cleaned = raw?.trim()?.removeSuffix("*")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (cleaned.equals("null", ignoreCase = true)) return null
        return cleaned
    }

    internal fun parseDispCap(raw: String): List<AmlogicModeSpec> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<AmlogicModeSpec>()
        val seen = HashSet<String>()
        raw.lineSequence().forEach { line ->
            val cleaned = line.trim().removeSuffix("*").trim()
            if (cleaned.isEmpty()) return@forEach
            val parsed = parseModeName(cleaned) ?: return@forEach
            if (seen.add(parsed.rawName.lowercase(Locale.ROOT))) {
                result.add(parsed)
            }
        }
        return result
    }

    internal fun parseModeName(modeName: String): AmlogicModeSpec? {
        val cleaned = modeName.trim().removeSuffix("*").trim().lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) return null

        FOURK2K_SMPTE_REGEX.matchEntire(cleaned)?.let { match ->
            val suffix = match.groupValues[1]
            return AmlogicModeSpec(
                rawName = cleaned,
                width = 4096,
                height = 2160,
                nominalHz = 24f,
                interlaced = false,
                isYuv420 = suffix.contains("420")
            )
        }

        SMPTE_MODE_REGEX.matchEntire(cleaned)?.let { match ->
            val hzInt = match.groupValues[1].toIntOrNull() ?: return null
            val nominalHz = mapNominalHz(hzInt) ?: return null
            val suffix = match.groupValues[2]
            return AmlogicModeSpec(
                rawName = cleaned,
                width = 4096,
                height = 2160,
                nominalHz = nominalHz,
                interlaced = false,
                isYuv420 = suffix.contains("420")
            )
        }

        FOURK2K_MODE_REGEX.matchEntire(cleaned)?.let { match ->
            val hzInt = match.groupValues[1].toIntOrNull() ?: return null
            val nominalHz = mapNominalHz(hzInt) ?: return null
            val suffix = match.groupValues[2]
            return AmlogicModeSpec(
                rawName = cleaned,
                width = 3840,
                height = 2160,
                nominalHz = nominalHz,
                interlaced = false,
                isYuv420 = suffix.contains("420")
            )
        }

        EXPLICIT_RES_MODE_REGEX.matchEntire(cleaned)?.let { match ->
            val width = match.groupValues[1].toIntOrNull()?.takeIf { it in 320..8192 } ?: return null
            val height = match.groupValues[2].toIntOrNull()?.takeIf { it in 200..4320 } ?: return null
            val scan = match.groupValues[3]
            val hzInt = match.groupValues[4].toIntOrNull() ?: return null
            val nominalHz = mapNominalHz(hzInt) ?: return null
            val suffix = match.groupValues[5]
            return AmlogicModeSpec(
                rawName = cleaned,
                width = width,
                height = height,
                nominalHz = nominalHz,
                interlaced = scan == "i",
                isYuv420 = suffix.contains("420")
            )
        }

        STANDARD_MODE_REGEX.matchEntire(cleaned)?.let { match ->
            val prefix = match.groupValues[1]
            val scan = match.groupValues[2]
            val hzInt = match.groupValues[3].toIntOrNull() ?: return null
            val nominalHz = mapNominalHz(hzInt) ?: return null
            val suffix = match.groupValues[4]
            val (width, height) = when (prefix) {
                "2160" -> 3840 to 2160
                "1080" -> 1920 to 1080
                "720" -> 1280 to 720
                "576" -> 720 to 576
                "480" -> 720 to 480
                else -> return null
            }
            return AmlogicModeSpec(
                rawName = cleaned,
                width = width,
                height = height,
                nominalHz = nominalHz,
                interlaced = scan == "i",
                isYuv420 = suffix.contains("420")
            )
        }

        return null
    }

    private fun mapNominalHz(hzInt: Int): Float? {
        if (hzInt !in 20..144) return null
        return when (hzInt) {
            23 -> 24000f / 1001f
            29 -> 30000f / 1001f
            59 -> 60000f / 1001f
            else -> hzInt.toFloat()
        }
    }

    internal fun isFractionalRate(fps: Float): Boolean =
        fps in 23.90f..23.988f || fps in 29.90f..29.985f || fps in 59.90f..59.97f

    internal fun effectiveRefreshRate(nominalHz: Float, fracRatePolicy: Int): Float =
        if (fracRatePolicy == 1 && (nominalHz == 24f || nominalHz == 30f || nominalHz == 60f)) {
            nominalHz * 1000f / 1001f
        } else {
            nominalHz
        }

    internal fun selectAmlogicMode(
        availableModes: List<AmlogicModeSpec>,
        activeModeName: String?,
        targetFps: Float,
        videoWidth: Int?,
        videoHeight: Int?,
        resolutionMatchingEnabled: Boolean,
        fracRatePolicySupported: Boolean = true
    ): AmlogicSwitchPlan? {
        if (targetFps <= 0f || availableModes.isEmpty()) return null
        val progressive = availableModes.filter { !it.interlaced }.ifEmpty { availableModes }
        val activeSpec = activeModeName?.let(::parseModeName)
        val fractionalTarget = isFractionalRate(targetFps)
        val nominalTarget = when {
            targetFps in 23.5f..24.5f -> 24f
            targetFps in 24.5f..25.5f -> 25f
            targetFps in 29.5f..30.5f -> 30f
            targetFps in 49.5f..50.5f -> 50f
            targetFps in 59.5f..60.5f -> 60f
            else -> targetFps
        }

        fun pickClosest(group: List<AmlogicModeSpec>, rate: Float): AmlogicModeSpec? {
            if (group.isEmpty()) return null
            if (fractionalTarget && rate == nominalTarget) {
                group.filter { !it.isYuv420 && abs(it.nominalHz - targetFps) <= 0.05f }
                    .minByOrNull { abs(it.nominalHz - targetFps) }
                    ?.let { return it }
                if (!fracRatePolicySupported) {
                    group.filter { abs(it.nominalHz - targetFps) <= 0.05f }
                        .minWithOrNull(
                            compareBy<AmlogicModeSpec>(
                                { abs(it.nominalHz - targetFps) },
                                { if (it.isYuv420) 1 else 0 }
                            )
                        )
                        ?.let { return it }
                }
            }
            if (fractionalTarget && rate == nominalTarget * 2f) {
                group.filter { !it.isYuv420 && abs(it.nominalHz - targetFps * 2f) <= 0.08f }
                    .minByOrNull { abs(it.nominalHz - targetFps * 2f) }
                    ?.let { return it }
            }
            return group.minWithOrNull(
                compareBy<AmlogicModeSpec>(
                    { abs(it.nominalHz - rate) },
                    { if (it.isYuv420) 1 else 0 }
                )
            )?.takeIf { abs(it.nominalHz - rate) <= 0.6f }
        }

        fun pickExactOrDouble(group: List<AmlogicModeSpec>): AmlogicModeSpec? {
            pickClosest(group, nominalTarget)?.let { return it }
            return pickClosest(group, nominalTarget * 2f)
        }

        fun pickInGroup(group: List<AmlogicModeSpec>): AmlogicModeSpec? {
            pickExactOrDouble(group)?.let { return it }
            return pickClosest(group, nominalTarget * 2.5f)
        }

        val chosen: AmlogicModeSpec? = if (resolutionMatchingEnabled && (videoWidth ?: 0) > 0 && (videoHeight ?: 0) > 0) {
            val vw = videoWidth ?: 0
            val vh = videoHeight ?: 0
            val hdPlus = progressive.filter { min(it.width, it.height) >= 720 }.ifEmpty { progressive }
            val byRes = hdPlus.groupBy { it.width to it.height }
            val fittingGroups = byRes.entries
                .filter { (res, _) -> res.first >= vw && res.second >= vh }
                .sortedBy { (res, _) -> res.first.toLong() * res.second.toLong() }
                .map { it.value }
            val candidateGroups = fittingGroups.ifEmpty {
                listOf(byRes.entries.maxBy { (res, _) -> res.first.toLong() * res.second.toLong() }.value)
            }
            candidateGroups.firstNotNullOfOrNull { pickExactOrDouble(it) }
                ?: pickInGroup(candidateGroups.first())
        } else {
            val sameRes = activeSpec?.let { spec ->
                progressive.filter { it.width == spec.width && it.height == spec.height }
            }.orEmpty()
            val fromSameRes = pickInGroup(sameRes)
            val sameResDistinctRates = sameRes.map { (it.nominalHz * 1000f).roundToInt() }.toSet().size
            if (fromSameRes != null && sameResDistinctRates >= 2) {
                fromSameRes
            } else {
                // Cross-resolution fallback only for >= 1080p modes (never downscale below 1080p implicitly).
                val activeArea = activeSpec?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                val hdPlusGroups = progressive
                    .filter { min(it.width, it.height) >= 1080 }
                    .groupBy { it.width to it.height }
                    .entries
                    .sortedWith(
                        compareBy<Map.Entry<Pair<Int, Int>, List<AmlogicModeSpec>>>(
                            { if (it.key.first.toLong() * it.key.second.toLong() >= activeArea) 0 else 1 },
                            { abs(it.key.first.toLong() * it.key.second.toLong() - activeArea) }
                        )
                    )
                    .map { it.value }
                hdPlusGroups.firstNotNullOfOrNull { pickExactOrDouble(it) } ?: fromSameRes
            }
        }

        val selected = chosen ?: return null
        val alreadyFractional = abs(selected.nominalHz - selected.nominalHz.roundToInt()) > 0.01f
        val fracPolicy = when {
            alreadyFractional -> 0
            !fracRatePolicySupported -> 0
            fractionalTarget && selected.nominalHz in setOf(24f, 30f, 60f) -> 1
            else -> 0
        }
        val effectiveRate = if (alreadyFractional || !fracRatePolicySupported) {
            selected.nominalHz
        } else {
            effectiveRefreshRate(selected.nominalHz, fracPolicy)
        }
        return AmlogicSwitchPlan(
            modeName = selected.rawName,
            fracRatePolicy = fracPolicy,
            width = selected.width,
            height = selected.height,
            effectiveRefreshRate = effectiveRate
        )
    }

    fun isSuAvailable(): Boolean = backendOps.resolveSuCommand() != null

    private fun isDroidLogicAvailable(): Boolean = backendOps.isDroidLogicClassPresent()

    fun probe(context: Context? = null): AmlogicProbeReport = synchronized(modeLock) {
        val ops = backendOps
        val hasSysfsNode = ops.fileExists(AMHDMITX_DIR_PATH) ||
            ops.fileExists(VIRTUAL_DISP_CAP_PATH) ||
            ops.fileExists(DISPLAY_MODE_PATH)
        val droidLogicClassPresent = ops.isDroidLogicClassPresent()
        val su = ops.resolveSuCommand() != null
        if (!hasSysfsNode && !droidLogicClassPresent && !su) {
            val report = AmlogicProbeReport(
                dispCapReadable = false,
                activeMode = null,
                fracRatePolicy = null,
                availableModes = emptyList(),
                sysfsWritable = false,
                droidLogicAvailable = false,
                suAvailable = false,
                droidLogicReadable = false,
                droidLogicWritable = false,
                suVerified = false,
                fracRatePolicySupported = false
            )
            lastFracNodeExists = false
            lastProbeReport = report
            lastProbeSummary = formatProbeReport(report)
            return report
        }

        val canUseDroidLogic = droidLogicClassPresent && context != null
        val dlMode = if (canUseDroidLogic) {
            ops.readViaDroidLogic(context, DISPLAY_MODE_PATH)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val triedDlDispCap = canUseDroidLogic && dlMode == null
        val dlDispCap = if (triedDlDispCap) {
            ops.readViaDroidLogic(context, DISP_CAP_PATH)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val droidLogicReadable = dlMode != null || dlDispCap != null

        var dispCapRaw = ops.readFileDirect(DISP_CAP_PATH)?.takeIf { it.isNotBlank() }
            ?: ops.readFileDirect(VIRTUAL_DISP_CAP_PATH)?.takeIf { it.isNotBlank() }
            ?: dlDispCap
            ?: if (canUseDroidLogic && !triedDlDispCap) {
                ops.readViaDroidLogic(context, DISP_CAP_PATH)?.takeIf { it.isNotBlank() }
                    ?: ops.readViaDroidLogic(context, VIRTUAL_DISP_CAP_PATH)?.takeIf { it.isNotBlank() }
            } else if (canUseDroidLogic) {
                ops.readViaDroidLogic(context, VIRTUAL_DISP_CAP_PATH)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        var vesaCapRaw = ops.readFileDirect(VESA_CAP_PATH)?.takeIf { it.isNotBlank() }
            ?: if (canUseDroidLogic) ops.readViaDroidLogic(context, VESA_CAP_PATH)?.takeIf { it.isNotBlank() } else null
        var customModeRaw = ops.readFileDirect(CUSTOM_MODE_PATH)?.takeIf { it.isNotBlank() }
            ?: if (canUseDroidLogic) ops.readViaDroidLogic(context, CUSTOM_MODE_PATH)?.takeIf { it.isNotBlank() } else null
        var activeModeRaw = ops.readFileDirect(DISPLAY_MODE_PATH)?.takeIf { it.isNotBlank() } ?: dlMode
        var fracRaw = ops.readFileDirect(FRAC_RATE_POLICY_PATH)?.takeIf { it.isNotBlank() }
            ?: if (canUseDroidLogic) ops.readViaDroidLogic(context, FRAC_RATE_POLICY_PATH)?.takeIf { it.isNotBlank() } else null
        var fracNodeExists = ops.fileExists(FRAC_RATE_POLICY_PATH) || fracRaw != null
        var fracPolicy = normalizeFracPolicy(fracRaw)

        val sysfsWritable = ops.fileExists(DISPLAY_MODE_PATH) && ops.fileCanWrite(DISPLAY_MODE_PATH)

        val droidLogicWritable = if (!droidLogicReadable || context == null) {
            false
        } else if (ops.hasSystemControlPermission(context)) {
            true
        } else if (fracPolicy != null) {
            writeViaDroidLogic(context, FRAC_RATE_POLICY_PATH, fracPolicy)
        } else {
            false
        }

        val needSuRead = su && (dispCapRaw == null || activeModeRaw == null || fracRaw == null)
        var suVerified = false
        if (needSuRead) {
            val batched = runBatchedSuProbe()
            if (batched != null) {
                suVerified = batched.suVerified
                ops.recordVerifiedRoot(suVerified)
                if (dispCapRaw == null && !batched.dispCap.isNullOrBlank()) {
                    dispCapRaw = batched.dispCap
                }
                if (vesaCapRaw == null && !batched.vesaCap.isNullOrBlank()) {
                    vesaCapRaw = batched.vesaCap
                }
                if (customModeRaw == null && !batched.customMode.isNullOrBlank()) {
                    customModeRaw = batched.customMode
                }
                if (activeModeRaw == null && !batched.activeMode.isNullOrBlank()) {
                    activeModeRaw = batched.activeMode
                }
                if (fracRaw == null && !batched.fracPolicyRaw.isNullOrBlank()) {
                    fracRaw = batched.fracPolicyRaw
                    fracPolicy = normalizeFracPolicy(fracRaw)
                }
                if (batched.fracNodeExists) {
                    fracNodeExists = true
                }
            } else {
                ops.recordVerifiedRoot(false)
            }
        } else if (su && !sysfsWritable && !droidLogicWritable) {
            suVerified = ops.hasVerifiedRoot()
        }

        val combinedCaps = listOfNotNull(dispCapRaw, vesaCapRaw, customModeRaw)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        val modes = if (combinedCaps.isNotBlank()) parseDispCap(combinedCaps) else emptyList()
        val activeMode = activeModeRaw?.trim()?.removeSuffix("*")?.trim()?.takeIf { it.isNotEmpty() }

        val report = AmlogicProbeReport(
            dispCapReadable = dispCapRaw != null,
            activeMode = activeMode,
            fracRatePolicy = fracPolicy,
            availableModes = modes,
            sysfsWritable = sysfsWritable,
            droidLogicAvailable = droidLogicWritable,
            suAvailable = su,
            droidLogicReadable = droidLogicReadable,
            droidLogicWritable = droidLogicWritable,
            suVerified = suVerified,
            fracRatePolicySupported = fracPolicy != null || fracNodeExists
        )
        lastFracNodeExists = fracNodeExists
        lastProbeReport = report
        lastProbeSummary = formatProbeReport(report)
        return report
    }

    fun probeSummary(): String = lastProbeSummary ?: "amlogic: not probed yet"

    internal fun formatProbeReport(report: AmlogicProbeReport): String {
        val modesStr = report.availableModes.take(24).joinToString(",") { it.rawName }.ifEmpty { "none" }
        return "amlogic: dispCapReadable=${report.dispCapReadable} active=${report.activeMode ?: "unknown"} " +
            "fracPolicy=${report.fracRatePolicy ?: "unknown"} fracSupported=${report.fracRatePolicySupported} " +
            "sysfsWritable=${report.sysfsWritable} " +
            "droidLogic=${report.droidLogicAvailable} droidLogicReadable=${report.droidLogicReadable} " +
            "droidLogicWritable=${report.droidLogicWritable} su=${report.suAvailable} " +
            "suVerified=${report.suVerified} canSwitch=${report.canSwitch()} modes=[$modesStr]"
    }

    fun switchForFrameRate(
        context: Context,
        targetFps: Float,
        videoWidth: Int?,
        videoHeight: Int?,
        resolutionMatchingEnabled: Boolean,
        requireCleanMatch: Boolean = false
    ): AmlogicSwitchPlan? = synchronized(modeLock) {
        val report = probe(context)
        if (!report.canSwitch()) return@synchronized null
        val plan = selectAmlogicMode(
            availableModes = report.availableModes,
            activeModeName = report.activeMode,
            targetFps = targetFps,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            resolutionMatchingEnabled = resolutionMatchingEnabled,
            fracRatePolicySupported = report.fracRatePolicySupported
        ) ?: return@synchronized null
        if (requireCleanMatch && !FrameRateUtils.isCleanRefreshMatch(plan.effectiveRefreshRate, targetFps)) {
            return@synchronized null
        }

        val currentMode = sanitizeModeName(report.activeMode)
        val currentFrac = report.fracRatePolicy
        val fracFileExists = report.fracRatePolicySupported ||
            backendOps.fileExists(FRAC_RATE_POLICY_PATH) ||
            currentFrac != null ||
            lastFracNodeExists

        val targetFrac = plan.fracRatePolicy.toString()
        val fracChanged = if (currentFrac != null) currentFrac != targetFrac else fracFileExists
        val modeChanged = !plan.modeName.equals(currentMode, ignoreCase = true)
        if (!fracChanged && !modeChanged) {
            return@synchronized plan.copy(switched = false)
        }

        val ok = applyModeTransition(
            context = context,
            report = report,
            targetMode = plan.modeName,
            targetFrac = targetFrac,
            fracChanged = fracChanged,
            modeChanged = modeChanged,
            previousModeForRollback = currentMode,
            previousFracForRollback = currentFrac
        )
        if (ok) {
            switchGeneration++
            if (originalMode == null && currentMode != null) {
                originalMode = currentMode
                originalFracRatePolicy = currentFrac
            }
            Log.i(TAG, "Switched Amlogic mode ${currentMode ?: "?"} (frac=$currentFrac) -> ${plan.modeName} (frac=$targetFrac)")
            return@synchronized plan
        }
        Log.w(TAG, "Failed Amlogic mode switch to ${plan.modeName} (fracChanged=$fracChanged modeChanged=$modeChanged)")
        return@synchronized null
    }

    @JvmOverloads
    fun restoreOriginalMode(
        context: Context,
        expectedGeneration: Long? = null
    ): Boolean = synchronized(modeLock) {
        if (expectedGeneration != null && expectedGeneration != switchGeneration) {
            return@synchronized false
        }
        val prevMode = sanitizeModeName(originalMode)
        val prevFrac = normalizeFracPolicy(originalFracRatePolicy)
        originalMode = null
        originalFracRatePolicy = null
        if (prevMode == null) return@synchronized false

        val report = probe(context)
        val currentMode = sanitizeModeName(report.activeMode)
        val currentFrac = report.fracRatePolicy
        val fracChanged = prevFrac != null && currentFrac != prevFrac
        val modeChanged = !prevMode.equals(currentMode, ignoreCase = true)
        if (!fracChanged && !modeChanged) {
            return@synchronized true
        }

        val ok = applyModeTransition(
            context = context,
            report = report,
            targetMode = prevMode,
            targetFrac = prevFrac ?: "0",
            fracChanged = fracChanged,
            modeChanged = modeChanged,
            previousModeForRollback = currentMode,
            previousFracForRollback = currentFrac
        )
        Log.i(TAG, "Restored Amlogic mode -> $prevMode (frac=$prevFrac, ok=$ok)")
        return@synchronized ok
    }

    fun clearOriginalMode() = synchronized(modeLock) {
        switchGeneration++
        originalMode = null
        originalFracRatePolicy = null
    }

    private fun applyModeTransition(
        context: Context,
        report: AmlogicProbeReport,
        targetMode: String,
        targetFrac: String,
        fracChanged: Boolean,
        modeChanged: Boolean,
        previousModeForRollback: String?,
        previousFracForRollback: String?
    ): Boolean {
        val normalizedTarget = sanitizeModeName(targetMode) ?: return false

        // 1. Direct sysfs write path
        if (report.sysfsWritable) {
            val ok = applyViaDirectSysfs(
                targetMode = normalizedTarget,
                targetFrac = targetFrac,
                fracChanged = fracChanged,
                modeChanged = modeChanged,
                previousModeForRollback = previousModeForRollback,
                previousFracForRollback = previousFracForRollback
            )
            if (ok) return true
        }

        // 2. DroidLogic SystemControlManager / OutputModeManager path
        if (report.droidLogicWritable) {
            val ok = applyViaDroidLogic(
                context = context,
                targetMode = normalizedTarget,
                targetFrac = targetFrac,
                fracChanged = fracChanged,
                modeChanged = modeChanged,
                previousModeForRollback = previousModeForRollback,
                previousFracForRollback = previousFracForRollback
            )
            if (ok) return true
        }

        // 3. Verified root shell batched sequence (single su invocation + read-back verification)
        if (report.suVerified) {
            return applyViaSuBatched(
                targetMode = normalizedTarget,
                targetFrac = targetFrac,
                fracChanged = fracChanged,
                modeChanged = modeChanged,
                previousModeForRollback = previousModeForRollback,
                previousFracForRollback = previousFracForRollback
            )
        }

        // 4. Non-root OutputModeManager-only fallback (when writeSysFs is not permitted):
        //    skip "null" reset and FRAC_RATE_POLICY_PATH write; never claim success if fracChanged.
        if (!fracChanged && modeChanged) {
            return setOutputModeViaDroidLogic(context, normalizedTarget)
        }
        return false
    }

    private fun applyViaDirectSysfs(
        targetMode: String,
        targetFrac: String,
        fracChanged: Boolean,
        modeChanged: Boolean,
        previousModeForRollback: String?,
        previousFracForRollback: String?
    ): Boolean {
        val ops = backendOps
        if (fracChanged) {
            val nullOk = ops.writeFileDirect(DISPLAY_MODE_PATH, "null")
            if (!nullOk) return false
            val fracOk = ops.writeFileDirect(FRAC_RATE_POLICY_PATH, targetFrac)
            if (!fracOk) {
                previousModeForRollback?.let { ops.writeFileDirect(DISPLAY_MODE_PATH, it) }
                return false
            }
            val modeOk = ops.writeFileDirect(DISPLAY_MODE_PATH, targetMode)
            if (!modeOk) {
                previousFracForRollback?.let { ops.writeFileDirect(FRAC_RATE_POLICY_PATH, it) }
                previousModeForRollback?.let { ops.writeFileDirect(DISPLAY_MODE_PATH, it) }
                return false
            }
            return true
        }
        return if (modeChanged) {
            ops.writeFileDirect(DISPLAY_MODE_PATH, targetMode)
        } else {
            true
        }
    }

    private fun applyViaDroidLogic(
        context: Context,
        targetMode: String,
        targetFrac: String,
        fracChanged: Boolean,
        modeChanged: Boolean,
        previousModeForRollback: String?,
        previousFracForRollback: String?
    ): Boolean {
        if (fracChanged) {
            // CoreELEC/afrd sequence via SystemControlManager.writeSysFs:
            // "null" -> frac_rate_policy -> targetMode
            val nullOk = writeViaDroidLogic(context, DISPLAY_MODE_PATH, "null")
            if (!nullOk) return false
            val fracOk = writeViaDroidLogic(context, FRAC_RATE_POLICY_PATH, targetFrac)
            if (!fracOk) {
                previousModeForRollback?.let { writeViaDroidLogic(context, DISPLAY_MODE_PATH, it) }
                return false
            }
            val modeOk = writeViaDroidLogic(context, DISPLAY_MODE_PATH, targetMode) ||
                setOutputModeViaDroidLogic(context, targetMode)
            if (!modeOk) {
                previousFracForRollback?.let { writeViaDroidLogic(context, FRAC_RATE_POLICY_PATH, it) }
                previousModeForRollback?.let {
                    writeViaDroidLogic(context, DISPLAY_MODE_PATH, it) || setOutputModeViaDroidLogic(context, it)
                }
                return false
            }
            return true
        }
        return if (modeChanged) {
            writeViaDroidLogic(context, DISPLAY_MODE_PATH, targetMode) ||
                setOutputModeViaDroidLogic(context, targetMode)
        } else {
            true
        }
    }

    private fun applyViaSuBatched(
        targetMode: String,
        targetFrac: String,
        fracChanged: Boolean,
        modeChanged: Boolean,
        previousModeForRollback: String?,
        previousFracForRollback: String?
    ): Boolean {
        val safeMode = targetMode.trim().lowercase(Locale.ROOT)
        if (!MODE_NAME_SAFE_REGEX.matches(safeMode)) {
            Log.w(TAG, "Rejected unsafe mode name for root shell: $targetMode")
            return false
        }
        val safeFrac = targetFrac.trim()
        if (fracChanged && !FRAC_SAFE_REGEX.matches(safeFrac)) {
            Log.w(TAG, "Rejected unsafe frac_rate_policy for root shell: $targetFrac")
            return false
        }

        val rollbackMode = previousModeForRollback?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it != "null" && MODE_NAME_SAFE_REGEX.matches(it) }
        val rollbackFrac = previousFracForRollback?.trim()
            ?.takeIf { FRAC_SAFE_REGEX.matches(it) }

        val command = if (fracChanged) {
            val rollbackBlock = buildString {
                if (rollbackFrac != null) append("echo $rollbackFrac > $FRAC_RATE_POLICY_PATH; ")
                if (rollbackMode != null) append("echo $rollbackMode > $DISPLAY_MODE_PATH; ")
                append("exit 1")
            }
            "echo null > $DISPLAY_MODE_PATH && " +
                "echo $safeFrac > $FRAC_RATE_POLICY_PATH && " +
                "{ echo $safeMode > $DISPLAY_MODE_PATH || { $rollbackBlock; }; } && " +
                "echo \"$DELIM_VERIFY_MODE\" && cat $DISPLAY_MODE_PATH 2>/dev/null; echo \"\"; " +
                "echo \"$DELIM_VERIFY_FRAC\" && cat $FRAC_RATE_POLICY_PATH 2>/dev/null; echo \"\""
        } else if (modeChanged) {
            "echo $safeMode > $DISPLAY_MODE_PATH && " +
                "echo \"$DELIM_VERIFY_MODE\" && cat $DISPLAY_MODE_PATH 2>/dev/null; echo \"\""
        } else {
            return true
        }

        val result = backendOps.execSu(command, SU_TIMEOUT_MS)
        if (!result.succeeded) {
            backendOps.recordVerifiedRoot(false)
            return false
        }
        val verified = verifySuTransitionOutput(
            output = result.output,
            expectedMode = safeMode,
            expectedFrac = if (fracChanged) safeFrac else null
        )
        if (!verified) {
            backendOps.recordVerifiedRoot(false)
        }
        return verified
    }

    internal fun verifySuTransitionOutput(
        output: String,
        expectedMode: String,
        expectedFrac: String?
    ): Boolean {
        val sections = parseDelimitedSections(output)
        val verifiedMode = sections[DELIM_VERIFY_MODE]
            ?.trim()
            ?.removeSuffix("*")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        if (!verifiedMode.equals(expectedMode, ignoreCase = true)) {
            return false
        }
        if (expectedFrac != null) {
            val verifiedFrac = normalizeFracPolicy(sections[DELIM_VERIFY_FRAC]) ?: return false
            if (verifiedFrac != expectedFrac) return false
        }
        return true
    }

    private fun runBatchedSuProbe(): BatchedSuProbeResult? {
        val command = buildString {
            append("echo \"$DELIM_UID\"; id -u 2>/dev/null || id 2>/dev/null; echo \"\"; ")
            append("echo \"$DELIM_DISPCAP\"; ")
            append("if [ -r $DISP_CAP_PATH ]; then cat $DISP_CAP_PATH 2>/dev/null; ")
            append("else cat $VIRTUAL_DISP_CAP_PATH 2>/dev/null; fi; echo \"\"; ")
            append("echo \"$DELIM_VESACAP\"; cat $VESA_CAP_PATH 2>/dev/null; echo \"\"; ")
            append("echo \"$DELIM_CUSTOM\"; cat $CUSTOM_MODE_PATH 2>/dev/null; echo \"\"; ")
            append("echo \"$DELIM_MODE\"; cat $DISPLAY_MODE_PATH 2>/dev/null; echo \"\"; ")
            append("echo \"$DELIM_FRAC\"; cat $FRAC_RATE_POLICY_PATH 2>/dev/null; echo \"\"; ")
            append("echo \"$DELIM_FRAC_EXISTS\"; [ -e $FRAC_RATE_POLICY_PATH ] && echo 1 || echo 0; ")
            append("echo \"$DELIM_END\"")
        }
        val result = backendOps.execSu(command, SU_TIMEOUT_MS)
        if (!result.succeeded) return null
        return parseBatchedSuProbeOutput(result.output)
    }

    internal fun parseBatchedSuProbeOutput(output: String): BatchedSuProbeResult {
        val sections = parseDelimitedSections(output)
        val uidText = sections[DELIM_UID]?.trim().orEmpty()
        val suVerified = uidText == "0" || UID_ZERO_REGEX.containsMatchIn(uidText)
        val dispCap = sections[DELIM_DISPCAP]?.trim()?.takeIf { it.isNotEmpty() }
        val vesaCap = sections[DELIM_VESACAP]?.trim()?.takeIf { it.isNotEmpty() }
        val customMode = sections[DELIM_CUSTOM]?.trim()?.takeIf { it.isNotEmpty() }
        val activeMode = sections[DELIM_MODE]?.trim()?.takeIf { it.isNotEmpty() }
        val fracRaw = sections[DELIM_FRAC]?.trim()?.takeIf { it.isNotEmpty() }
        val fracExists = sections[DELIM_FRAC_EXISTS]?.trim() == "1" || fracRaw != null
        return BatchedSuProbeResult(
            suVerified = suVerified,
            dispCap = dispCap,
            vesaCap = vesaCap,
            customMode = customMode,
            activeMode = activeMode,
            fracPolicyRaw = fracRaw,
            fracNodeExists = fracExists
        )
    }

    private fun parseDelimitedSections(output: String): Map<String, String> {
        val sections = LinkedHashMap<String, StringBuilder>()
        var currentKey: String? = null
        val knownDelimiters = setOf(
            DELIM_UID,
            DELIM_DISPCAP,
            DELIM_VESACAP,
            DELIM_CUSTOM,
            DELIM_MODE,
            DELIM_FRAC,
            DELIM_FRAC_EXISTS,
            DELIM_END,
            DELIM_VERIFY_MODE,
            DELIM_VERIFY_FRAC
        )
        output.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed in knownDelimiters) {
                currentKey = if (trimmed == DELIM_END) null else trimmed
                if (currentKey != null) {
                    sections.getOrPut(trimmed) { StringBuilder() }
                }
            } else if (currentKey != null) {
                val sb = sections.getValue(currentKey!!)
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
            }
        }
        return sections.mapValues { it.value.toString() }
    }

    private fun readSysfsWithoutSu(context: Context?, path: String): String? {
        backendOps.readFileDirect(path)?.let { return it }
        return if (context != null && backendOps.isDroidLogicClassPresent()) {
            backendOps.readViaDroidLogic(context, path)
        } else {
            null
        }
    }

    private fun resolveSystemControl(context: Context?): Any? {
        return runCatching {
            val cls = Class.forName("com.droidlogic.app.SystemControlManager")
            runCatching { cls.getMethod("getInstance").invoke(null) }.getOrNull()
                ?: context?.let { ctx ->
                    runCatching { cls.getConstructor(Context::class.java).newInstance(ctx.applicationContext) }.getOrNull()
                }
        }.getOrNull()
    }

    internal fun writeViaDroidLogic(context: Context, path: String, value: String): Boolean {
        val invocation = backendOps.invokeDroidLogicWrite(context, path, value)
        if (invocation !is DroidLogicWriteInvocation.Invoked) return false
        val readBack = readSysfsWithoutSu(context, path)
        if (readBack == null) {
            return invocation.explicitTrue
        }
        return if (path == FRAC_RATE_POLICY_PATH) {
            normalizeFracPolicy(readBack) == normalizeFracPolicy(value)
        } else {
            readBack.trim().removeSuffix("*").trim().equals(value.trim(), ignoreCase = true)
        }
    }

    internal fun setOutputModeViaDroidLogic(context: Context, modeName: String): Boolean {
        val normalizedTarget = sanitizeModeName(modeName) ?: return false
        val invoked = backendOps.invokeOutputModeManager(context, normalizedTarget)
        if (!invoked) return false
        val readBack = readSysfsWithoutSu(context, DISPLAY_MODE_PATH)
            ?.trim()
            ?.removeSuffix("*")
            ?.trim()
            ?: return false
        return readBack.equals(normalizedTarget, ignoreCase = true)
    }

    internal fun resetForTest() {
        synchronized(modeLock) {
            backendOps = DefaultBackendOps
            originalMode = null
            originalFracRatePolicy = null
            lastFracNodeExists = false
            lastProbeSummary = null
            lastProbeReport = null
            switchGeneration = 0L
        }
    }
}
