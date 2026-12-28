package com.nuvio.tv.core.player

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Heuristic detection of whether the current display supports refresh-rate
 * and resolution switching via Display.getSupportedModes().
 *
 * EDID-based detection is best-effort: some boxes/TVs misreport modes in
 * either direction. The result is intended to inform the UI (so the user
 * can disable a setting that appears to do nothing on their hardware), not
 * to gate execution — FrameRateUtils already silently no-ops when no
 * matching mode is available.
 */
object DisplayCapabilities {

    private const val TAG = "DisplayCapabilities"

    @Volatile
    private var lastAndroidSummary: String? = null

    data class Snapshot(
        val supportsFrameRateSwitching: Boolean,
        val supportsResolutionSwitching: Boolean,
        val supportedModes: List<Display.Mode>,
        val currentModeId: Int,
        val apiSupported: Boolean,
        val amlogicBackendAvailable: Boolean = false,
        val amlogicModesSummary: String? = null,
        val androidCrossResAfrAvailable: Boolean = false,
    ) {
        companion object {
            val Unknown = Snapshot(
                supportsFrameRateSwitching = false,
                supportsResolutionSwitching = false,
                supportedModes = emptyList(),
                currentModeId = -1,
                apiSupported = false,
            )
        }
    }

    internal data class ModeSpec(
        val modeId: Int,
        val width: Int,
        val height: Int,
        val refreshRate: Float
    )

