@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.di.AppExtrasEntryPoint
import com.nuvio.tv.data.mediaserver.MediaFileDetailsRequest
import com.nuvio.tv.data.mediaserver.ServerItemFileDetails
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.formatEpochDateTime
import com.nuvio.tv.data.mediaserver.formatExternalIdsSummary
import com.nuvio.tv.data.mediaserver.formatFileSizeWithBytes
import com.nuvio.tv.data.mediaserver.formatMediaFileDetailsReport
import com.nuvio.tv.data.mediaserver.formatMetadataSourceLabel
import com.nuvio.tv.data.mediaserver.loadMediaFileDetails
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionButton
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionRow
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MediaFileDetailsDialog(
    request: MediaFileDetailsRequest,
    serverRepository: ServerRepository,
    serverMatcher: ServerMatcher? = null,
    onRemoveFromLibraryOnly: (() -> Unit)? = null,
    onSearchLocalMetadata: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember(request) { mutableStateOf(true) }
    var detailsList by remember(request) { mutableStateOf<List<ServerItemFileDetails>>(emptyList()) }
    var errorMessage by remember(request) { mutableStateOf<String?>(null) }
    var confirmRemoveFromLibrary by remember(request) { mutableStateOf(false) }
    var removingFromLibrary by remember(request) { mutableStateOf(false) }

    LaunchedEffect(request) {
        loading = true
        errorMessage = null
        try {
            detailsList = loadMediaFileDetails(
                request = request,
                serverRepository = serverRepository,
                serverMatcher = serverMatcher
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            errorMessage = err.message ?: "Failed to load file details"
        } finally {
            loading = false
        }
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = "File / Folder Details",
        subtitle = if (detailsList.size == 1) detailsList.first().displayTitle else null,
        width = 780.dp
    ) {
        when {
            loading -> {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.Center
                ) {
                    LoadingIndicator()
                }
            }
            errorMessage != null -> {
                Text(
                    text = errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.Error
                )
            }
            detailsList.isEmpty() -> {
                Text(
                    text = "No matching local or media-server files found for this item.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.TextSecondary
                )
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        detailsList.forEach { details ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(NuvioTheme.colors.Background, RoundedCornerShape(10.dp))
                                    .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(10.dp))
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = details.displayTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = NuvioTheme.colors.TextPrimary
                                )
                                DetailLine("Server", "${details.serverName} (${details.providerName})")
                                if (details.shareOrServerUrl.isNotBlank()) {
                                    DetailLine("Share / URL", details.shareOrServerUrl)
                                }
                                details.libraryName?.takeIf { it.isNotBlank() }?.let { lib ->
                                    val suffix = details.libraryKind?.let { " [${it.name}]" }.orEmpty()
                                    DetailLine("Library", "$lib$suffix")
                                }
                                if (details.folderPaths.isNotEmpty()) {
                                    DetailLine("Folder(s)", details.folderPaths.joinToString("\n"))
                                }
                                formatExternalIdsSummary(details.externalIds)?.let { ids ->
                                    DetailLine("Matched IDs", ids)
                                }
                                details.metadataSource?.let { source ->
                                    DetailLine("Metadata Source", formatMetadataSourceLabel(source))
                                }
                                details.nfoPath?.takeIf { it.isNotBlank() }?.let { nfo ->
                                    DetailLine("NFO File", nfo)
                                }
                                details.artworkSource?.takeIf { it.isNotBlank() }?.let { artSrc ->
                                    DetailLine("Artwork Source", artSrc)
                                }
                                details.tmdbMatched?.let { matched ->
                                    DetailLine("TMDB", if (matched) "Matched" else "Not matched")
                                }
                                if (details.localArtworkPaths.isNotEmpty()) {
                                    DetailLine("Local Art", details.localArtworkPaths.joinToString(", "))
                                }
                                details.note?.takeIf { it.isNotBlank() }?.let { note ->
                                    DetailLine("Note", note)
                                }
                                if (details.files.isNotEmpty()) {
                                    Text(
                                        text = "Files (${details.files.size})",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = NuvioTheme.colors.Secondary,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    details.files.forEach { file ->
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(NuvioTheme.colors.BackgroundCard, RoundedCornerShape(8.dp))
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            val epPrefix = if (file.season != null && file.episode != null) {
                                                "S${file.season.toString().padStart(2, '0')}E${file.episode.toString().padStart(2, '0')} · "
                                            } else ""
                                            Text(
                                                text = "$epPrefix${file.fileName}",
                                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                                color = NuvioTheme.colors.TextPrimary
                                            )
                                            Text(
                                                text = "Path: ${file.relativePath}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = NuvioTheme.colors.TextSecondary
                                            )
                                            file.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                                                Text(
                                                    text = "Size: ${formatFileSizeWithBytes(bytes)}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = NuvioTheme.colors.TextSecondary
                                                )
                                            }
                                            if (file.qualityTags.isNotEmpty()) {
                                                Text(
                                                    text = "Tags: ${file.qualityTags.joinToString(" · ")}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = NuvioTheme.colors.TextSecondary
                                                )
                                            }
                                            file.lastModifiedEpochMs?.takeIf { it > 0L }?.let { ts ->
                                                Text(
                                                    text = "Modified: ${formatEpochDateTime(ts)}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = NuvioTheme.colors.TextTertiary
                                                )
                                            }
                                            if (file.sidecarSubtitles.isNotEmpty()) {
                                                Text(
                                                    text = "Subtitles: ${file.sidecarSubtitles.joinToString(", ")}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = NuvioTheme.colors.TextSecondary
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val catalogRequest = request as? MediaFileDetailsRequest.CatalogItem
            val directRef = catalogRequest?.let { ServerItemRef.parse(it.metaId) }
            val isSmbItem = when {
                directRef != null -> serverRepository.connection(directRef.connectionId)?.providerId == SmbProvider.ID
                else -> detailsList.any { it.providerName.equals("SMB", ignoreCase = true) }
            }
            val canRemoveFromLibrary = catalogRequest != null && isSmbItem
            if (onSearchLocalMetadata != null && !loading) {
                SettingsDialogActionButton(
                    text = "Local Meta",
                    enabled = !removingFromLibrary,
                    onClick = {
                        onSearchLocalMetadata()
                        onDismiss()
                    }
                )
            }
            if (canRemoveFromLibrary && !loading) {
                SettingsDialogActionButton(
                    text = "Remove from Library",
                    enabled = !removingFromLibrary,
                    onClick = { confirmRemoveFromLibrary = true }
                )
            }
            if (detailsList.isNotEmpty()) {
                SettingsDialogActionButton(
                    text = "Copy Report",
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(
                            ClipData.newPlainText("File Details", formatMediaFileDetailsReport(detailsList))
                        )
                        Toast.makeText(context, "Copied file details", Toast.LENGTH_SHORT).show()
                    }
                )
            }
            SettingsDialogActionButton(text = "Close", onClick = onDismiss, primary = true)
        }
    }

    if (confirmRemoveFromLibrary && request is MediaFileDetailsRequest.CatalogItem) {
        NuvioDialog(
            onDismiss = { if (!removingFromLibrary) confirmRemoveFromLibrary = false },
            title = "Remove from Library?",
            subtitle = "Removes from Nuvio's library only and prevents future scans from re-adding it. Files on your disk / NAS will NOT be deleted.",
            width = 580.dp
        ) {
            SettingsDialogActionRow {
                SettingsDialogActionButton(
                    text = "Cancel",
                    enabled = !removingFromLibrary,
                    onClick = { confirmRemoveFromLibrary = false }
                )
                SettingsDialogActionButton(
                    text = if (removingFromLibrary) "Removing…" else "Remove from Library",
                    enabled = !removingFromLibrary,
                    primary = true,
                    onClick = {
                        removingFromLibrary = true
                        scope.launch {
                            try {
                                val removed = AppExtrasEntryPoint.from(context)
                                    .serverLibraryExclusionManager()
                                    .removeFromLibraryOnly(
                                        itemId = request.metaId,
                                        itemType = request.type
                                    )
                                Toast.makeText(
                                    context,
                                    if (removed) {
                                        "Removed from library (files on disk untouched)"
                                    } else {
                                        "Could not remove entry from library"
                                    },
                                    Toast.LENGTH_SHORT
                                ).show()
                                confirmRemoveFromLibrary = false
                                if (removed) {
                                    onRemoveFromLibraryOnly?.invoke()
                                    onDismiss()
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Throwable) {
                                Toast.makeText(
                                    context,
                                    err.message ?: "Failed to remove from library",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } finally {
                                removingFromLibrary = false
                            }
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
            color = NuvioTheme.colors.TextTertiary
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextPrimary
        )
    }
}
