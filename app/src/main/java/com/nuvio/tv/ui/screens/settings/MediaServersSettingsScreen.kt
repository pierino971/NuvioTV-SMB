@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.annotation.RawRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.plex.PlexProvider
import com.nuvio.tv.data.mediaserver.silo.SiloProvider
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.tailscale.TailscaleRepository
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
internal fun MediaServersSettingsContent(
    initialFocusRequester: FocusRequester?,
    onOpenServer: (String) -> Unit,
    onOpenTailscale: () -> Unit = {},
    viewModel: MediaServersViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val tailscaleState by TailscaleRepository.uiState.collectAsStateWithLifecycle()
    var signIn by remember { mutableStateOf<ServerSignInRequest?>(null) }
    val connections = uiState.connections
    val focusModifier = initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SettingsDetailHeader(
            title = stringResource(R.string.settings_media_servers),
            subtitle = stringResource(R.string.settings_media_servers_subtitle)
        )
        SettingsGroupCard(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            val listState = rememberLazyListState()
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = NuvioTheme.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item(key = "servers_label") { ServerSectionLabel(stringResource(R.string.servers_section_connected)) }
                    if (connections.isEmpty()) {
                        item(key = "servers_empty") {
                            Text(
                                text = stringResource(R.string.servers_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = NuvioTheme.colors.TextSecondary,
                                modifier = Modifier.padding(horizontal = NuvioTheme.spacing.sm)
                            )
                        }
                    }
                    items(connections, key = { "server_${it.id}" }) { connection ->
                        val status = connection.statusText(
                            providerName = viewModel.provider(connection)?.displayName ?: connection.providerId,
                            failure = uiState.failures[connection.id]
                        )
                        val folderSummary = connection.folderSummary()
                        SettingsActionRow(
                            title = connection.name,
                            subtitle = listOfNotNull(folderSummary, status).joinToString(" · "),
                            onClick = { onOpenServer(connection.id) },
                            leadingIcon = Icons.Default.Dns,
                            modifier = if (connection == connections.first()) focusModifier else Modifier
                        )
                    }
                    item(key = "servers_add_label") { ServerSectionLabel(stringResource(R.string.servers_section_add)) }
                    items(viewModel.providers, key = { "provider_${it.id}" }) { provider ->
                        SettingsActionRow(
                            title = provider.displayName,
                            subtitle = when (provider.id) {
                                PlexProvider.ID -> stringResource(R.string.plex_add_description)
                                SiloProvider.ID -> stringResource(R.string.silo_add_description)
                                SmbProvider.ID -> "Connect to a local NAS or Tailscale SMB share"
                                else -> stringResource(R.string.servers_add_description, provider.displayName)
                            },
                            onClick = { signIn = ServerSignInRequest(provider) },
                            leadingRawIconRes = serverLogoRes(provider.id),
                            modifier = if (connections.isEmpty() && provider == viewModel.providers.first()) focusModifier else Modifier
                        )
                    }
                    item(key = "tailscale_section_label") { ServerSectionLabel("Network") }
                    item(key = "tailscale_settings_row") {
                        SettingsActionRow(
                            title = "Tailscale VPN",
                            subtitle = tailscaleState.selfIp?.let { "Connected · $it" }
                                ?: if (!tailscaleState.isSupported) "Unavailable in this build" else "Connect to remote SMB shares (${tailscaleState.state.name})",
                            value = tailscaleState.state.name,
                            onClick = onOpenTailscale
                        )
                    }
                }
                SettingsVerticalScrollIndicators(state = listState)
            }
        }
    }

    signIn?.let { request ->
        ServerSignInRoute(
            request = request,
            viewModel = viewModel,
            onConnected = { connection ->
                signIn = null
                onOpenServer(connection.id)
            },
            onDismiss = { signIn = null }
        )
    }
}

