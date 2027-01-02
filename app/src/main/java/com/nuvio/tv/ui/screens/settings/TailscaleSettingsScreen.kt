@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.data.mediaserver.tailscale.TailscaleConnectionState
import com.nuvio.tv.data.mediaserver.tailscale.TailscaleRepository
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.account.InputField
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.launch

@Composable
fun TailscaleSettingsScreen(
    onBackPress: () -> Unit
) {
    BackHandler { onBackPress() }
    SettingsStandaloneScaffold(
        title = "Tailscale Network",
        subtitle = "Connect directly to remote SMB servers over your Tailnet (lazy-loaded, 0 MB RAM when off)."
    ) {
        TailscaleSettingsContent()
    }
}

@Composable
fun TailscaleSettingsContent() {
    val state by TailscaleRepository.uiState.collectAsState()
    val scope = rememberCoroutineScope()
    var showAuthKeyDialog by remember { mutableStateOf(false) }
    var authKeyInput by remember { mutableStateOf("") }
    var showLogsDialog by remember { mutableStateOf(false) }
    var probeStatusByPeer by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var probingPeerKey by remember { mutableStateOf<String?>(null) }

    val qrBitmap = remember(state.authUrl) {
        state.authUrl?.takeIf { it.isNotBlank() }?.let { url ->
            runCatching { QrCodeGenerator.generate(url, size = 360) }.getOrNull()
        }
    }

    SettingsGroupCard(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = NuvioTheme.spacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "ts_status") {
                val statusText = buildString {
                    append(state.state.name)
                    state.selfIp?.let { append(" · ").append(it) }
                    state.tailnetName?.let { append(" · ").append(it) }
                }
                SettingsActionRow(
                    title = "Status",
                    subtitle = state.errorMessage ?: if (!state.isSupported) "Native bridge not bundled" else statusText,
                    value = if (state.state == TailscaleConnectionState.CONNECTED) "Connected" else state.state.name,
                    enabled = false,
                    onClick = {}
                )
            }

            item(key = "ts_toggle") {
                val active = state.state == TailscaleConnectionState.CONNECTED ||
                    state.state == TailscaleConnectionState.STARTING ||
                    state.state == TailscaleConnectionState.NEEDS_LOGIN
                SettingsToggleRow(
                    title = "Enable Built-In Tailscale",
                    subtitle = "Starts the Go tsnet userspace bridge on demand",
                    checked = active,
                    enabled = state.isSupported,
                    onToggle = {
                        scope.launch {
                            if (active) TailscaleRepository.disconnect() else TailscaleRepository.connect()
                        }
                    }
                )
            }

            item(key = "ts_auth_key") {
                SettingsActionRow(
                    title = "Connect with Auth Key",
                    subtitle = "Use a reusable or ephemeral tskey-auth-... key",
                    enabled = state.isSupported,
                    onClick = { showAuthKeyDialog = true }
                )
            }

            if (qrBitmap != null && !state.authUrl.isNullOrBlank()) {
                item(key = "ts_qr") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(NuvioTheme.colors.Background, RoundedCornerShape(12.dp))
                            .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(12.dp))
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "Tailscale login QR",
                            modifier = Modifier.size(160.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Scan to Authenticate",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = NuvioTheme.colors.TextPrimary
                            )
                            Text(
                                text = state.authUrl.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = NuvioTheme.colors.Secondary
                            )
                        }
                    }
                }
            }

            if (state.state != TailscaleConnectionState.STOPPED && state.state != TailscaleConnectionState.UNAVAILABLE) {
                item(key = "ts_disconnect") {
                    SettingsActionRow(
                        title = "Disconnect",
                        subtitle = "Stop the Tailscale bridge and free native memory",
                        onClick = { scope.launch { TailscaleRepository.disconnect() } }
                    )
                }
            }

            item(key = "ts_logs") {
                val redactedDialError = state.lastDialError?.let(AppDiagnostics::redactSensitive)
                SettingsActionRow(
                    title = "View Tailscale Logs",
                    subtitle = redactedDialError ?: "Inspect recent bridge connection logs (${state.recentLogs.size})",
                    onClick = {
                        TailscaleRepository.refreshStatus()
                        showLogsDialog = true
                    }
                )
            }

            if (state.peers.isNotEmpty()) {
                item(key = "ts_peers_header") {
                    ServerSectionLabel("Tailnet Peers (${state.peers.size}) — select online peer to test SMB (445)")
                }
                itemsIndexed(
                    items = state.peers,
                    key = { idx, peer -> "${idx}_${peer.tailscaleIp}_${peer.dnsName}" }
                ) { _, peer ->
                    val peerKey = peer.tailscaleIp.ifBlank { peer.dnsName.ifBlank { peer.hostName } }
                    val isProbing = probingPeerKey == peerKey
                    val probeNote = probeStatusByPeer[peerKey]
                    val subtitleParts = buildList {
                        add(peerKey)
                        add(if (peer.online) "Online" else "Offline")
                        if (peer.routes.isNotEmpty()) add("routes: ${peer.routes.joinToString(", ")}")
                        if (probeNote != null) add(probeNote)
                    }
                    SettingsActionRow(
                        title = peer.displayName,
                        subtitle = subtitleParts.joinToString(" · "),
                        value = when {
                            isProbing -> "Testing…"
                            peer.online -> "Test SMB"
                            else -> "○"
                        },
                        enabled = peer.online && !isProbing,
                        onClick = {
                            probingPeerKey = peerKey
                            scope.launch {
                                val res = TailscaleRepository.probePeer(peerKey, 445)
                                val summary = if (res.ok) {
                                    "SMB port 445 reachable (${res.latencyMs}ms)"
                                } else {
                                    val detail = res.error?.takeIf { it.isNotBlank() }?.let(AppDiagnostics::redactSensitive) ?: "unreachable"
                                    "SMB 445 failed: $detail"
                                }
                                probeStatusByPeer = probeStatusByPeer + (peerKey to summary)
                                probingPeerKey = null
                            }
                        }
                    )
                }
            }
        }
    }

    if (showLogsDialog) {
        val redactedDialError = state.lastDialError?.let(AppDiagnostics::redactSensitive)
        NuvioDialog(
            onDismiss = { showLogsDialog = false },
            title = "Tailscale Logs",
            subtitle = redactedDialError?.let { "Last dial error: $it" } ?: "State: ${state.state.name}",
            width = 760.dp
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .background(NuvioTheme.colors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(10.dp))
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                val logText = if (state.recentLogs.isEmpty()) {
                    "No Tailscale logs recorded yet."
                } else {
                    state.recentLogs.joinToString("\n", transform = AppDiagnostics::redactSensitive)
                }
                Text(
                    text = logText,
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary
                )
            }
            SettingsDialogActionRow {
                SettingsDialogActionButton(text = "Refresh", onClick = { TailscaleRepository.refreshStatus() })
                SettingsDialogActionButton(text = "Close", primary = true, onClick = { showLogsDialog = false })
            }
        }
    }

    if (showAuthKeyDialog) {
        NuvioDialog(
            onDismiss = { showAuthKeyDialog = false },
            title = "Tailscale Auth Key",
            subtitle = "Paste your tskey-auth-... token to sign in headlessly.",
            width = 640.dp
        ) {
            InputField(
                value = authKeyInput,
                onValueChange = { authKeyInput = it },
                placeholder = "tskey-auth-...",
                keyboardType = KeyboardType.Password,
                isPassword = true,
                imeAction = ImeAction.Done,
                modifier = Modifier.fillMaxWidth()
            )
            SettingsDialogActionRow {
                SettingsDialogActionButton(text = "Cancel", onClick = { showAuthKeyDialog = false })
                SettingsDialogActionButton(
                    text = "Connect",
                    primary = true,
                    enabled = authKeyInput.isNotBlank(),
                    onClick = {
                        val key = authKeyInput.trim()
                        showAuthKeyDialog = false
                        authKeyInput = ""
                        scope.launch { TailscaleRepository.connect(key) }
                    }
                )
            }
        }
    }
}
