package com.nuvio.tv.data.backup

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.favorites.FavoriteItem
import com.nuvio.tv.data.favorites.FavoritesRepository
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.smb.SmbCredentials
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import kotlin.random.Random

object NuvioBackupService {
    private val LOOPBACK_URL_REGEX = Regex("""^http://127\.0\.0\.1:\d+/.*$""")

    fun buildExportPayload(
        options: BackupExportOptions = BackupExportOptions(),
        profileId: Int = 1,
        nowEpochMs: Long = System.currentTimeMillis(),
        libraryItemsProvider: (Int) -> List<NuvioBackupLibraryItem> = { emptyList() },
        favoritesProvider: (Int) -> List<FavoriteItem> = { FavoritesRepository.snapshotItems(it) },
        connectionsProvider: () -> List<ServerConnection> = { emptyList() },
        tokenProvider: (String) -> String? = { null },
        addonsProvider: (Int) -> List<NuvioBackupAddonEntry> = { emptyList() }
    ): NuvioBackupPayload {
        val exportedServers = if (options.includeServers) {
            connectionsProvider().map { conn ->
                NuvioBackupServerEntry(
                    originalConnectionId = conn.id,
                    providerId = conn.providerId,
                    name = conn.name,
                    address = conn.address,
                    remoteServerId = conn.remoteServerId,
                    remoteUserId = conn.remoteUserId,
                    userName = conn.userName,
                    libraries = conn.libraries,
                    enabled = conn.enabled,
                    useCatalogMetadata = conn.useCatalogMetadata,
                    importWatchState = conn.importWatchState,
                    token = if (options.includeCredentials) tokenProvider(conn.id) else null
                )
            }
        } else {
            null
        }

        val exportedLibrary = if (options.includeLibrary) {
            libraryItemsProvider(profileId).map(::sanitizeLibraryItemForExport)
        } else {
            null
        }

        val exportedFavorites = if (options.includeFavorites) {
            favoritesProvider(profileId).map(::sanitizeFavoriteForExport)
        } else {
            null
        }

        val exportedAddons = if (options.includeAddons) {
            addonsProvider(profileId)
        } else {
            null
        }

        val hasCredentials = options.includeServers &&
            options.includeCredentials &&
            exportedServers.orEmpty().any { !it.token.isNullOrEmpty() }

        return NuvioBackupPayload(
            version = NUVIO_BACKUP_VERSION,
            exportedAtEpochMs = nowEpochMs,
            appVersion = BuildConfig.VERSION_NAME,
            includesCredentials = hasCredentials,
            libraryItems = exportedLibrary,
            favorites = exportedFavorites,
            mediaServers = exportedServers,
            addons = exportedAddons
        )
    }

