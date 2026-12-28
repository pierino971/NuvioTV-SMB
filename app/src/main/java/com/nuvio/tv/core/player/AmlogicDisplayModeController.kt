package com.nuvio.tv.core.player

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.device.RootShellExecutor
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * Vendor-level display mode controller for Amlogic TV boxes (e.g. TX3MINI / S905W, BB2 PRO / S912)
 * whose Android Display.getSupportedModes() often exposes only a single synthetic mode while
 * real HDMI EDID modes live in Amlogic sysfs and DroidLogic APIs.
 */
object AmlogicDisplayModeController {
    private const val TAG = "AmlogicDisplayMode"
    internal const val AMHDMITX_DIR_PATH = "/sys/class/amhdmitx"
    internal const val DISP_CAP_PATH = "/sys/class/amhdmitx/amhdmitx0/disp_cap"
    internal const val DISPLAY_MODE_PATH = "/sys/class/display/mode"
    internal const val FRAC_RATE_POLICY_PATH = "/sys/class/amhdmitx/amhdmitx0/frac_rate_policy"
    private const val SU_TIMEOUT_MS = 2_000L
    private val FRAC_POLICY_REGEX = Regex("""\b([01])\b""")

    private val MODE_REGEX = Regex(
        """^(smpte|2160|1080|720|576|480)([pi]?)(\d{2,3})hz$""",
        RegexOption.IGNORE_CASE
    )

    data class AmlogicModeSpec(
        val rawName: String,
        val width: Int,
        val height: Int,
        val nominalHz: Float,
        val interlaced: Boolean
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
        val suAvailable: Boolean
    ) {
        fun canSwitch(): Boolean {
            val distinctRates = availableModes
                .filter { !it.interlaced }
                .map { it.nominalHz.toInt() }
                .toSet()
            return distinctRates.size >= 2 && (sysfsWritable || droidLogicAvailable || suAvailable)
        }
    }

    @Volatile
    private var originalMode: String? = null

    @Volatile
    private var originalFracRatePolicy: String? = null

    @Volatile
    private var lastProbeSummary: String? = null

    @Volatile
    private var lastProbeReport: AmlogicProbeReport? = null

    fun hasPendingRestore(): Boolean = originalMode != null

    internal fun cachedProbeReport(): AmlogicProbeReport? = lastProbeReport

