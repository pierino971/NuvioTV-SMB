package com.nuvio.tv.data.favorites

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import java.util.Locale
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

object CompatPosterShapeSerializer : KSerializer<PosterShape> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("CompatPosterShape", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: PosterShape) {
        val wire = when (value) {
            PosterShape.POSTER -> "Poster"
            PosterShape.LANDSCAPE -> "Landscape"
            PosterShape.SQUARE -> "Square"
        }
        encoder.encodeString(wire)
    }

    override fun deserialize(decoder: Decoder): PosterShape =
        PosterShape.fromString(decoder.decodeString())
}

@Serializable
data class FavoriteItem(
    val id: String,
    val type: String,
    val name: String,
    val poster: String? = null,
    val banner: String? = null,
    val logo: String? = null,
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
    val genres: List<String> = emptyList(),
    @Serializable(with = CompatPosterShapeSerializer::class)
    val posterShape: PosterShape = PosterShape.POSTER,
    val imdbId: String? = null,
    val tmdbId: Int? = null,
    val rawPosterUrl: String? = null,
    val landscapePoster: String? = null,
    val favoritedAtEpochMs: Long = 0L
) {
    val canonicalType: String
        get() = canonicalFavoriteType(type)

    val canonicalKey: String
        get() = favoriteCanonicalKey(id, type)

    val resolvedImdbId: String?
        get() = extractImdbId(imdbId) ?: extractImdbId(id)

    val resolvedTmdbId: Int?
        get() = tmdbId?.takeIf { it > 0 } ?: extractTmdbId(id)

    fun toMetaPreview(): MetaPreview = MetaPreview(
        id = id,
        type = ContentType.fromString(type),
        rawType = type,
        name = name,
        poster = poster,
        posterShape = posterShape,
        background = banner,
        logo = logo,
        description = null,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating?.toFloatOrNull(),
        genres = genres,
        imdbId = imdbId,
        rawPosterUrl = rawPosterUrl,
        landscapePoster = landscapePoster
    )
}

@Serializable
data class FavoriteTombstone(
    val key: String,
    val deletedAtEpochMs: Long,
    val canonicalType: String = "",
    val imdbId: String? = null,
    val tmdbId: Int? = null
)

@Serializable
data class StoredFavoritesPayload(
    val items: List<FavoriteItem> = emptyList(),
    val tombstones: List<FavoriteTombstone> = emptyList()
)

data class FavoritesUiState(
    val items: List<FavoriteItem> = emptyList(),
    val isLoaded: Boolean = false
)

enum class FavoritesFilter {
    ALL,
    MOVIES,
    SERIES
}

internal object FavoritesPayloadCodec {
    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun decode(raw: String): StoredFavoritesPayload =
        try {
            json.decodeFromString(StoredFavoritesPayload.serializer(), raw)
        } catch (_: Throwable) {
            StoredFavoritesPayload()
        }

    fun encode(payload: StoredFavoritesPayload): String =
        json.encodeToString(StoredFavoritesPayload.serializer(), payload)
}

fun canonicalFavoriteType(type: String): String = when (type.trim().lowercase(Locale.ROOT)) {
    "movie", "film", "films", "movies" -> "movie"
    "series", "tv", "show", "shows", "tvshow", "tvshows" -> "series"
    else -> type.trim().lowercase(Locale.ROOT)
}

fun isFavoriteSupportedType(type: String): Boolean =
    canonicalFavoriteType(type) in setOf("movie", "series")

fun favoriteCanonicalKey(id: String, type: String): String =
    "${canonicalFavoriteType(type)}:${id.trim()}"

internal fun extractImdbId(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val candidate = trimmed.substringBefore(':').lowercase(Locale.ROOT)
    return candidate.takeIf { it.startsWith("tt") && it.length >= 7 && it.substring(2).all(Char::isDigit) }
}

internal fun extractTmdbId(raw: String?): Int? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val lower = trimmed.lowercase(Locale.ROOT)
    val numeric = if (lower.startsWith("tmdb:")) lower.removePrefix("tmdb:").substringBefore(':') else return null
    return numeric.toIntOrNull()?.takeIf { it > 0 }
}

internal fun FavoriteItem.matchesIdentity(
    id: String,
    type: String,
    imdbId: String? = null,
    tmdbId: Int? = null
): Boolean {
    val targetType = canonicalFavoriteType(type)
    if (canonicalType != targetType) return false
    if (canonicalKey == favoriteCanonicalKey(id, targetType)) return true

    val targetTmdb = tmdbId?.takeIf { it > 0 } ?: extractTmdbId(id)
    val selfTmdb = resolvedTmdbId
    if (selfTmdb != null && targetTmdb != null && selfTmdb == targetTmdb) return true

    val targetImdb = extractImdbId(imdbId) ?: extractImdbId(id)
    val selfImdb = resolvedImdbId
    if (selfImdb != null && targetImdb != null && selfImdb.equals(targetImdb, ignoreCase = true)) return true

    return false
}

internal fun FavoriteTombstone.matchesItem(item: FavoriteItem): Boolean {
    val tombType = canonicalType.takeIf { it.isNotBlank() } ?: key.substringBefore(':').trim().lowercase(Locale.ROOT)
    if (tombType != item.canonicalType) return false
    if (key == item.canonicalKey) return true

    val tombTmdb = tmdbId?.takeIf { it > 0 } ?: extractTmdbId(key.substringAfter(':', ""))
    val itemTmdb = item.resolvedTmdbId
    if (tombTmdb != null && itemTmdb != null && tombTmdb == itemTmdb) return true

    val tombImdb = extractImdbId(imdbId) ?: extractImdbId(key.substringAfter(':', ""))
    val itemImdb = item.resolvedImdbId
    if (tombImdb != null && itemImdb != null && tombImdb.equals(itemImdb, ignoreCase = true)) return true

    return false
}

