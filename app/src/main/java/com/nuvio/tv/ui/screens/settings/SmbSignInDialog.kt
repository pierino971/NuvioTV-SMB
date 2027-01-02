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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.smb.DiscoveredSmbServer
import com.nuvio.tv.data.mediaserver.smb.SmbDiscoveredShare
import com.nuvio.tv.data.mediaserver.smb.SmbFileEntry
import com.nuvio.tv.data.mediaserver.smb.SmbFilenameParser
import com.nuvio.tv.data.mediaserver.smb.SmbFolderConfig
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.smb.normalizeSmbRelativePath
import com.nuvio.tv.data.mediaserver.tailscale.TailscaleRepository
import com.nuvio.tv.data.mediaserver.tailscale.resolveTailscalePeerIp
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
    val tailscaleState by TailscaleRepository.uiState.collectAsStateWithLifecycle()
    val onlineTailscalePeers = remember(tailscaleState.peers, tailscaleState.selfIp) {
        val selfIp = tailscaleState.selfIp?.trim().orEmpty()
        tailscaleState.peers.filter { peer ->
            peer.online &&
                peer.tailscaleIp.isNotBlank() &&
                (selfIp.isEmpty() || (
                    !peer.tailscaleIp.equals(selfIp, ignoreCase = true) &&
                        peer.allIps.none { it.equals(selfIp, ignoreCase = true) }
                    ))
        }
    }
    var step by remember { mutableStateOf(SmbSignInStep.HOST_AND_AUTH) }
    var address by remember { mutableStateOf(initialAddress) }
    var displayName by remember { mutableStateOf("") }
    var autoFilledDisplayName by remember { mutableStateOf("") }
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
    var splitHistory by remember { mutableStateOf<List<SmbFolderConfig>>(emptyList()) }
    var editingKindFolderPath by remember { mutableStateOf<String?>(null) }
    var selectedShareUrl by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        TailscaleRepository.refreshStatus()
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
                splitHistory = emptyList()
                editingKindFolderPath = null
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
        val effectiveRaw = resolveSmbAddressWithTailscalePeers(raw, tailscaleState.peers)
        val hostOnly = SmbLocation.parseHostOnly(effectiveRaw)
        if (hostOnly != null) {
            scope.launch {
                busy = true
                error = null
                try {
                    val (target, foundShares) = provider.discoverShares(
                        address = effectiveRaw,
                        username = username,
                        password = password,
                        domain = domain,
                        guest = guest
                    )
                    val cleanTargetHost = target.host.trim().removePrefix("[").removeSuffix("]")
                    val hostPart = if (':' in cleanTargetHost) "[$cleanTargetHost]" else cleanTargetHost
                    shareHostAddress = if (target.port == 445) "smb://$hostPart" else "smb://$hostPart:${target.port}"
                    shares = foundShares
                    if (foundShares.isEmpty()) {
                        val isTs = TailscaleRepository.isTailscaleHost(cleanTargetHost)
                        if (isTs) TailscaleRepository.refreshStatus()
                        val dialDetail = if (isTs) {
                            tailscaleState.lastDialError?.takeIf { it.isNotBlank() }?.let(AppDiagnostics::redactSensitive)
                        } else {
                            null
                        }
                        error = buildString {
                            append("No shares returned.")
                            if (dialDetail != null) append(" ($dialDetail)")
                            append(
                                if (isTs) {
                                    " Tip: you can also enter smb://$hostPart/<ShareName> directly."
                                } else {
                                    " Enter smb://host/share manually."
                                }
                            )
                        }
                    } else {
                        step = SmbSignInStep.SHARES
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    val cleanErrHost = hostOnly.host.trim().removePrefix("[").removeSuffix("]")
                    val isTs = TailscaleRepository.isTailscaleHost(cleanErrHost)
                    if (isTs) TailscaleRepository.refreshStatus()
                    val dialDetail = if (isTs) {
                        tailscaleState.lastDialError?.takeIf { it.isNotBlank() }?.let(AppDiagnostics::redactSensitive)
                    } else {
                        null
                    }
                    val baseMsg = err.message ?: "Failed to list SMB shares"
                    error = buildString {
                        append(baseMsg)
                        if (dialDetail != null && !baseMsg.contains(dialDetail, ignoreCase = true)) {
                            append(" — ").append(dialDetail)
                        }
                        if (isTs) {
                            val tipHost = if (':' in cleanErrHost) "[$cleanErrHost]" else cleanErrHost
                            append("\nTip: you can also enter smb://$tipHost/<ShareName> directly.")
                        }
                    }
                } finally {
                    busy = false
                }
            }
        } else {
            loadFoldersFor(effectiveRaw)
        }
    }

    fun expandSubfolders(folder: SmbFolderConfig) {
        val target = selectedShareUrl.ifBlank { resolveSmbAddressWithTailscalePeers(address.trim(), tailscaleState.peers) }
        if (target.isEmpty() || busy) return
        scope.launch {
            busy = true
            error = null
            try {
                val subEntries = provider.listSubfolders(
                    address = target,
                    username = username,
                    password = password,
                    domain = domain,
                    guest = guest,
                    relativePath = folder.path
                )
                if (subEntries.isEmpty()) {
                    error = "No subfolders found in ${folder.name}"
                } else {
                    val children = subEntries.toSmbFolderConfigs()
                    splitHistory = splitHistory + folder
                    folders = replaceFolderWithSubfolders(folders, folder.path, children)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                error = err.message ?: "Unable to list subfolders in ${folder.name}"
            } finally {
                busy = false
            }
        }
    }

    fun finishConnect() {
        val target = selectedShareUrl.ifBlank { resolveSmbAddressWithTailscalePeers(address.trim(), tailscaleState.peers) }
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
            SmbSignInStep.FOLDERS -> "Select folders, set Movies / TV Series / Mixed, or expand mixed folders into subfolders."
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
                        if (initialAddress.isBlank() && onlineTailscalePeers.isNotEmpty()) {
                            item(key = "tailscale_peers_header") {
                                Text(
                                    text = "Tailscale Peers (Online)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = NuvioTheme.colors.Secondary
                                )
                            }
                            itemsIndexed(onlineTailscalePeers, key = { idx, peer -> "ts_${idx}_${peer.tailscaleIp}" }) { _, peer ->
                                val cleanPeerIp = peer.tailscaleIp.trim().removePrefix("[").removeSuffix("]")
                                val peerHost = if (':' in cleanPeerIp) "[$cleanPeerIp]" else cleanPeerIp
                                SettingsActionRow(
                                    title = peer.displayName,
                                    subtitle = listOfNotNull(
                                        "smb://$peerHost",
                                        peer.dnsName.takeIf { it.isNotBlank() },
                                        peer.os.takeIf { it.isNotBlank() },
                                        peer.routes.takeIf { it.isNotEmpty() }?.joinToString(", ") { "route:$it" }
                                    ).joinToString(" · "),
                                    onClick = {
                                        address = "smb://$peerHost"
                                        if (displayName.isBlank() || displayName == autoFilledDisplayName) {
                                            displayName = peer.displayName
                                            autoFilledDisplayName = peer.displayName
                                        }
                                    }
                                )
                            }
                        }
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
                                        if (displayName.isBlank() || displayName == autoFilledDisplayName) {
                                            displayName = server.displayTitle
                                            autoFilledDisplayName = server.displayTitle
                                        }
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
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (splitHistory.isNotEmpty()) {
                            val parentToRestore = splitHistory.last()
                            item(key = "restore_parent_${parentToRestore.path}") {
                                SettingsActionRow(
                                    title = "Restore parent folder: ${parentToRestore.name}",
                                    subtitle = "Merge subfolders back into ${parentToRestore.path.ifBlank { "/" }}",
                                    leadingIcon = Icons.AutoMirrored.Filled.Undo,
                                    enabled = !busy,
                                    onClick = {
                                        folders = restoreSplitParent(folders, parentToRestore)
                                        splitHistory = dropRestoredSplitHistory(splitHistory, parentToRestore)
                                        error = null
                                    }
                                )
                            }
                        }
                        items(folders, key = { it.path.lowercase() }) { folder ->
                            SmbFolderConfigCard(
                                folder = folder,
                                enabled = !busy,
                                onToggleSelected = {
                                    folders = folders.map {
                                        if (it.path.equals(folder.path, ignoreCase = true)) {
                                            it.copy(selected = !it.selected)
                                        } else {
                                            it
                                        }
                                    }
                                },
                                onToggleBrowseOnly = {
                                    val nextBrowseOnly = !folder.browseOnly
                                    folders = folders.map {
                                        if (it.path.equals(folder.path, ignoreCase = true)) {
                                            it.copy(
                                                browseOnly = nextBrowseOnly,
                                                selected = if (nextBrowseOnly) false else true
                                            )
                                        } else {
                                            it
                                        }
                                    }
                                },
                                onPickKind = { editingKindFolderPath = folder.path },
                                onExpandSubfolders = { expandSubfolders(folder) }
                            )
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

    val editingKindFolder = editingKindFolderPath?.let { path ->
        folders.firstOrNull { it.path.equals(path, ignoreCase = true) }
    }
    if (editingKindFolder != null) {
        SmbMediaKindDialog(
            title = "Content Type: ${editingKindFolder.name}",
            selectedKind = editingKindFolder.kind,
            onKindSelected = { kind ->
                val targetPath = editingKindFolder.path
                folders = folders.map {
                    if (it.path.equals(targetPath, ignoreCase = true)) it.copy(kind = kind) else it
                }
                editingKindFolderPath = null
            },
            onDismiss = { editingKindFolderPath = null }
        )
    }
}

internal fun resolveSmbAddressWithTailscalePeers(
    raw: String,
    peers: List<com.nuvio.tv.data.mediaserver.tailscale.TailscalePeer>
): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || peers.isEmpty()) return trimmed
    val isUncPath = trimmed.startsWith("\\\\")
    val isUrlScheme = trimmed.startsWith("smb://", ignoreCase = true) ||
        trimmed.startsWith("cifs://", ignoreCase = true) ||
        trimmed.startsWith("smb:\\\\", ignoreCase = true) ||
        trimmed.startsWith("cifs:\\\\", ignoreCase = true) ||
        trimmed.startsWith("smb:/", ignoreCase = true) ||
        trimmed.startsWith("cifs:/", ignoreCase = true)
    val withoutScheme = when {
        trimmed.startsWith("smb://", ignoreCase = true) -> trimmed.substring(6)
        trimmed.startsWith("cifs://", ignoreCase = true) -> trimmed.substring(7)
        trimmed.startsWith("smb:\\\\", ignoreCase = true) -> trimmed.substring(6)
        trimmed.startsWith("cifs:\\\\", ignoreCase = true) -> trimmed.substring(7)
        trimmed.startsWith("smb:/", ignoreCase = true) -> trimmed.substring(5)
        trimmed.startsWith("cifs:/", ignoreCase = true) -> trimmed.substring(6)
        trimmed.startsWith("\\\\") -> trimmed.substring(2)
        trimmed.startsWith("//") -> trimmed.substring(2)
        else -> trimmed
    }.trimStart('/', '\\')
    val slashIdx = withoutScheme.indexOfFirst { it == '/' || it == '\\' }
    val authority = if (slashIdx >= 0) withoutScheme.substring(0, slashIdx) else withoutScheme
    val pathSuffix = if (slashIdx >= 0) withoutScheme.substring(slashIdx).replace('\\', '/') else ""
    val atIdx = if (isUncPath) -1 else authority.lastIndexOf('@')
    val userInfoPrefix = if (atIdx >= 0) authority.substring(0, atIdx + 1) else ""
    val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
    val portMatch = Regex(""":(\d{1,5})$""").find(hostPort)
    val rawHostOnly = if (portMatch != null && !hostPort.startsWith("[")) {
        hostPort.substring(0, portMatch.range.first)
    } else {
        hostPort
    }
    val hostOnly = if (isUrlScheme) percentDecodeHost(rawHostOnly) else rawHostOnly
    val portSuffix = if (portMatch != null && !hostPort.startsWith("[")) portMatch.value else ""
    val resolvedIp = resolveTailscalePeerIp(hostOnly, peers) ?: return trimmed
    val formattedIp = if (':' in resolvedIp) "[$resolvedIp]" else resolvedIp
    val scheme = if (trimmed.startsWith("cifs:", ignoreCase = true)) "cifs://" else "smb://"
    return "$scheme$userInfoPrefix$formattedIp$portSuffix$pathSuffix"
}

