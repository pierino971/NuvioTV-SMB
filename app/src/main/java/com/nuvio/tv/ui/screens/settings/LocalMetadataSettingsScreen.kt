@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
fun LocalMetadataSettingsContent(
    viewModel: LocalMetadataSettingsViewModel = hiltViewModel(),
    initialFocusRequester: FocusRequester? = null
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var showModeDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.local_metadata_title),
            subtitle = stringResource(R.string.local_metadata_subtitle)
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
                    item(key = "local_metadata_mode") {
                        SettingsActionRow(
                            title = stringResource(R.string.local_metadata_mode_title),
                            subtitle = modeDescription(uiState.mode),
                            value = modeLabel(uiState.mode),
                            onClick = { showModeDialog = true },
                            modifier = Modifier
                                .padding(top = NuvioTheme.spacing.xxs)
                                .then(
                                    if (initialFocusRequester != null) {
                                        Modifier.focusRequester(initialFocusRequester)
                                    } else {
                                        Modifier
                                    }
                                )
                        )
                    }

                    item(key = "local_metadata_prefer_artwork") {
                        SettingsToggleRow(
                            title = stringResource(R.string.local_metadata_prefer_artwork_title),
                            subtitle = stringResource(R.string.local_metadata_prefer_artwork_subtitle),
                            checked = uiState.preferLocalArtwork,
                            onToggle = {
                                viewModel.onEvent(
                                    LocalMetadataSettingsEvent.TogglePreferLocalArtwork(!uiState.preferLocalArtwork)
                                )
                            }
                        )
                    }

                    item(key = "local_metadata_show_badge") {
                        SettingsToggleRow(
                            title = stringResource(R.string.local_metadata_show_badge_title),
                            subtitle = stringResource(R.string.local_metadata_show_badge_subtitle),
                            checked = uiState.showSourceBadge,
                            onToggle = {
                                viewModel.onEvent(
                                    LocalMetadataSettingsEvent.ToggleShowSourceBadge(!uiState.showSourceBadge)
                                )
                            }
                        )
                    }

                    item(key = "local_metadata_supported_files_note") {
                        SettingsNote(
                            text = stringResource(R.string.local_metadata_supported_files_summary)
                        )
                    }
                }
                SettingsVerticalScrollIndicators(state = listState)
            }
        }
    }

    if (showModeDialog) {
        LocalMetadataModeDialog(
            selectedMode = uiState.mode,
            onSelect = { mode ->
                viewModel.onEvent(LocalMetadataSettingsEvent.SetMode(mode))
                showModeDialog = false
            },
            onDismiss = { showModeDialog = false }
        )
    }
}

@Composable
private fun LocalMetadataModeDialog(
    selectedMode: LocalMetadataMode,
    onSelect: (LocalMetadataMode) -> Unit,
    onDismiss: () -> Unit
) {
    val selectedFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { selectedFocusRequester.requestFocus() }
    }
    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.local_metadata_mode_dialog_title),
        subtitle = stringResource(R.string.local_metadata_subtitle),
        width = 660.dp
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LocalMetadataMode.entries.forEach { mode ->
                val isSelected = mode == selectedMode
                SettingsActionRow(
                    title = modeLabel(mode),
                    subtitle = modeDescription(mode),
                    leadingIcon = if (isSelected) Icons.Default.Check else null,
                    onClick = { onSelect(mode) },
                    modifier = if (isSelected) {
                        Modifier.focusRequester(selectedFocusRequester)
                    } else {
                        Modifier
                    }
                )
            }
        }
        SettingsDialogActionRow {
            SettingsDialogActionButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss
            )
        }
    }
}

@Composable
private fun modeLabel(mode: LocalMetadataMode): String = when (mode) {
    LocalMetadataMode.LOCAL_FIRST -> stringResource(R.string.local_metadata_mode_local_first)
    LocalMetadataMode.LOCAL_ONLY -> stringResource(R.string.local_metadata_mode_local_only)
    LocalMetadataMode.TMDB_FIRST -> stringResource(R.string.local_metadata_mode_tmdb_first)
}

@Composable
private fun modeDescription(mode: LocalMetadataMode): String = when (mode) {
    LocalMetadataMode.LOCAL_FIRST -> stringResource(R.string.local_metadata_mode_local_first_desc)
    LocalMetadataMode.LOCAL_ONLY -> stringResource(R.string.local_metadata_mode_local_only_desc)
    LocalMetadataMode.TMDB_FIRST -> stringResource(R.string.local_metadata_mode_tmdb_first_desc)
}
