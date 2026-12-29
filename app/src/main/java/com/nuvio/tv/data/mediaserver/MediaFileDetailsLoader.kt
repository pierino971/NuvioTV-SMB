package com.nuvio.tv.data.mediaserver

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.data.mediaserver.smb.SmbBrowseItem
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.domain.model.MetadataSource
import java.time.Instant
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface MediaFileDetailsRequest {
    data class ServerItem(
        val ref: ServerItemRef,
        val season: Int? = null,
        val episode: Int? = null,
        val fallbackTitle: String? = null
    ) : MediaFileDetailsRequest

    data class CatalogItem(
        val type: String,
        val metaId: String,
        val videoId: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val title: String? = null
    ) : MediaFileDetailsRequest

    data class DirectSmbBrowse(
        val connectionId: String,
        val item: SmbBrowseItem
    ) : MediaFileDetailsRequest
}

/**
 * Strictly O(1), non-blocking availability check safe to call during Compose composition.
 * Never loads SMB indexes from disk or touches the network.
 */
fun canInspectMediaFileDetails(
    serverRepository: ServerRepository?,
    id: String?,
    type: String? = null,
    videoId: String? = null
): Boolean {
    if (ServerItemRef.isServerId(id) || ServerItemRef.isServerId(videoId)) return true
    val repo = serverRepository ?: return false
    return repo.uiState.value.connections.any { connection ->
        connection.enabled && (
            type == null ||
                ServerMediaKind.fromContentType(type)?.let { kind ->
                    connection.selectedLibraries(kind).isNotEmpty()
                } ?: true
            )
    }
}

