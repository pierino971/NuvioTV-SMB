package com.nuvio.tv.data.mediaserver.smb

import android.os.Build
import android.util.Log
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.domain.model.TmdbApiKeyHolder
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class SmbEnrichedResult(
    val externalIds: SmbExternalIds,
    val metadata: SmbRichMetadata
)

internal sealed interface SmbEnrichAttempt {
    data class Enriched(val result: SmbEnrichedResult) : SmbEnrichAttempt
    data object NotFound : SmbEnrichAttempt
    data object TransientFailure : SmbEnrichAttempt
}

internal data class SmbEpisodeMetadata(
    val title: String?,
    val overview: String?,
    val airDate: String?,
    val thumbnailUrl: String?,
    val runtimeMinutes: Int?,
    val rating: Double?
)

internal data class SmbHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap()
)

internal class SmbMetadataEnricher(
    private val httpGet: (suspend (String) -> String)? = null,
    private val apiKeyProvider: () -> String = { TmdbApiKeyHolder.effectiveApiKey() },
    private val languageProvider: () -> String = { TmdbApiKeyHolder.language.ifBlank { "en" } },
    private val httpRawGet: suspend (String) -> SmbHttpResponse = DEFAULT_HTTP_RAW_GET,
    private val minRequestIntervalMs: Long = DEFAULT_MIN_REQUEST_INTERVAL_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxConcurrency: Int = defaultMaxConcurrency(),
    private val fallbackLanguageProvider: () -> String? = { Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() } },
) {
    private val tag = "SmbMetadataEnricher"
    private val json = Json { ignoreUnknownKeys = true }
    private val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
    private val paceMutex = Mutex()
    private var lastRequestAtMs = 0L

    @Volatile
    private var backoffUntilMs = 0L

    fun isConfigured(): Boolean = apiKeyProvider().trim().isNotEmpty()

    suspend fun enrichMovie(
        title: String,
        year: Int?,
        existingIds: SmbExternalIds,
        existingMetadata: SmbRichMetadata,
        preferExisting: Boolean = false,
        originalTitle: String? = existingMetadata.originalTitle,
    ): SmbEnrichedResult? =
        (enrichMovieAttempt(title, year, existingIds, existingMetadata, preferExisting, originalTitle) as? SmbEnrichAttempt.Enriched)?.result

    suspend fun enrichMovieAttempt(
        title: String,
        year: Int?,
        existingIds: SmbExternalIds,
        existingMetadata: SmbRichMetadata,
        preferExisting: Boolean = false,
        originalTitle: String? = existingMetadata.originalTitle,
        alternateTitles: List<String> = emptyList(),
    ): SmbEnrichAttempt {
        val apiKey = apiKeyProvider().trim().ifEmpty { return SmbEnrichAttempt.TransientFailure }
        val language = languageProvider().trim().ifEmpty { "en" }
        return semaphore.withPermit {
            try {
                suspend fun fetchMovieDetails(id: Long): TmdbMovieDetailWire? = fetch(
                    endpoint = "movie/$id",
                    apiKey = apiKey,
                    query = mapOf(
                        "language" to language,
                        "append_to_response" to "external_ids,credits,images",
                        "include_image_language" to "${language.substringBefore('-')},en,null"
                    )
                )

                var tmdbId = existingIds.tmdb
                var details: TmdbMovieDetailWire? = tmdbId?.let { fetchMovieDetails(it) }
                if (details == null) {
                    val staleTmdbId = tmdbId
                    val fallbackId = existingIds.imdb?.let { findTmdbIdByImdb(it, isMovie = true, apiKey = apiKey) }
                        ?: searchMovieTmdbId(
                            title = title,
                            year = year,
                            apiKey = apiKey,
                            language = language,
                            originalTitle = originalTitle,
                            alternateTitles = alternateTitles,
                        )
                    if (fallbackId == null || fallbackId == staleTmdbId) {
                        return@withPermit SmbEnrichAttempt.NotFound
                    }
                    tmdbId = fallbackId
                    details = fetchMovieDetails(fallbackId) ?: return@withPermit SmbEnrichAttempt.NotFound
                }

                val baseIds = if (existingIds.tmdb != null && existingIds.tmdb != tmdbId) {
                    existingIds.copy(tmdb = tmdbId)
                } else {
                    existingIds
                }
                val ids = baseIds.mergeMissing(
                    SmbExternalIds(
                        imdb = details.externalIds?.imdbId?.takeIf { it.startsWith("tt") }
                            ?: details.imdbId?.takeIf { it.startsWith("tt") },
                        tmdb = tmdbId
                    )
                )
                val releaseYear = details.releaseDate?.take(4)?.toIntOrNull()
                val directors = details.credits?.crew.orEmpty()
                    .filter { it.job.equals("Director", ignoreCase = true) }
                    .mapNotNull { it.name?.takeIf(String::isNotBlank) }
                    .distinct()
                val maxWriters = if (AppMemoryPressure.isConstrainedHeap()) 2 else 5
                val maxCast = if (AppMemoryPressure.isConstrainedHeap()) 6 else 15
                val writers = details.credits?.crew.orEmpty()
                    .filter { it.department.equals("Writing", ignoreCase = true) }
                    .mapNotNull { it.name?.takeIf(String::isNotBlank) }
                    .distinct()
                    .take(maxWriters)
                val cast = details.credits?.cast.orEmpty()
                    .sortedBy { it.order ?: Int.MAX_VALUE }
                    .take(maxCast)
                    .mapNotNull { actor ->
                        val name = actor.name?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                        SmbPersonInfo(
                            name = name,
                            role = actor.character?.takeIf(String::isNotBlank),
                            photo = tmdbImage(actor.profilePath, "w185")
                        )
                    }
                val logoPath = selectLogoPath(details.images?.logos.orEmpty(), language)
                val tmdbCountry = details.productionCountries
                    .mapNotNull { it.iso31661?.takeIf(String::isNotBlank) ?: it.name?.takeIf(String::isNotBlank) }
                    .distinct()
                    .take(3)
                    .joinToString(", ")
                    .ifBlank { null }
                val tmdbLanguage = details.originalLanguage?.trim()?.takeIf(String::isNotBlank)
                val tmdbStudios = details.productionCompanies
                    .mapNotNull { it.name?.trim()?.takeIf(String::isNotBlank) }
                    .distinct()
                    .take(5)
                val tmdbMeta = SmbRichMetadata(
                    title = details.title?.takeIf(String::isNotBlank),
                    originalTitle = details.originalTitle?.takeIf(String::isNotBlank),
                    year = releaseYear,
                    releaseDate = details.releaseDate?.take(10)?.takeIf(String::isNotBlank),
                    status = details.status?.takeIf(String::isNotBlank),
                    overview = details.overview?.takeIf(String::isNotBlank),
                    rating = details.voteAverage?.takeIf { it > 0.0 },
                    runtimeMinutes = details.runtime?.takeIf { it > 0 },
                    genres = details.genres.mapNotNull { it.name?.takeIf(String::isNotBlank) },
                    directors = directors,
                    writers = writers,
                    cast = cast,
                    country = tmdbCountry,
                    language = tmdbLanguage,
                    studios = tmdbStudios,
                    posterUrl = tmdbImage(details.posterPath, "w500"),
                    backdropUrl = tmdbImage(details.backdropPath, "w1280"),
                    logoUrl = tmdbImage(logoPath, "w500"),
                )

                SmbEnrichAttempt.Enriched(
                    SmbEnrichedResult(
                        externalIds = ids,
                        metadata = mergeTmdbMetadata(
                            existing = existingMetadata,
                            tmdb = tmdbMeta,
                            preferExisting = preferExisting,
                        )
                    )
                )
            } catch (timeout: TimeoutCancellationException) {
                runCatching { Log.w(tag, "TMDB movie enrich timed out for '$title': ${timeout.message}") }
                SmbEnrichAttempt.TransientFailure
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (transient: TmdbTransientHttpException) {
                runCatching { Log.w(tag, "TMDB movie enrich transient HTTP error for '$title': ${transient.message}") }
                SmbEnrichAttempt.TransientFailure
            } catch (error: Exception) {
                runCatching { Log.w(tag, "TMDB movie enrich failed for '$title': ${error.message}") }
                SmbEnrichAttempt.TransientFailure
            }
        }
    }

    suspend fun enrichSeries(
        title: String,
        year: Int?,
        existingIds: SmbExternalIds,
        existingMetadata: SmbRichMetadata,
        preferExisting: Boolean = false,
        originalTitle: String? = existingMetadata.originalTitle,
    ): SmbEnrichedResult? =
        (enrichSeriesAttempt(title, year, existingIds, existingMetadata, preferExisting, originalTitle) as? SmbEnrichAttempt.Enriched)?.result

    suspend fun enrichSeriesAttempt(
        title: String,
        year: Int?,
        existingIds: SmbExternalIds,
        existingMetadata: SmbRichMetadata,
        preferExisting: Boolean = false,
        originalTitle: String? = existingMetadata.originalTitle,
        alternateTitles: List<String> = emptyList(),
    ): SmbEnrichAttempt {
        val apiKey = apiKeyProvider().trim().ifEmpty { return SmbEnrichAttempt.TransientFailure }
        val language = languageProvider().trim().ifEmpty { "en" }
        return semaphore.withPermit {
            try {
                suspend fun fetchTvDetails(id: Long): TmdbTvDetailWire? = fetch(
                    endpoint = "tv/$id",
                    apiKey = apiKey,
                    query = mapOf(
                        "language" to language,
                        "append_to_response" to "external_ids,credits,images",
                        "include_image_language" to "${language.substringBefore('-')},en,null"
                    )
                )

                var tmdbId = existingIds.tmdb
                var details: TmdbTvDetailWire? = tmdbId?.let { fetchTvDetails(it) }
                if (details == null) {
                    val staleTmdbId = tmdbId
                    val fallbackId = existingIds.imdb?.let { findTmdbIdByImdb(it, isMovie = false, apiKey = apiKey) }
                        ?: existingIds.tvdb?.let { findTmdbIdByTvdb(it, apiKey = apiKey) }
                        ?: searchTvTmdbId(
                            title = title,
                            year = year,
                            apiKey = apiKey,
                            language = language,
                            originalTitle = originalTitle,
                            alternateTitles = alternateTitles,
                        )
                    if (fallbackId == null || fallbackId == staleTmdbId) {
                        return@withPermit SmbEnrichAttempt.NotFound
                    }
                    tmdbId = fallbackId
                    details = fetchTvDetails(fallbackId) ?: return@withPermit SmbEnrichAttempt.NotFound
                }

                val baseIds = if (existingIds.tmdb != null && existingIds.tmdb != tmdbId) {
                    existingIds.copy(tmdb = tmdbId)
                } else {
                    existingIds
                }
                val ids = baseIds.mergeMissing(
                    SmbExternalIds(
                        imdb = details.externalIds?.imdbId?.takeIf { it.startsWith("tt") },
                        tmdb = tmdbId,
                        tvdb = details.externalIds?.tvdbId?.takeIf { it > 0L }
                    )
                )
                val firstYear = details.firstAirDate?.take(4)?.toIntOrNull()
                val lastYear = details.lastAirDate?.take(4)?.toIntOrNull()
                val creators = details.createdBy.mapNotNull { it.name?.takeIf(String::isNotBlank) }.distinct()
                val maxCast = if (AppMemoryPressure.isConstrainedHeap()) 6 else 15
                val cast = details.credits?.cast.orEmpty()
                    .sortedBy { it.order ?: Int.MAX_VALUE }
                    .take(maxCast)
                    .mapNotNull { actor ->
                        val name = actor.name?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                        SmbPersonInfo(
                            name = name,
                            role = actor.character?.takeIf(String::isNotBlank),
                            photo = tmdbImage(actor.profilePath, "w185")
                        )
                    }
                val logoPath = selectLogoPath(details.images?.logos.orEmpty(), language)
                val tmdbCountry = details.originCountry
                    .mapNotNull { it.trim().takeIf(String::isNotBlank) }
                    .distinct()
                    .take(3)
                    .joinToString(", ")
                    .ifBlank { null }
                val tmdbLanguage = details.originalLanguage?.trim()?.takeIf(String::isNotBlank)
                val tmdbStudios = details.networks
                    .mapNotNull { it.name?.trim()?.takeIf(String::isNotBlank) }
                    .ifEmpty { details.productionCompanies.mapNotNull { it.name?.trim()?.takeIf(String::isNotBlank) } }
                    .distinct()
                    .take(5)
                val tmdbMeta = SmbRichMetadata(
                    title = details.name?.takeIf(String::isNotBlank),
                    originalTitle = details.originalName?.takeIf(String::isNotBlank),
                    year = firstYear,
                    releaseDate = details.firstAirDate?.take(10)?.takeIf(String::isNotBlank),
                    endYear = lastYear,
                    status = details.status?.takeIf(String::isNotBlank),
                    overview = details.overview?.takeIf(String::isNotBlank),
                    rating = details.voteAverage?.takeIf { it > 0.0 },
                    runtimeMinutes = details.episodeRunTime.firstOrNull { it > 0 },
                    genres = details.genres.mapNotNull { it.name?.takeIf(String::isNotBlank) },
                    directors = creators,
                    cast = cast,
                    country = tmdbCountry,
                    language = tmdbLanguage,
                    studios = tmdbStudios,
                    posterUrl = tmdbImage(details.posterPath, "w500"),
                    backdropUrl = tmdbImage(details.backdropPath, "w1280"),
                    logoUrl = tmdbImage(logoPath, "w500"),
                )

                SmbEnrichAttempt.Enriched(
                    SmbEnrichedResult(
                        externalIds = ids,
                        metadata = mergeTmdbMetadata(
                            existing = existingMetadata,
                            tmdb = tmdbMeta,
                            preferExisting = preferExisting,
                        )
                    )
                )
            } catch (timeout: TimeoutCancellationException) {
                runCatching { Log.w(tag, "TMDB series enrich timed out for '$title': ${timeout.message}") }
                SmbEnrichAttempt.TransientFailure
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (transient: TmdbTransientHttpException) {
                runCatching { Log.w(tag, "TMDB series enrich transient HTTP error for '$title': ${transient.message}") }
                SmbEnrichAttempt.TransientFailure
            } catch (error: Exception) {
                runCatching { Log.w(tag, "TMDB series enrich failed for '$title': ${error.message}") }
                SmbEnrichAttempt.TransientFailure
            }
        }
    }

    private fun mergeTmdbMetadata(
        existing: SmbRichMetadata,
        tmdb: SmbRichMetadata,
        preferExisting: Boolean,
    ): SmbRichMetadata {
        val primary = if (preferExisting) existing else tmdb
        val fallback = if (preferExisting) tmdb else existing
        val source = if (preferExisting && existing.hasLocalNfo) SmbMetadataSource.LOCAL_TMDB else SmbMetadataSource.TMDB
        return existing.copy(
            title = primary.title?.takeIf(String::isNotBlank) ?: fallback.title?.takeIf(String::isNotBlank),
            originalTitle = primary.originalTitle?.takeIf(String::isNotBlank) ?: fallback.originalTitle?.takeIf(String::isNotBlank),
            year = primary.year ?: fallback.year,
            releaseDate = primary.releaseDate?.takeIf(String::isNotBlank) ?: fallback.releaseDate?.takeIf(String::isNotBlank),
            endYear = primary.endYear ?: fallback.endYear,
            status = primary.status?.takeIf(String::isNotBlank) ?: fallback.status?.takeIf(String::isNotBlank),
            overview = primary.overview?.takeIf(String::isNotBlank) ?: fallback.overview?.takeIf(String::isNotBlank),
            rating = primary.rating ?: fallback.rating,
            ageRating = primary.ageRating?.takeIf(String::isNotBlank) ?: fallback.ageRating?.takeIf(String::isNotBlank),
            runtimeMinutes = primary.runtimeMinutes ?: fallback.runtimeMinutes,
            genres = primary.genres.ifEmpty { fallback.genres },
            directors = primary.directors.ifEmpty { fallback.directors },
            writers = primary.writers.ifEmpty { fallback.writers },
            cast = primary.cast.ifEmpty { fallback.cast },
            country = primary.country?.takeIf(String::isNotBlank) ?: fallback.country?.takeIf(String::isNotBlank),
            language = primary.language?.takeIf(String::isNotBlank) ?: fallback.language?.takeIf(String::isNotBlank),
            studios = primary.studios.ifEmpty { fallback.studios },
            posterUrl = primary.posterUrl?.takeIf(String::isNotBlank) ?: fallback.posterUrl?.takeIf(String::isNotBlank),
            backdropUrl = primary.backdropUrl?.takeIf(String::isNotBlank) ?: fallback.backdropUrl?.takeIf(String::isNotBlank),
            logoUrl = primary.logoUrl?.takeIf(String::isNotBlank) ?: fallback.logoUrl?.takeIf(String::isNotBlank),
            tmdbEnriched = true,
            tmdbLastAttemptEpochMs = null,
            hasLocalNfo = existing.hasLocalNfo,
            metadataSource = source,
        )
    }

    suspend fun fetchSeasonEpisodes(tmdbId: Long, seasonNumber: Int): Map<Int, SmbEpisodeMetadata> {
        val apiKey = apiKeyProvider().trim().ifEmpty { return emptyMap() }
        val language = languageProvider().trim().ifEmpty { "en" }
        return semaphore.withPermit {
            try {
                val season = fetch<TmdbSeasonDetailWire>(
                    endpoint = "tv/$tmdbId/season/$seasonNumber",
                    apiKey = apiKey,
                    query = mapOf("language" to language)
                ) ?: return@withPermit emptyMap()

                season.episodes.mapNotNull { ep ->
                    val number = ep.episodeNumber ?: return@mapNotNull null
                    number to SmbEpisodeMetadata(
                        title = ep.name?.takeIf(String::isNotBlank),
                        overview = ep.overview?.takeIf(String::isNotBlank),
                        airDate = ep.airDate?.take(10)?.takeIf(String::isNotBlank),
                        thumbnailUrl = tmdbImage(ep.stillPath, "w500"),
                        runtimeMinutes = ep.runtime?.takeIf { it > 0 },
                        rating = ep.voteAverage?.takeIf { it > 0.0 }
                    )
                }.toMap()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }
        }
    }

    private suspend fun findTmdbIdByImdb(imdbId: String, isMovie: Boolean, apiKey: String): Long? {
        val response = fetch<TmdbFindWire>(
            endpoint = "find/$imdbId",
            apiKey = apiKey,
            query = mapOf("external_source" to "imdb_id")
        ) ?: return null
        return (if (isMovie) response.movieResults else response.tvResults)
            .firstOrNull()?.id?.takeIf { it > 0L }
    }

    private suspend fun findTmdbIdByTvdb(tvdbId: Long, apiKey: String): Long? {
        val response = fetch<TmdbFindWire>(
            endpoint = "find/$tvdbId",
            apiKey = apiKey,
            query = mapOf("external_source" to "tvdb_id")
        ) ?: return null
        return response.tvResults.firstOrNull()?.id?.takeIf { it > 0L }
    }

    private fun distinctSecondaryLanguage(primaryLanguage: String): String? {
        val candidate = fallbackLanguageProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val primaryBase = primaryLanguage.substringBefore('-').lowercase(Locale.ROOT)
        val candidateBase = candidate.substringBefore('-').lowercase(Locale.ROOT)
        if (candidateBase.isEmpty() || candidateBase == primaryBase || candidateBase == "und") return null
        return candidate
    }

    private suspend fun searchMovieCandidates(
        queryTitle: String,
        year: Int?,
        apiKey: String,
        language: String,
    ): List<SearchCandidate> {
        val encodedQuery = urlEncodeQueryValue(queryTitle)
        val firstPass = fetch<TmdbSearchMovieResponseWire>(
            endpoint = "search/movie",
            apiKey = apiKey,
            query = buildMap {
                put("query", encodedQuery)
                put("language", language)
                if (year != null) put("year", year.toString())
            }
        )?.results.orEmpty()

        val raw = if (firstPass.isEmpty() && year != null) {
            fetch<TmdbSearchMovieResponseWire>(
                endpoint = "search/movie",
                apiKey = apiKey,
                query = mapOf("query" to encodedQuery, "language" to language)
            )?.results.orEmpty()
        } else {
            firstPass
        }

        return raw.map {
            SearchCandidate(
                id = it.id,
                title = it.title.orEmpty(),
                originalTitle = it.originalTitle.orEmpty(),
                year = it.releaseDate?.take(4)?.toIntOrNull(),
                popularity = it.popularity ?: 0.0
            )
        }
    }

    private suspend fun searchMovieTmdbId(
        title: String,
        year: Int?,
        apiKey: String,
        language: String,
        originalTitle: String? = null,
        alternateTitles: List<String> = emptyList(),
    ): Long? {
        val cleanTitle = title.trim()
        val allAlternates = buildList {
            originalTitle?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            alternateTitles.forEach { alt -> alt.trim().takeIf { it.isNotEmpty() }?.let(::add) }
        }.distinctBy(SmbFilenameParser::normalizeTitleKey)

        val primaryCandidates = if (cleanTitle.isNotEmpty()) {
            searchMovieCandidates(cleanTitle, year, apiKey, language)
        } else {
            emptyList()
        }
        pickBestSearchMatch(
            targetTitle = cleanTitle,
            targetYear = year,
            candidates = primaryCandidates,
            alternateTitles = allAlternates,
            allowLocalizedRank1Fallback = false,
        )?.let { return it }

        // Retry search with originalTitle / distinct alternates when primary localized title didn't match.
        val titleNorm = SmbFilenameParser.normalizeTitleKey(cleanTitle)
        for (alt in allAlternates) {
            if (SmbFilenameParser.normalizeTitleKey(alt) == titleNorm) continue
            val altCandidates = searchMovieCandidates(alt, year, apiKey, language)
            pickBestSearchMatch(
                targetTitle = alt,
                targetYear = year,
                candidates = altCandidates,
                alternateTitles = listOf(cleanTitle) + allAlternates,
                allowLocalizedRank1Fallback = false,
            )?.let { return it }
        }

        // If TMDB returned results for a localized title (e.g. Italian title under language=en),
        // retry with the device's secondary locale so localized titles match directly.
        val secondaryLang = distinctSecondaryLanguage(language)
        if (secondaryLang != null && primaryCandidates.isNotEmpty() && cleanTitle.isNotEmpty()) {
            val localizedCandidates = runCatching {
                searchMovieCandidates(cleanTitle, year, apiKey, secondaryLang)
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
            pickBestSearchMatch(
                targetTitle = cleanTitle,
                targetYear = year,
                candidates = localizedCandidates,
                alternateTitles = allAlternates,
                allowLocalizedRank1Fallback = false,
            )?.let { return it }
        }

        pickBestSearchMatch(
            targetTitle = cleanTitle,
            targetYear = year,
            candidates = primaryCandidates,
            alternateTitles = allAlternates,
            allowLocalizedRank1Fallback = true,
        )?.let { return it }

        // If year-filtered search returned only weak/off-year candidates (e.g. Italian release date = US year + 1),
        // retry yearless so near-year original titles in top results can match.
        if (year != null && cleanTitle.isNotEmpty() && primaryCandidates.none { it.year == year && it.popularity >= 5.0 }) {
            val yearlessCandidates = runCatching {
                searchMovieCandidates(cleanTitle, year = null, apiKey = apiKey, language = language)
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
            if (yearlessCandidates.isNotEmpty()) {
                pickBestSearchMatch(
                    targetTitle = cleanTitle,
                    targetYear = year,
                    candidates = yearlessCandidates,
                    alternateTitles = allAlternates,
                    allowLocalizedRank1Fallback = true,
                )?.let { return it }
            }
        }
        return null
    }

    private suspend fun searchTvCandidates(
        queryTitle: String,
        year: Int?,
        apiKey: String,
        language: String,
    ): List<SearchCandidate> {
        val encodedQuery = urlEncodeQueryValue(queryTitle)
        val firstPass = fetch<TmdbSearchTvResponseWire>(
            endpoint = "search/tv",
            apiKey = apiKey,
            query = buildMap {
                put("query", encodedQuery)
                put("language", language)
                if (year != null) put("first_air_date_year", year.toString())
            }
        )?.results.orEmpty()

        val raw = if (firstPass.isEmpty() && year != null) {
            fetch<TmdbSearchTvResponseWire>(
                endpoint = "search/tv",
                apiKey = apiKey,
                query = mapOf("query" to encodedQuery, "language" to language)
            )?.results.orEmpty()
        } else {
            firstPass
        }

        return raw.map {
            SearchCandidate(
                id = it.id,
                title = it.name.orEmpty(),
                originalTitle = it.originalName.orEmpty(),
                year = it.firstAirDate?.take(4)?.toIntOrNull(),
                popularity = it.popularity ?: 0.0
            )
        }
    }

    private suspend fun searchTvTmdbId(
        title: String,
        year: Int?,
        apiKey: String,
        language: String,
        originalTitle: String? = null,
        alternateTitles: List<String> = emptyList(),
    ): Long? {
        val cleanTitle = title.trim()
        val allAlternates = buildList {
            originalTitle?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            alternateTitles.forEach { alt -> alt.trim().takeIf { it.isNotEmpty() }?.let(::add) }
        }.distinctBy(SmbFilenameParser::normalizeTitleKey)

        val primaryCandidates = if (cleanTitle.isNotEmpty()) {
            searchTvCandidates(cleanTitle, year, apiKey, language)
        } else {
            emptyList()
        }
        pickBestSearchMatch(
            targetTitle = cleanTitle,
            targetYear = year,
            candidates = primaryCandidates,
            alternateTitles = allAlternates,
            allowLocalizedRank1Fallback = false,
        )?.let { return it }

        val titleNorm = SmbFilenameParser.normalizeTitleKey(cleanTitle)
        for (alt in allAlternates) {
            if (SmbFilenameParser.normalizeTitleKey(alt) == titleNorm) continue
            val altCandidates = searchTvCandidates(alt, year, apiKey, language)
            pickBestSearchMatch(
                targetTitle = alt,
                targetYear = year,
                candidates = altCandidates,
                alternateTitles = listOf(cleanTitle) + allAlternates,
                allowLocalizedRank1Fallback = false,
            )?.let { return it }
        }

        val secondaryLang = distinctSecondaryLanguage(language)
        if (secondaryLang != null && primaryCandidates.isNotEmpty() && cleanTitle.isNotEmpty()) {
            val localizedCandidates = runCatching {
                searchTvCandidates(cleanTitle, year, apiKey, secondaryLang)
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
            pickBestSearchMatch(
                targetTitle = cleanTitle,
                targetYear = year,
                candidates = localizedCandidates,
                alternateTitles = allAlternates,
                allowLocalizedRank1Fallback = false,
            )?.let { return it }
        }

        pickBestSearchMatch(
            targetTitle = cleanTitle,
            targetYear = year,
            candidates = primaryCandidates,
            alternateTitles = allAlternates,
            allowLocalizedRank1Fallback = true,
        )?.let { return it }

        // If year-filtered search returned only weak/off-year candidates (e.g. Italian release date = US year + 1),
        // retry yearless so near-year original titles in top results can match.
        if (year != null && cleanTitle.isNotEmpty() && primaryCandidates.none { it.year == year && it.popularity >= 5.0 }) {
            val yearlessCandidates = runCatching {
                searchTvCandidates(cleanTitle, year = null, apiKey = apiKey, language = language)
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
            if (yearlessCandidates.isNotEmpty()) {
                pickBestSearchMatch(
                    targetTitle = cleanTitle,
                    targetYear = year,
                    candidates = yearlessCandidates,
                    alternateTitles = allAlternates,
                    allowLocalizedRank1Fallback = true,
                )?.let { return it }
            }
        }
        return null
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend inline fun <reified T> fetch(
        endpoint: String,
        apiKey: String,
        query: Map<String, String> = emptyMap()
    ): T? {
        val url = buildTmdbUrl(endpoint = endpoint, apiKey = apiKey, query = query)
        if (httpGet == null && httpRawGet === DEFAULT_HTTP_RAW_GET) {
            return performGetStreaming(endpoint, url) { stream ->
                json.decodeFromStream<T>(stream)
            }
        }
        val body = performGet(url) ?: return null
        if (body.isBlank()) throw TmdbTransientHttpException("TMDB empty body for $endpoint")
        return try {
            json.decodeFromString<T>(body)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw TmdbTransientHttpException("TMDB JSON decode failed for $endpoint: ${error.message}")
        }
    }

    private sealed interface StreamOutcome<out T> {
        data class Value<T>(val value: T) : StreamOutcome<T>
        data object NotFound : StreamOutcome<Nothing>
        data class RetryAfter(val delayMs: Long) : StreamOutcome<Nothing>
        data class RetryDelay(val delayMs: Long) : StreamOutcome<Nothing>
    }

    internal suspend fun <T> performGetStreaming(
        endpoint: String,
        url: String,
        decoder: (java.io.InputStream) -> T
    ): T? {
        var attempt = 0
        while (true) {
            paceRequest()
            val outcome = withContext(Dispatchers.IO) {
                withTimeout(requestTimeoutMs) {
                    val (call, response) = enqueueCancellable(url)
                    withCancellableResponse(call, response) { resp ->
                        when (resp.code) {
                            in 200..299 -> {
                                val body = resp.body
                                val decoded = try {
                                    body.byteStream().use(decoder)
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    coroutineContext.ensureActive()
                                    throw TmdbTransientHttpException("TMDB JSON decode failed for $endpoint: ${error.message}")
                                }
                                StreamOutcome.Value(decoded)
                            }
                            404 -> StreamOutcome.NotFound
                            429 -> {
                                if (attempt >= MAX_RATE_LIMIT_RETRIES) {
                                    throw TmdbTransientHttpException("TMDB rate limited (429)")
                                }
                                val headers = resp.headers.names().associateWith { resp.header(it).orEmpty() }
                                StreamOutcome.RetryAfter(parseRetryAfterMs(headers, attempt))
                            }
                            in 500..599 -> {
                                val status = resp.code
                                if (attempt >= 1) throw TmdbTransientHttpException("TMDB server error ($status)")
                                StreamOutcome.RetryDelay(SERVER_ERROR_RETRY_DELAY_MS)
                            }
                            else -> throw TmdbTransientHttpException("TMDB HTTP ${resp.code}")
                        }
                    }
                }
            }
            when (outcome) {
                is StreamOutcome.Value -> return outcome.value
                StreamOutcome.NotFound -> return null
                is StreamOutcome.RetryAfter -> {
                    waitRateLimitBackoff(outcome.delayMs)
                    attempt++
                }
                is StreamOutcome.RetryDelay -> {
                    delayFn(outcome.delayMs)
                    attempt++
                }
            }
        }
    }

    private suspend fun performGet(url: String): String? {
        val legacyGet = httpGet
        if (legacyGet != null) {
            return withTimeout(requestTimeoutMs) { legacyGet(url) }
        }
        var attempt = 0
        while (true) {
            paceRequest()
            val response = withTimeout(requestTimeoutMs) { httpRawGet(url) }
            when (response.status) {
                in 200..299 -> return response.body
                404 -> return null
                429 -> {
                    if (attempt >= MAX_RATE_LIMIT_RETRIES) {
                        throw TmdbTransientHttpException("TMDB rate limited (429)")
                    }
                    waitRateLimitBackoff(parseRetryAfterMs(response.headers, attempt))
                    attempt++
                }
                in 500..599 -> {
                    if (attempt >= 1) throw TmdbTransientHttpException("TMDB server error (${response.status})")
                    delayFn(SERVER_ERROR_RETRY_DELAY_MS)
                    attempt++
                }
                else -> throw TmdbTransientHttpException("TMDB HTTP ${response.status}")
            }
        }
    }

    private suspend fun waitRateLimitBackoff(retryAfterMs: Long) {
        val deadline = paceMutex.withLock {
            val target = nowMs() + retryAfterMs
            if (target > backoffUntilMs) backoffUntilMs = target
            target
        }
        delayFn(retryAfterMs)
        paceMutex.withLock {
            if (backoffUntilMs <= deadline) backoffUntilMs = 0L
        }
    }

    private suspend fun paceRequest() {
        if (minRequestIntervalMs <= 0L && backoffUntilMs == 0L) return
        val waitMs = paceMutex.withLock {
            val now = nowMs()
            if (backoffUntilMs in 1L..now) backoffUntilMs = 0L
            var earliest = maxOf(now, backoffUntilMs)
            if (minRequestIntervalMs > 0L) {
                earliest = maxOf(earliest, lastRequestAtMs + minRequestIntervalMs)
                lastRequestAtMs = earliest
            }
            (earliest - now).coerceAtLeast(0L)
        }
        if (waitMs > 0L) delayFn(waitMs)
    }

    private fun parseRetryAfterMs(headers: Map<String, String>, attempt: Int): Long {
        val headerValue = headers.entries
            .firstOrNull { it.key.equals("retry-after", ignoreCase = true) }
            ?.value?.trim()
        val parsedSeconds = headerValue?.toLongOrNull()?.takeIf { it > 0L }
        val rawMs = if (parsedSeconds != null) parsedSeconds * 1_000L else 1_000L * (1L shl attempt.coerceAtMost(3))
        return rawMs.coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
    }

    private fun selectLogoPath(logos: List<TmdbImageWire>, language: String): String? {
        val preferredLang = language.substringBefore('-').lowercase()
        return logos
            .filter { !it.filePath.isNullOrBlank() && !it.filePath.endsWith(".svg", ignoreCase = true) }
            .sortedWith(
                compareBy<TmdbImageWire>(
                    {
                        when (it.iso6391?.lowercase()) {
                            preferredLang -> 0
                            "en" -> 1
                            null, "" -> 2
                            else -> 3
                        }
                    },
                    { -(it.voteAverage ?: 0.0) }
                )
            )
            .firstOrNull()?.filePath
    }

    private fun tmdbImage(path: String?, size: String): String? =
        path?.trim()?.takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/$size$it" }

    private class TmdbTransientHttpException(message: String) : Exception(message)

    companion object {
        internal const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
        internal const val DEFAULT_MIN_REQUEST_INTERVAL_MS = 0L
        private const val MAX_RATE_LIMIT_RETRIES = 2
        private const val MIN_RETRY_AFTER_MS = 500L
        private const val MAX_RETRY_AFTER_MS = 5_000L
        private const val SERVER_ERROR_RETRY_DELAY_MS = 500L

        internal fun defaultMaxConcurrency(): Int = when {
            AppMemoryPressure.isConstrainedHeap() -> 2
            Build.VERSION.SDK_INT in 1..28 -> 3
            else -> 4
        }

        private val httpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        internal val DEFAULT_HTTP_RAW_GET: suspend (String) -> SmbHttpResponse = ::defaultHttpRawGet

        private suspend fun enqueueCancellable(url: String): Pair<Call, Response> =
            suspendCancellableCoroutine { continuation ->
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .build()
                val call = httpClient.newCall(request)
                val pendingResponse = AtomicReference<Response?>()
                continuation.invokeOnCancellation {
                    runCatching { call.cancel() }
                    pendingResponse.getAndSet(null)?.let { runCatching { it.close() } }
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        pendingResponse.set(response)
                        if (continuation.isActive) {
                            continuation.resume(call to response)
                            if (continuation.isCancelled) {
                                pendingResponse.getAndSet(null)?.let { runCatching { it.close() } }
                            } else {
                                pendingResponse.set(null)
                            }
                        } else {
                            pendingResponse.getAndSet(null)?.let { runCatching { it.close() } }
                        }
                    }
                })
            }

        private suspend fun <R> withCancellableResponse(
            call: Call,
            response: Response,
            block: kotlinx.coroutines.CoroutineScope.(Response) -> R
        ): R = coroutineScope {
            val completed = AtomicBoolean(false)
            val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!completed.get()) {
                        runCatching { call.cancel() }
                        runCatching { response.close() }
                    }
                }
            }
            try {
                currentCoroutineContext().ensureActive()
                block(response)
            } finally {
                completed.set(true)
                cancelWatcher.cancel()
                runCatching { response.close() }
            }
        }

        private suspend fun defaultHttpRawGet(url: String): SmbHttpResponse =
            withContext(Dispatchers.IO) {
                val (call, response) = enqueueCancellable(url)
                withCancellableResponse(call, response) { resp ->
                    try {
                        val headers = resp.headers.names().associateWith { name -> resp.header(name).orEmpty() }
                        val bodyString = resp.body.string()
                        SmbHttpResponse(
                            status = resp.code,
                            body = bodyString,
                            headers = headers
                        )
                    } catch (error: IOException) {
                        coroutineContext.ensureActive()
                        throw error
                    }
                }
            }
    }
}

internal fun buildTmdbUrl(
    endpoint: String,
    apiKey: String,
    query: Map<String, String> = emptyMap()
): String = buildString {
    append("https://api.themoviedb.org/3/")
    append(endpoint.trimStart('/'))
    append("?api_key=")
    append(urlEncodeQueryValue(apiKey))
    query.forEach { (k, v) ->
        append('&').append(k).append('=').append(v)
    }
}

internal data class SearchCandidate(
    val id: Long,
    val title: String,
    val originalTitle: String,
    val year: Int?,
    val popularity: Double
)

private fun foldDiacriticsForMatch(text: String): String {
    val norm = SmbFilenameParser.normalizeTitleKey(text)
    if (norm.isEmpty()) return ""
    val decomposed = Normalizer.normalize(norm, Normalizer.Form.NFD)
    val sb = StringBuilder(decomposed.length)
    for (ch in decomposed) {
        if (ch !in '\u0300'..'\u036F') sb.append(ch)
    }
    return sb.toString()
}

internal fun pickBestSearchMatch(
    targetTitle: String,
    targetYear: Int?,
    candidates: List<SearchCandidate>,
    alternateTitles: List<String> = emptyList(),
    allowLocalizedRank1Fallback: Boolean = true,
): Long? {
    val validCandidates = candidates.filter { it.id > 0L }
    if (validCandidates.isEmpty()) return null
    val normalizedTargets = (listOf(targetTitle) + alternateTitles)
        .flatMap { raw ->
            val base = SmbFilenameParser.normalizeTitleKey(raw)
            val folded = foldDiacriticsForMatch(raw)
            listOf(base, folded)
        }
        .filter { it.isNotEmpty() }
        .distinct()
    if (normalizedTargets.isEmpty()) return null

    val scored = validCandidates
        .map { candidate ->
            val candidateTitles = listOf(candidate.title, candidate.originalTitle)
                .flatMap { raw ->
                    val base = SmbFilenameParser.normalizeTitleKey(raw)
                    val folded = foldDiacriticsForMatch(raw)
                    listOf(base, folded)
                }
                .filter { it.isNotEmpty() }
                .distinct()
            val titleScore = candidateTitles.maxOfOrNull { norm ->
                normalizedTargets.maxOfOrNull { target ->
                    when {
                        norm == target -> 100.0
                        norm.startsWith(target) || target.startsWith(norm) -> 60.0
                        norm.contains(target) || target.contains(norm) -> 35.0
                        else -> 0.0
                    }
                } ?: 0.0
            } ?: 0.0

            var score = titleScore
            if (targetYear != null && candidate.year != null) {
                val diff = abs(targetYear - candidate.year)
                score += when {
                    diff == 0 -> 50.0
                    diff == 1 -> 25.0
                    diff <= 2 -> 5.0
                    else -> -40.0
                }
            }
            score += candidate.popularity.coerceAtMost(500.0) / 50.0
            Triple(candidate.id, titleScore, score)
        }
        .filter { (_, titleScore, totalScore) -> titleScore > 0.0 && totalScore >= 30.0 }

    scored.maxByOrNull { it.third }?.first?.let { return it }

    if (!allowLocalizedRank1Fallback) return null

    // Localized-title fallback: TMDB matches foreign/Italian queries internally (e.g. "Il Padrino"
    // queried with language=en returns "The Godfather" at rank 1 with titleScore == 0.0).
    // Accept high-confidence TMDB top-result match when year matches (checking top 5 so newer sequels/remakes
    // at rank 1 don't hide an exact/near-year original) or single strong / clearly dominant yearless result.
    val primaryTargetLen = SmbFilenameParser.normalizeTitleKey(targetTitle).length
    if (targetYear != null && primaryTargetLen >= 3) {
        val topPool = validCandidates.take(5)
        val exactYearMatch = topPool
            .filter { it.year == targetYear && (validCandidates.size == 1 || it.popularity >= 1.5) }
            .maxByOrNull { it.popularity }
        if (exactYearMatch != null) return exactYearMatch.id

        val nearYearMatch = topPool
            .filter { it.year != null && abs(targetYear - it.year) == 1 && (validCandidates.size == 1 || it.popularity >= 5.0) }
            .maxByOrNull { it.popularity }
        if (nearYearMatch != null) return nearYearMatch.id
    }
    val top = validCandidates.first()
    if (targetYear == null && primaryTargetLen >= 4) {
        if (validCandidates.size == 1 && top.popularity >= 8.0) {
            return top.id
        }
        if (validCandidates.size >= 2 &&
            top.popularity >= 25.0 &&
            top.popularity >= validCandidates[1].popularity * 2.5
        ) {
            return top.id
        }
    }
    return null
}

internal fun urlEncodeQueryValue(value: String): String = buildString(value.length * 2) {
    for (byte in value.encodeToByteArray()) {
        val unsigned = byte.toInt() and 0xFF
        val ch = unsigned.toChar()
        if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
            append(ch)
        } else if (ch == ' ') {
            append("%20")
        } else {
            append('%')
            append("0123456789ABCDEF"[unsigned ushr 4])
            append("0123456789ABCDEF"[unsigned and 0x0F])
        }
    }
}

@Serializable
private data class TmdbFindWire(
    @SerialName("movie_results") val movieResults: List<TmdbIdOnlyWire> = emptyList(),
    @SerialName("tv_results") val tvResults: List<TmdbIdOnlyWire> = emptyList()
)

@Serializable
private data class TmdbIdOnlyWire(val id: Long = 0L)

@Serializable
private data class TmdbSearchMovieResponseWire(val results: List<TmdbSearchMovieWire> = emptyList())

@Serializable
private data class TmdbSearchMovieWire(
    val id: Long = 0L,
    val title: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val popularity: Double? = null
)

@Serializable
private data class TmdbSearchTvResponseWire(val results: List<TmdbSearchTvWire> = emptyList())

@Serializable
private data class TmdbSearchTvWire(
    val id: Long = 0L,
    val name: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    val popularity: Double? = null
)

@Serializable
private data class TmdbMovieDetailWire(
    val id: Long = 0L,
    val title: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    val overview: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val runtime: Int? = null,
    val status: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    @SerialName("original_language") val originalLanguage: String? = null,
    val genres: List<TmdbGenreWire> = emptyList(),
    @SerialName("production_countries") val productionCountries: List<TmdbCountryWire> = emptyList(),
    @SerialName("production_companies") val productionCompanies: List<TmdbNameWire> = emptyList(),
    @SerialName("external_ids") val externalIds: TmdbExternalIdsWire? = null,
    val credits: TmdbCreditsWire? = null,
    val images: TmdbImagesWire? = null
)

@Serializable
private data class TmdbTvDetailWire(
    val id: Long = 0L,
    val name: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    val overview: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("last_air_date") val lastAirDate: String? = null,
    val status: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("episode_run_time") val episodeRunTime: List<Int> = emptyList(),
    @SerialName("original_language") val originalLanguage: String? = null,
    @SerialName("origin_country") val originCountry: List<String> = emptyList(),
    val genres: List<TmdbGenreWire> = emptyList(),
    @SerialName("created_by") val createdBy: List<TmdbCreatorWire> = emptyList(),
    val networks: List<TmdbNameWire> = emptyList(),
    @SerialName("production_companies") val productionCompanies: List<TmdbNameWire> = emptyList(),
    @SerialName("external_ids") val externalIds: TmdbExternalIdsWire? = null,
    val credits: TmdbCreditsWire? = null,
    val images: TmdbImagesWire? = null
)

@Serializable
private data class TmdbCountryWire(
    @SerialName("iso_3166_1") val iso31661: String? = null,
    val name: String? = null
)

@Serializable
private data class TmdbNameWire(val name: String? = null)

@Serializable
private data class TmdbGenreWire(val name: String? = null)

@Serializable
private data class TmdbCreatorWire(val name: String? = null)

@Serializable
private data class TmdbExternalIdsWire(
    @SerialName("imdb_id") val imdbId: String? = null,
    @SerialName("tvdb_id") val tvdbId: Long? = null
)

@Serializable
private data class TmdbCreditsWire(
    val cast: List<TmdbCastWire> = emptyList(),
    val crew: List<TmdbCrewWire> = emptyList()
)

@Serializable
private data class TmdbCastWire(
    val name: String? = null,
    val character: String? = null,
    @SerialName("profile_path") val profilePath: String? = null,
    val order: Int? = null
)

@Serializable
private data class TmdbCrewWire(
    val name: String? = null,
    val job: String? = null,
    val department: String? = null
)

@Serializable
private data class TmdbImagesWire(val logos: List<TmdbImageWire> = emptyList())

@Serializable
private data class TmdbImageWire(
    @SerialName("file_path") val filePath: String? = null,
    @SerialName("iso_639_1") val iso6391: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null
)

@Serializable
private data class TmdbSeasonDetailWire(val episodes: List<TmdbEpisodeWire> = emptyList())

@Serializable
private data class TmdbEpisodeWire(
    @SerialName("episode_number") val episodeNumber: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    @SerialName("air_date") val airDate: String? = null,
    @SerialName("still_path") val stillPath: String? = null,
    val runtime: Int? = null,
    @SerialName("vote_average") val voteAverage: Double? = null
)
