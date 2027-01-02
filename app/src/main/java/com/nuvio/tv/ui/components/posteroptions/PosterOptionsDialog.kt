package com.nuvio.tv.ui.components.posteroptions

import com.nuvio.tv.core.tracking.providerId
import com.nuvio.tv.ui.theme.NuvioTheme

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.di.AppExtrasEntryPoint
import com.nuvio.tv.core.tracking.TrackingMembershipRemovalImpact
import com.nuvio.tv.core.tracking.TrackingMembershipRemovalConfirmation
import com.nuvio.tv.core.tracking.supportsMembershipFor
import com.nuvio.tv.data.mediaserver.MediaFileDetailsRequest
import com.nuvio.tv.domain.model.isSeriesLikeType
import com.nuvio.tv.ui.components.MediaFileDetailsDialog
import com.nuvio.tv.ui.components.NuvioDialog

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun PosterOptionsDialog(
    title: String,
    isInLibrary: Boolean,
    isLibraryPending: Boolean,
    isWatched: Boolean,
    isWatchedPending: Boolean,
    isFavorite: Boolean? = null,
    onDismiss: () -> Unit,
    onDetails: () -> Unit,
    onToggleLibrary: () -> Unit,
    onToggleFavorite: (() -> Unit)? = null,
    onFileDetails: (() -> Unit)? = null,
    onManageLists: () -> Unit,
    onToggleWatched: () -> Unit
) {
    val primaryFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        primaryFocusRequester.requestFocus()
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = title,
        subtitle = stringResource(R.string.home_poster_dialog_subtitle)
    ) {
        Button(
            onClick = onDetails,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(primaryFocusRequester),
            colors = ButtonDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                contentColor = NuvioTheme.colors.TextPrimary
            )
        ) {
            Text(stringResource(R.string.cw_action_go_to_details))
        }

        Button(
            onClick = onToggleLibrary,
            enabled = !isLibraryPending,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                contentColor = NuvioTheme.colors.TextPrimary
            )
        ) {
            Text(
                if (isInLibrary) {
                    stringResource(R.string.hero_remove_from_library)
                } else {
                    stringResource(R.string.hero_add_to_library)
                }
            )
        }

        Button(
            onClick = onManageLists,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                contentColor = NuvioTheme.colors.TextPrimary
            )
        ) {
            Text(stringResource(R.string.library_manage_lists))
        }

        Button(
            onClick = onToggleWatched,
            enabled = !isWatchedPending,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                contentColor = NuvioTheme.colors.TextPrimary
            )
        ) {
            Text(
                if (isWatched) {
                    stringResource(R.string.hero_mark_unwatched)
                } else {
                    stringResource(R.string.hero_mark_watched)
                }
            )
        }

        if (onToggleFavorite != null && isFavorite != null) {
            Button(
                onClick = onToggleFavorite,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.colors(
                    containerColor = NuvioTheme.colors.BackgroundCard,
                    contentColor = NuvioTheme.colors.TextPrimary
                )
            ) {
                Text(if (isFavorite) "Remove from Favorites" else "Add to Favorites")
            }
        }

        if (onFileDetails != null) {
            Button(
                onClick = onFileDetails,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.colors(
                    containerColor = NuvioTheme.colors.BackgroundCard,
                    contentColor = NuvioTheme.colors.TextPrimary
                )
            ) {
                Text("File / Folder Details")
            }
        }
    }
}

