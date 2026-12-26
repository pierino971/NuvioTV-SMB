package com.nuvio.tv.data.backup

import com.nuvio.tv.data.favorites.CompatPosterShapeSerializer
import com.nuvio.tv.data.favorites.FavoriteItem
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val NUVIO_BACKUP_VERSION = 1

@Serializable
data class NuvioBackupLibraryItem(
    val id: String,
    val type: String,
    val name: String,
    val poster: String? = null,
    val banner: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
    val genres: List<String> = emptyList(),
    @Serializable(with = CompatPosterShapeSerializer::class)
    val posterShape: PosterShape = PosterShape.POSTER,
    val imdbId: String? = null,
    val tmdbId: Int? = null,
    val rawPosterUrl: String? = null,
    val landscapePoster: String? = null,
    val savedAtEpochMs: Long = 0L
) {
    fun toSavedLibraryItem(): SavedLibraryItem = SavedLibraryItem(
        id = id,
        type = type,
        name = name,
        poster = poster,
        posterShape = posterShape,
        background = banner,
        description = description,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating?.toFloatOrNull(),
        genres = genres,
        addonBaseUrl = null,
        logo = logo,
        addedAt = savedAtEpochMs
    )

    companion object {
        fun fromSavedLibraryItem(item: SavedLibraryItem): NuvioBackupLibraryItem = NuvioBackupLibraryItem(
            id = item.id,
            type = item.type,
            name = item.name,
            poster = item.poster,
            banner = item.background,
            logo = item.logo,
            description = item.description,
            releaseInfo = item.releaseInfo,
            imdbRating = item.imdbRating?.toString(),
            genres = item.genres,
            posterShape = item.posterShape,
            savedAtEpochMs = item.addedAt
        )
    }
}

@Serializable
data class NuvioBackupPayload(
    val version: Int = NUVIO_BACKUP_VERSION,
    val exportedAtEpochMs: Long = 0L,
    val appVersion: String = "",
    val includesCredentials: Boolean = false,
    val libraryItems: List<NuvioBackupLibraryItem>? = null,
    val favorites: List<FavoriteItem>? = null,
    val mediaServers: List<NuvioBackupServerEntry>? = null,
    val addons: List<NuvioBackupAddonEntry>? = null
) {
    val libraryCount: Int get() = libraryItems?.size ?: 0
    val favoritesCount: Int get() = favorites?.size ?: 0
    val serversCount: Int get() = mediaServers?.size ?: 0
    val addonsCount: Int get() = addons?.size ?: 0
    val hasAnySection: Boolean
        get() = libraryItems != null || favorites != null || mediaServers != null || addons != null
}

@Serializable
data class NuvioBackupServerEntry(
    val originalConnectionId: String,
    val providerId: String,
    val name: String,
    val address: String,
    val remoteServerId: String,
    val remoteUserId: String,
    val userName: String? = null,
    val libraries: List<ServerLibrary> = emptyList(),
    val enabled: Boolean = true,
    val useCatalogMetadata: Boolean = false,
    val importWatchState: Boolean = false,
    val token: String? = null
)

@Serializable
data class NuvioBackupAddonEntry(
    val manifestUrl: String,
    val name: String? = null,
    val enabled: Boolean = true,
    val sortOrder: Int = 0
)

data class BackupExportOptions(
    val includeLibrary: Boolean = true,
    val includeFavorites: Boolean = true,
    val includeServers: Boolean = true,
    val includeCredentials: Boolean = false,
    val includeAddons: Boolean = true
) {
    val hasSelection: Boolean
        get() = includeLibrary || includeFavorites || includeServers || includeAddons
}

enum class BackupImportMode {
    MERGE,
    REPLACE
}

data class BackupImportSummary(
    val libraryImported: Int = 0,
    val favoritesImported: Int = 0,
    val serversImported: Int = 0,
    val addonsImported: Int = 0,
    val remappedConnectionIds: Map<String, String> = emptyMap()
)

data class LocalBackupFileEntry(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long
)

sealed interface BackupFileResult {
    data class Success(val displayPath: String, val content: String? = null) : BackupFileResult
    data object Cancelled : BackupFileResult
    data class Error(val message: String) : BackupFileResult
}

@OptIn(ExperimentalSerializationApi::class)
object NuvioBackupCodec {
    private val encodeJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val decodeJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun encode(payload: NuvioBackupPayload): String =
        encodeJson.encodeToString(NuvioBackupPayload.serializer(), payload)

    fun decode(raw: String): NuvioBackupPayload? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            decodeJson.decodeFromString(NuvioBackupPayload.serializer(), trimmed)
        }.getOrNull()?.takeIf { it.version in 1..NUVIO_BACKUP_VERSION && it.hasAnySection }
    }
}
