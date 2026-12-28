package com.nuvio.tv.core.device

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat

data class HdmiCecStatus(
    val enabled: Boolean?,
    val hasSecureSettingsPermission: Boolean,
    val hasRootFallback: Boolean
)

sealed interface HdmiCecToggleResult {
    data class Applied(val enabled: Boolean, val method: String) : HdmiCecToggleResult
    data class NeedsPermission(val adbGrantCommand: String, val openedSystemSettings: Boolean) : HdmiCecToggleResult
    data class Failed(val message: String) : HdmiCecToggleResult
}

object HdmiCecController {
    internal const val SETTING_HDMI_CONTROL_ENABLED = "hdmi_control_enabled"
    internal const val SETTING_AUTO_WAKEUP = "hdmi_control_auto_wakeup_enabled"
    internal const val SETTING_AUTO_DEVICE_OFF = "hdmi_control_auto_device_off_enabled"
    internal const val ACTION_HDMI_CONTROL_SETTINGS = "android.settings.HDMI_CONTROL_SETTINGS"
    private const val SU_TIMEOUT_MS = 3_000L

    fun adbGrantCommand(packageName: String): String =
        "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

    internal fun interpretSettingValue(raw: Int): Boolean? = when (raw) {
        1 -> true
        0 -> false
        else -> null
    }

    internal fun decideToggleStrategy(
        hasSecureSettingsPermission: Boolean,
        hasRootFallback: Boolean
    ): String = when {
        hasSecureSettingsPermission -> "secure_settings"
        hasRootFallback -> "root"
        else -> "needs_permission"
    }

    fun readStatus(context: Context): HdmiCecStatus {
        val raw = runCatching {
            Settings.Global.getInt(context.contentResolver, SETTING_HDMI_CONTROL_ENABLED, -1)
        }.getOrDefault(-1)
        val hasPerm = runCatching {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val hasRoot = RootShellExecutor.isSuAvailable()
        return HdmiCecStatus(
            enabled = interpretSettingValue(raw),
            hasSecureSettingsPermission = hasPerm,
            hasRootFallback = hasRoot
        )
    }

    fun setEnabled(context: Context, enable: Boolean): HdmiCecToggleResult {
        val status = readStatus(context)
        return when (decideToggleStrategy(status.hasSecureSettingsPermission, status.hasRootFallback)) {
            "secure_settings" -> {
                val intValue = if (enable) 1 else 0
                val wrote = runCatching {
                    val cr = context.contentResolver
                    val ok = Settings.Global.putInt(cr, SETTING_HDMI_CONTROL_ENABLED, intValue)
                    if (enable) {
                        runCatching { Settings.Global.putInt(cr, SETTING_AUTO_WAKEUP, 1) }
                        runCatching { Settings.Global.putInt(cr, SETTING_AUTO_DEVICE_OFF, 1) }
                    }
                    ok
                }
                wrote.fold(
                    onSuccess = { ok ->
                        if (ok) {
                            HdmiCecToggleResult.Applied(enabled = enable, method = "WRITE_SECURE_SETTINGS")
                        } else {
                            HdmiCecToggleResult.Failed("System refused HDMI-CEC setting change")
                        }
                    },
                    onFailure = { error ->
                        HdmiCecToggleResult.Failed(error.message ?: "Unable to update HDMI-CEC")
                    }
                )
            }
            "root" -> {
                val command = buildSuCommand(enable)
                val applied = RootShellExecutor.exec(command, SU_TIMEOUT_MS).succeeded
                if (applied) {
                    HdmiCecToggleResult.Applied(enabled = enable, method = "root")
                } else {
                    HdmiCecToggleResult.NeedsPermission(
                        adbGrantCommand = adbGrantCommand(context.packageName),
                        openedSystemSettings = false
                    )
                }
            }
            else -> HdmiCecToggleResult.NeedsPermission(
                adbGrantCommand = adbGrantCommand(context.packageName),
                openedSystemSettings = false
            )
        }
    }

    fun openSystemCecSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent(ACTION_HDMI_CONTROL_SETTINGS),
            Intent().setComponent(
                ComponentName("com.droidlogic.tv.settings", "com.droidlogic.tv.settings.HdmiCecActivity")
            ),
            Intent().setComponent(
                ComponentName("com.android.tv.settings", "com.android.tv.settings.device.display.HdmiCecActivity")
            ),
            Intent(Settings.ACTION_DISPLAY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching { context.startActivity(intent) }.isSuccess
            if (launched) return true
        }
        return false
    }

    internal fun buildSuCommand(enable: Boolean): String = if (enable) {
        "settings put global $SETTING_HDMI_CONTROL_ENABLED 1 && " +
            "{ settings put global $SETTING_AUTO_WAKEUP 1 || true; " +
            "settings put global $SETTING_AUTO_DEVICE_OFF 1 || true; }"
    } else {
        "settings put global $SETTING_HDMI_CONTROL_ENABLED 0"
    }
}