    fun detect(activity: Activity): Snapshot {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return Snapshot.Unknown
        }
        val display = activity.window?.decorView?.display
            ?: FrameRateUtils.resolveActivityDisplay(activity)
            ?: return Snapshot.Unknown
        val modes = display.supportedModes.toList()
        val current = display.mode
        val cachedAmlogic = AmlogicDisplayModeController.cachedProbeReport()
        val snapshot = buildSnapshot(modes, current.modeId, cachedAmlogic)
        lastAndroidSummary = buildAndroidSummary(snapshot)
        return snapshot
    }

    suspend fun detectWithVendorProbe(activity: Activity): Snapshot {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return Snapshot.Unknown
        }
        val (modes, currentModeId) = withContext(Dispatchers.Main) {
            val display = activity.window?.decorView?.display
                ?: FrameRateUtils.resolveActivityDisplay(activity)
                ?: return@withContext null
            display.supportedModes.toList() to display.mode.modeId
        } ?: return Snapshot.Unknown
        val appContext = activity.applicationContext
        val amlogicReport = withContext(Dispatchers.IO) {
            runCatching { AmlogicDisplayModeController.probe(appContext) }.getOrNull()
        }
        val snapshot = buildSnapshot(modes, currentModeId, amlogicReport)
        lastAndroidSummary = buildAndroidSummary(snapshot)
        return snapshot
    }

    private fun buildSnapshot(
        modes: List<Display.Mode>,
        currentModeId: Int,
        amlogicReport: AmlogicDisplayModeController.AmlogicProbeReport?
    ): Snapshot {
        val specs = modes.map { ModeSpec(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
        val (sameResAfr, hdPlusAfr, res) = deriveSupportDetails(specs, currentModeId)
        val amlogicAvailable = amlogicReport?.canSwitch() == true
        val amlogicSummary = amlogicReport?.let(AmlogicDisplayModeController::formatProbeReport)
        return Snapshot(
            supportsFrameRateSwitching = sameResAfr || hdPlusAfr || amlogicAvailable,
            supportsResolutionSwitching = res || (amlogicReport?.availableModes?.map { it.width to it.height }?.toSet()?.size ?: 0) >= 2,
            supportedModes = modes,
            currentModeId = currentModeId,
            apiSupported = true,
            amlogicBackendAvailable = amlogicAvailable,
            amlogicModesSummary = amlogicSummary,
            androidCrossResAfrAvailable = !sameResAfr && hdPlusAfr
        )
    }

    fun lastDiagnosticSummary(): String = buildString {
        appendLine(lastAndroidSummary ?: "android: display modes not yet probed in this session (open Playback → Video Settings to refresh)")
        append(AmlogicDisplayModeController.probeSummary())
    }

    private fun buildAndroidSummary(snapshot: Snapshot): String {
        val current = snapshot.supportedModes.firstOrNull { it.modeId == snapshot.currentModeId }
        val modesList = snapshot.supportedModes.joinToString(",") {
            "${it.modeId}:${it.physicalWidth}x${it.physicalHeight}@${"%.3f".format(it.refreshRate)}"
        }
        val currentDesc = current?.let {
            "${it.physicalWidth}x${it.physicalHeight}@${"%.3f".format(it.refreshRate)}Hz"
        } ?: "unknown"
        return "android: api=${Build.VERSION.SDK_INT} current=$currentDesc afr=${snapshot.supportsFrameRateSwitching} " +
            "crossResAfr=${snapshot.androidCrossResAfrAvailable} res=${snapshot.supportsResolutionSwitching} " +
            "modes=[$modesList]"
    }

    fun logSummary(snapshot: Snapshot) {
        if (!snapshot.apiSupported) {
            Log.i(TAG, "api=${Build.VERSION.SDK_INT} apiSupported=false (no display introspection)")
            return
        }
        val current = snapshot.supportedModes.firstOrNull { it.modeId == snapshot.currentModeId }
        val rates = snapshot.supportedModes
            .map { roundedMilliHz(it.refreshRate) / 1000f }
            .distinct()
            .sorted()
            .joinToString(",")
        val resolutions = snapshot.supportedModes
            .map { "${it.physicalWidth}x${it.physicalHeight}" }
            .distinct()
            .joinToString(",")
        val currentDesc = current?.let {
            "${it.physicalWidth}x${it.physicalHeight}@${"%.3f".format(it.refreshRate)}Hz"
        } ?: "unknown"
        Log.i(
            TAG,
            "api=${Build.VERSION.SDK_INT} current=$currentDesc modeCount=${snapshot.supportedModes.size} " +
                "rates=[$rates] resolutions=[$resolutions] " +
                "afrSupported=${snapshot.supportsFrameRateSwitching} " +
                "crossResAfr=${snapshot.androidCrossResAfrAvailable} " +
                "amlogicBackend=${snapshot.amlogicBackendAvailable} " +
                "resSupported=${snapshot.supportsResolutionSwitching}"
        )
        snapshot.amlogicModesSummary?.let { Log.i(TAG, it) }
    }

    /**
     * Pure predicate, extracted for unit testing.
     *
     * Returns Pair(supportsFrameRateSwitching, supportsResolutionSwitching).
     * Refresh rates are deduped at millihertz precision to avoid float-noise
     * false positives like 59.94f != 59.940002f.
     */
    internal fun deriveSupport(modes: List<Display.Mode>, currentModeId: Int): Pair<Boolean, Boolean> {
        val specs = modes.map { ModeSpec(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
        val (sameResAfr, hdPlusAfr, res) = deriveSupportDetails(specs, currentModeId)
        return (sameResAfr || hdPlusAfr) to res
    }

    internal fun deriveSupportDetails(modes: List<ModeSpec>, currentModeId: Int): Triple<Boolean, Boolean, Boolean> {
        if (modes.isEmpty()) return Triple(false, false, false)
        val current = modes.firstOrNull { it.modeId == currentModeId } ?: modes.first()
        val sameResModes = modes.filter {
            it.width == current.width && it.height == current.height
        }
        val sameResRates = sameResModes.map { roundedMilliHz(it.refreshRate) }.toSet()
        val hdPlusRates = modes
            .filter { min(it.width, it.height) >= 1080 }
            .map { roundedMilliHz(it.refreshRate) }
            .toSet()
        val distinctResolutions = modes.map { it.width to it.height }.toSet()
        return Triple(sameResRates.size >= 2, hdPlusRates.size >= 2, distinctResolutions.size >= 2)
    }

    private fun roundedMilliHz(refreshRate: Float): Int = (refreshRate * 1000f).roundToInt()
}
