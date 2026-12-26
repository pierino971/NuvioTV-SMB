@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.smb.DiscoveredSmbServer
import com.nuvio.tv.data.mediaserver.smb.SmbDiscoveredShare
import com.nuvio.tv.data.mediaserver.smb.SmbFolderConfig
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.account.InputField
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class SmbSignInStep {
    HOST_AND_AUTH,
    SHARES,
    FOLDERS
}

@Composable
internal fun SmbSignInDialog(
    provider: SmbProvider,
    viewModel: MediaServersViewModel,
    initialAddress: String = "",
    initialUsername: String = "",
    onConnected: (ServerConnection) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(SmbSignInStep.HOST_AND_AUTH) }
    var address by remember { mutableStateOf(initialAddress) }
    var displayName by remember { mutableStateOf("") }
    var username by remember { mutableStateOf(initialUsername) }
    var password by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var guest by remember { mutableStateOf(initialUsername.isBlank()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    var discoveredServers by remember { mutableStateOf<List<DiscoveredSmbServer>>(emptyList()) }
    var discoveringLan by remember { mutableStateOf(false) }
    var shares by remember { mutableStateOf<List<SmbDiscoveredShare>>(emptyList()) }
    var shareHostAddress by remember { mutableStateOf("") }
    var folders by remember { mutableStateOf<List<SmbFolderConfig>>(emptyList()) }
    var selectedShareUrl by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        if (provider.supportsNetworkDiscovery && initialAddress.isBlank()) {
            discoveringLan = true
            try {
                provider.discoverNetworkServers(4_500L).collect { found ->
                    discoveredServers = found
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // LAN discovery is best-effort; manual entry remains available.
            } finally {
                discoveringLan = false
            }
        }
    }

    fun loadFoldersFor(targetAddress: String) {
        scope.launch {
            busy = true
            error = null
            try {
                val (location, foundFolders) = provider.discoverFolders(
                    address = targetAddress,
                    username = username,
                    password = password,
                    domain = domain,
                    guest = guest
                )
                selectedShareUrl = location.canonicalUrl
                folders = foundFolders
                step = SmbSignInStep.FOLDERS
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                error = err.message ?: "Unable to read SMB folders"
            } finally {
                busy = false
            }
        }
    }

    fun proceedFromHost() {
        val raw = address.trim()
        if (raw.isEmpty()) {
            error = "Enter an SMB host or smb://server/share address"
            return
        }
        val hostOnly = SmbLocation.parseHostOnly(raw)
        if (hostOnly != null) {
            scope.launch {
                busy = true
                error = null
                try {
                    val (target, foundShares) = provider.discoverShares(
                        address = raw,
                        username = username,
                        password = password,
                        domain = domain,
                        guest = guest
                    )
                    shareHostAddress = if (target.port == 445) "smb://${target.host}" else "smb://${target.host}:${target.port}"
                    shares = foundShares
                    if (foundShares.isEmpty()) {
                        error = "No shares returned. Enter smb://host/share manually."
                    } else {
                        step = SmbSignInStep.SHARES
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    error = err.message ?: "Failed to list SMB shares"
                } finally {
                    busy = false
                }
            }
        } else {
            loadFoldersFor(raw)
        }
    }

    fun finishConnect() {
        val target = selectedShareUrl.ifBlank { address.trim() }
        if (target.isEmpty()) return
        scope.launch {
            busy = true
            error = null
            try {
                val connection = viewModel.connectSmb(
                    provider = provider,
                    address = target,
                    username = username,
                    password = password,
                    domain = domain,
                    guest = guest,
                    displayName = displayName,
                    customFolders = folders
                )
                password = ""
                onConnected(connection)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                error = err.message ?: "SMB sign-in failed"
            } finally {
                busy = false
            }
        }
    }

    NuvioDialog(
        onDismiss = { if (!busy) onDismiss() },
        title = when (step) {
            SmbSignInStep.HOST_AND_AUTH -> "Add SMB Server"
            SmbSignInStep.SHARES -> "Select SMB Share"
            SmbSignInStep.FOLDERS -> "Configure SMB Folders"
        },
        subtitle = when (step) {
            SmbSignInStep.HOST_AND_AUTH -> "Discover a NAS on your LAN or enter smb://host/share (or Tailscale 100.x.y.z)."
            SmbSignInStep.SHARES -> shareHostAddress
            SmbSignInStep.FOLDERS -> "Select folders to index or mark them Browse-Only (Bookshelf)."
        },
        width = 740.dp
    ) {
        when (step) {
            SmbSignInStep.HOST_AND_AUTH -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                ) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (discoveringLan || discoveredServers.isNotEmpty()) {
                            item(key = "lan_header") {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = if (discoveringLan) "Scanning local network…" else "Discovered LAN Servers",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = NuvioTheme.colors.Secondary
                                    )
                                    if (discoveringLan) LoadingIndicator()
                                }
                            }
                            items(discoveredServers, key = { "${it.host}:${it.port}" }) { server ->
                                SettingsActionRow(
                                    title = server.displayTitle,
                                    subtitle = "smb://${server.host}${if (server.port != 445) ":${server.port}" else ""}",
                                    onClick = {
                                        address = "smb://${server.host}${if (server.port != 445) ":${server.port}" else ""}"
                                        if (displayName.isBlank()) displayName = server.displayTitle
                                    }
                                )
                            }
                        }
                        item(key = "smb_address") {
                            InputField(
                                value = address,
                                onValueChange = { address = it },
                                placeholder = "smb://192.168.1.10/Media or 192.168.1.10",
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item(key = "smb_name") {
                            InputField(
                                value = displayName,
                                onValueChange = { displayName = it },
                                placeholder = "Display name (optional)",
                                imeAction = ImeAction.Next,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item(key = "smb_guest") {
                            SettingsToggleRow(
                                title = "Guest / Anonymous",
                                subtitle = "Turn off if your NAS requires username and password",
                                checked = guest,
                                onToggle = { guest = !guest }
                            )
                        }
                        if (!guest) {
                            item(key = "smb_user") {
                                InputField(
                                    value = username,
                                    onValueChange = { username = it },
                                    placeholder = "Username",
                                    imeAction = ImeAction.Next,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            item(key = "smb_pass") {
                                InputField(
                                    value = password,
                                    onValueChange = { password = it },
                                    placeholder = "Password",
                                    keyboardType = KeyboardType.Password,
                                    isPassword = true,
                                    imeAction = ImeAction.Next,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            item(key = "smb_domain") {
                                InputField(
                                    value = domain,
                                    onValueChange = { domain = it },
                                    placeholder = "Domain / Workgroup (optional)",
                                    imeAction = ImeAction.Done,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }

            SmbSignInStep.SHARES -> {
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(shares, key = { it.name }) { share ->
                            SettingsActionRow(
                                title = share.name,
                                subtitle = share.comment.ifBlank { "SMB Share" },
                                onClick = { loadFoldersFor("$shareHostAddress/${share.name}") }
                            )
                        }
                    }
                }
            }

            SmbSignInStep.FOLDERS -> {
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(folders.indices.toList(), key = { folders[it].path }) { idx ->
                            val folder = folders[idx]
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(NuvioTheme.colors.Background, RoundedCornerShape(10.dp))
                                    .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(10.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "${folder.name} (${folder.path.ifBlank { "/" }})",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = NuvioTheme.colors.TextPrimary
                                )
                                SettingsToggleRow(
                                    title = "Include in Index",
                                    subtitle = if (folder.browseOnly) "Disabled because folder is Browse-Only" else "Scan files & fetch TMDB metadata",
                                    checked = folder.selected && !folder.browseOnly,
                                    enabled = !folder.browseOnly,
                                    onToggle = {
                                        folders = folders.toMutableList().also {
                                            it[idx] = folder.copy(selected = !folder.selected)
                                        }
                                    }
                                )
                                SettingsToggleRow(
                                    title = "Browse-Only (Bookshelf)",
                                    subtitle = "Skip scanning & TMDB; browse files directly in Library → Servers",
                                    checked = folder.browseOnly,
                                    onToggle = {
                                        val nextBrowseOnly = !folder.browseOnly
                                        folders = folders.toMutableList().also {
                                            it[idx] = folder.copy(
                                                browseOnly = nextBrowseOnly,
                                                selected = if (nextBrowseOnly) false else true
                                            )
                                        }
                                    }
                                )
                                SettingsActionRow(
                                    title = "Media Kind",
                                    subtitle = null,
                                    value = folder.kind.name,
                                    onClick = {
                                        val nextKind = when (folder.kind) {
                                            ServerMediaKind.MIXED -> ServerMediaKind.MOVIE
                                            ServerMediaKind.MOVIE -> ServerMediaKind.SERIES
                                            else -> ServerMediaKind.MIXED
                                        }
                                        folders = folders.toMutableList().also {
                                            it[idx] = folder.copy(kind = nextKind)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        error?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.Error
            )
        }

        SettingsDialogActionRow {
            SettingsDialogActionButton(
                text = if (step == SmbSignInStep.HOST_AND_AUTH) "Cancel" else "Back",
                enabled = !busy,
                onClick = {
                    when (step) {
                        SmbSignInStep.HOST_AND_AUTH -> onDismiss()
                        SmbSignInStep.SHARES -> step = SmbSignInStep.HOST_AND_AUTH
                        SmbSignInStep.FOLDERS -> step = if (shares.isNotEmpty()) SmbSignInStep.SHARES else SmbSignInStep.HOST_AND_AUTH
                    }
                }
            )
            when (step) {
                SmbSignInStep.HOST_AND_AUTH -> SettingsDialogActionButton(
                    text = if (busy) "Connecting…" else "Next",
                    enabled = !busy && address.isNotBlank(),
                    primary = true,
                    onClick = ::proceedFromHost
                )
                SmbSignInStep.SHARES -> SettingsDialogActionButton(
                    text = if (busy) "Scanning…" else "Refresh Shares",
                    enabled = !busy && address.isNotBlank(),
                    primary = true,
                    onClick = ::proceedFromHost
                )
                SmbSignInStep.FOLDERS -> SettingsDialogActionButton(
                    text = if (busy) "Saving…" else "Save & Connect",
                    enabled = !busy,
                    primary = true,
                    onClick = ::finishConnect
                )
            }
        }
    }
}
