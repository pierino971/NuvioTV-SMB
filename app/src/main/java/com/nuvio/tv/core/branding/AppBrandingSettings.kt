package com.nuvio.tv.core.branding

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.Serializable

const val DEFAULT_APP_BRAND_NAME = "Nuvio"
const val MAX_CUSTOM_APP_NAME_LENGTH = 48

@Serializable
enum class AppBrandingLogoMode {
    AUTO,
    TEXT_WORDMARK,
    CUSTOM_IMAGE,
    DEFAULT_LOGO
}

enum class EffectiveBrandWordmarkMode {
    CUSTOM_IMAGE,
    TEXT_WORDMARK,
    DEFAULT_LOGO
}

@Serializable
data class AppBrandingState(
    val customAppName: String? = null,
    val customLogoPath: String? = null,
    val logoMode: AppBrandingLogoMode = AppBrandingLogoMode.AUTO,
    val logoVersion: Long = 0L
) {
    val effectiveAppName: String
        get() = customAppName?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_APP_BRAND_NAME

    val hasCustomName: Boolean
        get() = !customAppName.isNullOrBlank() &&
            !customAppName.trim().equals(DEFAULT_APP_BRAND_NAME, ignoreCase = false)

    val hasCustomLogo: Boolean
        get() = !customLogoPath.isNullOrBlank()
}

sealed interface AppBrandingLogoImportResult {
    data class Success(val savedPath: String) : AppBrandingLogoImportResult
    data object Cancelled : AppBrandingLogoImportResult
    data class Error(val message: String) : AppBrandingLogoImportResult
}

fun resolveEffectiveWordmarkMode(
    state: AppBrandingState,
    customLogoAvailable: Boolean = state.hasCustomLogo
): EffectiveBrandWordmarkMode = when (state.logoMode) {
    AppBrandingLogoMode.DEFAULT_LOGO -> EffectiveBrandWordmarkMode.DEFAULT_LOGO
    AppBrandingLogoMode.TEXT_WORDMARK -> EffectiveBrandWordmarkMode.TEXT_WORDMARK
    AppBrandingLogoMode.CUSTOM_IMAGE -> when {
        customLogoAvailable -> EffectiveBrandWordmarkMode.CUSTOM_IMAGE
        state.hasCustomName -> EffectiveBrandWordmarkMode.TEXT_WORDMARK
        else -> EffectiveBrandWordmarkMode.DEFAULT_LOGO
    }
    AppBrandingLogoMode.AUTO -> when {
        customLogoAvailable -> EffectiveBrandWordmarkMode.CUSTOM_IMAGE
        state.hasCustomName -> EffectiveBrandWordmarkMode.TEXT_WORDMARK
        else -> EffectiveBrandWordmarkMode.DEFAULT_LOGO
    }
}

private val BRAND_WORD_BOUNDARY_REGEX = Regex("""\bNuvio\b""")

fun String.applyAppBranding(appName: String = AppBrandingRepository.effectiveAppName()): String {
    val trimmed = appName.trim()
    if (trimmed.isEmpty() || trimmed == DEFAULT_APP_BRAND_NAME) return this
    if ("Nuvio" !in this) return this
    return BRAND_WORD_BOUNDARY_REGEX.replace(this, Regex.escapeReplacement(trimmed))
}

fun String.escapeBrandingHtml(): String =
    replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

@Composable
fun rememberAppBrandingState(): AppBrandingState {
    val state by remember {
        AppBrandingRepository.ensureLoaded()
        AppBrandingRepository.state
    }.collectAsStateWithLifecycle()
    return state
}

@Composable
fun rememberAppDisplayName(): String = rememberAppBrandingState().effectiveAppName

@Composable
fun brandedStringResource(@StringRes id: Int): String {
    val appName = rememberAppDisplayName()
    return stringResource(id).applyAppBranding(appName)
}

@Composable
fun brandedStringResource(@StringRes id: Int, vararg formatArgs: Any): String {
    val appName = rememberAppDisplayName()
    return stringResource(id, *formatArgs).applyAppBranding(appName)
}
