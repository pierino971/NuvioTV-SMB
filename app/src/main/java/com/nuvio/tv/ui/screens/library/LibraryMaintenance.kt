package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import kotlinx.coroutines.CancellationException

internal data class LibraryUpdateAllResult(
    val updatedSources: Int,
    val failedSources: Int,
)

internal data class LibraryCleanResult(
    val removedSavedItems: Int,
    val cleanedSmbEntries: Int,
) {
    val totalCleaned: Int
        get() = removedSavedItems + cleanedSmbEntries
}

/**
 * Refreshes every enabled library source: Saved/tracking library, Cloud library (if enabled),
 * and every enabled media server (including re-indexing SMB shares with indexed libraries).
 */
internal suspend fun updateAllLibrarySources(
    pullSaved: suspend () -> Unit,
    isCloudEnabled: () -> Boolean,
    refreshCloud: suspend () -> Unit,
    enabledServers: () -> List<ServerConnection>,
    latestConnection: (String) -> ServerConnection? = { null },
    refreshServerLibraries: suspend (String) -> Unit,
    reindexSmb: suspend (String) -> Unit,
    syncServerToSaved: suspend (String) -> Unit = {},
    notifyServersUpdated: () -> Unit,
    onAfterServer: () -> Unit = {},
): LibraryUpdateAllResult {
    var updatedSources = 0
    var failedSources = 0

    try {
        pullSaved()
        updatedSources++
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        AppDiagnostics.recordError("LibraryMaintenance", "Failed to refresh Saved library", error)
        failedSources++
    }

    if (isCloudEnabled()) {
        try {
            refreshCloud()
            updatedSources++
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            AppDiagnostics.recordError("LibraryMaintenance", "Failed to refresh Cloud library", error)
            failedSources++
        }
    }

    val servers = enabledServers()
    for (connection in servers) {
        try {
            refreshServerLibraries(connection.id)
            if (connection.providerId == SmbProvider.ID) {
                val current = latestConnection(connection.id) ?: connection
                val hasIndexedLibraries = current.libraries.isEmpty() || current.selectedLibraries.isNotEmpty()
                if (hasIndexedLibraries) {
                    reindexSmb(connection.id)
                }
            }
            syncServerToSaved(connection.id)
            updatedSources++
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            AppDiagnostics.recordError("LibraryMaintenance", "Failed to update server ${connection.name}", error)
            failedSources++
        } finally {
            onAfterServer()
        }
    }

    if (servers.isNotEmpty()) {
        notifyServersUpdated()
    }

    return LibraryUpdateAllResult(
        updatedSources = updatedSources,
        failedSources = failedSources,
    )
}

/**
 * Cleans orphaned/missing media server entries and stale caches while keeping saved titles
 * and server connections intact.
 */
internal suspend fun cleanLibrary(
    enabledServers: () -> List<ServerConnection>,
    pruneOrphanedSavedServerItems: suspend ((ServerItemRef) -> Boolean) -> Int,
    cleanSmbProvider: suspend (List<ServerConnection>) -> Int,
    clearServerMatcher: () -> Unit,
    notifyServersUpdated: () -> Unit,
    pruneStaleActiveServerItems: suspend (List<ServerConnection>) -> Int = { 0 },
): LibraryCleanResult {
    val activeConnections = enabledServers()
    val enabledConnectionIds = activeConnections.mapTo(mutableSetOf()) { it.id }

    var removedSavedItems = pruneOrphanedSavedServerItems { ref -> ref.connectionId !in enabledConnectionIds }
    val cleanedSmbEntries = cleanSmbProvider(activeConnections)
    removedSavedItems += pruneStaleActiveServerItems(activeConnections)
    clearServerMatcher()
    if (removedSavedItems > 0 || cleanedSmbEntries > 0) {
        notifyServersUpdated()
    }
    return LibraryCleanResult(
        removedSavedItems = removedSavedItems,
        cleanedSmbEntries = cleanedSmbEntries,
    )
}