    internal fun normalizeFracPolicy(raw: String?): String? =
        raw?.let { FRAC_POLICY_REGEX.find(it)?.groupValues?.get(1) }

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
        val match = MODE_REGEX.matchEntire(cleaned) ?: return null
        val prefix = match.groupValues[1]
        val scan = match.groupValues[2]
        val hz = match.groupValues[3].toFloatOrNull()?.takeIf { it in 20f..144f } ?: return null
        val (width, height) = when (prefix) {
            "smpte" -> 4096 to 2160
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
            nominalHz = hz,
            interlaced = scan == "i"
        )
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
        resolutionMatchingEnabled: Boolean
    ): AmlogicSwitchPlan? {
        if (targetFps <= 0f || availableModes.isEmpty()) return null
        val progressive = availableModes.filter { !it.interlaced }.ifEmpty { availableModes }
        val activeSpec = activeModeName?.let(::parseModeName)
        val fracPolicy = if (isFractionalRate(targetFps)) 1 else 0
        val nominalTarget = when {
            targetFps in 23.5f..24.5f -> 24f
            targetFps in 24.5f..25.5f -> 25f
            targetFps in 29.5f..30.5f -> 30f
            targetFps in 49.5f..50.5f -> 50f
            targetFps in 59.5f..60.5f -> 60f
            else -> targetFps
        }

        fun pickExactOrDouble(group: List<AmlogicModeSpec>): AmlogicModeSpec? {
            if (group.isEmpty()) return null
            val exact = group.minByOrNull { abs(it.nominalHz - nominalTarget) }
                ?.takeIf { abs(it.nominalHz - nominalTarget) <= 0.6f }
            if (exact != null) return exact
            return group.minByOrNull { abs(it.nominalHz - nominalTarget * 2f) }
                ?.takeIf { abs(it.nominalHz - nominalTarget * 2f) <= 0.6f }
        }

        fun pickInGroup(group: List<AmlogicModeSpec>): AmlogicModeSpec? {
            pickExactOrDouble(group)?.let { return it }
            return group.minByOrNull { abs(it.nominalHz - nominalTarget * 2.5f) }
                ?.takeIf { abs(it.nominalHz - nominalTarget * 2.5f) <= 0.6f }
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
            if (fromSameRes != null && (sameRes.map { it.nominalHz.toInt() }.toSet().size >= 2)) {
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
        return AmlogicSwitchPlan(
            modeName = selected.rawName,
            fracRatePolicy = fracPolicy,
            width = selected.width,
            height = selected.height,
            effectiveRefreshRate = effectiveRefreshRate(selected.nominalHz, fracPolicy)
        )
    }

    fun isSuAvailable(): Boolean = RootShellExecutor.isSuAvailable()

    private fun isDroidLogicAvailable(): Boolean =
        runCatching { Class.forName("com.droidlogic.app.SystemControlManager") }.isSuccess ||
            runCatching { Class.forName("com.droidlogic.app.OutputModeManager") }.isSuccess

    fun probe(context: Context? = null): AmlogicProbeReport {
        val hasSysfsNode = runCatching {
            File(AMHDMITX_DIR_PATH).exists() || File(DISPLAY_MODE_PATH).exists()
        }.getOrDefault(false)
        val droidLogic = isDroidLogicAvailable()
        val su = isSuAvailable()
        if (!hasSysfsNode && !droidLogic) {
            val report = AmlogicProbeReport(
                dispCapReadable = false,
                activeMode = null,
                fracRatePolicy = null,
                availableModes = emptyList(),
                sysfsWritable = false,
                droidLogicAvailable = false,
                suAvailable = su
            )
            lastProbeReport = report
            lastProbeSummary = formatProbeReport(report)
            return report
        }
        val dispCapRaw = readSysfs(context, DISP_CAP_PATH, allowSuFallback = hasSysfsNode)
        val activeMode = readSysfs(context, DISPLAY_MODE_PATH, allowSuFallback = hasSysfsNode)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val fracPolicy = normalizeFracPolicy(
            readSysfs(context, FRAC_RATE_POLICY_PATH, allowSuFallback = hasSysfsNode)
        )
        val modes = dispCapRaw?.let(::parseDispCap).orEmpty()
        val sysfsWritable = runCatching {
            val modeFile = File(DISPLAY_MODE_PATH)
            modeFile.exists() && modeFile.canWrite()
        }.getOrDefault(false)
        val report = AmlogicProbeReport(
            dispCapReadable = dispCapRaw != null,
            activeMode = activeMode,
            fracRatePolicy = fracPolicy,
            availableModes = modes,
            sysfsWritable = sysfsWritable,
            droidLogicAvailable = droidLogic,
            suAvailable = su
        )
        lastProbeReport = report
        lastProbeSummary = formatProbeReport(report)
        return report
    }

    fun probeSummary(): String = lastProbeSummary ?: "amlogic: not probed yet"

    internal fun formatProbeReport(report: AmlogicProbeReport): String {
        val modesStr = report.availableModes.take(24).joinToString(",") { it.rawName }.ifEmpty { "none" }
        return "amlogic: dispCapReadable=${report.dispCapReadable} active=${report.activeMode ?: "unknown"} " +
            "fracPolicy=${report.fracRatePolicy ?: "unknown"} sysfsWritable=${report.sysfsWritable} " +
            "droidLogic=${report.droidLogicAvailable} su=${report.suAvailable} " +
            "canSwitch=${report.canSwitch()} modes=[$modesStr]"
    }

    fun switchForFrameRate(
        context: Context,
        targetFps: Float,
        videoWidth: Int?,
        videoHeight: Int?,
        resolutionMatchingEnabled: Boolean,
        requireCleanMatch: Boolean = false
    ): AmlogicSwitchPlan? {
        val report = probe(context)
        if (!report.canSwitch()) return null
        val plan = selectAmlogicMode(
            availableModes = report.availableModes,
            activeModeName = report.activeMode,
            targetFps = targetFps,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            resolutionMatchingEnabled = resolutionMatchingEnabled
        ) ?: return null
        if (requireCleanMatch && !FrameRateUtils.isCleanRefreshMatch(plan.effectiveRefreshRate, targetFps)) {
            return null
        }

        val currentMode = report.activeMode
        val currentFrac = report.fracRatePolicy
        val fracFileExists = runCatching { File(FRAC_RATE_POLICY_PATH).exists() }.getOrDefault(false)

        // Amlogic HDMI TX samples frac_rate_policy during mode commit, so write frac_rate_policy FIRST.
        val targetFrac = plan.fracRatePolicy.toString()
        val fracChanged = if (currentFrac != null) currentFrac != targetFrac else fracFileExists
        val modeChanged = !plan.modeName.equals(currentMode, ignoreCase = true)
        if (!fracChanged && !modeChanged) {
            return plan.copy(switched = false)
        }

        val shouldWriteFrac = fracChanged && (currentFrac != null || fracFileExists)
        val fracOk = if (shouldWriteFrac) {
            writeSysfs(context, FRAC_RATE_POLICY_PATH, targetFrac)
        } else {
            true
        }
        val modeOk = if (modeChanged) {
            writeDisplayMode(context, plan.modeName)
        } else {
            true
        }
        if (modeOk && (modeChanged || (shouldWriteFrac && fracOk)) && originalMode == null && !currentMode.isNullOrBlank()) {
            originalMode = currentMode
            originalFracRatePolicy = currentFrac
        }
        if (fracOk && modeOk) {
            Log.i(TAG, "Switched Amlogic mode ${currentMode ?: "?"} (frac=$currentFrac) -> ${plan.modeName} (frac=$targetFrac)")
            return plan
        }
        if (shouldWriteFrac && fracOk && !modeOk && currentFrac != null) {
            runCatching { writeSysfs(context, FRAC_RATE_POLICY_PATH, currentFrac) }
        }
        Log.w(TAG, "Failed Amlogic mode switch to ${plan.modeName} (fracOk=$fracOk modeOk=$modeOk)")
        return null
    }

    fun restoreOriginalMode(context: Context): Boolean {
        val prevMode = originalMode ?: return false
        val prevFrac = originalFracRatePolicy
        originalMode = null
        originalFracRatePolicy = null
        var ok = true
        if (prevFrac != null) {
            ok = writeSysfs(context, FRAC_RATE_POLICY_PATH, prevFrac) && ok
        }
        ok = writeDisplayMode(context, prevMode) && ok
        Log.i(TAG, "Restored Amlogic mode -> $prevMode (frac=$prevFrac, ok=$ok)")
        return ok
    }

    fun clearOriginalMode() {
        originalMode = null
        originalFracRatePolicy = null
    }

    private fun readSysfs(context: Context?, path: String, allowSuFallback: Boolean): String? {
        readSysfsWithoutSu(context, path)?.let { return it }
        return if (allowSuFallback) readViaSu(path) else null
    }

    private fun readSysfsWithoutSu(context: Context?, path: String): String? {
        runCatching {
            val file = File(path)
            if (file.exists() && file.canRead()) {
                return file.readText().trim()
            }
        }
        return readViaDroidLogic(context, path)
    }

    private fun writeSysfs(context: Context, path: String, value: String): Boolean {
        runCatching {
            val file = File(path)
            if (file.exists() && file.canWrite()) {
                file.writeText(value)
                return true
            }
        }
        if (writeViaDroidLogic(context, path, value)) return true
        return writeViaSu(path, value)
    }

    private fun writeDisplayMode(context: Context, modeName: String): Boolean {
        if (writeSysfs(context, DISPLAY_MODE_PATH, modeName)) return true
        return setOutputModeViaDroidLogic(context, modeName)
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

    private fun readViaDroidLogic(context: Context?, path: String): String? {
        val mgr = resolveSystemControl(context) ?: return null
        return runCatching {
            val method = mgr.javaClass.getMethod("readSysFs", String::class.java)
            (method.invoke(mgr, path) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun writeViaDroidLogic(context: Context, path: String, value: String): Boolean {
        val mgr = resolveSystemControl(context) ?: return false
        return runCatching {
            val method = mgr.javaClass.getMethod("writeSysFs", String::class.java, String::class.java)
            val result = method.invoke(mgr, path, value)
            if ((result as? Boolean) == false) return@runCatching false
            val readBack = readSysfsWithoutSu(context, path)
            if (readBack != null) {
                val matches = if (path == FRAC_RATE_POLICY_PATH) {
                    normalizeFracPolicy(readBack) == normalizeFracPolicy(value)
                } else {
                    readBack.trim().removeSuffix("*").trim().equals(value.trim(), ignoreCase = true)
                }
                if (!matches) return@runCatching false
            }
            true
        }.getOrDefault(false)
    }

    private fun setOutputModeViaDroidLogic(context: Context, modeName: String): Boolean {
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

    private fun readViaSu(path: String): String? {
        val result = RootShellExecutor.exec("cat $path", SU_TIMEOUT_MS)
        return if (result.succeeded) result.output.takeIf { it.isNotEmpty() } else null
    }

    private fun writeViaSu(path: String, value: String): Boolean {
        val safeValue = value.replace(Regex("[^a-zA-Z0-9._-]"), "")
        if (safeValue.isEmpty()) return false
        return RootShellExecutor.exec("echo $safeValue > $path", SU_TIMEOUT_MS).succeeded
    }
}
