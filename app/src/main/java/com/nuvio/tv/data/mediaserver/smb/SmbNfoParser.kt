package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.core.memory.AppMemoryPressure
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

@Serializable
internal enum class NfoKind {
    MOVIE,
    TVSHOW,
    EPISODE,
    URL_ONLY,
    UNKNOWN,
}

@Serializable
internal data class ParsedNfoMetadata(
    val kind: NfoKind = NfoKind.UNKNOWN,
    val title: String? = null,
    val originalTitle: String? = null,
    val showTitle: String? = null,
    val year: Int? = null,
    val releaseDate: String? = null,
    val endYear: Int? = null,
    val status: String? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val ageRating: String? = null,
    val runtimeMinutes: Int? = null,
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    val cast: List<SmbPersonInfo> = emptyList(),
    val country: String? = null,
    val language: String? = null,
    val studios: List<String> = emptyList(),
    val externalIds: SmbExternalIds = SmbExternalIds(),
    val season: Int? = null,
    val episode: Int? = null,
    val endEpisode: Int? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
    val hasRichMetadata: Boolean = false,
    val fullCached: Boolean = false,
)

internal object SmbNfoParser {
    private val IMDB_ID = Regex("""\b(tt\d{5,10})\b""", RegexOption.IGNORE_CASE)
    private val TMDB_URL = Regex("""themoviedb\.org/(?:movie|tv)/(\d+)""", RegexOption.IGNORE_CASE)
    private val TVDB_URL = Regex("""thetvdb\.com/(?:[^\s"<>]*?id=|series/|movies/)(\d+)""", RegexOption.IGNORE_CASE)
    private val UNIQUE_ID_TAG = Regex(
        """<uniqueid\b([^>]*)>(.*?)</uniqueid>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val TYPE_ATTR = Regex("""\btype\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val NAME_ATTR = Regex("""\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val DEFAULT_ATTR = Regex("""\bdefault\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ASPECT_ATTR = Regex("""\baspect\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val SEASON_ATTR = Regex("""\bseason\s*=\s*["'][^"']*["']""", RegexOption.IGNORE_CASE)
    private val ACTOR_BLOCK = Regex(
        """<actor\b[^>]*>(.*?)</actor>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val SET_BLOCK = Regex(
        """<set\b[^>]*>.*?</set>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FANART_BLOCK = Regex(
        """<fanart\b[^>]*>(.*?)</fanart>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FILEINFO_BLOCK = Regex(
        """<fileinfo\b[^>]*>.*?</fileinfo>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val AUDIO_BLOCK = Regex(
        """<audio\b[^>]*>(.*?)</audio>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RATINGS_BLOCK = Regex(
        """<ratings\b[^>]*>.*?</ratings>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RATING_BLOCK = Regex(
        """<rating\b([^>]*)>(.*?)</rating>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val THUMB_TAG = Regex(
        """<thumb\b([^>]*)>(.*?)</thumb>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val EPISODE_DETAILS_BLOCK = Regex(
        """<episodedetails\b[^>]*>(.*?)</episodedetails>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val XML_COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    private val XML_PROLOG_OR_COMMENT = Regex(
        """<\?xml\b.*?\?>|<!--.*?-->|<!DOCTYPE\b[^>]*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val OPENING_ROOT_TAG = Regex("""<\s*(movie|tvshow|episodedetails)\b""", RegexOption.IGNORE_CASE)
    private val ANY_XML_TAG = Regex("""<\s*[a-zA-Z_][\w:.-]*(?:\s[^>]*)?/?>""")
    private val GENRE_SPLIT = Regex("""[/,|]""")
    private val STUDIO_SPLIT = Regex("""[/,|]""")
    private val HOURS_MINS_REGEX = Regex("""(?i)(\d+)\s*h(?:ours?|rs?)?(?:\s*(\d+)\s*(?:m(?:in(?:ute)?s?)?)?)?""")
    private val COLON_RUNTIME_REGEX = Regex("""^(\d{1,2}):(\d{1,2})(?::(\d{1,2}))?$""")
    private val CERT_COUNTRY_PREFIX = Regex(
        """^(?:USA|US|United\s+States|UK|GB|United\s+Kingdom|Italy|IT|Germany|DE|France|FR|Spain|ES|Canada|CA|Australia|AU|Japan|JP|Brazil|BR|Netherlands|NL)\s*:\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val CERT_RATED_PREFIX = Regex("""^rated\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val CERT_FOR_SUFFIX = Regex("""\s+for\s+.+$""", RegexOption.IGNORE_CASE)
    private val IGNORED_CERTIFICATIONS = setOf("n/a", "na", "none", "unknown", "-", "null")
    private val IGNORED_AUDIO_LANGUAGES = setOf("und", "unk", "unknown", "none", "zxx", "n/a", "na", "-")
    private val DIGITS = Regex("""\d+""")
    private val CDATA_BLOCK = Regex("""<!\[CDATA\[(.*?)]]>""", RegexOption.DOT_MATCHES_ALL)
    private val XML_ENTITY = Regex("""&(?:(amp|lt|gt|quot|apos)|#x([0-9a-fA-F]+)|#(\d+));""")
    private val TAG_REGEXES: Map<String, Regex> = listOf(
        "imdbid", "imdb", "id", "tmdbid", "tmdb", "tvdbid", "tvdb",
        "title", "originaltitle", "showtitle", "premiered", "aired", "releasedate",
        "year", "enddate", "status", "plot", "outline", "tagline", "mpaa", "certification",
        "runtime", "durationinseconds", "country", "language", "original_language",
        "genre", "studio", "director", "creator", "credits", "writer",
        "name", "role", "thumb",
        "season", "episode", "value", "rating",
    ).associateWith(::buildTagRegex)

    internal fun defaultMaxCast(): Int =
        if (AppMemoryPressure.isConstrainedHeap()) 6 else 15

    fun parse(rawText: String, maxCast: Int = defaultMaxCast()): ParsedNfoMetadata {
        val trimmed = rawText.trimStart('\uFEFF').trim()
        if (trimmed.isEmpty()) return ParsedNfoMetadata()

        // Plain-URL NFO (no XML tags) only carries external IDs.
        if (!ANY_XML_TAG.containsMatchIn(trimmed)) {
            return ParsedNfoMetadata(
                kind = NfoKind.URL_ONLY,
                externalIds = extractExternalIds(trimmed),
                hasRichMetadata = false,
            )
        }

        val text = stripXmlCommentsPreservingCdata(trimmed).trim()
        if (text.isEmpty()) return ParsedNfoMetadata()

        val topExternalIds = extractExternalIds(text)

        val episodeBlocks = EPISODE_DETAILS_BLOCK.findAll(text).toList()
        if (episodeBlocks.size >= 2) {
            return parseMultiEpisodeBlocks(episodeBlocks.map { it.groupValues[1] }, topExternalIds, maxCast)
        }

        val kind = detectNfoKind(text)
        return parseSingleXml(text, kind, topExternalIds, maxCast)
    }

    private fun parseMultiEpisodeBlocks(
        blocks: List<String>,
        topExternalIds: SmbExternalIds,
        maxCast: Int,
    ): ParsedNfoMetadata {
        val parsedBlocks = blocks.map { block ->
            parseSingleXml(block, NfoKind.EPISODE, extractExternalIds(block), maxCast)
        }
        val season = parsedBlocks.mapNotNull { it.season }.minOrNull()
        val episodesInSeason = if (season != null) {
            parsedBlocks.filter { it.season == season }.mapNotNull { it.episode }
        } else {
            parsedBlocks.mapNotNull { it.episode }
        }
        val firstEpisode = episodesInSeason.minOrNull()
        val lastEpisode = episodesInSeason.maxOrNull()?.takeIf { ep -> firstEpisode != null && ep > firstEpisode }
        val mergedTitles = parsedBlocks.mapNotNull { it.title?.takeIf(String::isNotBlank) }.distinct()
        val mergedOverviews = parsedBlocks.mapNotNull { it.overview?.takeIf(String::isNotBlank) }.distinct()
        val mergedRatings = parsedBlocks.mapNotNull { it.rating }
        val rating = when {
            mergedRatings.isEmpty() -> null
            mergedRatings.size == 1 -> mergedRatings.first()
            else -> mergedRatings.average()
        }
        val mergedIds = parsedBlocks.fold(topExternalIds) { acc, item -> acc.mergeMissing(item.externalIds) }
        val mergedDirectors = parsedBlocks.flatMap { it.directors }.distinct()
        val mergedWriters = parsedBlocks.flatMap { it.writers }.distinct()
        val mergedCast = parsedBlocks.flatMap { it.cast }.distinctBy { it.name.lowercase() }.take(maxCast.coerceAtLeast(0))

        return ParsedNfoMetadata(
            kind = NfoKind.EPISODE,
            title = mergedTitles.joinToString(" / ").ifBlank { null },
            originalTitle = parsedBlocks.firstNotNullOfOrNull { it.originalTitle },
            showTitle = parsedBlocks.firstNotNullOfOrNull { it.showTitle },
            year = parsedBlocks.firstNotNullOfOrNull { it.year },
            releaseDate = parsedBlocks.firstNotNullOfOrNull { it.releaseDate },
            endYear = parsedBlocks.firstNotNullOfOrNull { it.endYear },
            status = parsedBlocks.firstNotNullOfOrNull { it.status },
            overview = mergedOverviews.joinToString("\n\n").ifBlank { null },
            rating = rating,
            ageRating = parsedBlocks.firstNotNullOfOrNull { it.ageRating },
            runtimeMinutes = parsedBlocks.firstNotNullOfOrNull { it.runtimeMinutes },
            genres = parsedBlocks.flatMap { it.genres }.distinct(),
            directors = mergedDirectors,
            writers = mergedWriters,
            cast = mergedCast,
            country = parsedBlocks.firstNotNullOfOrNull { it.country },
            language = parsedBlocks.firstNotNullOfOrNull { it.language },
            studios = parsedBlocks.flatMap { it.studios }.distinct().take(5),
            externalIds = mergedIds,
            season = season,
            episode = firstEpisode,
            endEpisode = lastEpisode,
            posterUrl = parsedBlocks.firstNotNullOfOrNull { it.posterUrl },
            backdropUrl = parsedBlocks.firstNotNullOfOrNull { it.backdropUrl },
            logoUrl = parsedBlocks.firstNotNullOfOrNull { it.logoUrl },
            hasRichMetadata = parsedBlocks.any { it.hasRichMetadata },
        )
    }

    private fun parseSingleXml(
        text: String,
        kind: NfoKind,
        externalIds: SmbExternalIds,
        maxCast: Int,
    ): ParsedNfoMetadata {
        val withoutActors = ACTOR_BLOCK.replace(text, "")
        val fanartUrl = extractFanartUrl(withoutActors)
        val topLevelArtXml = FANART_BLOCK.replace(withoutActors, "")
        val (posterUrl, thumbBackdropUrl, logoUrl) = extractTopLevelThumbs(topLevelArtXml)
        val backdropUrl = fanartUrl ?: thumbBackdropUrl

        val withoutFileInfo = FILEINFO_BLOCK.replace(withoutActors, "")

        val title = firstTag(withoutFileInfo, "title")
        val originalTitle = firstTag(withoutFileInfo, "originaltitle")
        val showTitle = firstTag(withoutFileInfo, "showtitle")
        val releaseDate = firstTag(withoutFileInfo, "premiered")
            ?: firstTag(withoutFileInfo, "aired")
            ?: firstTag(withoutFileInfo, "releasedate")
        val year = firstTag(withoutFileInfo, "year")?.toIntOrNull()?.takeIf { it in 1880..2100 }
            ?: releaseDate?.take(4)?.toIntOrNull()?.takeIf { it in 1880..2100 }
        val endYear = firstTag(withoutFileInfo, "enddate")
            ?.take(4)?.toIntOrNull()?.takeIf { it in 1880..2100 }
        val status = firstTag(withoutFileInfo, "status")
        val overview = firstTag(withoutFileInfo, "plot")
            ?: firstTag(withoutFileInfo, "outline")
            ?: firstTag(withoutFileInfo, "tagline")
        val rating = extractRating(withoutFileInfo)
        val ageRating = normalizeCertification(
            firstTag(withoutFileInfo, "mpaa") ?: firstTag(withoutFileInfo, "certification")
        )
        val runtimeMinutes = parseRuntimeMinutes(firstTag(withoutFileInfo, "runtime"))
            ?: parseDurationInSecondsMinutes(text)
        val genres = allTags(withoutFileInfo, "genre")
            .flatMap { GENRE_SPLIT.split(it).map(String::trim) }
            .filter { it.isNotEmpty() }
            .distinct()
        val rawDirectors = if (kind == NfoKind.TVSHOW) {
            allTags(withoutFileInfo, "creator") + allTags(withoutFileInfo, "director")
        } else {
            allTags(withoutFileInfo, "director")
        }
        val directors = rawDirectors
            .flatMap { it.split(',').map(String::trim) }
            .filter { it.isNotEmpty() }
            .distinct()
        val writers = (allTags(withoutFileInfo, "credits") + allTags(withoutFileInfo, "writer"))
            .flatMap { it.split(',').map(String::trim) }
            .filter { it.isNotEmpty() }
            .distinct()
        val country = allTags(withoutFileInfo, "country")
            .flatMap { it.split('/', ',').map(String::trim) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(3)
            .joinToString(", ")
            .ifBlank { null }
        val language = firstTag(withoutFileInfo, "language")
            ?: firstTag(withoutFileInfo, "original_language")
            ?: extractAudioStreamLanguage(text)
        val studios = allTags(withoutFileInfo, "studio")
            .flatMap { STUDIO_SPLIT.split(it).map(String::trim) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(5)
        val cast = ACTOR_BLOCK.findAll(text).mapNotNull { match ->
            val block = match.groupValues[1]
            val name = firstTag(block, "name") ?: return@mapNotNull null
            val role = firstTag(block, "role")
            val thumb = firstTag(block, "thumb")?.takeIf(::isHttpUrl)
            SmbPersonInfo(name = name, role = role, photo = thumb)
        }.take(maxCast.coerceAtLeast(0)).toList()

        // Never treat tvshow.nfo's <season>/<episode> counts as episode numbers!
        val season = if (kind == NfoKind.EPISODE || kind == NfoKind.UNKNOWN) {
            firstTag(withoutFileInfo, "season")?.toIntOrNull()?.takeIf { it >= 0 }
        } else {
            null
        }
        val episode = if (kind == NfoKind.EPISODE || kind == NfoKind.UNKNOWN) {
            firstTag(withoutFileInfo, "episode")?.toIntOrNull()?.takeIf { it >= 0 }
        } else {
            null
        }

        val hasRich = !title.isNullOrBlank() ||
            !overview.isNullOrBlank() ||
            genres.isNotEmpty() ||
            rating != null ||
            cast.isNotEmpty() ||
            directors.isNotEmpty() ||
            writers.isNotEmpty() ||
            runtimeMinutes != null ||
            !ageRating.isNullOrBlank() ||
            studios.isNotEmpty()

        return ParsedNfoMetadata(
            kind = kind,
            title = title,
            originalTitle = originalTitle,
            showTitle = showTitle,
            year = year,
            releaseDate = releaseDate?.take(10),
            endYear = endYear,
            status = status,
            overview = overview,
            rating = rating,
            ageRating = ageRating,
            runtimeMinutes = runtimeMinutes,
            genres = genres,
            directors = directors,
            writers = writers,
            cast = cast,
            country = country,
            language = language,
            studios = studios,
            externalIds = externalIds,
            season = season,
            episode = episode,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            logoUrl = logoUrl,
            hasRichMetadata = hasRich,
        )
    }

    private fun detectNfoKind(text: String): NfoKind {
        val cleaned = XML_PROLOG_OR_COMMENT.replace(text, "").trimStart()
        val match = OPENING_ROOT_TAG.find(cleaned) ?: return NfoKind.UNKNOWN
        return when (match.groupValues[1].lowercase()) {
            "movie" -> NfoKind.MOVIE
            "tvshow" -> NfoKind.TVSHOW
            "episodedetails" -> NfoKind.EPISODE
            else -> NfoKind.UNKNOWN
        }
    }

    private fun stripXmlCommentsPreservingCdata(text: String): String {
        if ("<!--" !in text) return text
        if ("<![CDATA[" !in text) return XML_COMMENT.replace(text, "")
        val sb = StringBuilder(text.length)
        var cursor = 0
        for (match in CDATA_BLOCK.findAll(text)) {
            if (match.range.first > cursor) {
                sb.append(XML_COMMENT.replace(text.substring(cursor, match.range.first), ""))
            }
            sb.append(match.value)
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            sb.append(XML_COMMENT.replace(text.substring(cursor), ""))
        }
        return sb.toString()
    }

    private fun extractExternalIds(rawText: String): SmbExternalIds {
        // Strip <actor> and <set> blocks so person/collection <tmdbid> or <uniqueid> never poisons movie/show IDs.
        val text = SET_BLOCK.replace(ACTOR_BLOCK.replace(rawText, ""), "")
        var imdbId: String? = null
        var tmdbId: Long? = null
        var tvdbId: Long? = null

        UNIQUE_ID_TAG.findAll(text).forEach { match ->
            val attrs = match.groupValues[1]
            val value = cleanTagValue(match.groupValues[2])
            if (value.isEmpty()) return@forEach
            val type = TYPE_ATTR.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase()
            when (type) {
                "imdb" -> if (imdbId == null && value.startsWith("tt", ignoreCase = true)) {
                    imdbId = value.lowercase()
                }
                "tmdb", "themoviedb" -> if (tmdbId == null) {
                    tmdbId = value.toLongOrNull()?.takeIf { it > 0L }
                }
                "tvdb", "thetvdb" -> if (tvdbId == null) {
                    tvdbId = value.toLongOrNull()?.takeIf { it > 0L }
                }
            }
        }

        if (imdbId == null) {
            val tagImdb = firstTag(text, "imdbid") ?: firstTag(text, "imdb") ?: firstTag(text, "id")
            imdbId = tagImdb?.let { IMDB_ID.find(it)?.groupValues?.get(1)?.lowercase() }
                ?: IMDB_ID.find(text)?.groupValues?.get(1)?.lowercase()
        }
        if (tmdbId == null) {
            tmdbId = (firstTag(text, "tmdbid") ?: firstTag(text, "tmdb"))
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: TMDB_URL.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
        }
        if (tvdbId == null) {
            tvdbId = (firstTag(text, "tvdbid") ?: firstTag(text, "tvdb"))
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: TVDB_URL.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
        }
        return SmbExternalIds(imdb = imdbId, tmdb = tmdbId, tvdb = tvdbId)
    }

    private fun extractRating(text: String): Double? {
        var bestPriority = Int.MAX_VALUE
        var bestValue: Double? = null
        // Kodi v18+ <ratings><rating name="imdb" default="true"><value>8.7</value></rating></ratings>
        RATING_BLOCK.findAll(text).forEach { match ->
            val attrs = match.groupValues[1]
            val block = match.groupValues[2]
            val rawValue = firstTag(block, "value") ?: return@forEach
            val parsed = parseDecimalRating(rawValue) ?: return@forEach
            val isDefault = DEFAULT_ATTR.find(attrs)?.groupValues?.get(1)?.trim().equals("true", ignoreCase = true)
            val name = NAME_ATTR.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase()
            val priority = when {
                isDefault -> 0
                name == "imdb" -> 1
                name == "themoviedb" || name == "tmdb" -> 2
                else -> 3
            }
            if (priority < bestPriority) {
                bestPriority = priority
                bestValue = parsed
            }
        }
        if (bestValue != null) return bestValue
        // Legacy <rating>8.7</rating> (outside <ratings> block)
        val withoutRatingsBlock = RATINGS_BLOCK.replace(text, "")
        return firstTag(withoutRatingsBlock, "rating")?.let(::parseDecimalRating)
    }

    private fun parseDecimalRating(raw: String): Double? =
        raw.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0.0 && it <= 10.0 }

    internal fun parseRuntimeMinutes(raw: String?): Int? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        COLON_RUNTIME_REGEX.matchEntire(trimmed)?.let { match ->
            val hours = match.groupValues[1].toIntOrNull() ?: return@let
            val mins = match.groupValues[2].toIntOrNull() ?: return@let
            val secs = match.groupValues[3].toIntOrNull() ?: 0
            val total = hours * 60 + mins + if (secs >= 30) 1 else 0
            return total.takeIf { it > 0 }
        }
        if (trimmed.contains('h', ignoreCase = true)) {
            HOURS_MINS_REGEX.find(trimmed)?.let { match ->
                val hours = match.groupValues[1].toIntOrNull() ?: 0
                val mins = match.groupValues[2].toIntOrNull() ?: 0
                val total = hours * 60 + mins
                if (total > 0) return total
            }
        }
        return DIGITS.find(trimmed)?.value?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun parseDurationInSecondsMinutes(text: String): Int? {
        val seconds = firstTag(text, "durationinseconds")
            ?.replace(',', '.')
            ?.toDoubleOrNull()
            ?.takeIf { it > 0.0 }
            ?.roundToLong()
            ?: return null
        val minutes = ((seconds + 30L) / 60L).toInt()
        return minutes.coerceAtLeast(1)
    }

    internal fun normalizeCertification(raw: String?): String? {
        var cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        CERT_COUNTRY_PREFIX.matchEntire(cleaned)?.let { match ->
            cleaned = match.groupValues[1].trim()
        }
        CERT_RATED_PREFIX.matchEntire(cleaned)?.let { match ->
            cleaned = match.groupValues[1].trim()
        }
        cleaned = CERT_FOR_SUFFIX.replace(cleaned, "").trim()
        if (cleaned.isEmpty() || cleaned.lowercase() in IGNORED_CERTIFICATIONS) return null
        return cleaned
    }

    private fun extractAudioStreamLanguage(text: String): String? {
        AUDIO_BLOCK.findAll(text).forEach { match ->
            val lang = firstTag(match.groupValues[1], "language")?.trim()
            if (!lang.isNullOrBlank() && lang.lowercase() !in IGNORED_AUDIO_LANGUAGES) return lang
        }
        return null
    }

    private fun extractFanartUrl(xmlWithoutActors: String): String? {
        FANART_BLOCK.findAll(xmlWithoutActors).forEach { match ->
            val block = match.groupValues[1]
            THUMB_TAG.findAll(block).forEach { thumb ->
                val url = cleanTagValue(thumb.groupValues[2])
                if (isHttpUrl(url)) return url
            }
            val direct = cleanTagValue(block)
            if (isHttpUrl(direct)) return direct
        }
        return null
    }

    private fun extractTopLevelThumbs(topLevelXml: String): Triple<String?, String?, String?> {
        var aspectPoster: String? = null
        var plainPoster: String? = null
        var backdrop: String? = null
        var logo: String? = null

        THUMB_TAG.findAll(topLevelXml).forEach { match ->
            val attrs = match.groupValues[1]
            val typeAttr = TYPE_ATTR.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase()
            if (typeAttr == "season" || SEASON_ATTR.containsMatchIn(attrs)) return@forEach
            val url = cleanTagValue(match.groupValues[2])
            if (!isHttpUrl(url)) return@forEach
            val aspect = ASPECT_ATTR.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase()
            when (aspect) {
                "poster" -> if (aspectPoster == null) aspectPoster = url
                "clearlogo", "logo" -> if (logo == null) logo = url
                "fanart", "backdrop", "landscape" -> if (backdrop == null) backdrop = url
                null, "" -> if (plainPoster == null) plainPoster = url
            }
        }
        return Triple(aspectPoster ?: plainPoster, backdrop, logo)
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun buildTagRegex(tagName: String): Regex = Regex(
        """<$tagName(?:\s[^>]*)?>(.*?)</$tagName>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private fun tagRegex(tagName: String): Regex = TAG_REGEXES[tagName] ?: buildTagRegex(tagName)

    private fun firstTag(xml: String, tagName: String): String? =
        tagRegex(tagName).find(xml)?.groupValues?.get(1)?.let(::cleanTagValue)?.takeIf { it.isNotEmpty() }

    private fun allTags(xml: String, tagName: String): List<String> =
        tagRegex(tagName).findAll(xml)
            .map { cleanTagValue(it.groupValues[1]) }
            .filter { it.isNotEmpty() }
            .toList()

    private fun cleanTagValue(raw: String): String {
        val stripped = raw.trim()
        if (stripped.isEmpty()) return ""
        if ("<![CDATA[" !in stripped) return unescapeXml(stripped)
        val sb = StringBuilder(stripped.length)
        var cursor = 0
        for (match in CDATA_BLOCK.findAll(stripped)) {
            if (match.range.first > cursor) {
                sb.append(unescapeXml(stripped.substring(cursor, match.range.first)))
            }
            sb.append(match.groupValues[1])
            cursor = match.range.last + 1
        }
        if (cursor < stripped.length) {
            sb.append(unescapeXml(stripped.substring(cursor)))
        }
        return sb.toString().trim()
    }

    internal fun unescapeXml(text: String): String {
        if ('&' !in text) return text
        return XML_ENTITY.replace(text) { match ->
            when {
                match.groupValues[1].isNotEmpty() -> when (match.groupValues[1]) {
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    else -> match.value
                }
                match.groupValues[2].isNotEmpty() ->
                    match.groupValues[2].toIntOrNull(16)?.let(::codePointToString) ?: match.value
                match.groupValues[3].isNotEmpty() ->
                    match.groupValues[3].toIntOrNull()?.let(::codePointToString) ?: match.value
                else -> match.value
            }
        }
    }

    private fun codePointToString(codePoint: Int): String? = when {
        codePoint in 0x0001..0xD7FF || codePoint in 0xE000..0xFFFF -> codePoint.toChar().toString()
        codePoint in 0x10000..0x10FFFF -> {
            val offset = codePoint - 0x10000
            val high = (0xD800 + (offset ushr 10)).toChar()
            val low = (0xDC00 + (offset and 0x3FF)).toChar()
            "$high$low"
        }
        else -> null
    }
}
