@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.branding.AppBrandingLogoImportResult
import com.nuvio.tv.core.branding.AppBrandingLogoMode
import com.nuvio.tv.core.branding.AppBrandingRepository
import com.nuvio.tv.core.branding.AppBrandingStorage
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.server.AppBrandingWebServer
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.ui.components.BrandWordmark
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.account.InputField
import com.nuvio.tv.ui.theme.NuvioTheme
import java.net.ServerSocket
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

@Composable
fun AppBrandingDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by AppBrandingRepository.state.collectAsState()
    var nameInput by remember(state.customAppName) { mutableStateOf(state.customAppName.orEmpty()) }
    var logoUrlInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var webServerActive by remember { mutableStateOf(false) }
    var webServerUrl by remember { mutableStateOf<String?>(null) }
    var activeServer by remember { mutableStateOf<AppBrandingWebServer?>(null) }

    fun stopWebServer() {
        runCatching { activeServer?.stop() }
        activeServer = null
        webServerActive = false
        webServerUrl = null
    }

    DisposableEffect(Unit) {
        onDispose { stopWebServer() }
    }

    fun startWebServer() {
        stopWebServer()
        val ip = DeviceIpAddress.get(context)
        if (ip.isNullOrBlank()) {
            statusMessage = "Unable to detect LAN IP address."
            return
        }
        val port = runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(8791)
        val server = AppBrandingWebServer(
            port = port,
            onLogoUploaded = { bytes ->
                val result = runBlocking { AppBrandingRepository.importCustomLogoBytes(bytes) }
                when (result) {
                    is AppBrandingLogoImportResult.Success -> {
                        scope.launch { statusMessage = "Logo uploaded via web!" }
                        Result.success(Unit)
                    }
                    AppBrandingLogoImportResult.Cancelled -> Result.failure(IllegalStateException("Cancelled"))
                    is AppBrandingLogoImportResult.Error -> Result.failure(IllegalStateException(result.message))
                }
            },
            onNameUpdated = { name ->
                AppBrandingRepository.setCustomAppName(name)
                scope.launch {
                    nameInput = name
                    statusMessage = "App name updated via web!"
                }
            }
        )
        runCatching { server.start() }
            .onSuccess {
                activeServer = server
                webServerUrl = "http://$ip:$port/"
                webServerActive = true
                statusMessage = "Scan the QR code from your phone or PC."
            }
            .onFailure { err ->
                statusMessage = "Web upload server failed: ${err.message}"
            }
    }

    val qrBitmap = remember(webServerUrl) {
        webServerUrl?.let { url -> runCatching { QrCodeGenerator.generate(url, size = 300) }.getOrNull() }
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = "App Branding",
        subtitle = "Customize the app name and starting logo locally on this device.",
        width = 760.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 390.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(NuvioTheme.colors.Background, RoundedCornerShape(10.dp))
                        .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Preview:",
                        style = MaterialTheme.typography.labelMedium,
                        color = NuvioTheme.colors.TextSecondary
                    )
                    BrandWordmark(modifier = Modifier.heightIn(max = 36.dp))
                }

                Text("Custom App Name", style = MaterialTheme.typography.labelMedium, color = NuvioTheme.colors.TextSecondary)
                InputField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    placeholder = "Leave blank for Nuvio",
                    imeAction = ImeAction.Done,
                    modifier = Modifier.fillMaxWidth()
                )
                SettingsActionRow(
                    title = "Save App Name",
                    subtitle = null,
                    onClick = {
                        AppBrandingRepository.setCustomAppName(nameInput)
                        statusMessage = "Saved app name: ${AppBrandingRepository.effectiveAppName()}"
                    }
                )

                Text("Logo URL (http/https)", style = MaterialTheme.typography.labelMedium, color = NuvioTheme.colors.TextSecondary)
                InputField(
                    value = logoUrlInput,
                    onValueChange = { logoUrlInput = it },
                    placeholder = "https://example.com/logo.png",
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                    modifier = Modifier.fillMaxWidth()
                )
                SettingsActionRow(
                    title = if (busy) "Downloading…" else "Download Logo from URL",
                    subtitle = null,
                    enabled = !busy && logoUrlInput.isNotBlank(),
                    onClick = {
                        scope.launch {
                            busy = true
                            when (val res = AppBrandingRepository.importCustomLogoFromUrl(logoUrlInput)) {
                                is AppBrandingLogoImportResult.Success -> {
                                    logoUrlInput = ""
                                    statusMessage = "Custom logo imported!"
                                }
                                AppBrandingLogoImportResult.Cancelled -> Unit
                                is AppBrandingLogoImportResult.Error -> statusMessage = res.message
                            }
                            busy = false
                        }
                    }
                )

                SettingsActionRow(
                    title = "Logo Display Mode",
                    subtitle = "Cycle between Auto, Custom Image, Text Wordmark, and Default Logo",
                    value = state.logoMode.name,
                    onClick = {
                        val modes = AppBrandingLogoMode.entries
                        val next = modes[(modes.indexOf(state.logoMode) + 1) % modes.size]
                        AppBrandingRepository.setLogoMode(next)
                    }
                )

                if (AppBrandingStorage.supportsSystemImagePicker) {
                    SettingsActionRow(
                        title = "Pick Logo Image (SAF)",
                        subtitle = "Choose a local image file if a picker is installed",
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                when (val res = AppBrandingRepository.importCustomLogoFromPicker()) {
                                    is AppBrandingLogoImportResult.Success -> statusMessage = "Custom logo imported!"
                                    AppBrandingLogoImportResult.Cancelled -> Unit
                                    is AppBrandingLogoImportResult.Error -> statusMessage = res.message
                                }
                                busy = false
                            }
                        }
                    )
                }

                SettingsActionRow(
                    title = if (webServerActive) "Stop QR Web Upload" else "Upload Name & Logo via Phone QR",
                    subtitle = webServerUrl ?: "Starts a temporary LAN web server",
                    onClick = { if (webServerActive) stopWebServer() else startWebServer() }
                )

                if (webServerActive && qrBitmap != null && webServerUrl != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(NuvioTheme.colors.Background, RoundedCornerShape(10.dp))
                            .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "Branding upload QR",
                            modifier = Modifier.size(140.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Open on Phone or PC", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = NuvioTheme.colors.TextPrimary)
                            Text(webServerUrl.orEmpty(), style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.Secondary)
                        }
                    }
                }
            }
        }

        statusMessage?.let { msg ->
            Text(text = msg, style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.Secondary)
        }

        SettingsDialogActionRow {
            SettingsDialogActionButton(
                text = "Reset Defaults",
                enabled = !busy,
                onClick = {
                    AppBrandingRepository.resetToDefault()
                    nameInput = ""
                    logoUrlInput = ""
                    statusMessage = "Reset to default Nuvio branding."
                }
            )
            SettingsDialogActionButton(text = "Close", primary = true, onClick = onDismiss)
        }
    }
}
