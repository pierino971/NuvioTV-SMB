package com.nuvio.tv.data.mediaserver.smb

import android.os.Build
import android.util.Log
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class SmbIndexer(
    private val transport: SmbTransport,
    private val enricher: SmbMetadataEnricher,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val metadataSettingsProvider: () -> LocalMetadataSettings = { LocalMetadataConfigHolder.current() },
) {
    private val tag = "SmbIndexer"

    suspend fun indexLibrary(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        library: ServerLibrary,
        previous: SmbIndexedLibrary?,
        forceRefresh: Boolean = false,
        excludedPaths: Set<String> = emptySet(),
        onProgress: (SmbIndexProgress) -> Unit = {},
        onScanComplete: (suspend (SmbIndexedLibrary) -> Unit)? = null,
        onPartialSave: (suspend (SmbIndexedLibrary) -> Unit)? = null,
        previousNfoCacheOverride: Map<String, ParsedNfoMetadata>? = null,
        retryNegativeCache: Boolean = false,
        forceRebuildMetadata: Boolean = false,
    ): SmbIndexedLibrary {
        AppMemoryPressure.trimIfPressured(excludeConnectionId = connectionId)
        val metadataSettings = metadataSettingsProvider()
        val metadataMode = metadataSettings.mode
        val preferLocalArtwork = metadataSettings.preferLocalArtwork
        val currentPolicyKey = metadataSettings.policyKey()
        val previousPolicyMode = previous?.metadataPolicyKey?.substringBefore(':')?.takeIf { it.isNotEmpty() }
        val modeChanged = previousPolicyMode != null && previousPolicyMode != metadataMode.name
        val maxNfoEntries = maxNfoCacheEntries()

        val libraryRoot = normalizeSmbRelativePath(library.id)
        val normalizedExcluded = excludedPaths
            .map { normalizeSmbRelativePath(it).lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

        fun isExcludedDir(dirPath: String): Boolean {
            if (normalizedExcluded.isEmpty()) return false
            val norm = normalizeSmbRelativePath(dirPath).lowercase()
            if (norm.isEmpty()) return false
            return normalizedExcluded.any { excl -> norm == excl || norm.startsWith("$excl/") }
        }

        val walkStateLock = Any()
        val walkSemaphore = Semaphore(WALK_CONCURRENCY)
        val scannedVideos = mutableListOf<ScannedVideo>()
        val directoryNfoCache = mutableMapOf<String, NfoWithPath>()
        val directoryArtCache = mutableMapOf<String, LocalArt>()
        val directorySeasonPostersCache = mutableMapOf<String, Map<Int, String>>()
        val auxiliaryFingerprints = linkedMapOf<String, SmbFileFingerprint>()
        val currentNfoCache = linkedMapOf<String, ParsedNfoMetadata>()
        val visitedDirs = mutableSetOf<String>()
        val seenVideoPaths = mutableSetOf<String>()
        val walkStartedMs = nowMs()
        val scannedDirsCounter = AtomicInteger(0)
        val foundVideosCounter = AtomicInteger(0)
        val nfoReadsCounter = AtomicInteger(0)

        val previousFingerprints = previous?.fileFingerprints.orEmpty()
        val previousNfoCache = previousNfoCacheOverride ?: previous?.nfoCache.orEmpty()

        suspend fun readOrReuseNfo(entry: SmbFileEntry): ParsedNfoMetadata? {
            val fp = SmbFileFingerprint(entry.sizeBytes, entry.lastModifiedEpochMs)
            val prevFp = previousFingerprints[entry.relativePath]
            if (!forceRebuildMetadata && prevFp != null && prevFp == fp && entry.relativePath in previousNfoCache) {
                val cached = previousNfoCache[entry.relativePath]
                if (cached != null && cached.fullCached) {
                    val compact = cached.compactForCache()
                    synchronized(walkStateLock) {
                        if (currentNfoCache.size < maxNfoEntries) {
                            currentNfoCache[entry.relativePath] = compact
                        }
                    }
                    return compact
                }
            }
            nfoReadsCounter.incrementAndGet()
            val parsed = walkSemaphore.withPermit {
                runCatching { transport.readTextFile(location, credentials, entry.relativePath)?.let(SmbNfoParser::parse) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
            }
            if (parsed != null) {
                val compact = parsed.compactForCache()
                synchronized(walkStateLock) {
                    if (currentNfoCache.size < maxNfoEntries) {
                        currentNfoCache[entry.relativePath] = compact
                    }
                }
                return compact
            }
            return null
        }

        suspend fun processDirectory(relativeDir: String, depth: Int): List<Pair<String, Int>> {
            if (depth > MAX_SCAN_DEPTH) return emptyList()
            if (depth > 0 && isExcludedDir(relativeDir)) return emptyList()
            val dirKey = relativeDir.lowercase()
            val shouldVisit = synchronized(walkStateLock) { visitedDirs.add(dirKey) }
            if (!shouldVisit) return emptyList()

            val entries = try {
                walkSemaphore.withPermit {
                    transport.listDirectory(location, credentials, relativeDir)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Propagate failures on the library root itself so connectivity/auth errors surface clearly.
                if (depth == 0) throw error
                runCatching { Log.w(tag, "Skipping unreadable SMB directory '$relativeDir': ${error.message}") }
                return emptyList()
            }

            val dirs = entries.filter { it.isDirectory }
            val files = entries.filterNot { it.isDirectory }

            val videos = files.filter { SmbFilenameParser.isVideoFile(it.name) && !SmbFilenameParser.isJunkVideoFile(it.name, it.sizeBytes) }
            val siblingSubs = files.filter { SmbFilenameParser.isSubtitleFile(it.name) }
            val nfoFiles = files.filter { it.name.endsWith(".nfo", ignoreCase = true) }
            val imageFiles = files.filter { it.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS }

            val nfoByStem = HashMap<String, SmbFileEntry>(nfoFiles.size).apply {
                for (nfo in nfoFiles.sortedBy { it.name.lowercase() }) {
                    val key = nfo.name.substringBeforeLast('.').lowercase()
                    if (key !in this) this[key] = nfo
                }
            }
            val imageByStem = HashMap<String, SmbFileEntry>(imageFiles.size).apply {
                for (img in imageFiles.sortedWith(IMAGE_FILE_PRIORITY_ORDER)) {
                    val key = img.name.substringBeforeLast('.').lowercase()
                    if (key !in this) this[key] = img
                }
            }

            val dirName = relativeDir.substringAfterLast('/')
            val localDirArt = detectDirectoryLocalArt(dirName = dirName, imageFiles = imageFiles)
            val localSeasonPosters = detectDirectorySeasonPosters(imageFiles)

            // Per-directory memoization avoids reading the same NFO twice when a single fallback NFO also matches a video stem.
            val dirNfoMemo = HashMap<String, ParsedNfoMetadata?>()
            suspend fun readDirNfo(entry: SmbFileEntry): NfoWithPath? {
                val parsed = if (entry.relativePath in dirNfoMemo) {
                    dirNfoMemo[entry.relativePath]
                } else {
                    readOrReuseNfo(entry).also { dirNfoMemo[entry.relativePath] = it }
                }
                return parsed?.let { NfoWithPath(path = entry.relativePath, nfo = it) }
            }

            // Collect directory-level NFOs (tvshow.nfo, movie.nfo, or single non-tvshow NFO fallback for dedicated movie folders)
            val showNfoEntry = nfoByStem["tvshow"]
            val showNfo = showNfoEntry?.let { readDirNfo(it) }
            val movieNfoEntry = nfoByStem["movie"]
            val movieNfo = movieNfoEntry?.let { readDirNfo(it) }

            val nonShowNfos = nfoFiles.filterNot { it.name.equals("tvshow.nfo", ignoreCase = true) }
            val singleFallbackNfoEntry = if (movieNfoEntry == null && nonShowNfos.size == 1 && videos.isNotEmpty()) {
                nonShowNfos.single()
            } else {
                null
            }

            // Collect sidecar subtitles from Subs/ or Subtitles/ subdirectories
            val subDirSubtitles = mutableListOf<SmbFileEntry>()
            if (videos.isNotEmpty()) {
                for (subDir in dirs.filter { it.name.trim().lowercase() in SmbFilenameParser.SUBTITLE_DIR_NAMES }) {
                    val subEntries = walkSemaphore.withPermit {
                        runCatching { transport.listDirectory(location, credentials, subDir.relativePath) }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrNull()
                            .orEmpty()
                    }
                    subEntries
                        .filter { !it.isDirectory && SmbFilenameParser.isSubtitleFile(it.name) }
                        .forEach { sub -> subDirSubtitles += sub }
                }
            }

            val localScannedVideos = mutableListOf<ScannedVideo>()
            for (video in videos) {
                val videoPathKey = normalizeSmbRelativePath(video.relativePath).lowercase()
                val added = synchronized(walkStateLock) { seenVideoPaths.add(videoPathKey) }
                if (!added) continue
                val stemLower = video.name.substringBeforeLast('.').lowercase()
                val matchingNfo = nfoByStem[stemLower]?.let { readDirNfo(it) }

                val subtitles = SmbFilenameParser.matchSidecarSubtitles(
                    videoFileName = video.name,
                    siblingSubtitles = siblingSubs,
                    subDirSubtitles = subDirSubtitles,
                    singleVideoInDir = videos.size == 1,
                )

                val fileArt = detectFileLocalArt(stemLower, imageByStem)

                localScannedVideos += ScannedVideo(
                    entry = video,
                    dirPath = relativeDir,
                    relativeToLibrary = relativeToRoot(video.relativePath, libraryRoot),
                    subtitles = subtitles,
                    fileNfo = matchingNfo,
                    fileArt = fileArt,
                )
            }

            val singleFallbackNfo = singleFallbackNfoEntry?.let { entry ->
                readDirNfo(entry)?.takeIf { it.nfo.kind != NfoKind.TVSHOW && it.nfo.kind != NfoKind.EPISODE }
            }

            synchronized(walkStateLock) {
                siblingSubs.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                nfoFiles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                imageFiles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                subDirSubtitles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                directoryArtCache[relativeDir] = localDirArt
                if (localSeasonPosters.isNotEmpty()) directorySeasonPostersCache[relativeDir] = localSeasonPosters
                if (showNfo != null) directoryNfoCache["show:$relativeDir"] = showNfo
                if (movieNfo != null) directoryNfoCache["movie:$relativeDir"] = movieNfo
                if (singleFallbackNfo != null) directoryNfoCache["single:$relativeDir"] = singleFallbackNfo
                scannedVideos.addAll(localScannedVideos)
            }

            val dirsDone = scannedDirsCounter.incrementAndGet()
            val videosDone = foundVideosCounter.addAndGet(localScannedVideos.size)
            if (dirsDone % 40 == 0) {
                AppMemoryPressure.trimIfPressured(excludeConnectionId = connectionId)
            }

            onProgress(
                SmbIndexProgress(
                    connectionId = connectionId,
                    phase = SmbIndexPhase.SCANNING,
                    scannedDirs = dirsDone,
                    foundVideos = videosDone,
                ),
            )

            if (depth >= MAX_SCAN_DEPTH) return emptyList()
            return dirs
                .filter { !SmbFilenameParser.isIgnoredDirectory(it.name) && !isExcludedDir(it.relativePath) }
                .map { it.relativePath to (depth + 1) }
        }

        // Bounded iterative BFS/work-queue walk: prevents pinning thousands of suspended coroutine frames
        // on deep/wide NAS directory trees (critical on 2 GB RAM Android TV boxes).
        try {
            val initialChildren = processDirectory(libraryRoot, depth = 0)
            if (initialChildren.isNotEmpty()) {
                val workQueue = Channel<Pair<String, Int>>(Channel.UNLIMITED)
                val pendingWork = AtomicInteger(initialChildren.size)
                for (child in initialChildren) {
                    workQueue.trySend(child)
                }
                val workerCount = minOf(WALK_CONCURRENCY, initialChildren.size)
                coroutineScope {
                    repeat(workerCount) {
                        launch {
                            for ((dirPath, dirDepth) in workQueue) {
                                currentCoroutineContext().ensureActive()
                                try {
                                    val nextChildren = processDirectory(dirPath, dirDepth)
                                    if (nextChildren.isNotEmpty()) {
                                        pendingWork.addAndGet(nextChildren.size)
                                        for (child in nextChildren) {
                                            workQueue.trySend(child)
                                        }
                                    }
                                } finally {
                                    if (pendingWork.decrementAndGet() == 0) {
                                        workQueue.close()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            if (onPartialSave != null) {
                val snapshot = synchronized(walkStateLock) {
                    WalkSnapshot(
                        videos = scannedVideos.sortedBy { it.entry.relativePath },
                        directoryNfoCache = directoryNfoCache.toMap(),
                        directoryArtCache = directoryArtCache.toMap(),
                        directorySeasonPostersCache = directorySeasonPostersCache.toMap(),
                        nfoCache = currentNfoCache.toMap(),
                    )
                }
                if (snapshot.videos.isNotEmpty()) {
                    val built = buildMediaBuckets(
                        scannedVideos = snapshot.videos,
                        library = library,
                        directoryNfoCache = snapshot.directoryNfoCache,
                        directoryArtCache = snapshot.directoryArtCache,
                        directorySeasonPostersCache = snapshot.directorySeasonPostersCache,
                    )
                    val mergedMovies = LinkedHashMap<String, SmbIndexedMovie>().apply {
                        previous?.movies.orEmpty().forEach { put(it.id, it) }
                    }
                    built.movies.values.forEach { acc ->
                        val incomingFiles = acc.files.sortedWith(MEDIA_FILE_ORDER)
                        val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
                        val existing = mergedMovies[acc.id]
                        if (existing == null) {
                            mergedMovies[acc.id] = SmbIndexedMovie(
                                id = acc.id,
                                libraryId = library.id,
                                parsedTitle = acc.parsedTitle,
                                parsedYear = acc.parsedYear,
                                externalIds = acc.externalIds,
                                metadata = nfoMeta,
                                files = incomingFiles,
                                localPosterPath = acc.art.poster,
                                localBackdropPath = acc.art.backdrop,
                                localLogoPath = acc.art.logo,
                                nfoPath = acc.nfoPath,
                            )
                        } else {
                            val combinedFiles = (existing.files + incomingFiles)
                                .distinctBy { normalizeSmbRelativePath(it.relativePath).lowercase() }
                                .sortedWith(MEDIA_FILE_ORDER)
                            val mergedMeta = resolveBaseMetadata(
                                nfoMeta = nfoMeta,
                                prevMeta = existing.metadata,
                                localPosterPath = acc.art.poster ?: existing.localPosterPath,
                                forceRebuildMetadata = false,
                                retryNegativeCache = false,
                                mode = metadataMode,
                                preferLocalArtwork = preferLocalArtwork,
                            )
                            mergedMovies[acc.id] = existing.copy(
                                externalIds = acc.externalIds.mergeMissing(existing.externalIds),
                                metadata = mergedMeta,
                                files = combinedFiles,
                                localPosterPath = acc.art.poster ?: existing.localPosterPath,
                                localBackdropPath = acc.art.backdrop ?: existing.localBackdropPath,
                                localLogoPath = acc.art.logo ?: existing.localLogoPath,
                                nfoPath = acc.nfoPath ?: existing.nfoPath,
                            )
                        }
                    }
                    val mergedSeries = LinkedHashMap<String, SmbIndexedSeries>().apply {
                        previous?.series.orEmpty().forEach { put(it.id, it) }
                    }
                    built.series.forEach { acc ->
                        val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
                        val incomingEpisodes = acc.episodes.values
                            .sortedWith(compareBy<EpisodeAccumulator> { it.season }.thenBy { it.episode })
                            .map { ep ->
                                SmbIndexedEpisode(
                                    id = "${acc.id}:s${ep.season}e${ep.episode}",
                                    seriesId = acc.id,
                                    season = ep.season,
                                    episode = ep.episode,
                                    endEpisode = ep.endEpisode,
                                    title = ep.title,
                                    overview = ep.overview,
                                    airDate = ep.airDate,
                                    thumbnailUrl = ep.thumbnailUrl,
                                    localThumbnailPath = ep.localThumbnailPath,
                                    runtimeMinutes = ep.runtimeMinutes,
                                    rating = ep.rating,
                                    nfoPath = ep.nfoPath,
                                    hasLocalNfo = ep.hasLocalNfo,
                                    files = ep.files.sortedWith(MEDIA_FILE_ORDER),
                                )
                            }
                        val existing = mergedSeries[acc.id]
                        if (existing == null) {
                            mergedSeries[acc.id] = SmbIndexedSeries(
                                id = acc.id,
                                libraryId = library.id,
                                parsedTitle = acc.parsedTitle,
                                parsedYear = acc.parsedYear,
                                externalIds = acc.externalIds,
                                metadata = nfoMeta,
                                episodes = incomingEpisodes,
                                localPosterPath = acc.art.poster,
                                localBackdropPath = acc.art.backdrop,
                                localLogoPath = acc.art.logo,
                                localSeasonPosterPaths = acc.seasonPosters.toMap(),
                                nfoPath = acc.nfoPath,
                            )
                        } else {
                            val epMap = LinkedHashMap<Pair<Int, Int>, SmbIndexedEpisode>()
                            existing.episodes.forEach { epMap[it.season to it.episode] = it }
                            val newlyAddedSeasons = mutableSetOf<Int>()
                            incomingEpisodes.forEach { incEp ->
                                val key = incEp.season to incEp.episode
                                val prevEp = epMap[key]
                                if (prevEp == null) {
                                    epMap[key] = incEp.copy(id = "${existing.id}:s${incEp.season}e${incEp.episode}", seriesId = existing.id)
                                    newlyAddedSeasons += incEp.season
                                } else {
                                    val combinedFiles = (prevEp.files + incEp.files)
                                        .distinctBy { normalizeSmbRelativePath(it.relativePath).lowercase() }
                                        .sortedWith(MEDIA_FILE_ORDER)
                                    epMap[key] = mergeEpisodeWithPrevious(
                                        fresh = incEp.copy(files = combinedFiles),
                                        previous = prevEp,
                                        mode = metadataMode,
                                        forceRebuild = false,
                                        seasonWasTmdbEnriched = incEp.season in existing.enrichedSeasons,
                                    )
                                }
                            }
                            val mergedMeta = resolveBaseMetadata(
                                nfoMeta = nfoMeta,
                                prevMeta = existing.metadata,
                                localPosterPath = acc.art.poster ?: existing.localPosterPath,
                                forceRebuildMetadata = false,
                                retryNegativeCache = false,
                                mode = metadataMode,
                                preferLocalArtwork = preferLocalArtwork,
                            )
                            mergedSeries[acc.id] = existing.copy(
                                externalIds = acc.externalIds.mergeMissing(existing.externalIds),
                                metadata = mergedMeta,
                                episodes = epMap.values.sortedWith(compareBy<SmbIndexedEpisode> { it.season }.thenBy { it.episode }),
                                enrichedSeasons = existing.enrichedSeasons - newlyAddedSeasons,
                                localPosterPath = acc.art.poster ?: existing.localPosterPath,
                                localBackdropPath = acc.art.backdrop ?: existing.localBackdropPath,
                                localLogoPath = acc.art.logo ?: existing.localLogoPath,
                                localSeasonPosterPaths = existing.localSeasonPosterPaths + acc.seasonPosters,
                                nfoPath = acc.nfoPath ?: existing.nfoPath,
                            )
                        }
                    }
                    val partialLib = SmbIndexedLibrary(
                        libraryId = library.id,
                        name = library.name,
                        kind = library.kind,
                        movies = mergedMovies.values.sortedBy { it.displayTitle.lowercase() },
                        series = mergedSeries.values.sortedBy { it.displayTitle.lowercase() },
                        fileFingerprints = emptyMap(),
                        nfoCache = snapshot.nfoCache,
                        indexedAtEpochMs = nowMs(),
                        metadataSchemaVersion = 0,
                        metadataPolicyKey = "",
                    )
                    withContext(NonCancellable) {
                        onPartialSave(partialLib)
                    }
                }
            }
            throw cancelled
        }
        AppMemoryPressure.trimIfPressured(excludeConnectionId = connectionId)

        // Sort deterministically regardless of concurrent directory walk completion order.
        scannedVideos.sortBy { it.entry.relativePath }
        val scannedDirs = scannedDirsCounter.get()
        val foundVideosCount = scannedVideos.size

        val currentFingerprints = linkedMapOf<String, SmbFileFingerprint>().apply {
            scannedVideos.forEach {
                put(it.entry.relativePath, SmbFileFingerprint(it.entry.sizeBytes, it.entry.lastModifiedEpochMs))
            }
            auxiliaryFingerprints.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) }
        }

        val scanCompletedNow = nowMs()
        val walkMs = (scanCompletedNow - walkStartedMs).coerceAtLeast(0L)

        // Fast path: if fingerprints, schema version, and metadata policy are identical and previous index is settled
        // (or TMDB isn't needed/configured), and no cached entry has a stale season-folder-like parsed title, reuse!
        if (!forceRefresh &&
            !forceRebuildMetadata &&
            previous != null &&
            previous.kind == library.kind &&
            previous.metadataSchemaVersion == SMB_METADATA_SCHEMA_VERSION &&
            previous.metadataPolicyKey == currentPolicyKey &&
            previous.fileFingerprints == currentFingerprints &&
            !hasStaleSeasonTitledItem(previous) &&
            (metadataMode == LocalMetadataMode.LOCAL_ONLY || !enricher.isConfigured() || allSettled(previous, scanCompletedNow, retryNegativeCache, metadataSettings))
        ) {
            val compactCache = currentNfoCache.ifEmpty {
                previousNfoCache.entries.take(maxNfoEntries).associate { (k, v) -> k to v.compactForCache() }
            }
            runCatching {
                Log.i(
                    tag,
                    "SMB scan fast-path '${library.name}': walkMs=$walkMs enrichMs=0 movies=${previous.movies.size} series=${previous.series.size} nfoReads=${nfoReadsCounter.get()}"
                )
            }
            return previous.copy(
                name = library.name,
                nfoCache = compactCache,
                indexedAtEpochMs = scanCompletedNow,
                metadataSchemaVersion = SMB_METADATA_SCHEMA_VERSION,
                metadataPolicyKey = currentPolicyKey,
            )
        }

        // Index previous movies and series by ID (plus normalized file relativePath fallback for merged buckets)
        val previousMoviesById = previous?.movies.orEmpty().associateByTo(HashMap()) { it.id }
        val previousMovieByPath = HashMap<String, SmbIndexedMovie>().apply {
            previous?.movies.orEmpty().forEach { movie ->
                movie.files.forEach { file ->
                    val key = normalizeSmbRelativePath(file.relativePath).lowercase()
                    if (key !in this) this[key] = movie
                }
            }
        }
        val previousSeriesById = previous?.series.orEmpty().associateByTo(HashMap()) { it.id }
        val previousSeriesByPath = HashMap<String, SmbIndexedSeries>().apply {
            previous?.series.orEmpty().forEach { series ->
                series.episodes.forEach { ep ->
                    ep.files.forEach { file ->
                        val key = normalizeSmbRelativePath(file.relativePath).lowercase()
                        if (key !in this) this[key] = series
                    }
                }
            }
        }

        val initialBuckets = buildMediaBuckets(
            scannedVideos = scannedVideos,
            library = library,
            directoryNfoCache = directoryNfoCache,
            directoryArtCache = directoryArtCache,
            directorySeasonPostersCache = directorySeasonPostersCache,
        )
        val movieBuckets = initialBuckets.movies
        val mergedSeriesBuckets = initialBuckets.series

        val baseMovies = movieBuckets.values.map { acc ->
            val prev = if (forceRebuildMetadata) {
                null
            } else {
                previousMoviesById[acc.id]
                    ?: acc.files.firstNotNullOfOrNull { file ->
                        previousMovieByPath[normalizeSmbRelativePath(file.relativePath).lowercase()]
                            ?.takeIf { candidate ->
                                canCarryOverByPath(
                                    accTitle = acc.parsedTitle,
                                    accIds = acc.externalIds,
                                    candidateTitle = candidate.parsedTitle,
                                    candidateIds = candidate.externalIds,
                                    isSeries = false,
                                )
                            }
                    }
            }
            val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
            val metadata = resolveBaseMetadata(
                nfoMeta = nfoMeta,
                prevMeta = prev?.metadata,
                localPosterPath = acc.art.poster,
                forceRebuildMetadata = forceRebuildMetadata,
                retryNegativeCache = retryNegativeCache,
                mode = metadataMode,
                preferLocalArtwork = preferLocalArtwork,
            )
            val ids = if (forceRebuildMetadata || metadataMode == LocalMetadataMode.LOCAL_ONLY) {
                acc.externalIds
            } else {
                acc.externalIds.mergeMissing(prev?.externalIds ?: SmbExternalIds())
            }
            SmbIndexedMovie(
                id = acc.id,
                libraryId = library.id,
                parsedTitle = acc.parsedTitle,
                parsedYear = acc.parsedYear,
                externalIds = ids,
                metadata = metadata,
                files = acc.files.sortedWith(MEDIA_FILE_ORDER),
                localPosterPath = acc.art.poster,
                localBackdropPath = acc.art.backdrop,
                localLogoPath = acc.art.logo,
                nfoPath = acc.nfoPath,
            )
        }

        val baseSeries = mergedSeriesBuckets.map { acc ->
            val prev = if (forceRebuildMetadata) {
                null
            } else {
                previousSeriesById[acc.id]
                    ?: acc.episodes.values.firstNotNullOfOrNull { ep ->
                        ep.files.firstNotNullOfOrNull { file ->
                            previousSeriesByPath[normalizeSmbRelativePath(file.relativePath).lowercase()]
                                ?.takeIf { candidate ->
                                    canCarryOverByPath(
                                        accTitle = acc.parsedTitle,
                                        accIds = acc.externalIds,
                                        candidateTitle = candidate.parsedTitle,
                                        candidateIds = candidate.externalIds,
                                        isSeries = true,
                                    )
                                }
                        }
                    }
            }
            val prevEpisodes = prev?.episodes.orEmpty().associateBy { it.season to it.episode }
            val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
            val metadata = resolveBaseMetadata(
                nfoMeta = nfoMeta,
                prevMeta = prev?.metadata,
                localPosterPath = acc.art.poster,
                forceRebuildMetadata = forceRebuildMetadata,
                retryNegativeCache = retryNegativeCache,
                mode = metadataMode,
                preferLocalArtwork = preferLocalArtwork,
            )
            val ids = if (forceRebuildMetadata || metadataMode == LocalMetadataMode.LOCAL_ONLY) {
                acc.externalIds
            } else {
                acc.externalIds.mergeMissing(prev?.externalIds ?: SmbExternalIds())
            }
            val seasonEnrichmentValid = !forceRebuildMetadata && metadataMode != LocalMetadataMode.LOCAL_ONLY && !modeChanged
            val seasonsWithLostNfo = mutableSetOf<Int>()
            val episodes = acc.episodes.values
                .sortedWith(compareBy<EpisodeAccumulator> { it.season }.thenBy { it.episode })
                .map { ep ->
                    val prevEp = prevEpisodes[ep.season to ep.episode]
                    val freshEp = SmbIndexedEpisode(
                        id = "${acc.id}:s${ep.season}e${ep.episode}",
                        seriesId = acc.id,
                        season = ep.season,
                        episode = ep.episode,
                        endEpisode = ep.endEpisode,
                        title = ep.title,
                        overview = ep.overview,
                        airDate = ep.airDate,
                        thumbnailUrl = ep.thumbnailUrl,
                        localThumbnailPath = ep.localThumbnailPath,
                        runtimeMinutes = ep.runtimeMinutes,
                        rating = ep.rating,
                        nfoPath = ep.nfoPath,
                        hasLocalNfo = ep.hasLocalNfo,
                        files = ep.files.sortedWith(MEDIA_FILE_ORDER),
                    )
                    if (prevEp?.hasLocalNfo == true && !freshEp.hasLocalNfo) {
                        seasonsWithLostNfo += freshEp.season
                    }
                    mergeEpisodeWithPrevious(
                        fresh = freshEp,
                        previous = prevEp,
                        mode = metadataMode,
                        forceRebuild = forceRebuildMetadata,
                        seasonWasTmdbEnriched = seasonEnrichmentValid && freshEp.season in prev?.enrichedSeasons.orEmpty(),
                    )
                }
            val seasonsWithNewEpisodes = acc.episodes.keys
                .filter { it !in prevEpisodes }
                .mapTo(mutableSetOf()) { it.first }
            val enrichedSeasons = if (!seasonEnrichmentValid) {
                emptySet()
            } else {
                prev?.enrichedSeasons.orEmpty() - seasonsWithNewEpisodes - seasonsWithLostNfo
            }
            SmbIndexedSeries(
                id = acc.id,
                libraryId = library.id,
                parsedTitle = acc.parsedTitle,
                parsedYear = acc.parsedYear,
                externalIds = ids,
                metadata = metadata,
                episodes = episodes,
                enrichedSeasons = enrichedSeasons,
                localPosterPath = acc.art.poster,
                localBackdropPath = acc.art.backdrop,
                localLogoPath = acc.art.logo,
                localSeasonPosterPaths = acc.seasonPosters.toMap(),
                nfoPath = acc.nfoPath,
            )
        }

        // Free dead walk and bucketing structures before starting TMDB enrichment so constrained heaps recover memory immediately.
        scannedVideos.clear()
        visitedDirs.clear()
        seenVideoPaths.clear()
        directoryNfoCache.clear()
        directoryArtCache.clear()
        directorySeasonPostersCache.clear()
        auxiliaryFingerprints.clear()
        previousMoviesById.clear()
        previousMovieByPath.clear()
        previousSeriesById.clear()
        previousSeriesByPath.clear()
        if (movieBuckets is HashMap<*, *>) movieBuckets.clear()
        if (mergedSeriesBuckets is ArrayList<*>) mergedSeriesBuckets.clear()

        // Enrich un-enriched items with TMDB according to Local metadata policy
        val enrichNow = nowMs()
        val preferExistingForTmdb = metadataMode == LocalMetadataMode.LOCAL_FIRST
        val preferLocalOnMerge = metadataMode != LocalMetadataMode.TMDB_FIRST
        val tasks = if (metadataMode != LocalMetadataMode.LOCAL_ONLY && enricher.isConfigured()) {
            buildList {
                baseMovies.forEachIndexed { idx, movie ->
                    if (needsTmdbEnrichment(movie.metadata, movie.localPosterPath, enrichNow, forceRebuildMetadata, retryNegativeCache, metadataSettings)) {
                        add(EnrichTask(isMovie = true, index = idx))
                    }
                }
                baseSeries.forEachIndexed { idx, series ->
                    if (needsTmdbEnrichment(series.metadata, series.localPosterPath, enrichNow, forceRebuildMetadata, retryNegativeCache, metadataSettings)) {
                        add(EnrichTask(isMovie = false, index = idx))
                    }
                }
            }
        } else {
            emptyList()
        }
        val totalToEnrich = tasks.size
        val enrichedDone = AtomicInteger(0)

        if (totalToEnrich > 0) {
            val scannedSnapshot = if (onScanComplete != null || onPartialSave != null) {
                SmbIndexedLibrary(
                    libraryId = library.id,
                    name = library.name,
                    kind = library.kind,
                    movies = mergeEnrichedMovies(baseMovies, preferLocal = preferLocalOnMerge).sortedBy { it.displayTitle.lowercase() },
                    series = mergeEnrichedSeries(baseSeries, preferLocal = preferLocalOnMerge).sortedBy { it.displayTitle.lowercase() },
                    fileFingerprints = currentFingerprints,
                    nfoCache = currentNfoCache,
                    indexedAtEpochMs = nowMs(),
                    metadataSchemaVersion = SMB_METADATA_SCHEMA_VERSION,
                    metadataPolicyKey = currentPolicyKey,
                )
            } else {
                null
            }
            if (scannedSnapshot != null) {
                onScanComplete?.invoke(scannedSnapshot)
                onPartialSave?.invoke(scannedSnapshot)
            }
            onProgress(
                SmbIndexProgress(
                    connectionId = connectionId,
                    phase = SmbIndexPhase.ENRICHING,
                    scannedDirs = scannedDirs,
                    foundVideos = foundVideosCount,
                    enrichedItems = 0,
                    totalToEnrich = totalToEnrich,
                ),
            )
        }

        val finalMovies: List<SmbIndexedMovie>
        val finalSeries: List<SmbIndexedSeries>
        if (tasks.isNotEmpty()) {
            val enrichedMovies = baseMovies.toMutableList()
            val enrichedSeries = baseSeries.toMutableList()
            val resultLock = Any()
            val nextTaskIndex = AtomicInteger(0)
            val lastPartialFlushAtMs = AtomicLong(nowMs())
            val workerCount = minOf(enrichWorkerCount(), tasks.size)
            val partialSaveEvery = partialSaveEveryItems()
            val partialSaveMinInterval = partialSaveMinIntervalMs()

            fun buildEnrichedSnapshot(): SmbIndexedLibrary {
                val (moviesSnap, seriesSnap) = synchronized(resultLock) {
                    enrichedMovies.toList() to enrichedSeries.toList()
                }
                return SmbIndexedLibrary(
                    libraryId = library.id,
                    name = library.name,
                    kind = library.kind,
                    movies = mergeEnrichedMovies(moviesSnap, preferLocal = preferLocalOnMerge).sortedBy { it.displayTitle.lowercase() },
                    series = mergeEnrichedSeries(seriesSnap, preferLocal = preferLocalOnMerge).sortedBy { it.displayTitle.lowercase() },
                    fileFingerprints = currentFingerprints,
                    nfoCache = currentNfoCache,
                    indexedAtEpochMs = nowMs(),
                    metadataSchemaVersion = SMB_METADATA_SCHEMA_VERSION,
                    metadataPolicyKey = currentPolicyKey,
                )
            }

            try {
                coroutineScope {
                    repeat(workerCount) {
                        launch {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val taskIdx = nextTaskIndex.getAndIncrement()
                                if (taskIdx >= tasks.size) break
                                val task = tasks[taskIdx]
                                if (task.isMovie) {
                                    val movie = baseMovies[task.index]
                                    val attempt = enricher.enrichMovieAttempt(
                                        title = movie.parsedTitle,
                                        year = movie.parsedYear,
                                        existingIds = movie.externalIds,
                                        existingMetadata = movie.metadata,
                                        preferExisting = preferExistingForTmdb,
                                    )
                                    val updated = when (attempt) {
                                        is SmbEnrichAttempt.Enriched -> movie.copy(
                                            externalIds = attempt.result.externalIds,
                                            metadata = attempt.result.metadata,
                                        )
                                        SmbEnrichAttempt.NotFound -> movie.copy(
                                            metadata = movie.metadata.copy(tmdbLastAttemptEpochMs = nowMs()),
                                        )
                                        SmbEnrichAttempt.TransientFailure -> movie
                                    }
                                    synchronized(resultLock) { enrichedMovies[task.index] = updated }
                                } else {
                                    val series = baseSeries[task.index]
                                    val attempt = enricher.enrichSeriesAttempt(
                                        title = series.parsedTitle,
                                        year = series.parsedYear,
                                        existingIds = series.externalIds,
                                        existingMetadata = series.metadata,
                                        preferExisting = preferExistingForTmdb,
                                    )
                                    val updated = when (attempt) {
                                        is SmbEnrichAttempt.Enriched -> series.copy(
                                            externalIds = attempt.result.externalIds,
                                            metadata = attempt.result.metadata,
                                        )
                                        SmbEnrichAttempt.NotFound -> series.copy(
                                            metadata = series.metadata.copy(tmdbLastAttemptEpochMs = nowMs()),
                                        )
                                        SmbEnrichAttempt.TransientFailure -> series
                                    }
                                    synchronized(resultLock) { enrichedSeries[task.index] = updated }
                                }
                                val done = enrichedDone.incrementAndGet()
                                if (done % 15 == 0) {
                                    AppMemoryPressure.trimIfPressured(excludeConnectionId = connectionId)
                                }
                                if (onPartialSave != null && done % partialSaveEvery == 0) {
                                    val now = nowMs()
                                    val prevFlush = lastPartialFlushAtMs.get()
                                    if (now - prevFlush >= partialSaveMinInterval &&
                                        lastPartialFlushAtMs.compareAndSet(prevFlush, now)
                                    ) {
                                        onPartialSave(buildEnrichedSnapshot())
                                    }
                                }
                                onProgress(
                                    SmbIndexProgress(
                                        connectionId = connectionId,
                                        phase = SmbIndexPhase.ENRICHING,
                                        scannedDirs = scannedDirs,
                                        foundVideos = foundVideosCount,
                                        enrichedItems = done,
                                        totalToEnrich = totalToEnrich,
                                    ),
                                )
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                if (onPartialSave != null) {
                    withContext(NonCancellable) {
                        onPartialSave(buildEnrichedSnapshot())
                    }
                }
                throw cancelled
            }
            finalMovies = mergeEnrichedMovies(enrichedMovies, preferLocal = preferLocalOnMerge)
            finalSeries = mergeEnrichedSeries(enrichedSeries, preferLocal = preferLocalOnMerge)
        } else {
            finalMovies = mergeEnrichedMovies(baseMovies, preferLocal = preferLocalOnMerge)
            finalSeries = mergeEnrichedSeries(baseSeries, preferLocal = preferLocalOnMerge)
        }
        val finishedAtMs = nowMs()
        val enrichMs = if (tasks.isNotEmpty()) (finishedAtMs - enrichNow).coerceAtLeast(0L) else 0L
        runCatching {
            Log.i(
                tag,
                "SMB scan complete '${library.name}': mode=$metadataMode walkMs=$walkMs enrichMs=$enrichMs movies=${finalMovies.size} series=${finalSeries.size} nfoReads=${nfoReadsCounter.get()}"
            )
        }

        return SmbIndexedLibrary(
            libraryId = library.id,
            name = library.name,
            kind = library.kind,
            movies = finalMovies.sortedBy { it.displayTitle.lowercase() },
            series = finalSeries.sortedBy { it.displayTitle.lowercase() },
            fileFingerprints = currentFingerprints,
            nfoCache = currentNfoCache,
            indexedAtEpochMs = finishedAtMs,
            metadataSchemaVersion = SMB_METADATA_SCHEMA_VERSION,
            metadataPolicyKey = currentPolicyKey,
        )
    }

    private fun resolveBaseMetadata(
        nfoMeta: SmbRichMetadata,
        prevMeta: SmbRichMetadata?,
        localPosterPath: String?,
        forceRebuildMetadata: Boolean,
        retryNegativeCache: Boolean,
        mode: LocalMetadataMode,
        preferLocalArtwork: Boolean,
    ): SmbRichMetadata {
        if (forceRebuildMetadata || mode == LocalMetadataMode.LOCAL_ONLY) {
            return nfoMeta
        }
        if (prevMeta == null) return nfoMeta

        return when (mode) {
            LocalMetadataMode.LOCAL_FIRST -> {
                if (hasSubstantialLocalMetadata(nfoMeta) &&
                    hasSufficientLocalOrNfoPoster(nfoMeta, localPosterPath, preferLocalArtwork)
                ) {
                    // Complete local NFO + cover: never retain stale TMDB data from an earlier scan.
                    nfoMeta
                } else if (!prevMeta.tmdbEnriched) {
                    // Previous entry had no TMDB data — never carry deleted/edited NFO fields from prevMeta.
                    if (retryNegativeCache) nfoMeta else nfoMeta.copy(tmdbLastAttemptEpochMs = prevMeta.tmdbLastAttemptEpochMs)
                } else if (prevMeta.hasLocalNfo && !nfoMeta.hasLocalNfo) {
                    // Local NFO was deleted from an earlier LOCAL_TMDB item: drop stale NFO fields baked into prevMeta
                    // so TMDB fallback can re-enrich cleanly instead of resurrecting deleted NFO text.
                    nfoMeta
                } else {
                    val merged = nfoMeta.mergeMissingMetadata(prevMeta, preferLocal = true).copy(
                        hasLocalNfo = nfoMeta.hasLocalNfo,
                        metadataSource = if (nfoMeta.hasLocalNfo) SmbMetadataSource.LOCAL_TMDB else SmbMetadataSource.TMDB,
                    )
                    if (retryNegativeCache) {
                        if (!hasSufficientLocalOrNfoPoster(merged, localPosterPath, preferLocalArtwork)) {
                            merged.copy(tmdbEnriched = false, tmdbLastAttemptEpochMs = null)
                        } else {
                            merged.copy(tmdbLastAttemptEpochMs = null)
                        }
                    } else {
                        merged
                    }
                }
            }
            LocalMetadataMode.LOCAL_ONLY -> nfoMeta
            LocalMetadataMode.TMDB_FIRST -> {
                if (prevMeta.tmdbEnriched && prevMeta.metadataSource != SmbMetadataSource.LOCAL_TMDB) {
                    val base = if (retryNegativeCache && !hasSufficientLocalOrNfoPoster(prevMeta, localPosterPath, preferLocalArtwork)) {
                        prevMeta.copy(tmdbEnriched = false, tmdbLastAttemptEpochMs = null)
                    } else {
                        prevMeta
                    }
                    base.mergeMissingMetadata(nfoMeta, preferLocal = false).copy(
                        hasLocalNfo = nfoMeta.hasLocalNfo,
                        metadataSource = when {
                            base.tmdbEnriched -> SmbMetadataSource.TMDB
                            nfoMeta.hasLocalNfo -> SmbMetadataSource.LOCAL
                            else -> SmbMetadataSource.FILENAME
                        },
                    )
                } else {
                    if (retryNegativeCache || prevMeta.metadataSource == SmbMetadataSource.LOCAL_TMDB) {
                        nfoMeta
                    } else {
                        nfoMeta.copy(tmdbLastAttemptEpochMs = prevMeta.tmdbLastAttemptEpochMs)
                    }
                }
            }
        }
    }

    private fun mergeEpisodeWithPrevious(
        fresh: SmbIndexedEpisode,
        previous: SmbIndexedEpisode?,
        mode: LocalMetadataMode,
        forceRebuild: Boolean,
        seasonWasTmdbEnriched: Boolean,
    ): SmbIndexedEpisode {
        if (forceRebuild || previous == null || mode == LocalMetadataMode.LOCAL_ONLY || !seasonWasTmdbEnriched) {
            return fresh
        }
        if (previous.hasLocalNfo && !fresh.hasLocalNfo) {
            // Episode's local NFO was deleted — never resurrect stale NFO text from previous snapshot.
            return fresh
        }
        return when (mode) {
            LocalMetadataMode.LOCAL_FIRST -> {
                if (fresh.hasLocalNfo) {
                    fresh.copy(
                        title = fresh.title?.takeIf { it.isNotBlank() } ?: previous.title,
                        overview = fresh.overview?.takeIf { it.isNotBlank() } ?: previous.overview,
                        airDate = fresh.airDate?.takeIf { it.isNotBlank() } ?: previous.airDate,
                        thumbnailUrl = fresh.thumbnailUrl?.takeIf { it.isNotBlank() } ?: previous.thumbnailUrl,
                        localThumbnailPath = fresh.localThumbnailPath,
                        runtimeMinutes = fresh.runtimeMinutes ?: previous.runtimeMinutes,
                        rating = fresh.rating ?: previous.rating,
                    )
                } else {
                    fresh.copy(
                        title = previous.title?.takeIf { it.isNotBlank() } ?: fresh.title,
                        overview = previous.overview?.takeIf { it.isNotBlank() } ?: fresh.overview,
                        airDate = previous.airDate?.takeIf { it.isNotBlank() } ?: fresh.airDate,
                        thumbnailUrl = previous.thumbnailUrl?.takeIf { it.isNotBlank() } ?: fresh.thumbnailUrl,
                        localThumbnailPath = fresh.localThumbnailPath,
                        runtimeMinutes = previous.runtimeMinutes ?: fresh.runtimeMinutes,
                        rating = previous.rating ?: fresh.rating,
                    )
                }
            }
            LocalMetadataMode.LOCAL_ONLY -> fresh
            LocalMetadataMode.TMDB_FIRST -> fresh.copy(
                title = previous.title?.takeIf { it.isNotBlank() } ?: fresh.title,
                overview = previous.overview?.takeIf { it.isNotBlank() } ?: fresh.overview,
                airDate = previous.airDate?.takeIf { it.isNotBlank() } ?: fresh.airDate,
                thumbnailUrl = previous.thumbnailUrl?.takeIf { it.isNotBlank() } ?: fresh.thumbnailUrl,
                localThumbnailPath = fresh.localThumbnailPath,
                runtimeMinutes = previous.runtimeMinutes ?: fresh.runtimeMinutes,
                rating = previous.rating ?: fresh.rating,
            )
        }
    }

    private fun needsTmdbEnrichment(
        metadata: SmbRichMetadata,
        localPosterPath: String? = null,
        now: Long,
        forceRebuildMetadata: Boolean = false,
        retryNegativeCache: Boolean = false,
        settings: LocalMetadataSettings = LocalMetadataSettings(),
    ): Boolean {
        if (settings.mode == LocalMetadataMode.LOCAL_ONLY) return false
        if (settings.mode == LocalMetadataMode.LOCAL_FIRST &&
            hasSubstantialLocalMetadata(metadata) &&
            hasSufficientLocalOrNfoPoster(metadata, localPosterPath, settings.preferLocalArtwork)
        ) {
            return false
        }
        if (forceRebuildMetadata) return true
        if (retryNegativeCache) {
            return !metadata.tmdbEnriched || !hasSufficientLocalOrNfoPoster(metadata, localPosterPath, settings.preferLocalArtwork)
        }
        if (metadata.tmdbEnriched) return false
        val lastAttempt = metadata.tmdbLastAttemptEpochMs ?: return true
        return now < lastAttempt || (now - lastAttempt) >= TMDB_NEGATIVE_CACHE_TTL_MS
    }

    private fun allSettled(
        library: SmbIndexedLibrary,
        now: Long,
        retryNegativeCache: Boolean = false,
        settings: LocalMetadataSettings = LocalMetadataSettings(),
    ): Boolean =
        library.movies.none { needsTmdbEnrichment(it.metadata, it.localPosterPath, now, retryNegativeCache = retryNegativeCache, settings = settings) } &&
            library.series.none { needsTmdbEnrichment(it.metadata, it.localPosterPath, now, retryNegativeCache = retryNegativeCache, settings = settings) }

    private fun relativeToRoot(fullPath: String, rootPath: String): String {
        val normFull = normalizeSmbRelativePath(fullPath)
        val normRoot = normalizeSmbRelativePath(rootPath)
        if (normRoot.isEmpty()) return normFull
        return if (normFull.startsWith("$normRoot/", ignoreCase = true)) {
            normFull.substring(normRoot.length + 1)
        } else {
            normFull
        }
    }

    internal fun detectDirectoryLocalArt(dirName: String, imageFiles: List<SmbFileEntry>): LocalArt {
        if (imageFiles.isEmpty()) return LocalArt()
        val dirStemLower = dirName.trim().lowercase().takeIf { it.isNotEmpty() }
        val posterCandidates = buildList {
            add("poster")
            add("cover")
            add("folder")
            add("movie")
            add("show")
            if (dirStemLower != null) {
                add("$dirStemLower-poster")
                add(dirStemLower)
            }
        }
        val backdropCandidates = buildList {
            add("fanart")
            add("backdrop")
            add("background")
            add("landscape")
            if (dirStemLower != null) {
                add("$dirStemLower-fanart")
                add("$dirStemLower-backdrop")
                add("$dirStemLower-background")
                add("$dirStemLower-landscape")
            }
        }
        val logoCandidates = buildList {
            add("clearlogo")
            add("logo")
            if (dirStemLower != null) {
                add("$dirStemLower-clearlogo")
                add("$dirStemLower-logo")
            }
        }

        val sorted = imageFiles.sortedWith(IMAGE_FILE_PRIORITY_ORDER)
        val byStem = HashMap<String, SmbFileEntry>(sorted.size).apply {
            for (img in sorted) {
                val stem = img.name.substringBeforeLast('.').lowercase()
                if (stem !in this) this[stem] = img
            }
        }

        val poster = posterCandidates.firstNotNullOfOrNull { byStem[it]?.relativePath }
        val backdrop = backdropCandidates.firstNotNullOfOrNull { byStem[it]?.relativePath }
        val logo = logoCandidates.firstNotNullOfOrNull { byStem[it]?.relativePath }
        return LocalArt(poster = poster, backdrop = backdrop, logo = logo)
    }

    internal fun detectDirectorySeasonPosters(imageFiles: List<SmbFileEntry>): Map<Int, String> {
        if (imageFiles.isEmpty()) return emptyMap()
        val bestBySeason = linkedMapOf<Int, Pair<Int, String>>()
        for (file in imageFiles.sortedWith(IMAGE_FILE_PRIORITY_ORDER)) {
            val stem = file.name.substringBeforeLast('.').lowercase().trim()
            val match = parseSeasonPosterStem(stem) ?: continue
            val (seasonNum, priority) = match
            val existing = bestBySeason[seasonNum]
            if (existing == null || priority < existing.first) {
                bestBySeason[seasonNum] = priority to file.relativePath
            }
        }
        return bestBySeason.mapValues { (_, pair) -> pair.second }
    }

    private fun parseSeasonPosterStem(stemLower: String): Pair<Int, Int>? {
        if (stemLower == "season-all" || stemLower == "season-all-poster") return null
        if (stemLower == "season-specials-poster") return 0 to 0
        if (stemLower == "season-specials") return 0 to 1
        val match = SEASON_POSTER_STEM_REGEX.matchEntire(stemLower) ?: return null
        val seasonNum = match.groupValues[1].toIntOrNull() ?: return null
        val hasPosterSuffix = match.groupValues[2].isNotEmpty()
        return seasonNum to (if (hasPosterSuffix) 0 else 1)
    }

    private fun detectFileLocalArt(videoStemLower: String, imageByStem: Map<String, SmbFileEntry>): LocalArt {
        if (imageByStem.isEmpty()) return LocalArt()
        val poster = imageByStem["$videoStemLower-poster"]?.relativePath
            ?: imageByStem[videoStemLower]?.relativePath
        val backdrop = imageByStem["$videoStemLower-fanart"]?.relativePath
            ?: imageByStem["$videoStemLower-backdrop"]?.relativePath
            ?: imageByStem["$videoStemLower-background"]?.relativePath
            ?: imageByStem["$videoStemLower-landscape"]?.relativePath
        val logo = imageByStem["$videoStemLower-clearlogo"]?.relativePath
            ?: imageByStem["$videoStemLower-logo"]?.relativePath
        val episodeThumb = imageByStem["$videoStemLower-thumb"]?.relativePath
            ?: imageByStem[videoStemLower]?.relativePath
            ?: imageByStem["$videoStemLower-poster"]?.relativePath
            ?: imageByStem["$videoStemLower-fanart"]?.relativePath
            ?: imageByStem["$videoStemLower-landscape"]?.relativePath
        return LocalArt(
            poster = poster,
            backdrop = backdrop,
            logo = logo,
            episodeThumb = episodeThumb,
        )
    }

    internal fun hasStaleSeasonTitledItem(library: SmbIndexedLibrary): Boolean =
        library.series.any {
            SmbFilenameParser.isSeasonOnlyLabel(it.parsedTitle) ||
                it.metadata.title?.let(SmbFilenameParser::isSeasonOnlyLabel) == true ||
                (!it.metadata.tmdbEnriched && !it.metadata.hasLocalNfo && (
                    SmbFilenameParser.stripBareTrailingSeriesMarker(it.parsedTitle).second ||
                        SmbFilenameParser.extractShowTitleAndSeasonHint(it.parsedTitle).second != null
                    ))
        } || library.movies.any {
            SmbFilenameParser.isSeasonOnlyLabel(it.parsedTitle) ||
                it.metadata.title?.let(SmbFilenameParser::isSeasonOnlyLabel) == true
        }

    private fun externalIdsConflict(a: SmbExternalIds, b: SmbExternalIds): Boolean =
        (a.tmdb != null && b.tmdb != null && a.tmdb != b.tmdb) ||
            (a.tvdb != null && b.tvdb != null && a.tvdb != b.tvdb) ||
            (a.imdb != null && b.imdb != null && !a.imdb.equals(b.imdb, ignoreCase = true))

    private fun externalIdsMatch(a: SmbExternalIds, b: SmbExternalIds): Boolean =
        (a.tmdb != null && a.tmdb == b.tmdb) ||
            (a.tvdb != null && a.tvdb == b.tvdb) ||
            (!a.imdb.isNullOrBlank() && a.imdb.equals(b.imdb, ignoreCase = true))

    private fun canCarryOverByPath(
        accTitle: String,
        accIds: SmbExternalIds,
        candidateTitle: String,
        candidateIds: SmbExternalIds,
        isSeries: Boolean,
    ): Boolean {
        if (externalIdsConflict(accIds, candidateIds)) return false
        if (SmbFilenameParser.isSeasonOnlyLabel(candidateTitle)) return false
        if (externalIdsMatch(accIds, candidateIds)) return true
        // Allow absorbed merged movies/series (different parsedTitle resolved to the same TMDB ID)
        // to reuse cached TMDB metadata on incremental scans, while rejecting stale season-titled
        // entries above (e.g. "1° Serie" / "1' Season").
        if (candidateIds.tmdb != null || !candidateIds.imdb.isNullOrBlank() || candidateIds.tvdb != null) {
            return true
        }
        val accKey = if (isSeries) {
            SmbFilenameParser.normalizeSeriesTitleKey(accTitle)
        } else {
            SmbFilenameParser.normalizeTitleKey(accTitle)
        }
        val candidateKey = if (isSeries) {
            SmbFilenameParser.normalizeSeriesTitleKey(candidateTitle)
        } else {
            SmbFilenameParser.normalizeTitleKey(candidateTitle)
        }
        return accKey.isNotEmpty() && accKey == candidateKey
    }

    private fun buildMovieGroupKey(ids: SmbExternalIds, title: String, year: Int?): String = when {
        ids.tmdb != null -> "tmdb:${ids.tmdb}"
        ids.imdb != null -> "imdb:${ids.imdb}"
        else -> "${SmbFilenameParser.normalizeTitleKey(title)}|${year ?: ""}"
    }

    private fun buildSeriesGroupKey(ids: SmbExternalIds, title: String, year: Int?): String = when {
        ids.tmdb != null -> "tmdb:${ids.tmdb}"
        ids.tvdb != null -> "tvdb:${ids.tvdb}"
        ids.imdb != null -> "imdb:${ids.imdb}"
        else -> "${SmbFilenameParser.normalizeSeriesTitleKey(title)}|${year ?: ""}"
    }

    internal fun ParsedNfoMetadata.compactForCache(): ParsedNfoMetadata {
        val maxCast = SmbNfoParser.defaultMaxCast()
        val trimmedOverview = overview?.trim()?.let { text ->
            if (text.length > MAX_CACHED_OVERVIEW_CHARS) text.take(MAX_CACHED_OVERVIEW_CHARS) else text
        }
        return copy(
            overview = trimmedOverview,
            cast = if (cast.size > maxCast) cast.take(maxCast) else cast,
            studios = if (studios.size > 5) studios.take(5) else studios,
            fullCached = true,
        )
    }

    private fun ParsedNfoMetadata.toRichMetadata(): SmbRichMetadata = SmbRichMetadata(
        title = title,
        originalTitle = originalTitle,
        year = year,
        releaseDate = releaseDate,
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
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        logoUrl = logoUrl,
        tmdbEnriched = false,
        hasLocalNfo = hasRichMetadata,
        metadataSource = if (hasRichMetadata) SmbMetadataSource.LOCAL else SmbMetadataSource.FILENAME,
    )

    private data class NfoWithPath(
        val path: String,
        val nfo: ParsedNfoMetadata,
    )

    private data class WalkSnapshot(
        val videos: List<ScannedVideo>,
        val directoryNfoCache: Map<String, NfoWithPath>,
        val directoryArtCache: Map<String, LocalArt>,
        val directorySeasonPostersCache: Map<String, Map<Int, String>>,
        val nfoCache: Map<String, ParsedNfoMetadata>,
    )

    private data class BuiltMediaBuckets(
        val movies: Map<String, MovieAccumulator>,
        val series: List<SeriesAccumulator>,
    )

    private fun buildMediaBuckets(
        scannedVideos: List<ScannedVideo>,
        library: ServerLibrary,
        directoryNfoCache: Map<String, NfoWithPath>,
        directoryArtCache: Map<String, LocalArt>,
        directorySeasonPostersCache: Map<String, Map<Int, String>>,
    ): BuiltMediaBuckets {
        val classifiedVideos = scannedVideos.map { video ->
            val parsed = SmbFilenameParser.parseMediaFile(video.relativeToLibrary, library.kind, library.name)
            val fileNfoMeta = video.fileNfo?.nfo
            val nfoEpisode = fileNfoMeta?.takeIf {
                it.kind == NfoKind.EPISODE && it.season != null && it.episode != null
            }
            val isEpisode = nfoEpisode != null || (parsed.isEpisode && parsed.season != null && parsed.episode != null)
            Triple(video, parsed, isEpisode)
        }
        // A directory is a dedicated single-movie folder if it contains NO episodes and all movie videos in it belong
        // to the same movie title (e.g., 1 video or multi-version copies of the same film).
        // Flat multi-movie folders or mixed show+video folders must NOT share movie.nfo or folder.jpg.
        val dirsWithEpisodes = classifiedVideos
            .filter { (_, _, isEpisode) -> isEpisode }
            .mapTo(HashSet()) { (video, _, _) -> video.dirPath }
        val dedicatedMovieDirs = classifiedVideos
            .filter { (video, _, isEpisode) -> !isEpisode && video.dirPath !in dirsWithEpisodes }
            .groupBy { (video, _, _) -> video.dirPath }
            .filterValues { entries ->
                entries.map { (_, p, _) -> SmbFilenameParser.normalizeTitleKey(p.title) }.distinct().size == 1
            }
            .keys

        val movieBuckets = linkedMapOf<String, MovieAccumulator>()
        val seriesBuckets = linkedMapOf<String, SeriesAccumulator>()

        for ((video, parsed, isEpisode) in classifiedVideos) {
            val parentDir = video.dirPath
            val mediaFile = SmbMediaFile(
                relativePath = video.entry.relativePath,
                fileName = video.entry.name,
                sizeBytes = video.entry.sizeBytes,
                lastModifiedEpochMs = video.entry.lastModifiedEpochMs,
                container = parsed.quality.container,
                resolution = parsed.quality.resolution,
                hdr = parsed.quality.hdr,
                source = parsed.quality.source,
                videoCodec = parsed.quality.videoCodec,
                audioCodec = parsed.quality.audioCodec,
                edition = parsed.quality.edition,
                subtitles = video.subtitles,
            )

            if (isEpisode) {
                val fileNfoEntry = video.fileNfo
                val fileNfoMeta = fileNfoEntry?.nfo
                val nfoEpisode = fileNfoMeta?.takeIf { it.kind == NfoKind.EPISODE }
                val showDir = SmbFilenameParser.resolveShowDirRelativePath(parentDir)
                val showNfoEntry = directoryNfoCache["show:$showDir"] ?: directoryNfoCache["show:$parentDir"]
                val showNfo = showNfoEntry?.nfo
                val effectiveTitle = showNfo?.title
                    ?.let(SmbFilenameParser::stripSeasonMarkersFromShowTitle)
                    ?.ifBlank { null }
                    ?: nfoEpisode?.showTitle
                        ?.let(SmbFilenameParser::stripSeasonMarkersFromShowTitle)
                        ?.ifBlank { null }
                    ?: SmbFilenameParser.stripSeasonMarkersFromShowTitle(parsed.title).ifBlank { null }
                    ?: library.name.takeUnless(SmbFilenameParser::isGenericLibraryDir)
                        ?.let(SmbFilenameParser::stripSeasonMarkersFromShowTitle)
                        ?.ifBlank { null }
                    ?: parsed.title.takeUnless { it.isBlank() || SmbFilenameParser.isSeasonOnlyLabel(it) }
                    ?: "Unknown Series"
                val effectiveYear = showNfo?.year ?: parsed.year
                val effectiveIds = (showNfo?.externalIds ?: SmbExternalIds()).mergeMissing(parsed.externalIds)
                val seriesKey = buildSeriesGroupKey(effectiveIds, effectiveTitle, effectiveYear)
                val showArt = (directoryArtCache[showDir] ?: LocalArt()).mergeMissing(directoryArtCache[parentDir] ?: LocalArt())

                val seasonPosters = linkedMapOf<Int, String>()
                directorySeasonPostersCache[showDir]?.let { seasonPosters.putAll(it) }
                if (parentDir != showDir) {
                    directorySeasonPostersCache[parentDir]?.forEach { (s, path) ->
                        seasonPosters.putIfAbsent(s, path)
                    }
                    val parentSeasonNum = SmbFilenameParser.parseSeasonFolderNumber(parentDir.substringAfterLast('/'))
                    val parentDirPoster = directoryArtCache[parentDir]?.poster
                    if (parentSeasonNum != null && parentDirPoster != null) {
                        seasonPosters.putIfAbsent(parentSeasonNum, parentDirPoster)
                    }
                }

                val acc = seriesBuckets.getOrPut(seriesKey) {
                    SeriesAccumulator(
                        id = stableItemId("s", library.id, seriesKey),
                        parsedTitle = effectiveTitle,
                        parsedYear = effectiveYear,
                        externalIds = effectiveIds,
                        nfo = showNfo,
                        nfoPath = showNfoEntry?.path,
                        art = showArt,
                    )
                }
                acc.externalIds = acc.externalIds.mergeMissing(effectiveIds)
                if ((acc.nfo == null || !acc.nfo!!.hasRichMetadata) && showNfo != null && (acc.nfo == null || showNfo.hasRichMetadata)) {
                    acc.nfo = showNfo
                    acc.nfoPath = showNfoEntry.path
                }
                acc.art = acc.art.mergeMissing(showArt)
                seasonPosters.forEach { (s, path) -> acc.seasonPosters.putIfAbsent(s, path) }

                val epSeason = nfoEpisode?.season ?: parsed.season ?: 0
                val epNum = nfoEpisode?.episode ?: parsed.episode ?: 0
                val epEnd = listOfNotNull(nfoEpisode?.endEpisode, parsed.endEpisode).maxOrNull()
                val epHasRichNfo = fileNfoMeta?.hasRichMetadata == true
                val epTitle = fileNfoMeta?.title?.takeIf { it.isNotBlank() } ?: parsed.episodeTitle
                val epOverview = fileNfoMeta?.overview
                val epAirDate = fileNfoMeta?.releaseDate ?: parsed.airDate
                val epThumbUrl = fileNfoMeta?.posterUrl
                val epLocalThumb = video.fileArt.episodeThumb
                val epRuntime = fileNfoMeta?.runtimeMinutes
                val epRating = fileNfoMeta?.rating
                val epKey = epSeason to epNum
                val epAcc = acc.episodes.getOrPut(epKey) {
                    EpisodeAccumulator(
                        season = epSeason,
                        episode = epNum,
                        endEpisode = epEnd,
                        title = epTitle,
                        overview = epOverview,
                        airDate = epAirDate,
                        thumbnailUrl = epThumbUrl,
                        localThumbnailPath = epLocalThumb,
                        runtimeMinutes = epRuntime,
                        rating = epRating,
                        nfoPath = fileNfoEntry?.path,
                        hasLocalNfo = epHasRichNfo,
                    )
                }
                if (epEnd != null && (epAcc.endEpisode == null || epEnd > epAcc.endEpisode!!)) {
                    epAcc.endEpisode = epEnd
                }
                // Fill missing episode metadata & local thumbnail across multi-version episode files; prefer rich .nfo over filename guess.
                if (epHasRichNfo && !epAcc.hasLocalNfo) {
                    if (!epTitle.isNullOrBlank()) epAcc.title = epTitle
                    if (!epOverview.isNullOrBlank()) epAcc.overview = epOverview
                    if (!epAirDate.isNullOrBlank()) epAcc.airDate = epAirDate
                    if (!epThumbUrl.isNullOrBlank()) epAcc.thumbnailUrl = epThumbUrl
                    if (epRuntime != null) epAcc.runtimeMinutes = epRuntime
                    if (epRating != null) epAcc.rating = epRating
                    epAcc.nfoPath = fileNfoEntry.path
                    epAcc.hasLocalNfo = true
                } else {
                    if (epAcc.title.isNullOrBlank() && !epTitle.isNullOrBlank()) epAcc.title = epTitle
                    if (epAcc.overview.isNullOrBlank() && !epOverview.isNullOrBlank()) epAcc.overview = epOverview
                    if (epAcc.airDate.isNullOrBlank() && !epAirDate.isNullOrBlank()) epAcc.airDate = epAirDate
                    if (epAcc.thumbnailUrl.isNullOrBlank() && !epThumbUrl.isNullOrBlank()) epAcc.thumbnailUrl = epThumbUrl
                    if (epAcc.runtimeMinutes == null && epRuntime != null) epAcc.runtimeMinutes = epRuntime
                    if (epAcc.rating == null && epRating != null) epAcc.rating = epRating
                    if (epAcc.nfoPath == null && fileNfoEntry?.path != null) epAcc.nfoPath = fileNfoEntry.path
                }
                if (epAcc.localThumbnailPath == null && epLocalThumb != null) {
                    epAcc.localThumbnailPath = epLocalThumb
                }
                if (epAcc.files.none { it.relativePath.equals(mediaFile.relativePath, ignoreCase = true) }) {
                    epAcc.files += mediaFile
                }
            } else {
                val isDedicatedFolder = parentDir in dedicatedMovieDirs
                val movieNfoEntry = video.fileNfo ?: if (isDedicatedFolder) {
                    directoryNfoCache["movie:$parentDir"] ?: directoryNfoCache["single:$parentDir"]
                } else {
                    null
                }
                val movieNfo = movieNfoEntry?.nfo
                val effectiveTitle = movieNfo?.title?.takeUnless(SmbFilenameParser::isSeasonOnlyLabel)
                    ?: parsed.title.takeUnless { it.isBlank() || SmbFilenameParser.isSeasonOnlyLabel(it) }
                    ?: library.name.takeUnless { SmbFilenameParser.isGenericLibraryDir(it) || SmbFilenameParser.isSeasonOnlyLabel(it) }
                    ?: "Unknown"
                val effectiveYear = movieNfo?.year ?: parsed.year
                val effectiveIds = (movieNfo?.externalIds ?: SmbExternalIds()).mergeMissing(parsed.externalIds)
                val movieKey = buildMovieGroupKey(effectiveIds, effectiveTitle, effectiveYear)
                val dirArt = if (isDedicatedFolder) directoryArtCache[parentDir] ?: LocalArt() else LocalArt()
                val art = video.fileArt.mergeMissing(dirArt)

                val acc = movieBuckets.getOrPut(movieKey) {
                    MovieAccumulator(
                        id = stableItemId("m", library.id, movieKey),
                        parsedTitle = effectiveTitle,
                        parsedYear = effectiveYear,
                        externalIds = effectiveIds,
                        nfo = movieNfo,
                        nfoPath = movieNfoEntry?.path,
                        art = art,
                    )
                }
                acc.externalIds = acc.externalIds.mergeMissing(effectiveIds)
                if ((acc.nfo == null || !acc.nfo!!.hasRichMetadata) && movieNfo != null && (acc.nfo == null || movieNfo.hasRichMetadata)) {
                    acc.nfo = movieNfo
                    acc.nfoPath = movieNfoEntry.path
                }
                acc.art = acc.art.mergeMissing(art)
                if (acc.files.none { it.relativePath.equals(mediaFile.relativePath, ignoreCase = true) }) {
                    acc.files += mediaFile
                }
            }
        }

        return BuiltMediaBuckets(
            movies = movieBuckets,
            series = mergeSeriesBuckets(seriesBuckets.values),
        )
    }

    private data class EnrichTask(
        val isMovie: Boolean,
        val index: Int,
    )

    private data class ScannedVideo(
        val entry: SmbFileEntry,
        val dirPath: String,
        val relativeToLibrary: String,
        val subtitles: List<SmbSubtitleFile>,
        val fileNfo: NfoWithPath?,
        val fileArt: LocalArt = LocalArt(),
    )

    internal data class LocalArt(
        val poster: String? = null,
        val backdrop: String? = null,
        val logo: String? = null,
        val episodeThumb: String? = null,
    ) {
        fun mergeMissing(other: LocalArt): LocalArt = LocalArt(
            poster = poster ?: other.poster,
            backdrop = backdrop ?: other.backdrop,
            logo = logo ?: other.logo,
            episodeThumb = episodeThumb ?: other.episodeThumb,
        )
    }

    private fun mergeSeriesBuckets(buckets: Collection<SeriesAccumulator>): List<SeriesAccumulator> {
        if (buckets.size <= 1) return buckets.toList()
        val merged = ArrayList<SeriesAccumulator>(buckets.size)
        val seasonsByIdx = ArrayList<MutableSet<Int>>(buckets.size)
        val byTmdb = HashMap<Long, MutableList<Int>>()
        val byTvdb = HashMap<Long, MutableList<Int>>()
        val byImdb = HashMap<String, MutableList<Int>>()
        val byTitle = HashMap<String, MutableList<Int>>()

        fun indexBucket(idx: Int, acc: SeriesAccumulator) {
            acc.externalIds.tmdb?.let { id ->
                val list = byTmdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            acc.externalIds.tvdb?.let { id ->
                val list = byTvdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            acc.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                val list = byImdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            val normTitle = SmbFilenameParser.normalizeSeriesTitleKey(acc.nfo?.title ?: acc.parsedTitle)
            if (normTitle.isNotEmpty()) {
                val list = byTitle.getOrPut(normTitle) { mutableListOf() }
                if (idx !in list) list += idx
            }
        }

        for (incoming in buckets) {
            val incSeasons = incoming.episodes.keys.mapTo(mutableSetOf()) { it.first }
            val incTitle = incoming.nfo?.title ?: incoming.parsedTitle
            val incYear = incoming.nfo?.year ?: incoming.parsedYear
            val incNormTitle = SmbFilenameParser.normalizeSeriesTitleKey(incTitle)

            var matchIdx = Int.MAX_VALUE
            fun consider(candidates: List<Int>?) {
                if (candidates == null) return
                for (idx in candidates) {
                    if (idx >= matchIdx) continue
                    val target = merged[idx]
                    if (smbSeriesCanMerge(
                            aIds = target.externalIds,
                            aTitle = target.nfo?.title ?: target.parsedTitle,
                            aYear = target.nfo?.year ?: target.parsedYear,
                            aSeasons = seasonsByIdx[idx],
                            bIds = incoming.externalIds,
                            bTitle = incTitle,
                            bYear = incYear,
                            bSeasons = incSeasons,
                        )
                    ) {
                        matchIdx = idx
                    }
                }
            }
            incoming.externalIds.tmdb?.let { consider(byTmdb[it]) }
            incoming.externalIds.tvdb?.let { consider(byTvdb[it]) }
            incoming.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[it]) }
            if (incNormTitle.isNotEmpty()) consider(byTitle[incNormTitle])

            if (matchIdx == Int.MAX_VALUE) {
                val newIdx = merged.size
                merged += incoming
                seasonsByIdx += incSeasons
                indexBucket(newIdx, incoming)
            } else {
                val existing = merged[matchIdx]
                existing.parsedYear = listOfNotNull(existing.parsedYear, incoming.parsedYear).minOrNull()
                existing.externalIds = existing.externalIds.mergeMissing(incoming.externalIds)
                if ((existing.nfo == null || !existing.nfo!!.hasRichMetadata) && incoming.nfo != null && (existing.nfo == null || incoming.nfo!!.hasRichMetadata)) {
                    existing.nfo = incoming.nfo
                    existing.nfoPath = incoming.nfoPath
                }
                existing.art = existing.art.mergeMissing(incoming.art)
                incoming.seasonPosters.forEach { (s, path) -> existing.seasonPosters.putIfAbsent(s, path) }
                seasonsByIdx[matchIdx].addAll(incSeasons)
                for ((epKey, incEp) in incoming.episodes) {
                    val targetEp = existing.episodes[epKey]
                    if (targetEp == null) {
                        existing.episodes[epKey] = incEp
                    } else {
                        if (incEp.endEpisode != null && (targetEp.endEpisode == null || incEp.endEpisode!! > targetEp.endEpisode!!)) {
                            targetEp.endEpisode = incEp.endEpisode
                        }
                        if (incEp.hasLocalNfo && !targetEp.hasLocalNfo) {
                            if (!incEp.title.isNullOrBlank()) targetEp.title = incEp.title
                            if (!incEp.overview.isNullOrBlank()) targetEp.overview = incEp.overview
                            if (!incEp.airDate.isNullOrBlank()) targetEp.airDate = incEp.airDate
                            if (!incEp.thumbnailUrl.isNullOrBlank()) targetEp.thumbnailUrl = incEp.thumbnailUrl
                            if (incEp.runtimeMinutes != null) targetEp.runtimeMinutes = incEp.runtimeMinutes
                            if (incEp.rating != null) targetEp.rating = incEp.rating
                            if (incEp.nfoPath != null) targetEp.nfoPath = incEp.nfoPath
                            targetEp.hasLocalNfo = true
                        } else {
                            if (targetEp.title.isNullOrBlank()) targetEp.title = incEp.title
                            if (targetEp.overview.isNullOrBlank()) targetEp.overview = incEp.overview
                            if (targetEp.airDate.isNullOrBlank()) targetEp.airDate = incEp.airDate
                            if (targetEp.thumbnailUrl.isNullOrBlank()) targetEp.thumbnailUrl = incEp.thumbnailUrl
                            if (targetEp.runtimeMinutes == null) targetEp.runtimeMinutes = incEp.runtimeMinutes
                            if (targetEp.rating == null) targetEp.rating = incEp.rating
                            if (targetEp.nfoPath == null) targetEp.nfoPath = incEp.nfoPath
                        }
                        if (targetEp.localThumbnailPath == null) targetEp.localThumbnailPath = incEp.localThumbnailPath
                        for (file in incEp.files) {
                            if (targetEp.files.none { it.relativePath.equals(file.relativePath, ignoreCase = true) }) {
                                targetEp.files += file
                            }
                        }
                    }
                }
                indexBucket(matchIdx, existing)
            }
        }
        return merged
    }

    private class MovieAccumulator(
        val id: String,
        val parsedTitle: String,
        val parsedYear: Int?,
        var externalIds: SmbExternalIds,
        var nfo: ParsedNfoMetadata?,
        var nfoPath: String? = null,
        var art: LocalArt,
        val files: MutableList<SmbMediaFile> = mutableListOf(),
    )

    private class SeriesAccumulator(
        val id: String,
        val parsedTitle: String,
        var parsedYear: Int?,
        var externalIds: SmbExternalIds,
        var nfo: ParsedNfoMetadata?,
        var nfoPath: String? = null,
        var art: LocalArt,
        val seasonPosters: MutableMap<Int, String> = linkedMapOf(),
        val episodes: MutableMap<Pair<Int, Int>, EpisodeAccumulator> = linkedMapOf(),
    )

    private class EpisodeAccumulator(
        val season: Int,
        val episode: Int,
        var endEpisode: Int?,
        var title: String?,
        var overview: String?,
        var airDate: String?,
        var thumbnailUrl: String? = null,
        var localThumbnailPath: String? = null,
        var runtimeMinutes: Int?,
        var rating: Double?,
        var nfoPath: String? = null,
        var hasLocalNfo: Boolean = false,
        val files: MutableList<SmbMediaFile> = mutableListOf(),
    )

    companion object {
        private const val MAX_SCAN_DEPTH = 8
        private const val WALK_CONCURRENCY = 2
        private const val PARTIAL_SAVE_EVERY_ITEMS = 25
        private const val PARTIAL_SAVE_MIN_INTERVAL_MS = 10_000L
        private const val CONSTRAINED_PARTIAL_SAVE_EVERY_ITEMS = 50
        private const val CONSTRAINED_PARTIAL_SAVE_MIN_INTERVAL_MS = 20_000L
        private const val MAX_NFO_CACHE_ENTRIES = 5_000
        private const val CONSTRAINED_MAX_NFO_CACHE_ENTRIES = 1_500
        private const val MAX_CACHED_OVERVIEW_CHARS = 2_000

        internal fun maxNfoCacheEntries(): Int =
            if (AppMemoryPressure.isConstrainedHeap()) CONSTRAINED_MAX_NFO_CACHE_ENTRIES else MAX_NFO_CACHE_ENTRIES

        internal fun partialSaveEveryItems(): Int =
            if (AppMemoryPressure.isConstrainedHeap()) CONSTRAINED_PARTIAL_SAVE_EVERY_ITEMS else PARTIAL_SAVE_EVERY_ITEMS

        internal fun partialSaveMinIntervalMs(): Long =
            if (AppMemoryPressure.isConstrainedHeap()) CONSTRAINED_PARTIAL_SAVE_MIN_INTERVAL_MS else PARTIAL_SAVE_MIN_INTERVAL_MS

        internal fun enrichWorkerCount(): Int = when {
            AppMemoryPressure.isConstrainedHeap() -> 2
            Build.VERSION.SDK_INT in 1..28 -> 3
            else -> 4
        }
        internal const val TMDB_NEGATIVE_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "tbn")
        private val SEASON_POSTER_STEM_REGEX = Regex("""^season[\s._-]*0*(\d{1,3})(?:-(poster))?$""")
        private val IMAGE_FILE_PRIORITY_ORDER = compareBy<SmbFileEntry>(
            { imageExtensionRank(it.name) },
            { it.name.lowercase() },
        )

        private fun imageExtensionRank(fileName: String): Int = when (fileName.substringAfterLast('.', "").lowercase()) {
            "png" -> 0
            "jpg" -> 1
            "jpeg" -> 2
            "webp" -> 3
            "tbn" -> 4
            else -> 5
        }

        internal fun hasSubstantialLocalMetadata(metadata: SmbRichMetadata): Boolean =
            metadata.hasLocalNfo &&
                !metadata.title.isNullOrBlank() &&
                (!metadata.overview.isNullOrBlank() ||
                    metadata.genres.isNotEmpty() ||
                    metadata.rating != null ||
                    metadata.cast.isNotEmpty())

        internal fun hasSufficientLocalOrNfoPoster(
            metadata: SmbRichMetadata,
            localPosterPath: String?,
            preferLocalArtwork: Boolean = true,
        ): Boolean =
            (preferLocalArtwork && !localPosterPath.isNullOrBlank()) || !metadata.posterUrl.isNullOrBlank()

        internal val MEDIA_FILE_ORDER = compareByDescending<SmbMediaFile> { resolutionRank(it.resolution) }
            .thenByDescending { it.sizeBytes }
            .thenBy { it.fileName.lowercase() }

        private fun resolutionRank(resolution: String?): Int = when (resolution) {
            "4K" -> 4
            "1080p" -> 3
            "720p" -> 2
            "480p" -> 1
            else -> 0
        }

        internal fun stableItemId(prefix: String, libraryId: String, key: String): String {
            val hash = fnv1a64("$libraryId|$key")
            return "$prefix-${hash.toULong().toString(16)}"
        }

        private fun fnv1a64(input: String): Long {
            var hash = -0x340d631b7bdddcdbL
            for (byte in input.encodeToByteArray()) {
                hash = hash xor (byte.toLong() and 0xffL)
                hash *= 0x100000001b3L
            }
            return hash
        }

        internal fun mergeEnrichedSeries(
            series: List<SmbIndexedSeries>,
            preferLocal: Boolean = true,
        ): List<SmbIndexedSeries> {
            if (series.size <= 1) return series
            val merged = ArrayList<SmbIndexedSeries>(series.size)
            val seasonsByIdx = ArrayList<MutableSet<Int>>(series.size)
            val titlesByIdx = ArrayList<List<String>>(series.size)
            val byTmdb = HashMap<Long, MutableList<Int>>()
            val byTvdb = HashMap<Long, MutableList<Int>>()
            val byImdb = HashMap<String, MutableList<Int>>()
            val byTitle = HashMap<String, MutableList<Int>>()

            fun seriesTitles(item: SmbIndexedSeries): List<String> =
                listOfNotNull(item.displayTitle, item.parsedTitle, item.metadata.originalTitle).distinct()

            fun indexSeries(idx: Int, item: SmbIndexedSeries, titles: List<String>) {
                item.externalIds.tmdb?.let { id ->
                    val list = byTmdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                item.externalIds.tvdb?.let { id ->
                    val list = byTvdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                item.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                    val list = byImdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                for (t in titles) {
                    val norm = SmbFilenameParser.normalizeSeriesTitleKey(t)
                    if (norm.isNotEmpty()) {
                        val list = byTitle.getOrPut(norm) { mutableListOf() }
                        if (idx !in list) list += idx
                    }
                }
            }

            for (incoming in series) {
                val incSeasons = incoming.episodes.mapTo(mutableSetOf()) { it.season }
                val incomingTitles = seriesTitles(incoming)

                var matchIndex = Int.MAX_VALUE
                fun consider(candidates: List<Int>?) {
                    if (candidates == null) return
                    for (idx in candidates) {
                        if (idx >= matchIndex) continue
                        val existing = merged[idx]
                        val exSeasons = seasonsByIdx[idx]
                        val existingTitles = titlesByIdx[idx]
                        val canMerge = existingTitles.any { exTitle ->
                            incomingTitles.any { incTitle ->
                                smbSeriesCanMerge(
                                    aIds = existing.externalIds,
                                    aTitle = exTitle,
                                    aYear = existing.displayYear,
                                    aSeasons = exSeasons,
                                    bIds = incoming.externalIds,
                                    bTitle = incTitle,
                                    bYear = incoming.displayYear,
                                    bSeasons = incSeasons,
                                )
                            }
                        }
                        if (canMerge) {
                            matchIndex = idx
                        }
                    }
                }

                incoming.externalIds.tmdb?.let { consider(byTmdb[it]) }
                incoming.externalIds.tvdb?.let { consider(byTvdb[it]) }
                incoming.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[it]) }
                for (t in incomingTitles) {
                    val norm = SmbFilenameParser.normalizeSeriesTitleKey(t)
                    if (norm.isNotEmpty()) consider(byTitle[norm])
                }

                if (matchIndex == Int.MAX_VALUE) {
                    val newIdx = merged.size
                    merged += incoming
                    seasonsByIdx += incSeasons
                    titlesByIdx += incomingTitles
                    indexSeries(newIdx, incoming, incomingTitles)
                } else {
                    val combined = combineIndexedSeries(merged[matchIndex], incoming, preferLocal = preferLocal)
                    val combinedTitles = seriesTitles(combined)
                    merged[matchIndex] = combined
                    seasonsByIdx[matchIndex].addAll(incSeasons)
                    titlesByIdx[matchIndex] = combinedTitles
                    indexSeries(matchIndex, combined, combinedTitles)
                }
            }
            return merged
        }

        internal fun combineIndexedSeries(
            first: SmbIndexedSeries,
            second: SmbIndexedSeries,
            preferLocal: Boolean = true,
        ): SmbIndexedSeries {
            val preferSecond = when {
                preferLocal && !first.metadata.hasLocalNfo && second.metadata.hasLocalNfo -> true
                preferLocal && first.metadata.hasLocalNfo && !second.metadata.hasLocalNfo -> false
                !first.metadata.tmdbEnriched && second.metadata.tmdbEnriched -> true
                first.metadata.tmdbEnriched == second.metadata.tmdbEnriched && second.episodes.size > first.episodes.size -> true
                else -> false
            }
            val primary = if (preferSecond) second else first
            val secondary = if (preferSecond) first else second
            val primaryId = first.id

            val epMap = linkedMapOf<Pair<Int, Int>, SmbIndexedEpisode>()
            fun absorbEpisode(ep: SmbIndexedEpisode) {
                val key = ep.season to ep.episode
                val current = epMap[key]
                if (current == null) {
                    epMap[key] = ep.copy(id = "${primaryId}:s${ep.season}e${ep.episode}", seriesId = primaryId)
                } else {
                    val combinedFiles = (current.files + ep.files)
                        .distinctBy { normalizeSmbRelativePath(it.relativePath).lowercase() }
                        .sortedWith(MEDIA_FILE_ORDER)
                    val endEp = listOfNotNull(current.endEpisode, ep.endEpisode).maxOrNull()
                    val epPrimary = if (preferLocal && ep.hasLocalNfo && !current.hasLocalNfo) ep else current
                    val epSecondary = if (epPrimary === ep) current else ep
                    epMap[key] = epPrimary.copy(
                        id = "${primaryId}:s${ep.season}e${ep.episode}",
                        seriesId = primaryId,
                        endEpisode = endEp,
                        title = epPrimary.title?.takeIf { it.isNotBlank() } ?: epSecondary.title,
                        overview = epPrimary.overview?.takeIf { it.isNotBlank() } ?: epSecondary.overview,
                        airDate = epPrimary.airDate?.takeIf { it.isNotBlank() } ?: epSecondary.airDate,
                        thumbnailUrl = epPrimary.thumbnailUrl?.takeIf { it.isNotBlank() } ?: epSecondary.thumbnailUrl,
                        localThumbnailPath = epPrimary.localThumbnailPath ?: epSecondary.localThumbnailPath,
                        runtimeMinutes = epPrimary.runtimeMinutes ?: epSecondary.runtimeMinutes,
                        rating = epPrimary.rating ?: epSecondary.rating,
                        nfoPath = epPrimary.nfoPath ?: epSecondary.nfoPath,
                        hasLocalNfo = epPrimary.hasLocalNfo || epSecondary.hasLocalNfo,
                        files = combinedFiles,
                    )
                }
            }
            primary.episodes.forEach(::absorbEpisode)
            secondary.episodes.forEach(::absorbEpisode)

            val firstSeasons = first.episodes.mapTo(mutableSetOf()) { it.season }
            val secondSeasons = second.episodes.mapTo(mutableSetOf()) { it.season }
            val combinedEnrichedSeasons = buildSet {
                for (s in firstSeasons + secondSeasons) {
                    val okFirst = s !in firstSeasons || s in first.enrichedSeasons
                    val okSecond = s !in secondSeasons || s in second.enrichedSeasons
                    if (okFirst && okSecond) add(s)
                }
            }

            return primary.copy(
                id = primaryId,
                parsedYear = listOfNotNull(first.parsedYear, second.parsedYear).minOrNull(),
                externalIds = primary.externalIds.mergeMissing(secondary.externalIds),
                metadata = primary.metadata.mergeMissingMetadata(secondary.metadata, preferLocal = preferLocal),
                episodes = epMap.values.sortedWith(compareBy<SmbIndexedEpisode> { it.season }.thenBy { it.episode }),
                enrichedSeasons = combinedEnrichedSeasons,
                localPosterPath = primary.localPosterPath ?: secondary.localPosterPath,
                localBackdropPath = primary.localBackdropPath ?: secondary.localBackdropPath,
                localLogoPath = primary.localLogoPath ?: secondary.localLogoPath,
                localSeasonPosterPaths = secondary.localSeasonPosterPaths + primary.localSeasonPosterPaths,
                nfoPath = primary.nfoPath ?: secondary.nfoPath,
            )
        }

        internal fun mergeEnrichedMovies(
            movies: List<SmbIndexedMovie>,
            preferLocal: Boolean = true,
        ): List<SmbIndexedMovie> {
            if (movies.size <= 1) return movies
            val merged = ArrayList<SmbIndexedMovie>(movies.size)
            val byTmdb = HashMap<Long, MutableList<Int>>()
            val byImdb = HashMap<String, MutableList<Int>>()

            fun indexMovie(idx: Int, movie: SmbIndexedMovie) {
                movie.externalIds.tmdb?.let { id ->
                    val list = byTmdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                movie.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                    val list = byImdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
            }

            for (incoming in movies) {
                var matchIndex = Int.MAX_VALUE
                fun consider(candidates: List<Int>?) {
                    if (candidates == null) return
                    for (idx in candidates) {
                        if (idx >= matchIndex) continue
                        val existing = merged[idx]
                        val conflict = (existing.externalIds.tmdb != null && incoming.externalIds.tmdb != null && existing.externalIds.tmdb != incoming.externalIds.tmdb) ||
                            (existing.externalIds.imdb != null && incoming.externalIds.imdb != null && !existing.externalIds.imdb.equals(incoming.externalIds.imdb, ignoreCase = true))
                        if (!conflict && (
                                (existing.externalIds.tmdb != null && existing.externalIds.tmdb == incoming.externalIds.tmdb) ||
                                    (existing.externalIds.imdb != null && existing.externalIds.imdb.equals(incoming.externalIds.imdb, ignoreCase = true))
                                )
                        ) {
                            matchIndex = idx
                        }
                    }
                }
                incoming.externalIds.tmdb?.let { consider(byTmdb[it]) }
                incoming.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[it]) }

                if (matchIndex == Int.MAX_VALUE) {
                    val newIdx = merged.size
                    merged += incoming
                    indexMovie(newIdx, incoming)
                } else {
                    val existing = merged[matchIndex]
                    val preferIncoming = when {
                        preferLocal && !existing.metadata.hasLocalNfo && incoming.metadata.hasLocalNfo -> true
                        preferLocal && existing.metadata.hasLocalNfo && !incoming.metadata.hasLocalNfo -> false
                        else -> !existing.metadata.tmdbEnriched && incoming.metadata.tmdbEnriched
                    }
                    val primary = if (preferIncoming) incoming else existing
                    val secondary = if (preferIncoming) existing else incoming
                    val combinedFiles = (existing.files + incoming.files)
                        .distinctBy { normalizeSmbRelativePath(it.relativePath).lowercase() }
                        .sortedWith(MEDIA_FILE_ORDER)
                    val combined = primary.copy(
                        id = existing.id,
                        parsedYear = listOfNotNull(existing.parsedYear, incoming.parsedYear).minOrNull(),
                        externalIds = primary.externalIds.mergeMissing(secondary.externalIds),
                        metadata = primary.metadata.mergeMissingMetadata(secondary.metadata, preferLocal = preferLocal),
                        files = combinedFiles,
                        localPosterPath = primary.localPosterPath ?: secondary.localPosterPath,
                        localBackdropPath = primary.localBackdropPath ?: secondary.localBackdropPath,
                        localLogoPath = primary.localLogoPath ?: secondary.localLogoPath,
                        nfoPath = primary.nfoPath ?: secondary.nfoPath,
                    )
                    merged[matchIndex] = combined
                    indexMovie(matchIndex, combined)
                }
            }
            return merged
        }

        private fun SmbRichMetadata.mergeMissingMetadata(
            other: SmbRichMetadata,
            preferLocal: Boolean = true,
        ): SmbRichMetadata {
            val combinedHasLocal = hasLocalNfo || other.hasLocalNfo
            val combinedTmdb = tmdbEnriched || other.tmdbEnriched
            val combinedSource = when {
                !preferLocal && combinedTmdb -> SmbMetadataSource.TMDB
                combinedHasLocal && combinedTmdb -> SmbMetadataSource.LOCAL_TMDB
                combinedHasLocal -> SmbMetadataSource.LOCAL
                combinedTmdb -> SmbMetadataSource.TMDB
                else -> SmbMetadataSource.FILENAME
            }
            return copy(
                title = title?.takeIf { it.isNotBlank() } ?: other.title,
                originalTitle = originalTitle?.takeIf { it.isNotBlank() } ?: other.originalTitle,
                year = year ?: other.year,
                releaseDate = releaseDate?.takeIf { it.isNotBlank() } ?: other.releaseDate,
                endYear = endYear ?: other.endYear,
                status = status?.takeIf { it.isNotBlank() } ?: other.status,
                overview = overview?.takeIf { it.isNotBlank() } ?: other.overview,
                rating = rating ?: other.rating,
                ageRating = ageRating?.takeIf { it.isNotBlank() } ?: other.ageRating,
                runtimeMinutes = runtimeMinutes ?: other.runtimeMinutes,
                genres = genres.ifEmpty { other.genres },
                directors = directors.ifEmpty { other.directors },
                writers = writers.ifEmpty { other.writers },
                cast = cast.ifEmpty { other.cast },
                country = country?.takeIf { it.isNotBlank() } ?: other.country,
                language = language?.takeIf { it.isNotBlank() } ?: other.language,
                studios = studios.ifEmpty { other.studios },
                posterUrl = posterUrl ?: other.posterUrl,
                backdropUrl = backdropUrl ?: other.backdropUrl,
                logoUrl = logoUrl ?: other.logoUrl,
                tmdbEnriched = combinedTmdb,
                tmdbLastAttemptEpochMs = if (combinedTmdb) null else (tmdbLastAttemptEpochMs ?: other.tmdbLastAttemptEpochMs),
                hasLocalNfo = combinedHasLocal,
                metadataSource = combinedSource,
            )
        }
    }
}