@Composable
fun PosterOptionsHost(
    state: PosterOptionsState,
    controller: PosterOptionsController,
    onNavigateToDetail: (id: String, type: String, addonBaseUrl: String) -> Unit
) {
    val context = LocalContext.current
    val entryPoint = remember(context) { AppExtrasEntryPoint.from(context) }
    var fileDetailsRequest by remember { mutableStateOf<MediaFileDetailsRequest?>(null) }

    val target = state.target
    if (target != null) {
        val isSeries = isSeriesLikeType(target.apiType)
        PosterOptionsDialog(
            title = target.name,
            isInLibrary = state.isInLibrary,
            isLibraryPending = state.isLibraryPending,
            isWatched = state.isWatched,
            isWatchedPending = state.isWatchedPending,
            isFavorite = state.isFavorite,
            onDismiss = { controller.dismiss() },
            onDetails = {
                onNavigateToDetail(target.id, target.apiType, state.addonBaseUrl)
                controller.dismiss()
            },
            onToggleLibrary = {
                controller.toggleLibrary()
                controller.dismiss()
            },
            onToggleFavorite = {
                controller.toggleFavorite()
                controller.dismiss()
            },
            onFileDetails = {
                fileDetailsRequest = MediaFileDetailsRequest.CatalogItem(
                    type = target.apiType,
                    metaId = target.id,
                    title = target.name
                )
                controller.dismiss()
            },
            onManageLists = { controller.openListPicker() },
            onToggleWatched = {
                if (isSeries) {
                    controller.toggleSeriesWatched()
                } else {
                    controller.toggleMovieWatched()
                }
                controller.dismiss()
            }
        )
    }

    fileDetailsRequest?.let { req ->
        MediaFileDetailsDialog(
            request = req,
            serverRepository = entryPoint.serverRepository(),
            serverMatcher = entryPoint.serverMatcher(),
            onDismiss = { fileDetailsRequest = null }
        )
    }

    if (state.listPickerActive) {
        val contentType = state.listPickerContentType.orEmpty()
        val destinationTabs = state.libraryListTabs.filter { tab ->
            tab.supportsMembershipFor(contentType)
        }
        PosterListPickerDialog(
            title = state.listPickerTitle.orEmpty(),
            tabs = destinationTabs,
            membership = state.listPickerMembership,
            isPending = state.listPickerPending,
            error = state.listPickerError,
            onToggle = { key -> controller.toggleListMembership(key) },
            onSave = { controller.saveListPicker() },
            onDismiss = { controller.dismissListPicker() },
            preferredSourceId = state.librarySourceMode.providerId?.storageId
        )
    }

    val confirmations = state.removalConfirmations
    if (confirmations.isNotEmpty()) {
        TrackingRemovalConfirmationDialog(
            itemTitle = state.listPickerTitle.orEmpty(),
            confirmations = confirmations,
            isPending = state.listPickerPending || state.isLibraryPending,
            onConfirm = controller::confirmDestructiveRemoval,
            onDismiss = controller::cancelDestructiveRemoval
        )
    }

    state.pendingServerLibraryRemoval?.let { pendingItem ->
        NuvioDialog(
            onDismiss = controller::cancelServerLibraryRemoval,
            title = "Remove from Library?",
            subtitle = "Removes \"${pendingItem.name}\" from Nuvio's library only and prevents future scans from re-adding it. Files on your disk / NAS will NOT be deleted.",
            width = 580.dp,
            suppressFirstKeyUp = false
        ) {
            Button(
                onClick = controller::confirmServerLibraryRemoval,
                enabled = !state.isLibraryPending,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Remove from Library")
            }
            Button(
                onClick = controller::cancelServerLibraryRemoval,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.colors(
                    containerColor = NuvioTheme.colors.BackgroundCard,
                    contentColor = NuvioTheme.colors.TextPrimary
                )
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    }
}

@Composable
fun TrackingRemovalConfirmationDialog(
    itemTitle: String,
    confirmations: List<TrackingMembershipRemovalConfirmation>,
    isPending: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val providers = confirmations.joinToString { confirmation ->
        confirmation.providerId.storageId.replaceFirstChar(Char::uppercase)
    }
    val impacts = confirmations.flatMapTo(linkedSetOf()) { confirmation -> confirmation.impacts }
    val impact = when (impacts) {
        setOf(TrackingMembershipRemovalImpact.WATCHED_HISTORY) ->
            stringResource(R.string.tracking_removal_impact_history)
        setOf(TrackingMembershipRemovalImpact.RATING) ->
            stringResource(R.string.tracking_removal_impact_rating)
        else -> stringResource(R.string.tracking_removal_impact_history_rating)
    }
    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.tracking_removal_title, providers),
        subtitle = stringResource(R.string.tracking_removal_message, itemTitle, providers, impact),
        width = 560.dp,
        suppressFirstKeyUp = false
    ) {
        Button(
            onClick = onConfirm,
            enabled = !isPending,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.action_remove_anyway))
        }
        Button(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                contentColor = NuvioTheme.colors.TextPrimary
            )
        ) {
            Text(stringResource(R.string.action_cancel))
        }
    }
}