private fun percentDecodeHost(input: String): String {
    if ('%' !in input) return input
    val bytes = ByteArray(input.length * 3)
    var byteCount = 0
    var i = 0
    while (i < input.length) {
        if (input[i] == '%' && i + 2 < input.length) {
            val hi = input[i + 1].digitToIntOrNull(16)
            val lo = input[i + 2].digitToIntOrNull(16)
            if (hi != null && lo != null) {
                bytes[byteCount++] = ((hi shl 4) or lo).toByte()
                i += 3
                continue
            }
        }
        val start = i
        i++
        while (i < input.length && input[i] != '%') i++
        val encoded = input.substring(start, i).encodeToByteArray()
        encoded.copyInto(bytes, byteCount)
        byteCount += encoded.size
    }
    return bytes.copyOf(byteCount).decodeToString()
}

internal fun ServerMediaKind.smbShortLabel(): String = when (this) {
    ServerMediaKind.MOVIE -> "Movies"
    ServerMediaKind.SERIES -> "TV Series"
    ServerMediaKind.COLLECTION -> "Collections"
    ServerMediaKind.MIXED -> "Mixed"
}

internal fun ServerMediaKind.smbDisplayLabel(): String = when (this) {
    ServerMediaKind.MOVIE -> "Movies"
    ServerMediaKind.SERIES -> "TV Series"
    ServerMediaKind.COLLECTION -> "Collections"
    ServerMediaKind.MIXED -> "Mixed (Auto-detect)"
}

