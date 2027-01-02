@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.mediaserver.ServerCapability
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.messageRes
import com.nuvio.tv.data.mediaserver.smb.SmbExcludedEntry
import com.nuvio.tv.data.mediaserver.smb.SmbFolderConfig
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.supports
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MediaServerSettingsContent(
    connectionId: String,
    initialFocusRequester: FocusRequester?,
    onOpenServer: (String) -> Unit,
    onBrowseSmbFolder: (connectionId: String, path: String, title: String) -> Unit = { _, _, _ -> },
    onBack: () -> Unit,
    viewModel: MediaServersViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val smbProgress by viewModel.smbProgress.collectAsStateWithLifecycle()
    val smbSummaries by viewModel.smbSummaries.collectAsStateWithLifecycle()
    val favoriteBrowseFolder by viewModel.favoriteBrowseFolder.collectAsStateWithLifecycle()
    val activeRefreshOp by viewModel.activeRefreshOp.collectAsStateWithLifecycle()
    val activeLibraryScanId by viewModel.activeLibraryScanId.collectAsStateWithLifecycle()
    val excludedItemsMap by viewModel.excludedItems.collectAsStateWithLifecycle()
    val connection = uiState.connections.firstOrNull { it.id == connectionId }
    if (connection == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val provider = viewModel.provider(connection)
    val isSmb = connection.providerId == SmbProvider.ID
    val activeProgress = smbProgress[connection.id]
    val summary = smbSummaries[connection.id]
    val excludedItems = excludedItemsMap[connection.id].orEmpty()
    LaunchedEffect(connection.id, isSmb) {
        if (isSmb) {
            if (smbSummaries[connection.id] == null) {
                viewModel.ensureSmbSummaryLoaded(connection.id)
            }
            viewModel.loadExcludedItems(connection.id)
        }
    }
    val providerName = provider?.displayName ?: connection.providerId
    var signIn by remember { mutableStateOf<ServerSignInRequest?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    var editingKindLibrary by remember { mutableStateOf<ServerLibrary?>(null) }
    var loadingSubfolders by remember { mutableStateOf(false) }
    var subfolderEditorState by remember { mutableStateOf<Pair<ServerLibrary, List<SmbFolderConfig>>?>(null) }
    var showHiddenItemsDialog by remember { mutableStateOf(false) }
    var pinSubfolderLibrary by remember { mutableStateOf<ServerLibrary?>(null) }

    val folderSummary = connection.folderSummary()
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SettingsDetailHeader(
            title = connection.name,
            subtitle = listOfNotNull(
                folderSummary,
                connection.statusText(providerName, uiState.failures[connection.id]),
                connection.address
            ).joinToString(" · ")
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
                    item(key = "server_enabled") {
                        SettingsToggleRow(
                            title = stringResource(R.string.servers_enabled),
                            subtitle = stringResource(R.string.servers_enabled_description),
                            checked = connection.enabled,
                            onToggle = { viewModel.setEnabled(connection.id, !connection.enabled) },
                            modifier = initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier
                        )
                    }
                    if (provider?.supports(ServerCapability.EXTERNAL_ID_LOOKUP) == true) {
                        item(key = "server_catalog_metadata") {
                            SettingsToggleRow(
                                title = stringResource(R.string.servers_catalog_metadata),
                                subtitle = stringResource(R.string.servers_catalog_metadata_description, providerName),
                                checked = connection.useCatalogMetadata,
                                enabled = connection.enabled,
                                onToggle = { viewModel.setCatalogMetadata(connection.id, !connection.useCatalogMetadata) }
                            )
                        }
                    }
                    if (provider?.supports(ServerCapability.USER_STATE_READ) == true) {
                        item(key = "server_import_watch_state") {
                            SettingsToggleRow(
                                title = stringResource(R.string.servers_import_watch_state),
                                subtitle = stringResource(R.string.servers_import_watch_state_description, providerName),
                                checked = connection.importWatchState,
                                enabled = connection.enabled,
                                onToggle = { viewModel.setImportWatchState(connection.id, !connection.importWatchState) }
                            )
                        }
                    }
                    item(key = "server_libraries_label") {
                        Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)) {
                            ServerSectionLabel(stringResource(R.string.servers_libraries))
                            Text(
                                text = stringResource(
                                    if (connection.libraries.isEmpty()) R.string.servers_no_libraries else R.string.servers_libraries_description
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = NuvioTheme.colors.TextSecondary,
                                modifier = Modifier.padding(horizontal = NuvioTheme.spacing.sm)
                            )
                        }
                    }
                    items(connection.libraries, key = { "library_${it.id}" }) { library ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SettingsToggleRow(
                                title = library.name,
                                subtitle = when {
                                    library.browseOnly -> "Browse-Only (Bookshelf) — excluded from index"
                                    isSmb -> buildString {
                                        append("Indexed folder · ${library.kind.smbShortLabel()}")
                                        if (library.id.isNotBlank()) append(" · ${library.id}")
                                    }
                                    else -> null
                                },
                                checked = if (library.browseOnly) false else library.selected,
                                enabled = connection.enabled && !library.browseOnly,
                                onToggle = { viewModel.setLibrarySelected(connection.id, library.id, !library.selected) }
                            )
                            if (isSmb) {
                                if (!library.browseOnly && library.selected) {
                                    SettingsActionRow(
                                        title = "${library.name}: Content Type",
                                        subtitle = "Choose whether this folder holds films, TV series, or both",
                                        value = library.kind.smbDisplayLabel(),
                                        enabled = connection.enabled,
                                        onClick = { editingKindLibrary = library }
                                    )
                                    val isThisLibScanning = refreshing == connection.id &&
                                        activeLibraryScanId.equals(library.id, ignoreCase = true)
                                    SettingsActionRow(
                                        title = if (isThisLibScanning) "Stop Scan: ${library.name}" else "Scan ${library.name} for New Videos",
                                        subtitle = if (isThisLibScanning) {
                                            "Tap to stop — scanned items are kept"
                                        } else {
                                            "Scan only this folder and add newly found videos to your library"
                                        },
                                        value = if (isThisLibScanning) "Stop Scan" else null,
                                        leadingIcon = if (isThisLibScanning) Icons.Default.Close else Icons.Default.Sync,
                                        enabled = connection.enabled && (refreshing == null || isThisLibScanning),
                                        onClick = {
                                            if (isThisLibScanning) {
                                                viewModel.stopRescanSmb(connection.id)
                                            } else {
                                                viewModel.rescanSmbLibrary(
                                                    connectionId = connection.id,
                                                    libraryId = library.id,
                                                    onDone = { result ->
                                                        result.onSuccess { added ->
                                                            val suffix = when (added) {
                                                                0 -> "no new videos"
                                                                1 -> "1 new video added"
                                                                else -> "$added new videos added"
                                                            }
                                                            Toast.makeText(context, "${library.name}: $suffix", Toast.LENGTH_SHORT).show()
                                                        }.onFailure { err ->
                                                            Toast.makeText(context, err.message ?: "Scan failed", Toast.LENGTH_SHORT).show()
                                                        }
                                                    },
                                                    onStopped = {
                                                        Toast.makeText(context, "Scan stopped for ${library.name}.", Toast.LENGTH_SHORT).show()
                                                    }
                                                )
                                            }
                                        }
                                    )
                                }
                                SettingsActionRow(
                                    title = "${library.name}: Configure Subfolders",
                                    subtitle = "Split a mixed folder into subfolders (Movies / TV Series / Browse-Only)",
                                    leadingIcon = Icons.Default.FolderOpen,
                                    enabled = connection.enabled && !loadingSubfolders,
                                    onClick = {
                                        scope.launch {
                                            loadingSubfolders = true
                                            try {
                                                val entries = viewModel.listSmbSubfolders(connection.id, library.id)
                                                if (entries.isEmpty()) {
                                                    Toast.makeText(context, "No subfolders found in ${library.name}", Toast.LENGTH_SHORT).show()
                                                } else {
                                                    subfolderEditorState = library to entries.toSmbFolderConfigs()
                                                }
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Throwable) {
                                                Toast.makeText(context, err.message ?: "Unable to list subfolders", Toast.LENGTH_SHORT).show()
                                            } finally {
                                                loadingSubfolders = false
                                            }
                                        }
                                    }
                                )
                                SettingsToggleRow(
                                    title = "${library.name}: Browse-Only (Bookshelf)",
                                    subtitle = "Skip scanning & TMDB; open directly in folder browser",
                                    checked = library.browseOnly,
                                    enabled = connection.enabled,
                                    onToggle = { viewModel.setLibraryBrowseOnly(connection.id, library.id, !library.browseOnly) }
                                )
                                val isPinnedRoot = favoriteBrowseFolder?.connectionId == connection.id &&
                                    favoriteBrowseFolder?.libraryId.equals(library.id, ignoreCase = true) &&
                                    favoriteBrowseFolder?.relativePath.isNullOrBlank()
                                SettingsActionRow(
                                    title = "Browse ${library.name}",
                                    subtitle = if (library.browseOnly) "Open unindexed SMB folder browser" else "Browse folder files & subfolders",
                                    leadingIcon = Icons.Default.FolderOpen,
                                    onClick = { onBrowseSmbFolder(connection.id, library.id, library.name) }
                                )
                                SettingsToggleRow(
                                    title = "Pin ${library.name} to Home",
                                    subtitle = when {
                                        isPinnedRoot -> "Pinned directly on Modern Home"
                                        library.browseOnly -> "Show a shortcut to this browse-only folder on Modern Home"
                                        else -> "Show direct access to this library directory on Modern Home"
                                    },
                                    checked = isPinnedRoot,
                                    enabled = connection.enabled,
                                    onToggle = {
                                        viewModel.toggleFavoriteBrowseFolder(
                                            connectionId = connection.id,
                                            libraryId = library.id,
                                            libraryName = library.name,
                                            serverName = connection.name,
                                            openAsCatalog = !library.browseOnly
                                        )
                                    }
                                )
                                SettingsActionRow(
                                    title = "Choose Subfolder to Pin to Home",
                                    subtitle = "Pick any folder inside ${library.name} for direct access on Home",
                                    leadingIcon = Icons.Default.FolderOpen,
                                    enabled = connection.enabled,
                                    onClick = { pinSubfolderLibrary = library }
                                )
                            }
                        }
                    }
                    if (isSmb) {
                        item(key = "smb_status_row") {
                            val statusText = when {
                                activeProgress != null -> {
                                    val tmdbSuffix = if (activeProgress.totalToEnrich > 0) {
                                        " (${activeProgress.enrichedItems}/${activeProgress.totalToEnrich} TMDB)"
                                    } else {
                                        ""
                                    }
                                    "${activeProgress.phase.name}: ${activeProgress.scannedDirs} dirs, ${activeProgress.foundVideos} videos$tmdbSuffix"
                                }
                                summary != null -> {
                                    val base = "${summary.movieCount} movies · ${summary.seriesCount} series · ${summary.episodeCount} episodes (${summary.fileCount} files)"
                                    val sourceParts = buildList {
                                        if (summary.localMetadataCount > 0) add("Local: ${summary.localMetadataCount}")
                                        if (summary.hybridMetadataCount > 0) add("Local+TMDB: ${summary.hybridMetadataCount}")
                                        if (summary.tmdbMetadataCount > 0) add("TMDB: ${summary.tmdbMetadataCount}")
                                    }
                                    if (sourceParts.isNotEmpty()) "$base · ${sourceParts.joinToString(" · ")}" else base
                                }
                                else -> "Not indexed yet. Trigger a manual scan below."
                            }
                            SettingsActionRow(
                                title = "SMB Index Status",
                                subtitle = statusText,
                                enabled = false,
                                onClick = {}
                            )
                        }
                        item(key = "smb_rescan") {
                            val isThisScanning = refreshing == connection.id &&
                                activeRefreshOp == ServerRefreshOperation.RESCAN_INCREMENTAL
                            SettingsActionRow(
                                title = if (isThisScanning) "Stop SMB Library Scan" else "Rescan SMB Library",
                                subtitle = if (isThisScanning) {
                                    "Tap to stop — scanned items will be kept"
                                } else {
                                    "Incrementally scan changed files & update Home shelves"
                                },
                                value = if (isThisScanning) "Stop Scan" else null,
                                enabled = connection.enabled && (refreshing == null || isThisScanning),
                                leadingIcon = if (isThisScanning) Icons.Default.Close else Icons.Default.Sync,
                                onClick = {
                                    if (isThisScanning) {
                                        viewModel.stopRescanSmb(connection.id)
                                    } else {
                                        viewModel.rescanSmb(
                                            connectionId = connection.id,
                                            forceRebuildMetadata = false,
                                            onDone = { result ->
                                                result.onSuccess {
                                                    Toast.makeText(context, "SMB scan complete: ${it.movieCount}M / ${it.seriesCount}S", Toast.LENGTH_SHORT).show()
                                                }.onFailure { err ->
                                                    Toast.makeText(context, err.message ?: "SMB scan failed", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            onStopped = {
                                                Toast.makeText(context, "SMB scan stopped. Scanned items were saved.", Toast.LENGTH_SHORT).show()
                                            }
                                        )
                                    }
                                }
                            )
                        }
                        item(key = "smb_force_rebuild") {
                            val isThisRebuilding = refreshing == connection.id &&
                                activeRefreshOp == ServerRefreshOperation.RESCAN_FORCE_REBUILD
                            SettingsActionRow(
                                title = if (isThisRebuilding) "Stop Metadata Rebuild" else "Force Rebuild Metadata",
                                subtitle = if (isThisRebuilding) {
                                    "Tap to stop — fetched items will be kept"
                                } else {
                                    "Re-read .nfo files, local covers, and fallback metadata for all indexed files"
                                },
                                value = if (isThisRebuilding) "Stop Scan" else null,
                                enabled = connection.enabled && (refreshing == null || isThisRebuilding),
                                leadingIcon = if (isThisRebuilding) Icons.Default.Close else Icons.Default.Refresh,
                                onClick = {
                                    if (isThisRebuilding) {
                                        viewModel.stopRescanSmb(connection.id)
                                    } else {
                                        viewModel.rescanSmb(
                                            connectionId = connection.id,
                                            forceRebuildMetadata = true,
                                            onDone = { result ->
                                                result.onSuccess {
                                                    Toast.makeText(context, "Metadata rebuilt: ${it.movieCount}M / ${it.seriesCount}S", Toast.LENGTH_SHORT).show()
                                                }.onFailure { err ->
                                                    Toast.makeText(context, err.message ?: "Rebuild failed", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            onStopped = {
                                                Toast.makeText(context, "Metadata rebuild stopped. Scanned items were saved.", Toast.LENGTH_SHORT).show()
                                            }
                                        )
                                    }
                                }
                            )
                        }
                        item(key = "smb_browse_root") {
                            SettingsActionRow(
                                title = "Browse Share Root",
                                subtitle = "Directly explore folders & play files without indexing",
                                leadingIcon = Icons.Default.FolderOpen,
                                onClick = { onBrowseSmbFolder(connection.id, "", connection.name) }
                            )
                        }
                        item(key = "smb_hidden_entries") {
                            SettingsActionRow(
                                title = "Hidden Library Entries (${excludedItems.size})",
                                subtitle = if (excludedItems.isEmpty()) {
                                    "Entries removed from Nuvio's library (files on disk untouched)"
                                } else {
                                    "Restore hidden entries so the next scan includes them again"
                                },
                                leadingIcon = Icons.AutoMirrored.Filled.Undo,
                                onClick = {
                                    viewModel.loadExcludedItems(connection.id)
                                    showHiddenItemsDialog = true
                                }
                            )
                        }
                    }
                    item(key = "server_refresh") {
                        SettingsActionRow(
                            title = stringResource(R.string.servers_refresh_libraries),
                            subtitle = null,
                            value = if (refreshing == connection.id && activeRefreshOp == ServerRefreshOperation.REFRESH_LIBRARIES) "…" else null,
                            enabled = connection.enabled && refreshing == null,
                            leadingIcon = Icons.Default.Sync,
                            onClick = {
                                viewModel.refreshLibraries(connection.id) { failure ->
                                    Toast.makeText(context, context.getString(failure.messageRes()), Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }
                    if (provider != null) {
                        item(key = "server_sign_in") {
                            SettingsActionRow(
                                title = stringResource(R.string.servers_sign_in_again),
                                subtitle = null,
                                leadingIcon = Icons.Default.Lock,
                                onClick = {
                                    signIn = ServerSignInRequest(provider, address = connection.address, username = connection.userName)
                                }
                            )
                        }
                    }
                    item(key = "server_remove") {
                        SettingsActionRow(
                            title = stringResource(R.string.servers_remove),
                            subtitle = null,
                            leadingIcon = Icons.Default.Delete,
                            onClick = { confirmRemove = true }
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
            onConnected = { connected ->
                signIn = null
                if (connected.id != connection.id) onOpenServer(connected.id)
            },
            onDismiss = { signIn = null }
        )
    }

    editingKindLibrary?.let { library ->
        SmbMediaKindDialog(
            title = "Content Type: ${library.name}",
            selectedKind = library.kind,
            onKindSelected = { kind ->
                viewModel.setLibraryKind(connection.id, library.id, kind)
                editingKindLibrary = null
                Toast.makeText(
                    context,
                    "${library.name} set to ${kind.smbShortLabel()}. Rescan to rebuild index.",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onDismiss = { editingKindLibrary = null }
        )
    }

    subfolderEditorState?.let { (parentLibrary, initialSubfolders) ->
        SmbSubfoldersDialog(
            parentLibrary = parentLibrary,
            initialFolders = initialSubfolders,
            onLoadSubfolders = { relativePath -> viewModel.listSmbSubfolders(connection.id, relativePath) },
            onApply = { configured ->
                viewModel.replaceSmbLibraryWithSubfolders(connection.id, parentLibrary.id, configured)
                subfolderEditorState = null
                Toast.makeText(
                    context,
                    "Subfolders updated. Rescan SMB Library to index them.",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onDismiss = { subfolderEditorState = null }
        )
    }

    if (confirmRemove) {
        NuvioDialog(
            onDismiss = { confirmRemove = false },
            title = stringResource(R.string.servers_remove_confirm_title),
            subtitle = stringResource(R.string.servers_remove_confirm_message, connection.name)
        ) {
            SettingsDialogActionRow {
                SettingsDialogActionButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { confirmRemove = false }
                )
                SettingsDialogActionButton(
                    text = stringResource(R.string.servers_remove),
                    onClick = {
                        confirmRemove = false
                        viewModel.remove(connection.id)
                    },
                    primary = true
                )
            }
        }
    }

    if (showHiddenItemsDialog) {
        HiddenLibraryEntriesDialog(
            items = excludedItems,
            onRestore = { entry ->
                viewModel.restoreExcludedItem(connection.id, entry.itemId) { ok ->
                    Toast.makeText(
                        context,
                        if (ok) "Restored \"${entry.title}\". Rescan to re-add it." else "Could not restore item",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onRestoreAll = {
                viewModel.restoreAllExcludedItems(connection.id) { count ->
                    Toast.makeText(
                        context,
                        if (count > 0) "Restored $count hidden entries. Rescan to re-add them." else "No hidden entries to restore",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onDismiss = { showHiddenItemsDialog = false }
        )
    }

    pinSubfolderLibrary?.let { library ->
        PinSubfolderToHomeDialog(
            rootPath = library.id,
            rootName = library.name,
            onLoadSubfolders = { path -> viewModel.listSmbSubfolders(connection.id, path) },
            onPin = { chosenPath, chosenTitle ->
                viewModel.pinHomeDirectory(
                    connectionId = connection.id,
                    libraryId = library.id,
                    title = chosenTitle,
                    serverName = connection.name,
                    relativePath = chosenPath.takeIf { !it.equals(library.id, ignoreCase = true) },
                    openAsCatalog = chosenPath.equals(library.id, ignoreCase = true) && !library.browseOnly
                )
                pinSubfolderLibrary = null
                Toast.makeText(context, "Pinned \"$chosenTitle\" to Home", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { pinSubfolderLibrary = null }
        )
    }
}

@Composable
private fun HiddenLibraryEntriesDialog(
    items: List<SmbExcludedEntry>,
    onRestore: (SmbExcludedEntry) -> Unit,
    onRestoreAll: () -> Unit,
    onDismiss: () -> Unit
) {
    NuvioDialog(
        onDismiss = onDismiss,
        title = "Hidden Library Entries",
        subtitle = "Items removed ONLY from Nuvio's library (files on disk are untouched).",
        width = 680.dp
    ) {
        if (items.isEmpty()) {
            Text(
                text = "No hidden library entries.",
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary
            )
        } else {
            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(items, key = { it.itemId }) { entry ->
                        SettingsActionRow(
                            title = entry.title.ifBlank { entry.itemId },
                            subtitle = entry.filePaths.firstOrNull() ?: entry.itemId,
                            value = "Restore",
                            leadingIcon = Icons.AutoMirrored.Filled.Undo,
                            onClick = { onRestore(entry) }
                        )
                    }
                }
            }
        }
        SettingsDialogActionRow {
            if (items.isNotEmpty()) {
                SettingsDialogActionButton(
                    text = "Restore All",
                    onClick = onRestoreAll
                )
            }
            SettingsDialogActionButton(text = "Close", onClick = onDismiss, primary = true)
        }
    }
}

@Composable
private fun PinSubfolderToHomeDialog(
    rootPath: String,
    rootName: String,
    onLoadSubfolders: suspend (String) -> List<com.nuvio.tv.data.mediaserver.smb.SmbFileEntry>,
    onPin: (path: String, title: String) -> Unit,
    onDismiss: () -> Unit
) {
    var currentPath by remember(rootPath) { mutableStateOf(rootPath) }
    var currentTitle by remember(rootPath, rootName) { mutableStateOf(rootName) }
    var subfolders by remember { mutableStateOf<List<com.nuvio.tv.data.mediaserver.smb.SmbFileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(currentPath) {
        loading = true
        error = null
        try {
            subfolders = onLoadSubfolders(currentPath)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            error = err.message ?: "Unable to list subfolders"
            subfolders = emptyList()
        } finally {
            loading = false
        }
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = "Pin Directory to Home",
        subtitle = "/$currentPath",
        width = 660.dp
    ) {
        Box(modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!currentPath.equals(rootPath, ignoreCase = true)) {
                    item(key = "pin_parent") {
                        SettingsActionRow(
                            title = "..",
                            subtitle = "Parent folder",
                            leadingIcon = Icons.AutoMirrored.Filled.Undo,
                            onClick = {
                                val parent = currentPath.substringBeforeLast('/', "")
                                currentPath = if (rootPath.isNotEmpty() &&
                                    !parent.equals(rootPath, ignoreCase = true) &&
                                    !parent.startsWith("$rootPath/", ignoreCase = true)
                                ) rootPath else parent
                                currentTitle = if (currentPath.equals(rootPath, ignoreCase = true)) rootName else currentPath.substringAfterLast('/')
                            }
                        )
                    }
                }
                when {
                    loading -> item(key = "loading") {
                        Text(
                            text = "Loading folders…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = NuvioTheme.colors.TextSecondary
                        )
                    }
                    error != null -> item(key = "error") {
                        Text(
                            text = error.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = NuvioTheme.colors.Error
                        )
                    }
                    subfolders.isEmpty() -> item(key = "empty") {
                        Text(
                            text = "No subfolders inside this directory.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = NuvioTheme.colors.TextSecondary
                        )
                    }
                    else -> items(subfolders, key = { it.relativePath }) { entry ->
                        SettingsActionRow(
                            title = entry.name,
                            subtitle = "Open folder",
                            leadingIcon = Icons.Default.FolderOpen,
                            onClick = {
                                currentPath = entry.relativePath
                                currentTitle = entry.name
                            }
                        )
                    }
                }
            }
        }
        SettingsDialogActionRow {
            SettingsDialogActionButton(text = stringResource(R.string.action_cancel), onClick = onDismiss)
            SettingsDialogActionButton(
                text = "Pin This Folder",
                primary = true,
                onClick = { onPin(currentPath, currentTitle.ifBlank { rootName }) }
            )
        }
    }
}

@Composable
private fun SmbSubfoldersDialog(
    parentLibrary: ServerLibrary,
    initialFolders: List<SmbFolderConfig>,
    onLoadSubfolders: suspend (String) -> List<com.nuvio.tv.data.mediaserver.smb.SmbFileEntry>,
    onApply: (List<SmbFolderConfig>) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var folders by remember(parentLibrary.id) { mutableStateOf(initialFolders) }
    var splitHistory by remember(parentLibrary.id) { mutableStateOf<List<SmbFolderConfig>>(emptyList()) }
    var editingKindPath by remember(parentLibrary.id) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    NuvioDialog(
        onDismiss = { if (!busy) onDismiss() },
        title = "Subfolders: ${parentLibrary.name}",
        subtitle = "Set each subfolder as Movies, TV Series, Mixed, or Browse-Only.",
        width = 740.dp
    ) {
        Box(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (splitHistory.isNotEmpty()) {
                    val parentToRestore = splitHistory.last()
                    item(key = "restore_${parentToRestore.path}") {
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
                        onPickKind = { editingKindPath = folder.path },
                        onExpandSubfolders = {
                            scope.launch {
                                busy = true
                                error = null
                                try {
                                    val subEntries = onLoadSubfolders(folder.path)
                                    if (subEntries.isEmpty()) {
                                        error = "No subfolders found in ${folder.name}"
                                    } else {
                                        splitHistory = splitHistory + folder
                                        folders = replaceFolderWithSubfolders(folders, folder.path, subEntries.toSmbFolderConfigs())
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
                    )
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
                text = stringResource(R.string.action_cancel),
                enabled = !busy,
                onClick = onDismiss
            )
            SettingsDialogActionButton(
                text = "Apply Subfolders",
                enabled = !busy && folders.isNotEmpty(),
                primary = true,
                onClick = { onApply(folders) }
            )
        }
    }

    val editingKindFolder = editingKindPath?.let { path ->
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
                editingKindPath = null
            },
            onDismiss = { editingKindPath = null }
        )
    }
}
