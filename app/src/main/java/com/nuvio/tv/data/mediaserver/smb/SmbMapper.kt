package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerCandidate
import com.nuvio.tv.data.mediaserver.ServerItemDetails
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerPlaybackTarget
import com.nuvio.tv.data.mediaserver.ServerTitle
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaCastMember
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.Video
import kotlin.math.roundToInt

internal class SmbMapper(
    private val connectionId: String,
    private val resolveLocalArtUrl: (String?) -> String? = { null }
) {
    fun ref(itemId: String): String = ServerItemRef(connectionId, itemId).encode()

    fun movieTitle(movie: SmbIndexedMovie): ServerTitle = ServerTitle(
        preview = MetaPreview(
            id = ref(movie.id),
            type = ContentType.MOVIE,
            rawType = ServerMediaKind.MOVIE.contentType,
            name = movie.displayTitle,
            poster = movie.metadata.posterUrl ?: resolveLocalArtUrl(movie.localPosterPath),
            posterShape = PosterShape.POSTER,
            background = movie.metadata.backdropUrl ?: resolveLocalArtUrl(movie.localBackdropPath),
            logo = movie.metadata.logoUrl ?: resolveLocalArtUrl(movie.localLogoPath),
            description = movie.metadata.overview,
            releaseInfo = movie.displayYear?.toString(),
            imdbRating = movie.metadata.rating?.toRoundedRatingFloat(),
            genres = movie.metadata.genres,
            released = movie.metadata.releaseDate,
            imdbId = movie.externalIds.imdb
        ),
        externalIds = movie.externalIds.toTrackingExternalIds()
    )

    fun seriesTitle(series: SmbIndexedSeries): ServerTitle = ServerTitle(
        preview = MetaPreview(
            id = ref(series.id),
            type = ContentType.SERIES,
            rawType = ServerMediaKind.SERIES.contentType,
            name = series.displayTitle,
            poster = series.metadata.posterUrl ?: resolveLocalArtUrl(series.localPosterPath),
            posterShape = PosterShape.POSTER,
            background = series.metadata.backdropUrl ?: resolveLocalArtUrl(series.localBackdropPath),
            logo = series.metadata.logoUrl ?: resolveLocalArtUrl(series.localLogoPath),
            description = series.metadata.overview,
            releaseInfo = series.releaseInfo(),
            imdbRating = series.metadata.rating?.toRoundedRatingFloat(),
            genres = series.metadata.genres,
            released = series.metadata.releaseDate,
            imdbId = series.externalIds.imdb
        ),
        externalIds = series.externalIds.toTrackingExternalIds()
    )

    fun movieDetails(movie: SmbIndexedMovie): ServerItemDetails {
        val externalIds = movie.externalIds.toTrackingExternalIds()
        return ServerItemDetails(
            meta = Meta(
                id = ref(movie.id),
                type = ContentType.MOVIE,
                rawType = ServerMediaKind.MOVIE.contentType,
                name = movie.displayTitle,
                poster = movie.metadata.posterUrl ?: resolveLocalArtUrl(movie.localPosterPath),
                posterShape = PosterShape.POSTER,
                background = movie.metadata.backdropUrl ?: resolveLocalArtUrl(movie.localBackdropPath),
                logo = movie.metadata.logoUrl ?: resolveLocalArtUrl(movie.localLogoPath),
                description = movie.metadata.overview,
                releaseInfo = movie.displayYear?.toString(),
                status = movie.metadata.status,
                imdbRating = movie.metadata.rating?.toRoundedRatingFloat(),
                genres = movie.metadata.genres,
                runtime = movie.metadata.runtimeMinutes?.let { "$it min" },
                director = movie.metadata.directors,
                writer = movie.metadata.writers,
                cast = movie.metadata.cast.map { it.name },
                castMembers = movie.metadata.cast.map { person ->
                    MetaCastMember(name = person.name, character = person.role, photo = person.photo)
                },
                videos = emptyList(),
                ageRating = movie.metadata.ageRating,
                country = null,
                awards = null,
                language = null,
                links = emptyList(),
                imdbId = externalIds.imdb,
                released = movie.metadata.releaseDate
            ),
            externalIds = externalIds
        )
    }

    fun seriesDetails(series: SmbIndexedSeries): ServerItemDetails {
        val externalIds = series.externalIds.toTrackingExternalIds()
        return ServerItemDetails(
            meta = Meta(
                id = ref(series.id),
                type = ContentType.SERIES,
                rawType = ServerMediaKind.SERIES.contentType,
                name = series.displayTitle,
                poster = series.metadata.posterUrl ?: resolveLocalArtUrl(series.localPosterPath),
                posterShape = PosterShape.POSTER,
                background = series.metadata.backdropUrl ?: resolveLocalArtUrl(series.localBackdropPath),
                logo = series.metadata.logoUrl ?: resolveLocalArtUrl(series.localLogoPath),
                description = series.metadata.overview,
                releaseInfo = series.releaseInfo(),
                status = series.metadata.status,
                imdbRating = series.metadata.rating?.toRoundedRatingFloat(),
                genres = series.metadata.genres,
                runtime = series.metadata.runtimeMinutes?.let { "$it min" },
                director = series.metadata.directors,
                writer = series.metadata.writers,
                cast = series.metadata.cast.map { it.name },
                castMembers = series.metadata.cast.map { person ->
                    MetaCastMember(name = person.name, character = person.role, photo = person.photo)
                },
                videos = series.episodes.map(::episodeVideo),
                ageRating = series.metadata.ageRating,
                country = null,
                awards = null,
                language = null,
                links = emptyList(),
                imdbId = externalIds.imdb,
                released = series.metadata.releaseDate
            ),
            externalIds = externalIds
        )
    }

    fun episodeVideo(episode: SmbIndexedEpisode): Video {
        val defaultTitle = if (episode.endEpisode != null && episode.endEpisode > episode.episode) {
            "Episodes ${episode.episode}-${episode.endEpisode}"
        } else {
            "Episode ${episode.episode}"
        }
        return Video(
            id = ref(episode.id),
            title = episode.title?.takeIf { it.isNotBlank() } ?: defaultTitle,
            released = episode.airDate,
            thumbnail = episode.thumbnailUrl,
            season = episode.season,
            episode = episode.episode,
            overview = episode.overview,
            runtime = episode.runtimeMinutes,
            rating = episode.rating,
            available = episode.files.isNotEmpty()
        )
    }

    fun candidates(itemId: String, files: List<SmbMediaFile>): List<ServerCandidate> {
        val itemRef = ServerItemRef(connectionId, itemId)
        return files.map { file ->
            val primaryParts = listOfNotNull(file.resolution, file.hdr, file.edition, file.source)
            val title = primaryParts.joinToString(" · ").ifBlank {
                file.container.ifBlank { file.fileName }
            }
            val detailParts = listOfNotNull(
                file.videoCodec,
                file.audioCodec,
                file.container.takeIf { it.isNotBlank() },
                file.subtitles.size.takeIf { it > 0 }?.let { count ->
                    if (count == 1) "1 subtitle" else "$count subtitles"
                }
            )
            ServerCandidate(
                target = ServerPlaybackTarget(item = itemRef, mediaSourceId = file.relativePath),
                title = title,
                description = detailParts.joinToString(" • ").ifBlank { null },
                filename = file.fileName,
                sizeBytes = file.sizeBytes.takeIf { it > 0L }
            )
        }
    }

    private fun SmbIndexedSeries.releaseInfo(): String? {
        val start = displayYear ?: return null
        val end = metadata.endYear
        return when {
            metadata.status.equals("Returning Series", ignoreCase = true) ||
                metadata.status.equals("Continuing", ignoreCase = true) -> "$start–"
            end != null && end > start -> "$start–$end"
            else -> start.toString()
        }
    }

    private fun Double.toRoundedRatingFloat(): Float = ((this * 10.0).roundToInt() / 10.0).toFloat()
}