    fun applyImportPayload(
        payload: NuvioBackupPayload,
        mode: BackupImportMode = BackupImportMode.MERGE,
        profileId: Int = 1,
        connectionsProvider: () -> List<ServerConnection> = { emptyList() },
        tokenProvider: (String) -> String? = { null },
        storeServer: (ServerConnection, String) -> Unit = { _, _ -> },
        removeServer: (String) -> Unit = {},
        importLibrary: (List<NuvioBackupLibraryItem>, Boolean, Int) -> Int = { _, _, _ -> 0 },
        importFavorites: (List<FavoriteItem>, Boolean, Int) -> Int = { items, replace, pid ->
            FavoritesRepository.importItems(items, replace, pid)
        },
        existingAddonsProvider: (Int) -> List<NuvioBackupAddonEntry> = { emptyList() },
        applyAddons: (Int, List<NuvioBackupAddonEntry>) -> Unit = { _, _ -> }
    ): BackupImportSummary {
        val replace = mode == BackupImportMode.REPLACE
        val connectionIdRemap = linkedMapOf<String, String>()
        var serversImported = 0

        val incomingServers = payload.mediaServers
        if (incomingServers != null) {
            val currentConnections = connectionsProvider()
            val preImportTokensByConnId = currentConnections.associate { conn ->
                conn.id to tokenProvider(conn.id)
            }
            if (replace) {
                currentConnections.forEach { removeServer(it.id) }
            }
            val existingAfterReplace = if (replace) emptyList() else currentConnections
            val usedIds = existingAfterReplace.mapTo(mutableSetOf()) { it.id }

            fun findMatchingConnection(
                candidates: List<ServerConnection>,
                entry: NuvioBackupServerEntry
            ): ServerConnection? = candidates.firstOrNull { conn ->
                conn.providerId == entry.providerId &&
                    ((conn.remoteServerId == entry.remoteServerId && conn.remoteUserId == entry.remoteUserId) ||
                        (conn.address.equals(entry.address, ignoreCase = true) && conn.remoteUserId == entry.remoteUserId))
            }

            for (entry in incomingServers) {
                val match = findMatchingConnection(existingAfterReplace, entry)
                val preImportMatch = match ?: findMatchingConnection(currentConnections, entry)
                val targetId = when {
                    match != null -> match.id
                    entry.originalConnectionId.isNotBlank() && entry.originalConnectionId !in usedIds ->
                        entry.originalConnectionId
                    else -> generateId("c", usedIds)
                }
                usedIds += targetId
                val credentialRef = match?.credentialRef ?: generateId("k", emptySet())
                val preservedToken = preImportMatch?.let { preImportTokensByConnId[it.id] }
                val resolvedToken = when {
                    entry.token != null -> entry.token
                    !preservedToken.isNullOrEmpty() -> preservedToken
                    entry.providerId == SmbProvider.ID && entry.remoteUserId.equals("guest", ignoreCase = true) ->
                        SmbCredentials(guest = true).encode()
                    else -> ""
                }
                val connection = ServerConnection(
                    id = targetId,
                    providerId = entry.providerId,
                    name = entry.name,
                    address = entry.address,
                    remoteServerId = entry.remoteServerId,
                    remoteUserId = entry.remoteUserId,
                    userName = entry.userName.orEmpty(),
                    credentialRef = credentialRef,
                    libraries = entry.libraries,
                    enabled = entry.enabled,
                    useCatalogMetadata = entry.useCatalogMetadata,
                    importWatchState = entry.importWatchState
                )
                storeServer(connection, resolvedToken)
                if (entry.originalConnectionId.isNotBlank()) {
                    connectionIdRemap[entry.originalConnectionId] = targetId
                }
                serversImported++
            }
        }

        val libraryImported = payload.libraryItems?.let { rawItems ->
            val remapped = rawItems.map { item ->
                val nextId = remapServerItemId(item.id, connectionIdRemap)
                if (nextId == item.id) item else item.copy(id = nextId)
            }
            importLibrary(remapped, replace, profileId)
        } ?: 0

        val favoritesImported = payload.favorites?.let { rawFavs ->
            val remapped = rawFavs.map { fav ->
                val nextId = remapServerItemId(fav.id, connectionIdRemap)
                if (nextId == fav.id) fav else fav.copy(id = nextId)
            }
            importFavorites(remapped, replace, profileId)
        } ?: 0

        val addonsImported = payload.addons?.let { rawAddons ->
            val incoming = rawAddons.mapIndexed { idx, entry ->
                entry.copy(
                    manifestUrl = entry.manifestUrl.trim(),
                    sortOrder = entry.sortOrder.takeIf { it >= 0 } ?: idx
                )
            }.filter { it.manifestUrl.isNotBlank() }

            if (replace) {
                applyAddons(profileId, incoming)
            } else {
                val existing = existingAddonsProvider(profileId)
                val mergedByUrl = linkedMapOf<String, NuvioBackupAddonEntry>()
                existing.sortedBy { it.sortOrder }.forEach { dto ->
                    mergedByUrl[dto.manifestUrl.trim().lowercase()] = dto
                }
                incoming.sortedBy { it.sortOrder }.forEach { dto ->
                    val key = dto.manifestUrl.trim().lowercase()
                    val prev = mergedByUrl[key]
                    mergedByUrl[key] = if (prev == null) {
                        dto.copy(sortOrder = mergedByUrl.size)
                    } else {
                        prev.copy(name = dto.name ?: prev.name, enabled = dto.enabled)
                    }
                }
                val finalAddons = mergedByUrl.values.mapIndexed { idx, dto -> dto.copy(sortOrder = idx) }
                applyAddons(profileId, finalAddons)
            }
            incoming.size
        } ?: 0

        return BackupImportSummary(
            libraryImported = libraryImported,
            favoritesImported = favoritesImported,
            serversImported = serversImported,
            addonsImported = addonsImported,
            remappedConnectionIds = connectionIdRemap.toMap()
        )
    }

    fun remapServerItemId(
        rawId: String,
        connectionIdRemap: Map<String, String>
    ): String {
        if (connectionIdRemap.isEmpty()) return rawId
        val ref = ServerItemRef.parse(rawId) ?: return rawId
        val mappedConnId = connectionIdRemap[ref.connectionId] ?: return rawId
        if (mappedConnId == ref.connectionId) return rawId
        return ServerItemRef(mappedConnId, ref.itemId).encode()
    }

    fun suggestedFileName(epochMs: Long = System.currentTimeMillis()): String =
        "nuvio-backup-$epochMs.json"

    private fun sanitizeUrl(url: String?): String? =
        url?.takeUnless { LOOPBACK_URL_REGEX.matches(it) }

    private fun sanitizeLibraryItemForExport(item: NuvioBackupLibraryItem): NuvioBackupLibraryItem =
        item.copy(
            poster = sanitizeUrl(item.poster),
            banner = sanitizeUrl(item.banner),
            logo = sanitizeUrl(item.logo),
            rawPosterUrl = sanitizeUrl(item.rawPosterUrl),
            landscapePoster = sanitizeUrl(item.landscapePoster)
        )

    private fun sanitizeFavoriteForExport(item: FavoriteItem): FavoriteItem =
        item.copy(
            poster = sanitizeUrl(item.poster),
            banner = sanitizeUrl(item.banner),
            logo = sanitizeUrl(item.logo),
            rawPosterUrl = sanitizeUrl(item.rawPosterUrl),
            landscapePoster = sanitizeUrl(item.landscapePoster)
        )

    private fun generateId(prefix: String, existing: Set<String>): String {
        while (true) {
            val candidate = prefix + (0 until 15).joinToString("") { Random.nextInt(16).toString(16) }
            if (candidate !in existing) return candidate
        }
    }
}