/** Plex signs in with a code at plex.tv/link, Silo with a code or its own password sign-in; the other servers with an address, user and password. */
@Composable
internal fun ServerSignInRoute(
    request: ServerSignInRequest,
    viewModel: MediaServersViewModel,
    onConnected: (ServerConnection) -> Unit,
    onDismiss: () -> Unit
) {
    when (request.provider.id) {
        PlexProvider.ID -> PlexSignInDialog(viewModel = viewModel, onConnected = onConnected, onDismiss = onDismiss)
        SiloProvider.ID -> SiloSignInDialog(request = request, viewModel = viewModel, onConnected = onConnected, onDismiss = onDismiss)
        SmbProvider.ID -> SmbSignInDialog(
            provider = request.provider as SmbProvider,
            viewModel = viewModel,
            initialAddress = request.address,
            initialUsername = request.username,
            onConnected = onConnected,
            onDismiss = onDismiss
        )
        else -> ServerSignInDialog(request = request, viewModel = viewModel, onConnected = onConnected, onDismiss = onDismiss)
    }
}

@Composable
internal fun ServerSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = NuvioTheme.colors.TextPrimary,
        modifier = Modifier.padding(start = NuvioTheme.spacing.sm, top = NuvioTheme.spacing.sm)
    )
}

internal fun ServerConnection.folderSummary(): String? {
    val activeLibraries = libraries.filter { it.selected || it.browseOnly }.ifEmpty { libraries }
    if (providerId == SmbProvider.ID) {
        val location = runCatching { SmbLocation.parse(address).location }.getOrNull()
        val sharePath = location?.let { loc ->
            if (loc.basePath.isNotEmpty()) "${loc.share}/${loc.basePath}" else loc.share
        }
        val folderLabels = activeLibraries.mapNotNull { lib ->
            val trimmedId = lib.id.trim()
            val trimmedName = lib.name.trim()
            when {
                trimmedId.isEmpty() -> {
                    val redundant = location != null && (
                        trimmedName.equals(location.share, ignoreCase = true) ||
                            (location.basePath.isNotEmpty() &&
                                trimmedName.equals(location.basePath.substringAfterLast('/'), ignoreCase = true))
                        )
                    trimmedName.takeIf { it.isNotEmpty() && !redundant }
                }
                '/' in trimmedId -> trimmedId
                else -> trimmedName.ifEmpty { trimmedId }
            }
        }.distinct()
        val formattedFolders = formatFolderLabels(folderLabels)
        return when {
            sharePath != null && formattedFolders != null -> "$sharePath ($formattedFolders)"
            sharePath != null -> sharePath
            else -> formattedFolders
        }
    }
    val libraryLabels = activeLibraries
        .map { it.name.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    return formatFolderLabels(libraryLabels)
}

private fun formatFolderLabels(labels: List<String>, maxShown: Int = 3): String? {
    if (labels.isEmpty()) return null
    return if (labels.size > maxShown) {
        "${labels.take(maxShown).joinToString(", ")} +${labels.size - maxShown}"
    } else {
        labels.joinToString(", ")
    }
}

@Composable
internal fun ServerConnection.statusText(providerName: String, failure: ServerFailure?): String {
    val identity = stringResource(R.string.servers_signed_in_as, providerName, userName)
    return listOfNotNull(identity, statusLabel(failure)).joinToString(" · ")
}

@Composable
internal fun ServerConnection.statusLabel(failure: ServerFailure?): String? = when {
    !enabled -> stringResource(R.string.servers_status_disabled)
    failure == ServerFailure.AUTH_REQUIRED -> stringResource(R.string.servers_status_auth)
    failure == ServerFailure.UNREACHABLE -> stringResource(R.string.servers_status_unreachable)
    else -> null
}

@RawRes
internal fun serverLogoRes(providerId: String): Int? = when (providerId) {
    "jellyfin" -> R.raw.jellyfin_logo
    "emby" -> R.raw.emby_logo
    PlexProvider.ID -> R.raw.plex_logo
    SiloProvider.ID -> R.raw.silo_logo
    else -> null
}