internal fun List<SmbFileEntry>.toSmbFolderConfigs(): List<SmbFolderConfig> = map { entry ->
    SmbFolderConfig(
        path = normalizeSmbRelativePath(entry.relativePath),
        name = entry.name,
        kind = SmbFilenameParser.inferLibraryKindFromFolderName(entry.name),
        selected = true,
        browseOnly = false
    )
}

internal fun replaceFolderWithSubfolders(
    folders: List<SmbFolderConfig>,
    targetPath: String,
    children: List<SmbFolderConfig>
): List<SmbFolderConfig> {
    if (children.isEmpty()) return folders
    val normalizedTarget = normalizeSmbRelativePath(targetPath).lowercase()
    val childKeys = children.mapTo(mutableSetOf()) { normalizeSmbRelativePath(it.path).lowercase() }
    val uniqueChildren = children.distinctBy { normalizeSmbRelativePath(it.path).lowercase() }
    return buildList {
        var inserted = false
        for (folder in folders) {
            val key = normalizeSmbRelativePath(folder.path).lowercase()
            when {
                key == normalizedTarget -> {
                    if (!inserted) {
                        addAll(uniqueChildren)
                        inserted = true
                    }
                }
                key in childKeys -> Unit
                else -> add(folder)
            }
        }
        if (!inserted) addAll(uniqueChildren)
    }
}

