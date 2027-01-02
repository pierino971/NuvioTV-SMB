@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.servers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.widget.Toast
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.di.AppExtrasEntryPoint
import com.nuvio.tv.data.mediaserver.MediaFileDetailsRequest
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.formatHumanReadableBytes
import com.nuvio.tv.data.mediaserver.smb.SmbBrowseItem
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.smb.normalizeSmbRelativePath
import com.nuvio.tv.domain.model.FavoriteBrowseFolderRef
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.MediaFileDetailsDialog
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionButton
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionRow
import com.nuvio.tv.ui.screens.settings.SettingsStandaloneScaffold
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun SmbFolderBrowserScreen(
    connectionId: String,
    initialPath: String,
    title: String,
    serverRepository: ServerRepository,
    onPlayStream: (url: String, title: String, filename: String, headers: Map<String, String>) -> Unit,
    onBackPress: () -> Unit
) {
    val rootPath = remember(initialPath) { normalizeSmbRelativePath(initialPath) }
    var currentPath by remember(rootPath) { mutableStateOf(rootPath) }
    var items by remember { mutableStateOf<List<SmbBrowseItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var optionsItem by remember { mutableStateOf<SmbBrowseItem?>(null) }
    var detailsItem by remember { mutableStateOf<SmbBrowseItem?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val layoutPrefs = remember(context) { AppExtrasEntryPoint.from(context).layoutPreferenceDataStore() }
    val pinnedFolder by layoutPrefs.favoriteBrowseFolder.collectAsState(initial = null)
    val connection = remember(serverRepository, connectionId) { serverRepository.connection(connectionId) }
    val isCurrentPinned = remember(pinnedFolder, connectionId, rootPath, currentPath) {
        val pin = pinnedFolder ?: return@remember false
        pin.connectionId == connectionId && pin.effectivePath.equals(currentPath, ignoreCase = true)
    }
    val smbProvider = remember(serverRepository) {
        serverRepository.providers.firstOrNull { it.id == SmbProvider.ID } as? SmbProvider
            ?: SmbProvider.sharedOrNull
    }

    fun navigateUpOrBack() {
        if (currentPath.equals(rootPath, ignoreCase = true) || currentPath.isEmpty()) {
            onBackPress()
        } else {
            val parent = currentPath.substringBeforeLast('/', "")
            currentPath = if (rootPath.isNotEmpty() &&
                !parent.equals(rootPath, ignoreCase = true) &&
                !parent.startsWith("$rootPath/", ignoreCase = true)
            ) rootPath else parent
        }
    }

    BackHandler { navigateUpOrBack() }

    LaunchedEffect(connectionId, currentPath) {
        val provider = smbProvider
        if (provider == null) {
            errorMessage = "SMB provider unavailable"
            loading = false
            return@LaunchedEffect
        }
        loading = true
        errorMessage = null
        try {
            items = provider.browseDirectory(connectionId, currentPath)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            errorMessage = err.message ?: "Unable to open folder"
            items = emptyList()
        } finally {
            loading = false
        }
    }

    fun playItem(item: SmbBrowseItem) {
        val provider = smbProvider ?: return
        scope.launch {
            try {
                val (_, session) = provider.prepareDirectFilePlayback(connectionId, item)
                com.nuvio.tv.ui.screens.player.StreamSidecarSubtitles.set(session.url, session.subtitles)
                onPlayStream(session.url, item.parsedTitle.ifBlank { item.name }, item.name, session.headers)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                errorMessage = err.message ?: "Unable to start SMB playback"
            }
        }
    }

    SettingsStandaloneScaffold(
        title = title.ifBlank { "Browse SMB Folder" },
        subtitle = "/${currentPath}"
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                loading -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        LoadingIndicator()
                    }
                }
                errorMessage != null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(NuvioTheme.colors.BackgroundCard, RoundedCornerShape(12.dp))
                            .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(12.dp))
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = NuvioTheme.colors.Error
                        )
                        SettingsActionRow(
                            title = "Go Back",
                            subtitle = null,
                            onClick = ::navigateUpOrBack
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item(key = "pin_current_folder") {
                            SettingsActionRow(
                                title = if (isCurrentPinned) "Pinned on Home" else "Pin to Home",
                                subtitle = if (isCurrentPinned) {
                                    "Remove this directory shortcut from Modern Home"
                                } else {
                                    "Add direct access to /${currentPath} on Modern Home"
                                },
                                leadingIcon = if (isCurrentPinned) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                                onClick = {
                                    scope.launch {
                                        if (isCurrentPinned) {
                                            layoutPrefs.setFavoriteBrowseFolder(null)
                                            Toast.makeText(context, "Removed shortcut from Home", Toast.LENGTH_SHORT).show()
                                        } else {
                                            val folderTitle = currentPath.substringAfterLast('/')
                                                .ifBlank { title.ifBlank { connection?.name.orEmpty().ifBlank { "SMB Share" } } }
                                            layoutPrefs.setFavoriteBrowseFolder(
                                                FavoriteBrowseFolderRef(
                                                    connectionId = connectionId,
                                                    libraryId = rootPath,
                                                    title = folderTitle,
                                                    serverName = connection?.name.orEmpty(),
                                                    relativePath = currentPath.takeIf { !it.equals(rootPath, ignoreCase = true) },
                                                    openAsCatalog = false
                                                )
                                            )
                                            Toast.makeText(context, "Pinned \"$folderTitle\" to Home", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            )
                        }
                        if (!currentPath.equals(rootPath, ignoreCase = true)) {
                            item(key = "parent_dir") {
                                SettingsActionRow(
                                    title = "..",
                                    subtitle = "Parent folder",
                                    leadingIcon = Icons.Default.ArrowUpward,
                                    onClick = ::navigateUpOrBack
                                )
                            }
                        }
                        if (items.isEmpty()) {
                            item(key = "empty_dir") {
                                Text(
                                    text = "No folders or video files here.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = NuvioTheme.colors.TextSecondary,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                        items(items, key = { it.relativePath }) { entry ->
                            val subtitle = if (entry.isDirectory) {
                                "Folder · Select to open"
                            } else {
                                listOfNotNull(
                                    entry.resolution,
                                    entry.hdr,
                                    entry.container?.takeIf { it.isNotBlank() }?.uppercase(),
                                    entry.sizeBytes.takeIf { it > 0L }?.let(::formatHumanReadableBytes)
                                ).joinToString(" · ").ifBlank { entry.name }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(modifier = Modifier.weight(1f)) {
                                    SettingsActionRow(
                                        title = if (entry.isDirectory) entry.name else entry.parsedTitle.ifBlank { entry.name },
                                        subtitle = subtitle,
                                        leadingIcon = if (entry.isDirectory) Icons.Default.Folder else Icons.Default.PlayArrow,
                                        onClick = {
                                            if (entry.isDirectory) currentPath = entry.relativePath
                                            else optionsItem = entry
                                        }
                                    )
                                }
                                Button(
                                    onClick = { detailsItem = entry },
                                    colors = ButtonDefaults.colors(
                                        containerColor = NuvioTheme.colors.BackgroundCard,
                                        focusedContainerColor = NuvioTheme.colors.FocusBackground,
                                        contentColor = NuvioTheme.colors.TextPrimary
                                    )
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(text = "Info")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    optionsItem?.let { entry ->
        NuvioDialog(
            onDismiss = { optionsItem = null },
            title = entry.parsedTitle.ifBlank { entry.name },
            subtitle = entry.name,
            width = 560.dp
        ) {
            SettingsDialogActionRow {
                SettingsDialogActionButton(
                    text = "Details",
                    onClick = {
                        optionsItem = null
                        detailsItem = entry
                    }
                )
                SettingsDialogActionButton(
                    text = "Play",
                    primary = true,
                    onClick = {
                        optionsItem = null
                        playItem(entry)
                    }
                )
            }
        }
    }

    detailsItem?.let { entry ->
        MediaFileDetailsDialog(
            request = MediaFileDetailsRequest.DirectSmbBrowse(connectionId = connectionId, item = entry),
            serverRepository = serverRepository,
            onDismiss = { detailsItem = null }
        )
    }
}
