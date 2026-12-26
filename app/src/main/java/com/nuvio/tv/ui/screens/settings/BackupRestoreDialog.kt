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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.server.BackupTransferWebServer
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.data.backup.BackupExportOptions
import com.nuvio.tv.data.backup.BackupFilePlatform
import com.nuvio.tv.data.backup.BackupFileResult
import com.nuvio.tv.data.backup.BackupImportMode
import com.nuvio.tv.data.backup.LocalBackupFileEntry
import com.nuvio.tv.data.backup.NuvioBackupAddonEntry
import com.nuvio.tv.data.backup.NuvioBackupCodec
import com.nuvio.tv.data.backup.NuvioBackupLibraryItem
import com.nuvio.tv.data.backup.NuvioBackupService
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.formatHumanReadableBytes
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun BackupRestoreDialog(
    profileId: Int,
    serverRepository: ServerRepository,
    libraryItemsProvider: () -> List<NuvioBackupLibraryItem>,
    onImportLibrary: (items: List<NuvioBackupLibraryItem>, replace: Boolean, profileId: Int) -> Int,
    addonsProvider: () -> List<NuvioBackupAddonEntry>,
    onImportAddons: (profileId: Int, addons: List<NuvioBackupAddonEntry>) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var includeCredentials by remember { mutableStateOf(false) }
    var replaceMode by remember { mutableStateOf(false) }
    var localBackups by remember { mutableStateOf<List<LocalBackupFileEntry>>(emptyList()) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var webServerActive by remember { mutableStateOf(false) }
    var webServerUrl by remember { mutableStateOf<String?>(null) }
    var activeServer by remember { mutableStateOf<BackupTransferWebServer?>(null) }

    suspend fun refreshLocalList() {
        localBackups = BackupFilePlatform.listLocalBackups()
    }

    LaunchedEffect(Unit) { refreshLocalList() }

    fun buildExportJson(withCredentials: Boolean): Pair<String, String> {
        val payload = NuvioBackupService.buildExportPayload(
            options = BackupExportOptions(
                includeLibrary = true,
                includeFavorites = true,
                includeServers = true,
                includeCredentials = withCredentials,
                includeAddons = true
            ),
            profileId = profileId,
            libraryItemsProvider = { libraryItemsProvider() },
            connectionsProvider = { serverRepository.uiState.value.connections },
            tokenProvider = { serverRepository.tokenFor(it) },
            addonsProvider = { addonsProvider() }
        )
        return NuvioBackupService.suggestedFileName() to NuvioBackupCodec.encode(payload)
    }

    fun applyImportJson(rawJson: String, replace: Boolean): Result<String> {
        val payload = NuvioBackupCodec.decode(rawJson)
            ?: return Result.failure(IllegalArgumentException("Invalid or unsupported backup JSON (expected v1)."))
        val summary = NuvioBackupService.applyImportPayload(
            payload = payload,
            mode = if (replace) BackupImportMode.REPLACE else BackupImportMode.MERGE,
            profileId = profileId,
            connectionsProvider = { serverRepository.uiState.value.connections },
            tokenProvider = { serverRepository.tokenFor(it) },
            storeServer = { conn, token -> serverRepository.store(conn, token) },
            removeServer = { id -> serverRepository.remove(id) },
            importLibrary = onImportLibrary,
            existingAddonsProvider = { addonsProvider() },
            applyAddons = onImportAddons
        )
        return Result.success(
            "Imported ${summary.libraryImported} library, ${summary.favoritesImported} favorites, ${summary.serversImported} servers, ${summary.addonsImported} addons."
        )
    }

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
        val port = runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(8792)
        val server = BackupTransferWebServer(
            exportJsonProvider = ::buildExportJson,
            onImportJson = { jsonText, replace ->
                val result = applyImportJson(jsonText, replace)
                val msg = result.getOrElse { it.message ?: "Import failed" }
                scope.launch { statusMessage = msg }
                result
            },
            port = port
        )
        runCatching { server.start() }
            .onSuccess {
                activeServer = server
                webServerUrl = "http://$ip:$port/"
                webServerActive = true
                statusMessage = "Scan the QR code to download or upload a JSON backup."
            }
            .onFailure { err -> statusMessage = "Failed to start QR transfer server: ${err.message}" }
    }

    val qrBitmap = remember(webServerUrl) {
        webServerUrl?.let { url -> runCatching { QrCodeGenerator.generate(url, size = 300) }.getOrNull() }
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = "Backup & Restore (v1)",
        subtitle = "Compatible with NuvioTV, NuvioMobile, and NuvioDesktop. Folder: ${BackupFilePlatform.localBackupDirectoryPath()}",
        width = 780.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 390.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow(
                    title = "Include Server Credentials",
                    subtitle = "Export SMB passwords and server tokens inside the JSON backup",
                    checked = includeCredentials,
                    onToggle = { includeCredentials = !includeCredentials }
                )
                SettingsToggleRow(
                    title = "Replace Existing Data on Import",
                    subtitle = if (replaceMode) "Replace mode: overwrites existing lists" else "Merge mode: keeps existing items and remaps IDs",
                    checked = replaceMode,
                    onToggle = { replaceMode = !replaceMode }
                )

                SettingsActionRow(
                    title = if (busy) "Exporting…" else "Export to Local Folder",
                    subtitle = BackupFilePlatform.localBackupDirectoryPath(),
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            val (fileName, json) = withContext(Dispatchers.IO) { buildExportJson(includeCredentials) }
                            when (val result = BackupFilePlatform.exportToLocalFolder(fileName, json)) {
                                is BackupFileResult.Success -> {
                                    statusMessage = "Exported: ${result.displayPath}"
                                    refreshLocalList()
                                }
                                BackupFileResult.Cancelled -> Unit
                                is BackupFileResult.Error -> statusMessage = result.message
                            }
                            busy = false
                        }
                    }
                )

                if (BackupFilePlatform.supportsSystemFilePicker) {
                    SettingsActionRow(
                        title = "Export / Save via File Picker (SAF)",
                        subtitle = null,
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                val (fileName, json) = withContext(Dispatchers.IO) { buildExportJson(includeCredentials) }
                                when (val result = BackupFilePlatform.exportWithFilePicker(fileName, json)) {
                                    is BackupFileResult.Success -> statusMessage = "Saved: ${result.displayPath}"
                                    BackupFileResult.Cancelled -> Unit
                                    is BackupFileResult.Error -> statusMessage = result.message
                                }
                                busy = false
                            }
                        }
                    )
                    SettingsActionRow(
                        title = "Import via File Picker (SAF)",
                        subtitle = null,
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                when (val result = BackupFilePlatform.importWithFilePicker()) {
                                    is BackupFileResult.Success -> {
                                        val content = result.content.orEmpty()
                                        statusMessage = withContext(Dispatchers.IO) {
                                            applyImportJson(content, replaceMode)
                                        }.getOrElse { it.message ?: "Import failed" }
                                    }
                                    BackupFileResult.Cancelled -> Unit
                                    is BackupFileResult.Error -> statusMessage = result.message
                                }
                                busy = false
                            }
                        }
                    )
                }

                SettingsActionRow(
                    title = if (webServerActive) "Stop QR Transfer Web Server" else "Transfer via Phone / PC QR Code",
                    subtitle = webServerUrl ?: "Download or upload .json backups from a browser on your LAN",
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
                            contentDescription = "Backup transfer QR",
                            modifier = Modifier.size(140.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Open on Phone or PC", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = NuvioTheme.colors.TextPrimary)
                            Text(webServerUrl.orEmpty(), style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.Secondary)
                        }
                    }
                }

                if (localBackups.isNotEmpty()) {
                    ServerSectionLabel("Local Backups (Select to Import)")
                    localBackups.forEach { entry ->
                        SettingsActionRow(
                            title = entry.name,
                            subtitle = formatHumanReadableBytes(entry.sizeBytes),
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    when (val read = BackupFilePlatform.readLocalBackup(entry.path)) {
                                        is BackupFileResult.Success -> {
                                            statusMessage = withContext(Dispatchers.IO) {
                                                applyImportJson(read.content.orEmpty(), replaceMode)
                                            }.getOrElse { it.message ?: "Import failed" }
                                        }
                                        BackupFileResult.Cancelled -> Unit
                                        is BackupFileResult.Error -> statusMessage = read.message
                                    }
                                    busy = false
                                }
                            }
                        )
                    }
                }
            }
        }

        statusMessage?.let { msg ->
            Text(text = msg, style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.Secondary)
        }

        SettingsDialogActionRow {
            SettingsDialogActionButton(text = "Refresh List", onClick = { scope.launch { refreshLocalList() } })
            SettingsDialogActionButton(text = "Close", primary = true, onClick = onDismiss)
        }
    }
}