internal fun restoreSplitParent(
    folders: List<SmbFolderConfig>,
    parent: SmbFolderConfig
): List<SmbFolderConfig> {
    val parentKey = normalizeSmbRelativePath(parent.path).lowercase()
    if (parentKey.isEmpty()) return listOf(parent)
    val prefix = "$parentKey/"
    return buildList {
        var inserted = false
        for (folder in folders) {
            val key = normalizeSmbRelativePath(folder.path).lowercase()
            if (key == parentKey || key.startsWith(prefix)) {
                if (!inserted) {
                    add(parent)
                    inserted = true
                }
            } else {
                add(folder)
            }
        }
        if (!inserted) add(parent)
    }
}

internal fun dropRestoredSplitHistory(
    history: List<SmbFolderConfig>,
    parent: SmbFolderConfig
): List<SmbFolderConfig> {
    val parentKey = normalizeSmbRelativePath(parent.path).lowercase()
    if (parentKey.isEmpty()) return emptyList()
    val prefix = "$parentKey/"
    return history.filterNot { entry ->
        val key = normalizeSmbRelativePath(entry.path).lowercase()
        key == parentKey || key.startsWith(prefix)
    }
}

@Composable
internal fun SmbFolderConfigCard(
    folder: SmbFolderConfig,
    enabled: Boolean,
    onToggleSelected: () -> Unit,
    onToggleBrowseOnly: () -> Unit,
    onPickKind: () -> Unit,
    onExpandSubfolders: () -> Unit
) {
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
            enabled = enabled && !folder.browseOnly,
            onToggle = onToggleSelected
        )
        SettingsToggleRow(
            title = "Browse-Only (Bookshelf)",
            subtitle = "Skip scanning & TMDB; browse files directly in Library → Servers",
            checked = folder.browseOnly,
            enabled = enabled,
            onToggle = onToggleBrowseOnly
        )
        if (!folder.browseOnly) {
            SettingsActionRow(
                title = "Content Type",
                subtitle = "Choose whether this folder holds films, TV series, or both",
                value = folder.kind.smbDisplayLabel(),
                enabled = enabled,
                onClick = onPickKind
            )
        }
        SettingsActionRow(
            title = "Configure Subfolders",
            subtitle = "Replace this folder with its subfolders to set each one individually",
            leadingIcon = Icons.Default.FolderOpen,
            enabled = enabled,
            onClick = onExpandSubfolders
        )
    }
}

@Composable
internal fun SmbMediaKindDialog(
    title: String,
    selectedKind: ServerMediaKind,
    onKindSelected: (ServerMediaKind) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        SettingsPickerOption(
            value = ServerMediaKind.MOVIE,
            title = ServerMediaKind.MOVIE.smbDisplayLabel(),
            description = "Treat all videos inside this folder as films"
        ),
        SettingsPickerOption(
            value = ServerMediaKind.SERIES,
            title = ServerMediaKind.SERIES.smbDisplayLabel(),
            description = "Treat all videos inside this folder as TV series episodes"
        ),
        SettingsPickerOption(
            value = ServerMediaKind.MIXED,
            title = ServerMediaKind.MIXED.smbDisplayLabel(),
            description = "Automatically detect films and TV series by filename"
        )
    )
    SettingsSingleChoiceDialog(
        title = title,
        subtitle = "Pick the content type stored inside this folder.",
        options = options,
        selectedValue = selectedKind,
        onOptionSelected = onKindSelected,
        onDismiss = onDismiss,
        width = 500.dp,
        maxHeight = 320.dp
    )
}