internal fun mergeFavoritesPayloads(
    local: StoredFavoritesPayload,
    remote: StoredFavoritesPayload
): StoredFavoritesPayload {
    val mergedItems = mutableListOf<FavoriteItem>()
    fun absorbItem(candidate: FavoriteItem) {
        if (!isFavoriteSupportedType(candidate.type)) return
        val existingIdx = mergedItems.indexOfFirst { existing ->
            existing.matchesIdentity(
                id = candidate.id,
                type = candidate.type,
                imdbId = candidate.resolvedImdbId,
                tmdbId = candidate.resolvedTmdbId
            )
        }
        if (existingIdx < 0) {
            mergedItems += candidate
        } else {
            val existing = mergedItems[existingIdx]
            val winner = if (candidate.favoritedAtEpochMs >= existing.favoritedAtEpochMs) candidate else existing
            val loser = if (winner === candidate) existing else candidate
            mergedItems[existingIdx] = winner.copy(
                poster = winner.poster ?: loser.poster,
                banner = winner.banner ?: loser.banner,
                logo = winner.logo ?: loser.logo,
                releaseInfo = winner.releaseInfo ?: loser.releaseInfo,
                imdbRating = winner.imdbRating ?: loser.imdbRating,
                genres = winner.genres.ifEmpty { loser.genres },
                imdbId = winner.resolvedImdbId ?: loser.resolvedImdbId,
                tmdbId = winner.resolvedTmdbId ?: loser.resolvedTmdbId,
                rawPosterUrl = winner.rawPosterUrl ?: loser.rawPosterUrl,
                landscapePoster = winner.landscapePoster ?: loser.landscapePoster
            )
        }
    }
    local.items.forEach(::absorbItem)
    remote.items.forEach(::absorbItem)

    val tombstonesByKey = linkedMapOf<String, FavoriteTombstone>()
    fun absorbTombstone(tombstone: FavoriteTombstone) {
        val existing = tombstonesByKey[tombstone.key]
        if (existing == null || tombstone.deletedAtEpochMs > existing.deletedAtEpochMs) {
            tombstonesByKey[tombstone.key] = tombstone
        }
    }
    local.tombstones.forEach(::absorbTombstone)
    remote.tombstones.forEach(::absorbTombstone)
    val allTombstones = tombstonesByKey.values.toList()

    val survivingItems = mergedItems.filter { item ->
        val newestDelete = allTombstones
            .filter { it.matchesItem(item) }
            .maxOfOrNull { it.deletedAtEpochMs }
        newestDelete == null || item.favoritedAtEpochMs > newestDelete
    }.sortedByDescending { it.favoritedAtEpochMs }

    val survivingTombstones = allTombstones.filter { tombstone ->
        val newestFavorite = survivingItems
            .filter { item -> tombstone.matchesItem(item) }
            .maxOfOrNull { it.favoritedAtEpochMs }
        newestFavorite == null || tombstone.deletedAtEpochMs >= newestFavorite
    }.sortedByDescending { it.deletedAtEpochMs }.take(MAX_FAVORITE_TOMBSTONES)

    return StoredFavoritesPayload(
        items = survivingItems,
        tombstones = survivingTombstones
    )
}

private const val MAX_FAVORITE_TOMBSTONES = 500

fun Meta.toFavoriteItem(
    favoritedAtEpochMs: Long,
    tmdbId: Int? = null
): FavoriteItem =
    FavoriteItem(
        id = id,
        type = apiType,
        name = name,
        poster = poster,
        banner = background,
        logo = logo,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating?.toString(),
        genres = genres,
        posterShape = posterShape,
        imdbId = extractImdbId(imdbId) ?: extractImdbId(id),
        tmdbId = tmdbId?.takeIf { it > 0 } ?: extractTmdbId(id),
        rawPosterUrl = rawPosterUrl,
        landscapePoster = landscapePoster,
        favoritedAtEpochMs = favoritedAtEpochMs
    )

fun MetaPreview.toFavoriteItem(
    favoritedAtEpochMs: Long,
    imdbId: String? = null,
    tmdbId: Int? = null
): FavoriteItem =
    FavoriteItem(
        id = id,
        type = apiType,
        name = name,
        poster = poster,
        banner = background,
        logo = logo,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating?.toString(),
        genres = genres,
        posterShape = posterShape,
        imdbId = extractImdbId(imdbId) ?: extractImdbId(this.imdbId) ?: extractImdbId(id),
        tmdbId = tmdbId?.takeIf { it > 0 } ?: extractTmdbId(id),
        rawPosterUrl = rawPosterUrl,
        landscapePoster = landscapePoster,
        favoritedAtEpochMs = favoritedAtEpochMs
    )

fun LibraryEntry.toFavoriteItem(favoritedAtEpochMs: Long): FavoriteItem =
    FavoriteItem(
        id = id,
        type = type,
        name = name,
        poster = poster,
        banner = background,
        logo = logo,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating?.toString(),
        genres = genres,
        posterShape = posterShape,
        imdbId = extractImdbId(imdbId) ?: extractImdbId(id),
        tmdbId = tmdbId?.takeIf { it > 0 } ?: extractTmdbId(id),
        rawPosterUrl = rawPosterUrl,
        landscapePoster = landscapePoster,
        favoritedAtEpochMs = favoritedAtEpochMs
    )
