package com.nuvio.tv.data.mediaserver

import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.serverDisplayFieldsEqual
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.librarySyncIdentity
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val SERVER_AUTO_SAVE_BATCH_SIZE = 2000
internal const val SERVER_AUTO_SAVE_CONSTRAINED_BATCH_SIZE = 1500

internal fun defaultAutoSaveBatchSize(): Int =
    if (AppMemoryPressure.isConstrainedHeap()) SERVER_AUTO_SAVE_CONSTRAINED_BATCH_SIZE else SERVER_AUTO_SAVE_BATCH_SIZE

internal fun MetaPreview.toServerSavedLibraryItem(addonBaseUrl: String): SavedLibraryItem? {
    val itemId = id.trim()
    val itemType = apiType.trim()
    if (itemId.isEmpty() || itemType.isEmpty()) return null
    if (itemType.equals(ServerMediaKind.COLLECTION.contentType, ignoreCase = true) ||
        ServerCatalog.isCollection(itemId, itemType)
    ) {
        return null
    }
    return SavedLibraryItem(
        id = itemId,
        type = itemType,
        name = name,
        poster = poster,
        posterShape = posterShape,
        background = null,
        description = null,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating,
        genres = genres,
        addonBaseUrl = addonBaseUrl,
        logo = logo,
        addedAt = addedAtEpochMs?.takeIf { it > 0L } ?: 0L
    )
}