suspend fun loadMediaFileDetails(
    request: MediaFileDetailsRequest,
    serverRepository: ServerRepository,
    serverMatcher: ServerMatcher? = null,
    smbProvider: SmbProvider? = SmbProvider.sharedOrNull
): List<ServerItemFileDetails> = withContext(Dispatchers.IO) {
    when (request) {
        is MediaFileDetailsRequest.DirectSmbBrowse -> {
            val provider = (serverRepository.providers.firstOrNull { it.id == SmbProvider.ID } as? SmbProvider)
                ?: smbProvider
                ?: return@withContext emptyList()
            listOf(provider.fileDetailsForBrowseItem(request.connectionId, request.item))
        }

        is MediaFileDetailsRequest.ServerItem -> {
            listOfNotNull(fetchServerFileDetails(serverRepository, request.ref, request.season, request.episode))
        }

        is MediaFileDetailsRequest.CatalogItem -> {
            val results = mutableListOf<ServerItemFileDetails>()
            val seenKeys = mutableSetOf<String>()
            fun addUnique(details: ServerItemFileDetails?) {
                if (details == null) return
                val key = "${details.providerName}|${details.serverName}|${details.displayTitle}|${details.files.joinToString(",") { it.relativePath }}"
                if (seenKeys.add(key)) {
                    results += details
                }
            }

            val directVideoRef = ServerItemRef.parse(request.videoId)
            val directMetaRef = ServerItemRef.parse(request.metaId)
            when {
                directVideoRef != null -> {
                    val loaded = fetchServerFileDetails(serverRepository, directVideoRef, request.season, request.episode)
                    addUnique(loaded)
                    if (loaded == null && directMetaRef != null && directMetaRef != directVideoRef) {
                        addUnique(fetchServerFileDetails(serverRepository, directMetaRef, request.season, request.episode))
                    }
                }
                directMetaRef != null -> addUnique(fetchServerFileDetails(serverRepository, directMetaRef, request.season, request.episode))
                serverMatcher != null -> {
                    val kind = ServerMediaKind.fromContentType(request.type)
                    val connections = serverRepository.enabledConnections()
                    for (connection in connections) {
                        if (kind != null && !serverMatcher.supports(connection, kind)) continue
                        val refs = try {
                            val matchReq = serverMatcher.request(
                                type = request.type,
                                videoId = request.videoId ?: request.metaId,
                                season = request.season,
                                episode = request.episode
                            ) ?: continue
                            serverMatcher.match(connection, matchReq, forceRefresh = false)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        for (ref in refs) {
                            addUnique(
                                fetchServerFileDetails(
                                    serverRepository = serverRepository,
                                    ref = ref,
                                    season = request.season,
                                    episode = request.episode
                                )
                            )
                        }
                    }
                }
            }
            results
        }
    }
}

private suspend fun fetchServerFileDetails(
    serverRepository: ServerRepository,
    ref: ServerItemRef,
    season: Int?,
    episode: Int?
): ServerItemFileDetails? = try {
    serverRepository.call(ref.connectionId) { provider, session ->
        provider.fileDetails(session, ref.itemId, season = season, episode = episode)
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Throwable) {
    null
}

fun formatMediaFileDetailsReport(detailsList: List<ServerItemFileDetails>): String = buildString {
    detailsList.forEachIndexed { idx, details ->
        if (idx > 0) appendLine("\n---")
        appendLine("Title: ${details.displayTitle}")
        if (!details.parsedTitle.isNullOrBlank()) {
            val yearSuffix = details.parsedYear?.let { " ($it)" }.orEmpty()
            appendLine("Parsed: ${details.parsedTitle}$yearSuffix")
        }
        appendLine("Server: ${details.serverName} (${details.providerName})")
        if (details.shareOrServerUrl.isNotBlank()) {
            appendLine("Location: ${details.shareOrServerUrl}")
        }
        if (!details.libraryName.isNullOrBlank()) {
            val kindSuffix = details.libraryKind?.let { " [${it.name}]" }.orEmpty()
            appendLine("Library: ${details.libraryName}$kindSuffix")
        }
        if (details.folderPaths.isNotEmpty()) {
            appendLine("Folders: ${details.folderPaths.joinToString(", ")}")
        }
        val idSummary = formatExternalIdsSummary(details.externalIds)
        if (idSummary != null) {
            appendLine("External IDs: $idSummary")
        }
        details.metadataSource?.let { source ->
            appendLine("Metadata Source: ${formatMetadataSourceLabel(source)}")
        }
        details.nfoPath?.takeIf { it.isNotBlank() }?.let { nfo ->
            appendLine("NFO File: $nfo")
        }
        details.artworkSource?.takeIf { it.isNotBlank() }?.let { artSrc ->
            appendLine("Artwork Source: $artSrc")
        }
        details.tmdbMatched?.let { matched ->
            appendLine("TMDB Match: ${if (matched) "Matched" else "Not matched on TMDB"}")
        }
        if (details.localArtworkPaths.isNotEmpty()) {
            appendLine("Local Artwork: ${details.localArtworkPaths.joinToString(", ")}")
        }
        details.note?.takeIf { it.isNotBlank() }?.let { note ->
            appendLine("Note: $note")
        }
        appendLine("Files (${details.files.size}):")
        details.files.forEach { file ->
            val epPrefix = if (file.season != null && file.episode != null) {
                "S${file.season.toString().padStart(2, '0')}E${file.episode.toString().padStart(2, '0')} "
            } else {
                ""
            }
            append("  - ").append(epPrefix).append(file.fileName)
            file.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                append(" [").append(formatFileSizeWithBytes(bytes)).append(']')
            }
            appendLine()
            appendLine("    Path: ${file.relativePath}")
            if (file.qualityTags.isNotEmpty()) {
                appendLine("    Tags: ${file.qualityTags.joinToString(" · ")}")
            }
            file.lastModifiedEpochMs?.takeIf { it > 0L }?.let { ts ->
                appendLine("    Modified: ${formatEpochDateTime(ts)}")
            }
            if (file.sidecarSubtitles.isNotEmpty()) {
                appendLine("    Subtitles: ${file.sidecarSubtitles.joinToString(", ")}")
            }
        }
    }
}.trimEnd()

fun formatMetadataSourceLabel(source: MetadataSource): String = when (source) {
    MetadataSource.LOCAL -> "Local"
    MetadataSource.LOCAL_TMDB -> "Local + TMDB"
    MetadataSource.TMDB -> "TMDB"
    MetadataSource.FILENAME -> "Filename"
}

fun formatExternalIdsSummary(ids: TrackingExternalIds): String? =
    listOfNotNull(
        ids.tmdb?.let { "TMDB:$it" },
        ids.imdb?.takeIf { it.isNotBlank() }?.let { "IMDb:$it" },
        ids.tvdb?.takeIf { it.isNotBlank() }?.let { "TVDB:$it" }
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")

fun formatFileSizeWithBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val human = formatHumanReadableBytes(bytes)
    return if (bytes >= 1024L) "$human (${formatGroupedLong(bytes)} bytes)" else human
}

fun formatHumanReadableBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val tb = gb * 1024.0
    return when {
        bytes >= tb -> "${((bytes / tb) * 100.0).roundToInt() / 100.0} TB"
        bytes >= gb -> "${((bytes / gb) * 100.0).roundToInt() / 100.0} GB"
        bytes >= mb -> "${((bytes / mb) * 10.0).roundToInt() / 10.0} MB"
        bytes >= kb -> "${((bytes / kb) * 10.0).roundToInt() / 10.0} KB"
        else -> "$bytes B"
    }
}

fun formatGroupedLong(value: Long): String {
    val raw = value.toString()
    if (raw.length <= 3) return raw
    return buildString(raw.length + raw.length / 3) {
        val rem = raw.length % 3
        for (i in raw.indices) {
            if (i > 0 && (i - rem) % 3 == 0) append(',')
            append(raw[i])
        }
    }
}

fun formatEpochDateTime(epochMs: Long): String = runCatching {
    Instant.ofEpochMilli(epochMs)
        .toString()
        .replace('T', ' ')
        .substringBefore('.')
        .removeSuffix("Z") + " UTC"
}.getOrDefault(epochMs.toString())
