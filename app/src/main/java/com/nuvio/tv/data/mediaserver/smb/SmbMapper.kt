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
import com.nuvio.tv.domain.model.MetaCompany
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.Video
import kotlin.math.roundToInt

internal class SmbMapper(
    private val connectionId: String,
    private val preferLocalArtwork: Boolean = true,
    private val resolveLocalArtUrl: (String?) -> String? = { null }
) {
    fun ref(itemId: String): String = ServerItemRef(connectionId, itemId).encode()

    private fun resolveArt(localPath: String?, remoteUrl: String?): String? =
        if (preferLocalArtwork) {
            resolveLocalArtUrl(localPath) ?: remoteUrl
        } else {
            remoteUrl ?: resolveLocalArtUrl(localPath)
        }

    fun movieTitle(movie: SmbIndexedMovie): ServerTitle = ServerTitle(
        preview = MetaPreview(
            id = ref(movie.id),
            type = ContentType.MOVIE,
            rawType = ServerMediaKind.MOVIE.contentType,
            name = movie.displayTitle,
            poster = resolveArt(movie.localPosterPath, movie.metadata.posterUrl),
            posterShape = PosterShape.POSTER,
            background = resolveArt(movie.localBackdropPath, movie.metadata.backdropUrl),
            logo = resolveArt(movie.localLogoPath, movie.metadata.logoUrl),
            description = movie.metadata.overview,
            releaseInfo = movie.displayYear?.toString(),
            imdbRating = movie.metadata.rating?.toRoundedRatingFloat(),
            genres = movie.metadata.genres,
            runtime = movie.metadata.runtimeMinutes?.let { "$it min" },
            status = movie.metadata.status,
            ageRating = movie.metadata.ageRating,
            language = movie.metadata.language,
            released = movie.metadata.releaseDate,
            country = movie.metadata.country,
            imdbId = movie.externalIds.imdb,
            director = movie.metadata.directors,
            writer = movie.metadata.writers,
            metadataSource = movie.metadata.effectiveMetadataSource.toDomain(),
            addedAtEpochMs = movie.latestFileModifiedEpochMs.takeIf { it > 0L }
        ),
        externalIds = movie.externalIds.toTrackingExternalIds()
    )

    fun seriesTitle(series: SmbIndexedSeries): ServerTitle {
        val seasonCount = series.episodes
            .asSequence()
            .map { it.season }
            .filter { it > 0 }
            .distinct()
            .count()
            .takeIf { it > 0 }
        return ServerTitle(
            preview = MetaPreview(
                id = ref(series.id),
                type = ContentType.SERIES,
                rawType = ServerMediaKind.SERIES.contentType,
                name = series.displayTitle,
                poster = resolveArt(series.localPosterPath, series.metadata.posterUrl),
                posterShape = PosterShape.POSTER,
                background = resolveArt(series.localBackdropPath, series.metadata.backdropUrl),
                logo = resolveArt(series.localLogoPath, series.metadata.logoUrl),
                description = series.metadata.overview,
                releaseInfo = series.releaseInfo(),
                imdbRating = series.metadata.rating?.toRoundedRatingFloat(),
                genres = series.metadata.genres,
                runtime = series.metadata.runtimeMinutes?.let { "$it min" },
                status = series.metadata.status,
                ageRating = series.metadata.ageRating,
                language = series.metadata.language,
                released = series.metadata.releaseDate,
                country = series.metadata.country,
                imdbId = series.externalIds.imdb,
                director = series.metadata.directors,
                writer = series.metadata.writers,
                seasonCount = seasonCount,
                metadataSource = series.metadata.effectiveMetadataSource.toDomain(),
                addedAtEpochMs = series.latestFileModifiedEpochMs.takeIf { it > 0L }
            ),
            externalIds = series.externalIds.toTrackingExternalIds()
        )
    }

    fun movieDetails(movie: SmbIndexedMovie): ServerItemDetails {
        val externalIds = movie.externalIds.toTrackingExternalIds()
        return ServerItemDetails(
            meta = Meta(
                id = ref(movie.id),
                type = ContentType.MOVIE,
                rawType = ServerMediaKind.MOVIE.contentType,
                name = movie.displayTitle,
                poster = resolveArt(movie.localPosterPath, movie.metadata.posterUrl),
                posterShape = PosterShape.POSTER,
                background = resolveArt(movie.localBackdropPath, movie.metadata.backdropUrl),
                logo = resolveArt(movie.localLogoPath, movie.metadata.logoUrl),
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
                productionCompanies = movie.metadata.studios.map { MetaCompany(name = it) },
                ageRating = movie.metadata.ageRating,
                country = movie.metadata.country,
                awards = null,
                language = movie.metadata.language,
                links = emptyList(),
                imdbId = externalIds.imdb,
                released = movie.metadata.releaseDate,
                metadataSource = movie.metadata.effectiveMetadataSource.toDomain()
            ),
            externalIds = externalIds
        )
    }

    fun seriesDetails(series: SmbIndexedSeries): ServerItemDetails {
        val externalIds = series.externalIds.toTrackingExternalIds()
        val seasonPosters = resolveSeasonPosters(series)
        return ServerItemDetails(
            meta = Meta(
                id = ref(series.id),
                type = ContentType.SERIES,
                rawType = ServerMediaKind.SERIES.contentType,
                name = series.displayTitle,
                poster = resolveArt(series.localPosterPath, series.metadata.posterUrl),
                posterShape = PosterShape.POSTER,
                background = resolveArt(series.localBackdropPath, series.metadata.backdropUrl),
                logo = resolveArt(series.localLogoPath, series.metadata.logoUrl),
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
                videos = series.episodes.map { episode ->
                    episodeVideo(episode, seasonPosters[episode.season])
                },
                networks = series.metadata.studios.map { MetaCompany(name = it) },
                ageRating = series.metadata.ageRating,
                country = series.metadata.country,
                awards = null,
                language = series.metadata.language,
                links = emptyList(),
                imdbId = externalIds.imdb,
                released = series.metadata.releaseDate,
                seasonPosters = seasonPosters,
                metadataSource = series.metadata.effectiveMetadataSource.toDomain()
            ),
            externalIds = externalIds
        )
    }

    fun resolveSeasonPosters(series: SmbIndexedSeries): Map<Int, String> {
        if (series.localSeasonPosterPaths.isEmpty()) return emptyMap()
        return buildMap(series.localSeasonPosterPaths.size) {
            series.localSeasonPosterPaths.forEach { (season, path) ->
                resolveLocalArtUrl(path)?.let { url -> put(season, url) }
            }
        }
    }

    fun episodeVideo(episode: SmbIndexedEpisode, seasonPoster: String? = null): Video {
        val defaultTitle = if (episode.endEpisode != null && episode.endEpisode > episode.episode) {
            "Episodes ${episode.episode}-${episode.endEpisode}"
        } else {
            "Episode ${episode.episode}"
        }
        return Video(
            id = ref(episode.id),
            title = episode.title?.takeIf { it.isNotBlank() } ?: defaultTitle,
            released = episode.airDate,
            thumbnail = resolveArt(episode.localThumbnailPath, episode.thumbnailUrl),
            season = episode.season,
            episode = episode.episode,
            overview = episode.overview,
            runtime = episode.runtimeMinutes,
            rating = episode.rating,
            available = episode.files.isNotEmpty(),
            seasonPoster = seasonPoster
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