internal suspend fun syncServerLibraryItemsToSaved(
    connection: ServerConnection,
    isStillActive: () -> Boolean,
    loadFirstPage: suspend (libraryId: String) -> CatalogRow,
    loadNextPage: suspend (row: CatalogRow, skip: Int) -> CatalogRow,
    importItems: suspend (List<SavedLibraryItem>) -> Int,
    batchSize: Int = SERVER_AUTO_SAVE_BATCH_SIZE,
    existingIdentities: suspend () -> Set<String> = { emptySet() },
    onLibraryError: (library: ServerLibrary, error: Throwable) -> Unit = { _, _ -> },
    existingServerItems: suspend () -> Map<String, SavedLibraryItem> = { emptyMap() },
    updateExistingItems: suspend (List<SavedLibraryItem>) -> Int = { 0 },
    pruneStaleServerItems: (suspend (connectionId: String, activeIdentities: Set<String>) -> Int)? = null
): Int {
    if (!connection.enabled || !isStillActive()) return 0
    val targetLibraries = connection.selectedLibraries.filter { it.kind != ServerMediaKind.COLLECTION }
    if (targetLibraries.isEmpty()) return 0

    val addonBaseUrl = ServerCatalog.baseUrl(connection.id)
    val safeBatchSize = batchSize.coerceAtLeast(1)
    val knownIdentities = existingIdentities().toMutableSet()
    val knownServerItems = existingServerItems().toMutableMap()
    val seenIdentities = HashSet<String>()
    val buffer = ArrayList<SavedLibraryItem>()
    val updateBuffer = ArrayList<SavedLibraryItem>()
    val queuedUpdates = HashSet<String>()
    var totalAdded = 0
    var allLibrariesCompleted = true

    for (library in targetLibraries) {
        currentCoroutineContext().ensureActive()
        if (!isStillActive()) {
            allLibrariesCompleted = false
            break
        }
        try {
            var row = loadFirstPage(library.id)
            var previousSkip = 0
            while (isStillActive()) {
                currentCoroutineContext().ensureActive()
                for (item in row.items) {
                    val saved = item.toServerSavedLibraryItem(addonBaseUrl) ?: continue
                    val identity = librarySyncIdentity(saved.id, saved.type)
                    seenIdentities.add(identity)
                    if (knownIdentities.add(identity)) {
                        buffer.add(saved)
                        if (buffer.size >= safeBatchSize) {
                            if (!isStillActive()) break
                            totalAdded += importItems(buffer.toList())
                            buffer.clear()
                        }
                    } else {
                        val existing = knownServerItems[identity]
                        if (existing != null &&
                            (!existing.serverDisplayFieldsEqual(saved) || existing.background != null || existing.description != null) &&
                            queuedUpdates.add(identity)
                        ) {
                            updateBuffer.add(saved)
                            knownServerItems[identity] = saved
                            if (updateBuffer.size >= safeBatchSize) {
                                if (!isStillActive()) break
                                updateExistingItems(updateBuffer.toList())
                                updateBuffer.clear()
                            }
                        }
                    }
                }
                if (!row.hasMore) break
                if (row.items.isEmpty()) {
                    allLibrariesCompleted = false
                    break
                }
                val nextSkip = row.nextSkip
                if (nextSkip <= previousSkip) {
                    allLibrariesCompleted = false
                    break
                }
                previousSkip = nextSkip
                row = loadNextPage(row, nextSkip)
            }
            if (!isStillActive()) {
                allLibrariesCompleted = false
                break
            }
            if (buffer.isNotEmpty()) {
                totalAdded += importItems(buffer.toList())
                buffer.clear()
            }
            if (updateBuffer.isNotEmpty()) {
                updateExistingItems(updateBuffer.toList())
                updateBuffer.clear()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            allLibrariesCompleted = false
            onLibraryError(library, error)
        }
        AppMemoryPressure.trimIfPressured(excludeConnectionId = connection.id)
    }

    if (pruneStaleServerItems != null &&
        allLibrariesCompleted &&
        isStillActive() &&
        seenIdentities.isNotEmpty()
    ) {
        pruneStaleServerItems(connection.id, seenIdentities)
    }

    return totalAdded
}

@Singleton
class ServerLibraryAutoSaver @Inject constructor(
    private val repository: ServerRepository,
    private val serverCatalog: ServerCatalog,
    private val libraryPreferences: LibraryPreferences,
    private val profileManager: ProfileManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    fun scheduleSync(
        connectionId: String,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        scope.launch {
            try {
                syncConnectionToSaved(connectionId, profileId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppDiagnostics.recordError(
                    "ServerAutoSave",
                    "Failed to auto-save items for server $connectionId",
                    error
                )
            }
        }
    }

    suspend fun syncLibraryToSaved(
        connectionId: String,
        libraryId: String,
        profileId: Int = profileManager.activeProfileId.value
    ): Int {
        val mutex = mutexes.getOrPut("$profileId:$connectionId") { Mutex() }
        return mutex.withLock {
            if (profileManager.activeProfileId.value != profileId) return@withLock 0
            val connection = repository.connection(connectionId, profileId) ?: return@withLock 0
            val targetLib = connection.libraries.firstOrNull {
                it.id.equals(libraryId, ignoreCase = true) &&
                    !it.browseOnly &&
                    it.selected &&
                    it.kind != ServerMediaKind.COLLECTION
            } ?: return@withLock 0
            val scopedConnection = connection.copy(libraries = listOf(targetLib.copy(selected = true)))
            libraryPreferences.compactBloatedServerItems(profileId)
            syncServerLibraryItemsToSaved(
                connection = scopedConnection,
                isStillActive = {
                    profileManager.activeProfileId.value == profileId &&
                        repository.connection(connectionId, profileId)?.enabled == true
                },
                loadFirstPage = { libId -> serverCatalog.row(connectionId, libId) },
                loadNextPage = { row, skip -> serverCatalog.page(row, skip) },
                importItems = { items ->
                    libraryPreferences.importItems(items = items, replace = false, profileId = profileId)
                },
                batchSize = defaultAutoSaveBatchSize(),
                existingIdentities = {
                    libraryPreferences.getExistingItemIdentities(profileId)
                },
                existingServerItems = {
                    libraryPreferences.getExistingServerItems(profileId)
                },
                updateExistingItems = { items ->
                    libraryPreferences.upsertServerDisplayItems(items = items, profileId = profileId)
                },
                pruneStaleServerItems = null,
                onLibraryError = { library, error ->
                    AppDiagnostics.recordError(
                        "ServerAutoSave",
                        "Failed to auto-save library '${library.name}' from '${connection.name}'",
                        error
                    )
                }
            )
        }
    }

    suspend fun syncConnectionToSaved(
        connectionId: String,
        profileId: Int = profileManager.activeProfileId.value
    ): Int {
        val mutex = mutexes.getOrPut("$profileId:$connectionId") { Mutex() }
        return mutex.withLock {
            if (profileManager.activeProfileId.value != profileId) return@withLock 0
            val connection = repository.connection(connectionId, profileId) ?: return@withLock 0
            libraryPreferences.compactBloatedServerItems(profileId)
            syncServerLibraryItemsToSaved(
                connection = connection,
                isStillActive = {
                    profileManager.activeProfileId.value == profileId &&
                        repository.connection(connectionId, profileId)?.enabled == true
                },
                loadFirstPage = { libraryId -> serverCatalog.row(connectionId, libraryId) },
                loadNextPage = { row, skip -> serverCatalog.page(row, skip) },
                importItems = { items ->
                    libraryPreferences.importItems(items = items, replace = false, profileId = profileId)
                },
                batchSize = defaultAutoSaveBatchSize(),
                existingIdentities = {
                    libraryPreferences.getExistingItemIdentities(profileId)
                },
                existingServerItems = {
                    libraryPreferences.getExistingServerItems(profileId)
                },
                updateExistingItems = { items ->
                    libraryPreferences.upsertServerDisplayItems(items = items, profileId = profileId)
                },
                pruneStaleServerItems = { connId, activeIdentities ->
                    val latestConn = repository.connection(connId, profileId)
                    val canPrune = if (latestConn != null && latestConn.providerId == SmbProvider.ID) {
                        val smb = repository.provider(latestConn) as? SmbProvider
                        val selectedIds = latestConn.selectedLibraries
                            .filter { it.kind != ServerMediaKind.COLLECTION }
                            .mapTo(mutableSetOf()) { it.id }
                        smb != null && !smb.hasIncompleteLibrary(connId, selectedIds)
                    } else {
                        latestConn != null
                    }
                    if (canPrune) {
                        libraryPreferences.pruneOrphanedServerItemsForConnection(
                            connectionId = connId,
                            activeIdentities = activeIdentities,
                            profileId = profileId
                        )
                    } else {
                        0
                    }
                },
                onLibraryError = { library, error ->
                    AppDiagnostics.recordError(
                        "ServerAutoSave",
                        "Failed to auto-save library '${library.name}' from '${connection.name}'",
                        error
                    )
                }
            )
        }
    }
}
