package com.nuvio.tv.data.mediaserver.smb

import android.util.Log
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.data.mediaserver.ServerCandidate
import com.nuvio.tv.data.mediaserver.ServerCapability
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerEpisode
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerFileDetailEntry
import com.nuvio.tv.data.mediaserver.ServerIndexEntry
import com.nuvio.tv.data.mediaserver.ServerItemDetails
import com.nuvio.tv.data.mediaserver.ServerItemFileDetails
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerPage
import com.nuvio.tv.data.mediaserver.ServerPlayMethod
import com.nuvio.tv.data.mediaserver.ServerPlaybackEvent
import com.nuvio.tv.data.mediaserver.ServerPlaybackEventType
import com.nuvio.tv.data.mediaserver.ServerPlaybackRequest
import com.nuvio.tv.data.mediaserver.ServerPlaybackSession
import com.nuvio.tv.data.mediaserver.ServerPlaybackTarget
import com.nuvio.tv.data.mediaserver.ServerProvider
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerSession
import com.nuvio.tv.data.mediaserver.ServerSignIn
import com.nuvio.tv.data.mediaserver.ServerTitle
import com.nuvio.tv.data.mediaserver.ServerTitleQuery
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.MetadataSource
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.librarySyncIdentity
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class SmbProvider internal constructor(
    private val transportProvider: () -> SmbTransport = { SmbPlatformBackend.transport },
    private val discoveryProvider: () -> SmbNetworkDiscovery = { SmbPlatformBackend.discovery },
    private val enricher: SmbMetadataEnricher = SmbMetadataEnricher(),
    private val indexStorageRead: (String) -> String? = DEFAULT_INDEX_READ,
    private val indexStorageWrite: (String, String?) -> Unit = DEFAULT_INDEX_WRITE,
    private val indexStorageClear: () -> Unit = SmbIndexStorage::clearAll,
    private val indexStorageClearCache: () -> Unit = SmbIndexStorage::clearCacheFiles,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val metadataSettingsProvider: () -> LocalMetadataSettings = { LocalMetadataConfigHolder.current() },
) : ServerProvider {
    @Volatile
    private var repository: ServerRepository? = null

    fun attachRepository(repo: ServerRepository) {
        repository = repo
        sharedOrNull = this
    }

    internal fun sessionFor(connectionId: String): ServerSession? = repository?.session(connectionId)

    private val useStreamingIndexRead: Boolean = indexStorageRead === DEFAULT_INDEX_READ
    private val useStreamingIndexWrite: Boolean = indexStorageWrite === DEFAULT_INDEX_WRITE

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val transportLazy = lazy { transportProvider() }
    private val transport: SmbTransport
        get() = transportLazy.value
    private val indexer by lazy {
        SmbIndexer(
            transport = transport,
            enricher = enricher,
            nowMs = nowMs,
            metadataSettingsProvider = metadataSettingsProvider,
        )
    }

    private val lock = Any()
    private val connectionMutexes = mutableMapOf<String, Mutex>()
    private val connectionLoadLocks = mutableMapOf<String, Any>()
    private val connectionGenerations = mutableMapOf<String, Long>()
    private val connectionAuthFingerprints = mutableMapOf<String, String>()
    private val memoryIndexes = LinkedHashMap<String, SmbConnectionIndex>(4, 0.75f, true)
    private val softMemoryIndexes = mutableMapOf<String, SoftReference<SmbConnectionIndex>>()
    private val activeScanJobs = mutableMapOf<String, MutableSet<Job>>()
    private val playbackTokens = mutableMapOf<String, Pair<String, List<String>>>()
    private val localArtUrls = linkedMapOf<String, Pair<String, String>>()
    private val exclusionLists = mutableMapOf<String, SmbExclusionList>()

    private val _progress = MutableStateFlow<Map<String, SmbIndexProgress>>(emptyMap())
    val progress: StateFlow<Map<String, SmbIndexProgress>> = _progress.asStateFlow()

    private val _summaries = MutableStateFlow<Map<String, SmbIndexSummary>>(emptyMap())
    val summaries: StateFlow<Map<String, SmbIndexSummary>> = _summaries.asStateFlow()

    private val _indexFailures = MutableStateFlow<Map<String, ServerFailure>>(emptyMap())
    val indexFailures: StateFlow<Map<String, ServerFailure>> = _indexFailures.asStateFlow()

    override val id: String = ID
    override val displayName: String = "SMB"
    override val capabilities: Set<ServerCapability> = setOf(
        ServerCapability.SEARCH,
        ServerCapability.EXTERNAL_ID_LOOKUP,
    )
    override val minimumVersion: String = "SMB 2.0"
    override val syncsSignIn: Boolean = false
    override val supportsManualAdd: Boolean = true
    override val preservesLibrarySelectionOnReconnect: Boolean = false

    private fun logW(message: String, error: Throwable? = null) {
        runCatching {
            if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
        }
    }

    override fun updateLibrarySelection(
        libraries: List<ServerLibrary>,
        libraryId: String,
        selected: Boolean,
    ): List<ServerLibrary> {
        val targetPath = normalizeSmbRelativePath(libraryId)
        val targetLib = libraries.firstOrNull { normalizeSmbRelativePath(it.id).equals(targetPath, ignoreCase = true) }
        val targetIsIndexed = targetLib?.browseOnly != true
        return libraries.map { library ->
            val currentPath = normalizeSmbRelativePath(library.id)
            when {
                currentPath.equals(targetPath, ignoreCase = true) -> library.copy(selected = selected)
                // Only de-overlap two indexed folders; browse-only folders can coexist inside or beside indexed folders.
                selected && targetIsIndexed && !library.browseOnly && smbPathsOverlap(currentPath, targetPath) ->
                    library.copy(selected = false)
                else -> library
            }
        }
    }

    override fun catalogVersion(connectionId: String): Long {
        _summaries.value[connectionId]?.indexedAtEpochMs?.let { return it }
        synchronized(lock) { getMemoryIndexLocked(connectionId)?.indexedAtEpochMs }?.let { if (it > 0L) return it }
        if (useStreamingIndexRead) {
            val sidecar = runCatching { SmbIndexStorage.readSummary(connectionId, json) }
                .getOrNull()
                ?.takeIf { it.version == SMB_INDEX_VERSION }
            if (sidecar != null) {
                val summary = sidecar.toSummary()
                _summaries.update { if (connectionId in it) it else it + (connectionId to summary) }
                return sidecar.indexedAtEpochMs
            }
        }
        return 0L
    }

    override suspend fun signIn(address: String, username: String, password: String): ServerSignIn =
        signIn(
            address = address,
            username = username,
            password = password,
            domain = "",
            guest = username.isBlank() && password.isBlank(),
            displayName = "",
            customFolders = emptyList(),
            autoAddToSaved = false,
        )

    internal suspend fun signIn(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
        displayName: String,
        customFolders: List<SmbFolderConfig>,
        autoAddToSaved: Boolean = false,
    ): ServerSignIn {
        requireSupported()
        val parsed = SmbLocation.parse(address)
        val effectiveUser = username.trim().ifEmpty { parsed.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else parsed.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { parsed.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
            customFolders = customFolders.map { folder ->
                folder.copy(path = normalizeSmbRelativePath(folder.path))
            }.distinctBy { it.path.lowercase() },
            autoAddToSaved = autoAddToSaved,
        )
        val check = transport.testConnection(parsed.location, credentials)
        val defaultName = check.serverName
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals(parsed.location.host, ignoreCase = true) }
            ?: parsed.location.defaultDisplayName
        val name = displayName.trim().ifEmpty { defaultName }
        return ServerSignIn(
            address = parsed.location.canonicalUrl,
            serverName = name,
            serverId = parsed.location.serverId,
            userId = credentials.remoteUserId,
            userName = credentials.displayUserName,
            token = credentials.encode(),
        )
    }

    internal suspend fun discoverShares(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
    ): Pair<SmbHostTarget, List<SmbDiscoveredShare>> {
        requireSupported()
        val hostTarget = SmbLocation.parseHostOnly(address) ?: run {
            val parsed = SmbLocation.parse(address)
            SmbHostTarget(
                host = parsed.location.host,
                port = parsed.location.port,
                embeddedDomain = parsed.embeddedDomain,
                embeddedUsername = parsed.embeddedUsername,
                embeddedPassword = parsed.embeddedPassword,
            )
        }
        val effectiveUser = username.trim().ifEmpty { hostTarget.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else hostTarget.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { hostTarget.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
        )
        val shares = transport.listShares(hostTarget.host, hostTarget.port, credentials)
        return hostTarget to shares
    }

    val supportsNetworkDiscovery: Boolean
        get() = discoveryProvider().isSupported

    internal fun discoverNetworkServers(timeoutMs: Long = 4_000L): Flow<List<DiscoveredSmbServer>> =
        discoveryProvider().discoverServers(timeoutMs)

    internal suspend fun discoverFolders(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
    ): Pair<SmbLocation, List<SmbFolderConfig>> {
        requireSupported()
        val parsed = SmbLocation.parse(address)
        val effectiveUser = username.trim().ifEmpty { parsed.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else parsed.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { parsed.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
        )
        val folders = autoDiscoverFolders(parsed.location, credentials)
        return parsed.location to folders
    }

    internal suspend fun listSubfolders(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
        relativePath: String,
    ): List<SmbFileEntry> {
        requireSupported()
        val parsed = SmbLocation.parse(address)
        val effectiveUser = username.trim().ifEmpty { parsed.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else parsed.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { parsed.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
        )
        return transport.listDirectory(parsed.location, credentials, normalizeSmbRelativePath(relativePath))
            .filter { it.isDirectory && !SmbFilenameParser.isIgnoredDirectory(it.name) }
            .sortedBy { it.name.lowercase() }
    }

    internal suspend fun listSubfolders(
        connectionId: String,
        relativePath: String,
    ): List<SmbFileEntry> {
        requireSupported()
        val session = repository?.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED, "SMB session unavailable")
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        return transport.listDirectory(location, credentials, normalizeSmbRelativePath(relativePath))
            .filter { it.isDirectory && !SmbFilenameParser.isIgnoredDirectory(it.name) }
            .sortedBy { it.name.lowercase() }
    }

    internal fun rewriteTokenWithLibraries(token: String, libraries: List<ServerLibrary>): String {
        val credentials = SmbCredentials.decode(token)
        val customFolders = libraries.map { library ->
            SmbFolderConfig(
                path = normalizeSmbRelativePath(library.id),
                name = library.name,
                kind = library.kind,
                selected = library.selected,
                browseOnly = library.browseOnly,
            )
        }.distinctBy { it.path.lowercase() }
        return credentials.copy(customFolders = customFolders).encode()
    }

    override suspend fun libraries(session: ServerSession): List<ServerLibrary> {
        requireSupported()
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        if (credentials.customFolders.isNotEmpty()) {
            val existingById = session.connection.libraries.associateBy {
                normalizeSmbRelativePath(it.id).lowercase()
            }
            val configured = credentials.customFolders.map { folder ->
                val normPath = normalizeSmbRelativePath(folder.path)
                ServerLibrary(
                    id = normPath,
                    name = folder.name.ifBlank {
                        folder.path.substringAfterLast('/').ifBlank { location.defaultLibraryName }
                    },
                    kind = folder.kind,
                    selected = folder.selected,
                    browseOnly = folder.browseOnly,
                )
            }
            val existingRoot = existingById[""]
            val effectiveRootSelected = if (existingRoot != null) {
                existingRoot.selected && !existingRoot.browseOnly
            } else {
                configured.firstOrNull { it.id.isEmpty() }?.let { it.selected && !it.browseOnly } ?: false
            }
            if (effectiveRootSelected) return configured

            val configuredIds = configured.mapTo(mutableSetOf()) { it.id.lowercase() }
            val nonRootKnownIds = (configuredIds + existingById.keys).filter { it.isNotEmpty() }
            val newlyDiscovered = runCatching { autoDiscoverFolders(location, credentials) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
                .orEmpty()
                .filter { folder ->
                    val normalized = normalizeSmbRelativePath(folder.path)
                    normalized.isNotEmpty() &&
                        normalized.lowercase() !in configuredIds &&
                        nonRootKnownIds.none { existingId -> smbPathsOverlap(existingId, normalized) }
                }
                .map { folder ->
                    ServerLibrary(
                        id = normalizeSmbRelativePath(folder.path),
                        name = folder.name,
                        kind = folder.kind,
                        selected = false,
                        browseOnly = folder.browseOnly,
                    )
                }
            return configured + newlyDiscovered
        }
        return autoDiscoverFolders(location, credentials).map { folder ->
            ServerLibrary(
                id = folder.path,
                name = folder.name,
                kind = folder.kind,
                selected = folder.selected,
                browseOnly = folder.browseOnly,
            )
        }
    }

    override suspend fun libraryPage(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        requireSupported()
        if (library.browseOnly) return ServerPage(items = emptyList(), totalCount = 0)
        val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
        return pageFromIndexedLibrary(session, library, indexed, start, limit)
    }

    internal suspend fun libraryPageFromCacheOnly(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        requireSupported()
        if (library.browseOnly) return ServerPage(items = emptyList(), totalCount = 0)
        val cachedIndex = cachedIndexOrLoad(session.connection.id) ?: return ServerPage(items = emptyList(), totalCount = 0)
        val cachedLib = cachedIndex.libraries[library.id]?.takeIf { it.kind == library.kind }
            ?: return ServerPage(items = emptyList(), totalCount = 0)
        return pageFromIndexedLibrary(session, library, cachedLib, start, limit)
    }

    private suspend fun pageFromIndexedLibrary(
        session: ServerSession,
        library: ServerLibrary,
        indexed: SmbIndexedLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        val safeStart = start.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)
        when (library.kind) {
            ServerMediaKind.MOVIE -> {
                val movies = indexed.movies
                val pageSlice = if (safeStart >= movies.size) {
                    emptyList()
                } else {
                    movies.subList(safeStart, (safeStart + safeLimit).coerceAtMost(movies.size))
                }
                val artPaths = buildList {
                    pageSlice.forEach { m ->
                        m.localPosterPath?.let(::add)
                        m.localBackdropPath?.let(::add)
                        m.localLogoPath?.let(::add)
                    }
                }
                val mapper = mapperFor(session, artPaths, indexed.fileFingerprints)
                return ServerPage(items = pageSlice.map(mapper::movieTitle), totalCount = movies.size)
            }
            ServerMediaKind.SERIES -> {
                val series = indexed.series
                val pageSlice = if (safeStart >= series.size) {
                    emptyList()
                } else {
                    series.subList(safeStart, (safeStart + safeLimit).coerceAtMost(series.size))
                }
                val artPaths = buildList {
                    pageSlice.forEach { s ->
                        s.localPosterPath?.let(::add)
                        s.localBackdropPath?.let(::add)
                        s.localLogoPath?.let(::add)
                    }
                }
                val mapper = mapperFor(session, artPaths, indexed.fileFingerprints)
                return ServerPage(items = pageSlice.map(mapper::seriesTitle), totalCount = series.size)
            }
            else -> {
                val orderedItems = orderedPageItems(indexed, library.kind)
                val pageSlice = if (safeStart >= orderedItems.size) {
                    emptyList()
                } else {
                    orderedItems.subList(safeStart, (safeStart + safeLimit).coerceAtMost(orderedItems.size))
                }
                val artPaths = buildList {
                    pageSlice.forEach { entry ->
                        when (entry) {
                            is PageItem.Movie -> {
                                val m = entry.movie
                                m.localPosterPath?.let(::add)
                                m.localBackdropPath?.let(::add)
                                m.localLogoPath?.let(::add)
                            }
                            is PageItem.Series -> {
                                val s = entry.series
                                s.localPosterPath?.let(::add)
                                s.localBackdropPath?.let(::add)
                                s.localLogoPath?.let(::add)
                            }
                        }
                    }
                }
                val mapper = mapperFor(session, artPaths, indexed.fileFingerprints)
                val titles = pageSlice.map { entry ->
                    when (entry) {
                        is PageItem.Movie -> mapper.movieTitle(entry.movie)
                        is PageItem.Series -> mapper.seriesTitle(entry.series)
                    }
                }
                return ServerPage(items = titles, totalCount = orderedItems.size)
            }
        }
    }

    /**
     * Lists a single SMB directory on demand for unindexed ("Bookshelf / Browse Folders") browsing.
     * Never recursively prefetches subdirectories and never touches the library index.
     */
    suspend fun browseDirectory(
        connectionId: String,
        relativePath: String,
    ): List<SmbBrowseItem> {
        requireSupported()
        val session = repository?.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED, "SMB session unavailable")
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        val normalized = normalizeSmbRelativePath(relativePath)
        val entries = transport.listDirectory(location, credentials, normalized)
        val dirs = entries
            .filter { it.isDirectory && !SmbFilenameParser.isIgnoredDirectory(it.name) }
            .sortedBy { it.name.lowercase() }
            .map { dir ->
                SmbBrowseItem(
                    relativePath = normalizeSmbRelativePath(dir.relativePath),
                    name = dir.name,
                    isDirectory = true,
                    sizeBytes = 0L,
                    lastModifiedEpochMs = dir.lastModifiedEpochMs,
                    parsedTitle = dir.name,
                )
            }
        val videos = entries
            .filter {
                !it.isDirectory &&
                    SmbFilenameParser.isVideoFile(it.name) &&
                    !SmbFilenameParser.isJunkVideoFile(it.name, it.sizeBytes)
            }
            .sortedBy { it.name.lowercase() }
            .map { file ->
                val normPath = normalizeSmbRelativePath(file.relativePath)
                val parsed = SmbFilenameParser.parseMediaFile(normPath, ServerMediaKind.MIXED)
                val displayTitle = buildString {
                    append(parsed.title.ifBlank { file.name.substringBeforeLast('.') })
                    if (parsed.isEpisode && parsed.season != null && parsed.episode != null) {
                        val sStr = parsed.season.toString().padStart(2, '0')
                        val eStr = parsed.episode.toString().padStart(2, '0')
                        append(" · S").append(sStr).append('E').append(eStr)
                    } else if (parsed.year != null) {
                        append(" (").append(parsed.year).append(')')
                    }
                }
                SmbBrowseItem(
                    relativePath = normPath,
                    name = file.name,
                    isDirectory = false,
                    sizeBytes = file.sizeBytes,
                    lastModifiedEpochMs = file.lastModifiedEpochMs,
                    parsedTitle = displayTitle,
                    resolution = parsed.quality.resolution,
                    hdr = parsed.quality.hdr,
                    container = parsed.quality.container,
                )
            }
        return dirs + videos
    }

    /**
     * Opens a direct playback stream for an unindexed browse-only SMB file, attaching any
     * matching sidecar subtitles found in the same directory or a Subs/Subtitles folder.
     */
    suspend fun prepareDirectFilePlayback(
        connectionId: String,
        file: SmbBrowseItem,
    ): Pair<ServerSession, ServerPlaybackSession> {
        requireSupported()
        val session = repository?.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED, "SMB session unavailable")
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        val normPath = normalizeSmbRelativePath(file.relativePath)

        val videoHandle = transport.openStreamUrl(
            connectionId = connectionId,
            location = location,
            credentials = credentials,
            relativePath = normPath,
            fileName = file.name,
            sizeBytes = file.sizeBytes.takeIf { it > 0L },
        )

        val registeredTokens = mutableListOf(videoHandle.token)
        val parentDir = normPath.substringBeforeLast('/', "")
        val subtitles = runCatching {
            val dirEntries = transport.listDirectory(location, credentials, parentDir)
            val siblingSubs = dirEntries.filter { !it.isDirectory && SmbFilenameParser.isSubtitleFile(it.name) }
            val videoCount = dirEntries.count { !it.isDirectory && SmbFilenameParser.isVideoFile(it.name) }
            val subDirSubs = mutableListOf<SmbFileEntry>()
            for (subDir in dirEntries.filter { it.isDirectory && it.name.trim().lowercase() in SmbFilenameParser.SUBTITLE_DIR_NAMES }) {
                val subEntries = runCatching { transport.listDirectory(location, credentials, subDir.relativePath) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                    .orEmpty()
                subEntries
                    .filter { !it.isDirectory && SmbFilenameParser.isSubtitleFile(it.name) }
                    .forEach { subDirSubs += it }
            }
            val matched = SmbFilenameParser.matchSidecarSubtitles(
                videoFileName = file.name,
                siblingSubtitles = siblingSubs,
                subDirSubtitles = subDirSubs,
                singleVideoInDir = videoCount <= 1,
            )
            matched.mapIndexedNotNull { idx, sub ->
                runCatching {
                    val handle = transport.openStreamUrl(
                        connectionId = connectionId,
                        location = location,
                        credentials = credentials,
                        relativePath = sub.relativePath,
                        fileName = sub.fileName,
                        sizeBytes = null,
                    )
                    registeredTokens += handle.token
                    Subtitle(
                        id = "smb-sub-$idx",
                        url = handle.url,
                        lang = sub.language,
                        addonName = "SMB",
                        addonLogo = null,
                        isStreamProvided = true,
                        label = sub.label,
                    )
                }.getOrNull()
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())

        synchronized(lock) {
            playbackTokens[videoHandle.token] = connectionId to registeredTokens
        }

        val playbackSession = ServerPlaybackSession(
            target = ServerPlaybackTarget(
                item = ServerItemRef(connectionId, "browse:$normPath"),
                mediaSourceId = normPath,
            ),
            mediaSourceId = normPath,
            url = videoHandle.url,
            headers = emptyMap(),
            subtitles = subtitles,
            playSessionId = videoHandle.token,
            playMethod = ServerPlayMethod.DIRECT_PLAY,
        )
        return session to playbackSession
    }

    override suspend fun details(session: ServerSession, itemId: String): ServerItemDetails {
        requireSupported()
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)

        index.libraries.values.forEach { lib ->
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                val artPaths = listOfNotNull(
                    movie.localPosterPath,
                    movie.localBackdropPath,
                    movie.localLogoPath,
                )
                return mapperFor(session, artPaths, lib.fileFingerprints).movieDetails(movie)
            }
        }

        index.libraries.values.forEach { lib ->
            lib.series.firstOrNull { it.id == itemId }?.let { series ->
                return buildSeriesDetails(session, lib, series, index)
            }
        }

        index.libraries.values.forEach { lib ->
            lib.series.firstOrNull { series -> series.episodes.any { it.id == itemId } }?.let { series ->
                return buildSeriesDetails(session, lib, series, index)
            }
        }

        throw ServerException(ServerFailure.NOT_FOUND, "SMB item $itemId not found")
    }

    fun cancelActiveScans(connectionId: String? = null) {
        val jobsToCancel: List<Job> = synchronized(lock) {
            if (connectionId == null) {
                activeScanJobs.values.flatten().also { activeScanJobs.clear() }
            } else {
                activeScanJobs.remove(connectionId)?.toList().orEmpty()
            }
        }
        jobsToCancel.forEach { it.cancel() }
        if (connectionId == null) {
            _progress.value = emptyMap()
        } else {
            _progress.update { it - connectionId }
        }
    }

    fun evictMemoryIndexes() = evictMemoryIndexes(excludeConnectionId = null)

    fun evictMemoryIndexes(excludeConnectionId: String?) {
        synchronized(lock) {
            if (excludeConnectionId == null) {
                clearMemoryIndexesLocked()
            } else {
                memoryIndexes.keys.removeAll { it != excludeConnectionId }
                softMemoryIndexes.entries.removeAll { (k, ref) -> k != excludeConnectionId || ref.get() == null }
            }
        }
    }

    internal fun memoryIndexCountForTest(): Int = synchronized(lock) {
        softMemoryIndexes.entries.removeAll { it.value.get() == null }
        (memoryIndexes.keys + softMemoryIndexes.keys).size
    }

    internal fun strongMemoryIndexCountForTest(): Int = synchronized(lock) {
        memoryIndexes.size
    }

    internal fun softMemoryIndexCountForTest(): Int = synchronized(lock) {
        softMemoryIndexes.entries.removeAll { it.value.get() == null }
        softMemoryIndexes.size
    }

    private fun getMemoryIndexLocked(connectionId: String): SmbConnectionIndex? {
        memoryIndexes[connectionId]?.let { return it }
        val ref = softMemoryIndexes[connectionId] ?: return null
        val referent = ref.get()
        if (referent == null) {
            softMemoryIndexes.remove(connectionId)
            return null
        }
        // Promote back to MRU strong slot so active browsing does not thrash disk loads.
        putMemoryIndexLocked(connectionId, referent)
        return referent
    }

    private fun putMemoryIndexLocked(connectionId: String, index: SmbConnectionIndex) {
        softMemoryIndexes.remove(connectionId)
        memoryIndexes[connectionId] = index
        enforceStrongCacheLimitLocked(preferredConnectionId = connectionId)
    }

    private fun enforceStrongCacheLimitLocked(preferredConnectionId: String?) {
        if (!AppMemoryPressure.isConstrainedHeap()) return
        var idleCount = 0
        for (key in memoryIndexes.keys) {
            if (activeScanJobs[key].isNullOrEmpty()) {
                idleCount++
            }
        }
        if (idleCount <= CONSTRAINED_STRONG_IDLE_CACHE_LIMIT) return
        val iterator = memoryIndexes.entries.iterator()
        while (iterator.hasNext() && idleCount > CONSTRAINED_STRONG_IDLE_CACHE_LIMIT) {
            val (key, value) = iterator.next()
            if (key == preferredConnectionId) continue
            if (!activeScanJobs[key].isNullOrEmpty()) continue
            iterator.remove()
            softMemoryIndexes[key] = SoftReference(value)
            idleCount--
        }
    }

    private fun removeMemoryIndexLocked(connectionId: String) {
        memoryIndexes.remove(connectionId)
        softMemoryIndexes.remove(connectionId)
    }

    private fun clearMemoryIndexesLocked() {
        memoryIndexes.clear()
        softMemoryIndexes.clear()
    }

    private fun memoryIndexKeysLocked(): Set<String> {
        softMemoryIndexes.entries.removeAll { it.value.get() == null }
        return memoryIndexes.keys + softMemoryIndexes.keys
    }

    private fun demoteIdleMemoryIndexLocked(connectionId: String) {
        enforceStrongCacheLimitLocked(preferredConnectionId = connectionId)
    }

    internal fun resolveArtworkUrl(connectionId: String, relativePath: String): String? {
        if (!transport.isSupported) return null
        val session = repository?.session(connectionId) ?: return null
        val location = runCatching { SmbLocation.parse(session.connection.address).location }.getOrNull() ?: return null
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull() ?: return null
        return runCatching {
            transport.buildArtworkUrl(connectionId, location, credentials, relativePath)
        }.getOrNull()
    }

    private suspend fun buildSeriesDetails(
        session: ServerSession,
        library: SmbIndexedLibrary,
        series: SmbIndexedSeries,
        index: SmbConnectionIndex,
    ): ServerItemDetails {
        val enriched = enrichSeriesEpisodesIfNeeded(session, library, series)
        val artPaths = buildList {
            enriched.localPosterPath?.let(::add)
            enriched.localBackdropPath?.let(::add)
            enriched.localLogoPath?.let(::add)
            addAll(enriched.localSeasonPosterPaths.values)
            enriched.episodes.forEach { ep -> ep.localThumbnailPath?.let(::add) }
        }
        val baseDetails = mapperFor(session, artPaths, library.fileFingerprints).seriesDetails(enriched)

        val primaryIds = enriched.externalIds
        val primaryTitle = enriched.displayTitle
        val primaryYear = enriched.displayYear
        val combinedSeasons = enriched.episodes.mapTo(mutableSetOf()) { it.season }
        val mergedSeasonPosters = baseDetails.meta.seasonPosters.toMutableMap()

        val episodeByKey = linkedMapOf<Pair<Int?, Int?>, Video>()
        fun absorbVideos(videos: List<Video>) {
            for (video in videos) {
                val key = video.season to video.episode
                val existing = episodeByKey[key]
                if (existing == null || (existing.available != true && video.available == true)) {
                    episodeByKey[key] = video
                }
            }
        }
        absorbVideos(baseDetails.meta.videos)

        val selectedLibIds = session.connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
        val otherLibsOnConnection = index.libraries.values.filter { otherLib ->
            otherLib.libraryId != library.libraryId &&
                (selectedLibIds.isEmpty() || otherLib.libraryId in selectedLibIds) &&
                otherLib.kind != ServerMediaKind.MOVIE
        }
        for (otherLib in otherLibsOnConnection) {
            for (otherShow in otherLib.series) {
                val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                if (!smbSeriesCanMerge(
                        aIds = primaryIds,
                        aTitle = primaryTitle,
                        aYear = primaryYear,
                        aSeasons = combinedSeasons,
                        bIds = otherShow.externalIds,
                        bTitle = otherShow.displayTitle,
                        bYear = otherShow.displayYear,
                        bSeasons = otherSeasons,
                    )
                ) {
                    continue
                }
                val otherEnriched = enrichSeriesEpisodesIfNeeded(session, otherLib, otherShow)
                val otherArtPaths = buildList {
                    addAll(otherEnriched.localSeasonPosterPaths.values)
                    otherEnriched.episodes.forEach { ep -> ep.localThumbnailPath?.let(::add) }
                }
                val otherMapper = mapperFor(session, otherArtPaths, otherLib.fileFingerprints)
                val otherSeasonPosters = otherMapper.resolveSeasonPosters(otherEnriched)
                otherSeasonPosters.forEach { (seasonNum, url) ->
                    mergedSeasonPosters.putIfAbsent(seasonNum, url)
                }
                absorbVideos(
                    otherEnriched.episodes.map { ep ->
                        otherMapper.episodeVideo(ep, otherSeasonPosters[ep.season] ?: mergedSeasonPosters[ep.season])
                    }
                )
                combinedSeasons += otherSeasons
            }
        }

        val otherConnections = repository?.enabledConnections().orEmpty().filter {
            it.providerId == ID && it.id != session.connection.id
        }
        val preferLocalArtwork = metadataSettingsProvider().preferLocalArtwork
        for (otherConn in otherConnections) {
            val otherIndex = synchronized(lock) { getMemoryIndexLocked(otherConn.id) }
                ?: loadIndexFromCache(otherConn.id)
                ?: continue
            val otherSelectedIds = otherConn.selectedLibraries.mapTo(mutableSetOf()) { it.id }
            val otherLibs = if (otherSelectedIds.isNotEmpty()) {
                otherIndex.libraries.filterKeys { it in otherSelectedIds }.values
            } else {
                otherIndex.libraries.values
            }
            val otherSession = repository?.session(otherConn.id)
            for (otherLib in otherLibs) {
                if (otherLib.kind == ServerMediaKind.MOVIE) continue
                for (otherShow in otherLib.series) {
                    val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                    if (!smbSeriesCanMerge(
                            aIds = primaryIds,
                            aTitle = primaryTitle,
                            aYear = primaryYear,
                            aSeasons = combinedSeasons,
                            bIds = otherShow.externalIds,
                            bTitle = otherShow.displayTitle,
                            bYear = otherShow.displayYear,
                            bSeasons = otherSeasons,
                        )
                    ) {
                        continue
                    }
                    val otherArtPaths = buildList {
                        addAll(otherShow.localSeasonPosterPaths.values)
                        otherShow.episodes.forEach { ep -> ep.localThumbnailPath?.let(::add) }
                    }
                    val otherMapper = if (otherSession != null) {
                        runCatching { mapperFor(otherSession, otherArtPaths, otherLib.fileFingerprints) }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrElse { SmbMapper(otherConn.id, preferLocalArtwork = preferLocalArtwork) }
                    } else {
                        SmbMapper(otherConn.id, preferLocalArtwork = preferLocalArtwork)
                    }
                    val otherSeasonPosters = otherMapper.resolveSeasonPosters(otherShow)
                    otherSeasonPosters.forEach { (seasonNum, url) ->
                        mergedSeasonPosters.putIfAbsent(seasonNum, url)
                    }
                    absorbVideos(
                        otherShow.episodes.map { ep ->
                            otherMapper.episodeVideo(ep, otherSeasonPosters[ep.season] ?: mergedSeasonPosters[ep.season])
                        }
                    )
                    combinedSeasons += otherSeasons
                }
            }
        }

        val mergedVideos = episodeByKey.values
            .map { video ->
                val seasonPoster = video.seasonPoster ?: video.season?.let { mergedSeasonPosters[it] }
                if (seasonPoster == video.seasonPoster) video else video.copy(seasonPoster = seasonPoster)
            }
            .sortedWith(
                compareBy<Video>({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE }),
            )
        return if (mergedVideos == baseDetails.meta.videos && mergedSeasonPosters == baseDetails.meta.seasonPosters) {
            baseDetails
        } else {
            baseDetails.copy(
                meta = baseDetails.meta.copy(
                    videos = mergedVideos,
                    seasonPosters = mergedSeasonPosters.toMap(),
                )
            )
        }
    }

    override suspend fun candidates(session: ServerSession, itemId: String): List<ServerCandidate> {
        requireSupported()
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
        val mapper = mapperFor(session)

        index.libraries.values.forEach { lib ->
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                return mapper.candidates(movie.id, movie.files)
            }
            lib.series.forEach { series ->
                series.episodes.firstOrNull { it.id == itemId }?.let { episode ->
                    return mapper.candidates(episode.id, episode.files)
                }
            }
        }

        throw ServerException(ServerFailure.NOT_FOUND, "No playable SMB files for $itemId")
    }

    override suspend fun fileDetails(
        session: ServerSession,
        itemId: String,
        season: Int?,
        episode: Int?,
    ): ServerItemFileDetails? = withContext(ioDispatcher) {
        val index = cachedIndexOrLoad(session.connection.id) ?: return@withContext null
        val shareUrl = runCatching { SmbLocation.parse(session.connection.address).location.canonicalUrl }
            .getOrDefault(session.connection.address)
        val selectedIds = activeSelectedLibraryIds(session.connection)
        val librariesToScan = if (!selectedIds.isNullOrEmpty()) {
            val selected = index.libraries.filterKeys { it in selectedIds }.values
            selected.ifEmpty { index.libraries.values }
        } else {
            index.libraries.values
        }

        val preferLocalArt = metadataSettingsProvider().preferLocalArtwork
        fun artworkSourceSummary(
            localSlots: List<String?>,
            remoteSlots: List<String?>,
            remoteLabel: String = "TMDB",
        ): String? {
            var usesLocal = false
            var usesRemote = false
            val count = maxOf(localSlots.size, remoteSlots.size)
            for (i in 0 until count) {
                val hasLocal = !localSlots.getOrNull(i).isNullOrBlank()
                val hasRemote = !remoteSlots.getOrNull(i).isNullOrBlank()
                if (preferLocalArt) {
                    if (hasLocal) usesLocal = true else if (hasRemote) usesRemote = true
                } else {
                    if (hasRemote) usesRemote = true else if (hasLocal) usesLocal = true
                }
            }
            return when {
                usesLocal && usesRemote -> "Local + $remoteLabel"
                usesLocal -> "Local"
                usesRemote -> remoteLabel
                else -> null
            }
        }

        for (lib in librariesToScan) {
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                val files = movie.files.map { file -> file.toDetailEntry() }
                val remoteArtLabel = if (!movie.metadata.tmdbEnriched && (movie.metadata.hasLocalNfo || movie.nfoPath != null)) "NFO URL" else "TMDB"
                return@withContext ServerItemFileDetails(
                    serverName = session.connection.name,
                    providerName = displayName,
                    shareOrServerUrl = shareUrl,
                    libraryName = lib.name,
                    libraryKind = lib.kind,
                    folderPaths = extractFolderPaths(files.map { it.relativePath }),
                    displayTitle = movie.displayTitle,
                    parsedTitle = movie.parsedTitle,
                    parsedYear = movie.parsedYear,
                    externalIds = movie.externalIds.toTrackingExternalIds(),
                    tmdbMatched = movie.metadata.tmdbEnriched || movie.externalIds.tmdb != null,
                    metadataSource = movie.metadata.effectiveMetadataSource.toDomain(),
                    nfoPath = movie.nfoPath,
                    artworkSource = artworkSourceSummary(
                        localSlots = listOf(movie.localPosterPath, movie.localBackdropPath, movie.localLogoPath),
                        remoteSlots = listOf(movie.metadata.posterUrl, movie.metadata.backdropUrl, movie.metadata.logoUrl),
                        remoteLabel = remoteArtLabel,
                    ),
                    localArtworkPaths = listOfNotNull(
                        movie.localPosterPath?.let { "Poster: $it" },
                        movie.localBackdropPath?.let { "Backdrop: $it" },
                        movie.localLogoPath?.let { "Logo: $it" },
                    ),
                    files = files,
                )
            }
        }

        for (lib in librariesToScan) {
            lib.series.firstOrNull { it.id == itemId }?.let { primarySeries ->
                val matchedSeries = mutableListOf(lib to primarySeries)
                val combinedSeasons = primarySeries.episodes.mapTo(mutableSetOf()) { it.season }
                var combinedIds = primarySeries.externalIds
                for (otherLib in librariesToScan) {
                    if (otherLib.kind == ServerMediaKind.MOVIE) continue
                    for (otherShow in otherLib.series) {
                        if (otherShow.id == primarySeries.id && otherLib.libraryId == lib.libraryId) continue
                        val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                        if (smbSeriesCanMerge(
                                aIds = combinedIds,
                                aTitle = primarySeries.displayTitle,
                                aYear = primarySeries.displayYear,
                                aSeasons = combinedSeasons,
                                bIds = otherShow.externalIds,
                                bTitle = otherShow.displayTitle,
                                bYear = otherShow.displayYear,
                                bSeasons = otherSeasons,
                            )
                        ) {
                            matchedSeries += otherLib to otherShow
                            combinedIds = combinedIds.mergeMissing(otherShow.externalIds)
                            combinedSeasons += otherSeasons
                        }
                    }
                }
                val episodeEntries = linkedMapOf<String, ServerFileDetailEntry>()
                matchedSeries
                    .flatMap { (_, show) -> show.episodes }
                    .filter { ep ->
                        (season == null || ep.season == season) &&
                            (episode == null || ep.episode == episode)
                    }
                    .sortedWith(compareBy<SmbIndexedEpisode> { it.season }.thenBy { it.episode })
                    .forEach { ep ->
                        ep.files.forEach { file ->
                            val key = "${ep.season}:${ep.episode}:${normalizeSmbRelativePath(file.relativePath).lowercase()}"
                            if (key !in episodeEntries) {
                                episodeEntries[key] = file.toDetailEntry(
                                    season = ep.season,
                                    episode = ep.episode,
                                    episodeTitle = ep.title,
                                )
                            }
                        }
                    }
                val files = episodeEntries.values.toList()
                val libNames = matchedSeries.map { it.first.name }.distinct().joinToString(" · ")
                val localPoster = matchedSeries.firstNotNullOfOrNull { it.second.localPosterPath }
                val localBackdrop = matchedSeries.firstNotNullOfOrNull { it.second.localBackdropPath }
                val localLogo = matchedSeries.firstNotNullOfOrNull { it.second.localLogoPath }
                val seasonPosterEntries = linkedMapOf<Int, String>()
                matchedSeries.forEach { (_, show) ->
                    show.localSeasonPosterPaths.forEach { (sNum, path) ->
                        seasonPosterEntries.putIfAbsent(sNum, path)
                    }
                }
                val localArt = buildList {
                    localPoster?.let { add("Poster: $it") }
                    localBackdrop?.let { add("Backdrop: $it") }
                    localLogo?.let { add("Logo: $it") }
                    seasonPosterEntries.entries.sortedBy { it.key }.forEach { (sNum, path) ->
                        val label = if (sNum == 0) "Specials Poster" else "Season $sNum Poster"
                        add("$label: $path")
                    }
                }
                val firstSeasonPoster = seasonPosterEntries.values.firstOrNull()
                return@withContext ServerItemFileDetails(
                    serverName = session.connection.name,
                    providerName = displayName,
                    shareOrServerUrl = shareUrl,
                    libraryName = libNames.ifBlank { lib.name },
                    libraryKind = lib.kind,
                    folderPaths = extractFolderPaths(files.map { it.relativePath }),
                    displayTitle = primarySeries.displayTitle,
                    parsedTitle = primarySeries.parsedTitle,
                    parsedYear = primarySeries.parsedYear,
                    externalIds = combinedIds.toTrackingExternalIds(),
                    tmdbMatched = matchedSeries.any { it.second.metadata.tmdbEnriched } || combinedIds.tmdb != null,
                    metadataSource = primarySeries.metadata.effectiveMetadataSource.toDomain(),
                    nfoPath = matchedSeries.firstNotNullOfOrNull { it.second.nfoPath },
                    artworkSource = artworkSourceSummary(
                        localSlots = listOf(localPoster, localBackdrop, localLogo, firstSeasonPoster),
                        remoteSlots = listOf(
                            primarySeries.metadata.posterUrl,
                            primarySeries.metadata.backdropUrl,
                            primarySeries.metadata.logoUrl,
                            null,
                        ),
                        remoteLabel = if (!primarySeries.metadata.tmdbEnriched && (primarySeries.metadata.hasLocalNfo || primarySeries.nfoPath != null)) "NFO URL" else "TMDB",
                    ),
                    localArtworkPaths = localArt,
                    files = files,
                )
            }
        }

        for (lib in librariesToScan) {
            for (series in lib.series) {
                val matchedEpisode = series.episodes.firstOrNull { it.id == itemId } ?: continue
                val files = matchedEpisode.files.map { file ->
                    file.toDetailEntry(
                        season = matchedEpisode.season,
                        episode = matchedEpisode.episode,
                        episodeTitle = matchedEpisode.title,
                    )
                }
                val effectiveEpisodeSource = when {
                    matchedEpisode.hasLocalNfo && series.metadata.tmdbEnriched -> MetadataSource.LOCAL_TMDB
                    matchedEpisode.hasLocalNfo -> MetadataSource.LOCAL
                    else -> series.metadata.effectiveMetadataSource.toDomain()
                }
                return@withContext ServerItemFileDetails(
                    serverName = session.connection.name,
                    providerName = displayName,
                    shareOrServerUrl = shareUrl,
                    libraryName = lib.name,
                    libraryKind = lib.kind,
                    folderPaths = extractFolderPaths(files.map { it.relativePath }),
                    displayTitle = series.displayTitle,
                    parsedTitle = series.parsedTitle,
                    parsedYear = series.parsedYear,
                    externalIds = series.externalIds.toTrackingExternalIds(),
                    tmdbMatched = series.metadata.tmdbEnriched || series.externalIds.tmdb != null,
                    metadataSource = effectiveEpisodeSource,
                    nfoPath = matchedEpisode.nfoPath ?: series.nfoPath,
                    artworkSource = artworkSourceSummary(
                        localSlots = listOf(
                            series.localPosterPath,
                            series.localBackdropPath,
                            series.localLogoPath,
                            matchedEpisode.localThumbnailPath,
                        ),
                        remoteSlots = listOf(
                            series.metadata.posterUrl,
                            series.metadata.backdropUrl,
                            series.metadata.logoUrl,
                            matchedEpisode.thumbnailUrl,
                        ),
                        remoteLabel = if (!series.metadata.tmdbEnriched && (matchedEpisode.hasLocalNfo || series.metadata.hasLocalNfo || matchedEpisode.nfoPath != null || series.nfoPath != null)) "NFO URL" else "TMDB",
                    ),
                    localArtworkPaths = listOfNotNull(
                        series.localPosterPath?.let { "Poster: $it" },
                        series.localBackdropPath?.let { "Backdrop: $it" },
                        series.localLogoPath?.let { "Logo: $it" },
                        matchedEpisode.localThumbnailPath?.let { "Episode Thumbnail: $it" },
                    ),
                    files = files,
                )
            }
        }
        null
    }

    internal fun fileDetailsForBrowseItem(
        connectionId: String,
        item: SmbBrowseItem,
    ): ServerItemFileDetails {
        val connection = repository?.connection(connectionId)
        val shareUrl = connection?.address?.let { raw ->
            runCatching { SmbLocation.parse(raw).location.canonicalUrl }.getOrDefault(raw)
        }.orEmpty()
        val normalizedPath = normalizeSmbRelativePath(item.relativePath)
        val parsed = if (!item.isDirectory) {
            SmbFilenameParser.parseMediaFile(normalizedPath, ServerMediaKind.MIXED)
        } else {
            null
        }
        val qualityTags = if (parsed != null) {
            listOfNotNull(
                parsed.quality.resolution ?: item.resolution,
                parsed.quality.hdr ?: item.hdr,
                parsed.quality.source,
                parsed.quality.videoCodec,
                parsed.quality.audioCodec,
                parsed.quality.container.takeIf { it.isNotBlank() } ?: item.container,
                parsed.quality.edition,
            ).distinct()
        } else {
            listOfNotNull(item.resolution, item.hdr, item.container)
        }
        val folderPath = if (item.isDirectory) {
            normalizedPath
        } else {
            normalizedPath.substringBeforeLast('/', "")
        }
        return ServerItemFileDetails(
            serverName = connection?.name ?: "SMB",
            providerName = displayName,
            shareOrServerUrl = shareUrl,
            libraryName = "Unindexed folder",
            folderPaths = listOf(folderPath.ifBlank { "/" }),
            displayTitle = item.parsedTitle.ifBlank { item.name },
            parsedTitle = parsed?.title ?: item.parsedTitle,
            parsedYear = parsed?.year,
            externalIds = parsed?.externalIds?.toTrackingExternalIds() ?: TrackingExternalIds(),
            tmdbMatched = null,
            files = if (item.isDirectory) {
                emptyList()
            } else {
                listOf(
                    ServerFileDetailEntry(
                        fileName = item.name,
                        relativePath = normalizedPath,
                        sizeBytes = item.sizeBytes.takeIf { it > 0L },
                        lastModifiedEpochMs = item.lastModifiedEpochMs.takeIf { it > 0L },
                        qualityTags = qualityTags,
                        season = parsed?.season,
                        episode = parsed?.episode,
                        episodeTitle = parsed?.episodeTitle,
                    ),
                )
            },
            note = if (item.isDirectory) "Directory inside unindexed browse-only SMB folder" else null,
        )
    }

    private fun SmbMediaFile.toDetailEntry(
        season: Int? = null,
        episode: Int? = null,
        episodeTitle: String? = null,
    ): ServerFileDetailEntry = ServerFileDetailEntry(
        fileName = fileName,
        relativePath = normalizeSmbRelativePath(relativePath),
        sizeBytes = sizeBytes.takeIf { it > 0L },
        lastModifiedEpochMs = lastModifiedEpochMs.takeIf { it > 0L },
        qualityTags = listOfNotNull(
            resolution,
            hdr,
            source,
            videoCodec,
            audioCodec,
            container.takeIf { it.isNotBlank() },
            edition,
        ),
        season = season,
        episode = episode,
        episodeTitle = episodeTitle,
        sidecarSubtitles = subtitles.map { sub -> "${sub.label} (${sub.fileName})" },
    )

    private fun extractFolderPaths(relativePaths: List<String>): List<String> =
        relativePaths.map { path ->
            val norm = normalizeSmbRelativePath(path)
            if ('/' in norm) norm.substringBeforeLast('/') else "/"
        }.distinct().sorted()

    override suspend fun preparePlayback(
        session: ServerSession,
        request: ServerPlaybackRequest,
    ): ServerPlaybackSession {
        requireSupported()
        if (!request.capabilities.allowDirectPlay) {
            throw ServerException(ServerFailure.UNSUPPORTED, "Direct play only")
        }
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
        val itemId = request.target.item.itemId
        val mediaFile = findMediaFile(index, itemId, request.target.mediaSourceId)
            ?: throw ServerException(ServerFailure.NOT_FOUND, "SMB file not found for $itemId")

        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        val connectionId = session.connection.id

        val videoHandle = transport.openStreamUrl(
            connectionId = connectionId,
            location = location,
            credentials = credentials,
            relativePath = mediaFile.relativePath,
            fileName = mediaFile.fileName,
            sizeBytes = mediaFile.sizeBytes.takeIf { it > 0L },
        )

        val registeredTokens = mutableListOf(videoHandle.token)
        val subtitles = mediaFile.subtitles.mapIndexedNotNull { idx, sub ->
            runCatching {
                val handle = transport.openStreamUrl(
                    connectionId = connectionId,
                    location = location,
                    credentials = credentials,
                    relativePath = sub.relativePath,
                    fileName = sub.fileName,
                    sizeBytes = null,
                )
                registeredTokens += handle.token
                Subtitle(
                    id = "smb-sub-$idx",
                    url = handle.url,
                    lang = sub.language,
                    addonName = "SMB",
                    addonLogo = null,
                    isStreamProvided = true,
                    label = sub.label,
                )
            }.getOrNull()
        }

        synchronized(lock) {
            playbackTokens[videoHandle.token] = connectionId to registeredTokens
        }

        return ServerPlaybackSession(
            target = request.target,
            mediaSourceId = mediaFile.relativePath,
            url = videoHandle.url,
            headers = emptyMap(),
            subtitles = subtitles,
            playSessionId = videoHandle.token,
            playMethod = ServerPlayMethod.DIRECT_PLAY,
        )
    }

    override suspend fun report(
        session: ServerSession,
        playback: ServerPlaybackSession,
        event: ServerPlaybackEvent,
    ) {
        if (event.type == ServerPlaybackEventType.STOP) {
            val sessionId = playback.playSessionId ?: return
            val tokens = synchronized(lock) { playbackTokens.remove(sessionId)?.second }.orEmpty()
            if (tokens.isNotEmpty() && transportLazy.isInitialized()) {
                tokens.forEach(transportLazy.value::releaseStream)
            }
        }
    }

    override suspend fun search(
        session: ServerSession,
        kind: ServerMediaKind,
        libraries: List<ServerLibrary>,
        query: String,
        limit: Int,
    ): List<ServerTitle> {
        requireSupported()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val normQuery = SmbFilenameParser.normalizeTitleKey(trimmed)
        if (normQuery.isEmpty()) return emptyList()
        val queryTokens = normQuery.split(' ').filter { it.isNotEmpty() }

        val scored = mutableListOf<Pair<Int, PageItem>>()
        val indexedLibraries = mutableListOf<SmbIndexedLibrary>()
        for (library in libraries) {
            if (library.browseOnly) continue
            val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
            indexedLibraries += indexed
            if (kind == ServerMediaKind.MOVIE || kind == ServerMediaKind.MIXED) {
                for (movie in indexed.movies) {
                    val score = scoreSearchMatch(
                        normQuery = normQuery,
                        queryTokens = queryTokens,
                        title = movie.displayTitle,
                        originalTitle = movie.metadata.originalTitle,
                        parsedTitle = movie.parsedTitle,
                        year = movie.displayYear,
                    )
                    if (score > 0) scored += score to PageItem.Movie(movie)
                }
            }
            if (kind == ServerMediaKind.SERIES || kind == ServerMediaKind.MIXED) {
                for (series in indexed.series) {
                    val score = scoreSearchMatch(
                        normQuery = normQuery,
                        queryTokens = queryTokens,
                        title = series.displayTitle,
                        originalTitle = series.metadata.originalTitle,
                        parsedTitle = series.parsedTitle,
                        year = series.displayYear,
                    )
                    if (score > 0) scored += score to PageItem.Series(series)
                }
            }
        }

        val sortedScored = scored
            .sortedWith(compareByDescending<Pair<Int, PageItem>> { it.first }.thenBy { it.second.sortName })
        val dedupedItems = mutableListOf<PageItem>()
        val seenSeries = ArrayList<SmbIndexedSeries>()
        val seenSeriesSeasons = ArrayList<Set<Int>>()
        val seenByTmdb = HashMap<Long, MutableList<Int>>()
        val seenByTvdb = HashMap<Long, MutableList<Int>>()
        val seenByImdb = HashMap<String, MutableList<Int>>()
        val seenByTitle = HashMap<String, MutableList<Int>>()
        val seenIds = mutableSetOf<String>()
        val maxResults = limit.coerceAtLeast(1)
        for ((_, item) in sortedScored) {
            if (dedupedItems.size >= maxResults) break
            if (!seenIds.add(item.id)) continue
            when (item) {
                is PageItem.Movie -> dedupedItems += item
                is PageItem.Series -> {
                    val s = item.series
                    val itemSeasons = s.episodes.mapTo(mutableSetOf()) { it.season }
                    val normTitle = SmbFilenameParser.normalizeSeriesTitleKey(s.displayTitle)
                    var alreadyMerged = false
                    fun checkCandidates(candidates: List<Int>?) {
                        if (alreadyMerged || candidates == null) return
                        for (idx in candidates) {
                            val existing = seenSeries[idx]
                            if (smbSeriesCanMerge(
                                    aIds = existing.externalIds,
                                    aTitle = existing.displayTitle,
                                    aYear = existing.displayYear,
                                    aSeasons = seenSeriesSeasons[idx],
                                    bIds = s.externalIds,
                                    bTitle = s.displayTitle,
                                    bYear = s.displayYear,
                                    bSeasons = itemSeasons,
                                )
                            ) {
                                alreadyMerged = true
                                return
                            }
                        }
                    }
                    s.externalIds.tmdb?.let { checkCandidates(seenByTmdb[it]) }
                    s.externalIds.tvdb?.let { checkCandidates(seenByTvdb[it]) }
                    s.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { checkCandidates(seenByImdb[it]) }
                    if (normTitle.isNotEmpty()) checkCandidates(seenByTitle[normTitle])
                    if (!alreadyMerged) {
                        val newIdx = seenSeries.size
                        seenSeries += s
                        seenSeriesSeasons += itemSeasons
                        s.externalIds.tmdb?.let { seenByTmdb.getOrPut(it) { mutableListOf() }.add(newIdx) }
                        s.externalIds.tvdb?.let { seenByTvdb.getOrPut(it) { mutableListOf() }.add(newIdx) }
                        s.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { seenByImdb.getOrPut(it) { mutableListOf() }.add(newIdx) }
                        if (normTitle.isNotEmpty()) seenByTitle.getOrPut(normTitle) { mutableListOf() }.add(newIdx)
                        dedupedItems += item
                    }
                }
            }
        }
        val topItems = dedupedItems

        val artPaths = buildList {
            topItems.forEach { item ->
                when (item) {
                    is PageItem.Movie -> {
                        item.movie.localPosterPath?.let(::add)
                        item.movie.localBackdropPath?.let(::add)
                        item.movie.localLogoPath?.let(::add)
                    }
                    is PageItem.Series -> {
                        item.series.localPosterPath?.let(::add)
                        item.series.localBackdropPath?.let(::add)
                        item.series.localLogoPath?.let(::add)
                    }
                }
            }
        }
        val artFingerprints = if (artPaths.isEmpty()) {
            emptyMap()
        } else {
            val needed = artPaths.toSet()
            buildMap(needed.size) {
                for (lib in indexedLibraries) {
                    for (path in needed) {
                        if (path !in this) {
                            lib.fileFingerprints[path]?.let { put(path, it) }
                        }
                    }
                }
            }
        }
        val mapper = mapperFor(session, artPaths, artFingerprints)
        return topItems.map { item ->
            when (item) {
                is PageItem.Movie -> mapper.movieTitle(item.movie)
                is PageItem.Series -> mapper.seriesTitle(item.series)
            }
        }
    }

    override suspend fun externalIdIndex(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerIndexEntry> {
        requireSupported()
        if (library.browseOnly) return ServerPage(items = emptyList(), totalCount = 0)
        val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
        val entries = buildList {
            indexed.movies.forEach { movie ->
                val ids = movie.externalIds.toTrackingExternalIds()
                if (ids.hasAny) {
                    add(ServerIndexEntry(itemId = movie.id, ids = ids, year = movie.displayYear))
                }
            }
            indexed.series.forEach { series ->
                val ids = series.externalIds.toTrackingExternalIds()
                if (ids.hasAny) {
                    add(ServerIndexEntry(itemId = series.id, ids = ids, year = series.displayYear))
                }
            }
        }
        val safeStart = start.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)
        val slice = if (safeStart >= entries.size) {
            emptyList()
        } else {
            entries.subList(safeStart, (safeStart + safeLimit).coerceAtMost(entries.size))
        }
        return ServerPage(items = slice, totalCount = entries.size)
    }

    override suspend fun lookupTitle(
        session: ServerSession,
        library: ServerLibrary,
        query: ServerTitleQuery,
    ): List<ServerIndexEntry>? {
        requireSupported()
        if (library.browseOnly) return emptyList()
        val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
        val results = mutableListOf<ServerIndexEntry>()

        fun consider(
            itemId: String,
            displayTitle: String,
            originalTitle: String?,
            parsedTitle: String,
            year: Int?,
            ids: SmbExternalIds,
        ) {
            val trackingIds = ids.toTrackingExternalIds()
            val idMatch = (query.ids.imdb != null && trackingIds.imdb.equals(query.ids.imdb, ignoreCase = true)) ||
                (query.ids.tmdb != null && trackingIds.tmdb == query.ids.tmdb) ||
                (query.ids.tvdb != null && trackingIds.tvdb == query.ids.tvdb)

            if (idMatch) {
                results += ServerIndexEntry(itemId = itemId, ids = trackingIds, year = year)
                return
            }

            if (!trackingIds.hasAny && !query.name.isNullOrBlank()) {
                val targetNames = listOfNotNull(query.name, query.originalName)
                    .map(SmbFilenameParser::normalizeTitleKey)
                    .filter { it.isNotEmpty() }
                val localNames = listOfNotNull(displayTitle, originalTitle, parsedTitle)
                    .map(SmbFilenameParser::normalizeTitleKey)
                    .filter { it.isNotEmpty() }
                val nameMatches = targetNames.any { it in localNames }
                val yearCompatible = query.year == null || year == null || abs(query.year - year) <= 1
                if (nameMatches && yearCompatible) {
                    results += ServerIndexEntry(itemId = itemId, ids = query.ids, year = year)
                }
            }
        }

        indexed.movies.forEach { m ->
            consider(m.id, m.displayTitle, m.metadata.originalTitle, m.parsedTitle, m.displayYear, m.externalIds)
        }
        indexed.series.forEach { s ->
            consider(s.id, s.displayTitle, s.metadata.originalTitle, s.parsedTitle, s.displayYear, s.externalIds)
        }
        return results
    }

    override suspend fun findEpisode(
        session: ServerSession,
        seriesItemId: String,
        season: Int,
        episode: Int,
    ): ServerEpisode? {
        requireSupported()
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
        val primarySeries = index.libraries.values
            .flatMap { it.series }
            .firstOrNull { it.id == seriesItemId }
            ?: return null
        primarySeries.episodes.firstOrNull { it.matchesEpisode(season, episode) }?.let { ep ->
            return ServerEpisode(itemId = ep.id, premiereDate = ep.airDate)
        }

        val primarySeasons = primarySeries.episodes.mapTo(mutableSetOf()) { it.season }
        val selectedLibIds = session.connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
        val candidateLibs = index.libraries.values.filter { lib ->
            (selectedLibIds.isEmpty() || lib.libraryId in selectedLibIds) &&
                lib.kind != ServerMediaKind.MOVIE
        }
        for (otherLib in candidateLibs) {
            for (otherShow in otherLib.series) {
                if (otherShow.id == primarySeries.id) continue
                val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                if (!smbSeriesCanMerge(
                        aIds = primarySeries.externalIds,
                        aTitle = primarySeries.displayTitle,
                        aYear = primarySeries.displayYear,
                        aSeasons = primarySeasons,
                        bIds = otherShow.externalIds,
                        bTitle = otherShow.displayTitle,
                        bYear = otherShow.displayYear,
                        bSeasons = otherSeasons,
                    )
                ) {
                    continue
                }
                otherShow.episodes.firstOrNull { it.matchesEpisode(season, episode) }?.let { ep ->
                    return ServerEpisode(itemId = ep.id, premiereDate = ep.airDate)
                }
            }
        }
        return null
    }

    override suspend fun signOut(session: ServerSession) {
        clearConnectionLocalState(session.connection.id)
    }

    fun clearConnectionLocalState(connectionId: String) {
        if (transportLazy.isInitialized()) {
            transportLazy.value.releaseConnectionStreams(connectionId)
        }
        synchronized(lock) {
            connectionGenerations[connectionId] = (connectionGenerations[connectionId] ?: 0L) + 1L
            connectionAuthFingerprints.remove(connectionId)
            removeMemoryIndexLocked(connectionId)
            playbackTokens.entries.removeAll { it.value.first == connectionId }
            localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
        }
        runCatching { indexStorageWrite(connectionId, null) }
        _progress.update { it - connectionId }
        _summaries.update { it - connectionId }
        _indexFailures.update { it - connectionId }
    }

    fun clearAllLocalState() {
        val (connectionIds, tokensToRelease) = synchronized(lock) {
            val ids = (connectionGenerations.keys + memoryIndexKeysLocked() + connectionAuthFingerprints.keys).toSet()
            ids.forEach { id ->
                connectionGenerations[id] = (connectionGenerations[id] ?: 0L) + 1L
            }
            connectionAuthFingerprints.clear()
            clearMemoryIndexesLocked()
            exclusionLists.clear()
            val tokens = playbackTokens.values.flatMap { it.second }
            playbackTokens.clear()
            localArtUrls.clear()
            ids to tokens
        }
        if (transportLazy.isInitialized()) {
            connectionIds.forEach(transportLazy.value::releaseConnectionStreams)
            tokensToRelease.forEach(transportLazy.value::releaseStream)
        }
        runCatching { indexStorageClear() }
        _progress.value = emptyMap()
        _summaries.value = emptyMap()
        _indexFailures.value = emptyMap()
    }

    fun clearCachedIndexes(): Int {
        val (connectionIds, hadIndexes) = synchronized(lock) {
            val liveKeys = memoryIndexKeysLocked()
            val ids = (connectionGenerations.keys + liveKeys).toSet()
            val count = liveKeys.size.coerceAtLeast(_summaries.value.size)
            ids.forEach { id ->
                connectionGenerations[id] = (connectionGenerations[id] ?: 0L) + 1L
            }
            clearMemoryIndexesLocked()
            localArtUrls.clear()
            ids to count
        }
        if (transportLazy.isInitialized()) {
            connectionIds.forEach(transportLazy.value::releaseConnectionStreams)
        }
        runCatching { indexStorageClearCache() }
        _summaries.value = emptyMap()
        repository?.notifyIndexUpdated()
        return hadIndexes
    }

    suspend fun cleanStaleData(
        activeConnections: List<ServerConnection>,
        allExistingConnectionIds: Set<String>? = null
    ): Int = withContext(workDispatcher) {
        val enabledSmbConnections = activeConnections.filter { it.enabled && it.providerId == ID }
        val activeIds = enabledSmbConnections.mapTo(mutableSetOf()) { it.id }
        val repoState = repository?.uiState?.value
        val repoLoaded = repoState != null && (repoState.profileId != null || repoState.connections.isNotEmpty())
        val existenceKnown = allExistingConnectionIds != null || repoLoaded
        val existingSmbIds = allExistingConnectionIds ?: buildSet {
            addAll(activeIds)
            repoState?.connections
                ?.filter { it.providerId == ID }
                ?.forEach { add(it.id) }
        }

        val staleConnectionIds = synchronized(lock) {
            val allKnown = (connectionGenerations.keys + memoryIndexKeysLocked() + _summaries.value.keys).toSet()
            val stale = allKnown - activeIds
            stale.forEach { id ->
                connectionGenerations[id] = (connectionGenerations[id] ?: 0L) + 1L
                connectionAuthFingerprints.remove(id)
                removeMemoryIndexLocked(id)
                localArtUrls.keys.removeAll { it.startsWith("$id|") }
            }
            stale
        }
        staleConnectionIds.forEach { id ->
            if (transportLazy.isInitialized()) {
                transportLazy.value.releaseConnectionStreams(id)
            }
            val connectionRemoved = existenceKnown && id !in existingSmbIds
            if (connectionRemoved) {
                synchronized(lock) { exclusionLists.remove(id) }
            }
            withContext(ioDispatcher) {
                runCatching { indexStorageWrite(id, null) }
                if (useStreamingIndexWrite) {
                    runCatching { SmbIndexStorage.writeSummary(id, null, json) }
                }
                if (connectionRemoved) {
                    runCatching { SmbIndexStorage.deleteExclusions(id) }
                }
            }
            _summaries.update { it - id }
        }

        var cleanedCount = staleConnectionIds.size
        if (!transport.isSupported) return@withContext cleanedCount

        for (connection in enabledSmbConnections) {
            val session = repository?.session(connection.id) ?: continue
            val selectedIds = activeSelectedLibraryIds(connection)
            val mutex = mutexFor(connection.id)
            mutex.withLock {
                val existing = cachedIndexOrLoad(connection.id) ?: return@withLock
                val staleLibKeys = if (selectedIds != null) {
                    existing.libraries.keys - selectedIds
                } else {
                    emptySet()
                }
                var working = if (staleLibKeys.isNotEmpty()) {
                    cleanedCount += staleLibKeys.size
                    existing.copy(libraries = existing.libraries.filterKeys { it in selectedIds!! })
                } else {
                    existing
                }
                var changed = staleLibKeys.isNotEmpty()

                if (working.libraries.isNotEmpty()) {
                    try {
                        val (verified, removedFiles) = pruneMissingFilesFromCachedIndex(session, working)
                        if (removedFiles > 0) {
                            working = verified
                            changed = true
                            cleanedCount += removedFiles
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Throwable) {
                        logW("Skipping live SMB clean for offline share ${connection.id}", err)
                        AppDiagnostics.recordError(
                            "SmbProvider",
                            "Clean skipped offline SMB share ${connection.name}: ${err.message}",
                            err,
                        )
                    }
                }

                if (changed) {
                    saveIndex(connection.id, working, selectedIds)
                    repository?.notifyIndexUpdated()
                }
            }
        }
        cleanedCount
    }

    internal suspend fun excludeItemFromLibrary(
        connectionId: String,
        itemId: String,
    ): SmbExcludedEntry? = withContext(workDispatcher) {
        if (connectionId.isBlank() || itemId.isBlank()) return@withContext null
        val mutex = mutexFor(connectionId)
        mutex.withLock {
            val currentIndex = cachedIndexOrLoad(connectionId) ?: return@withLock null
            val collectedPaths = linkedSetOf<String>()
            var displayTitle: String? = null
            var removedAny = false

            var targetSeries: SmbIndexedSeries? = null
            currentIndex.libraries.values.forEach { lib ->
                if (targetSeries == null) {
                    targetSeries = lib.series.firstOrNull { it.id == itemId }
                }
            }
            val combinedSeasons = targetSeries?.episodes?.mapTo(mutableSetOf()) { it.season }.orEmpty()
            val combinedIds = targetSeries?.externalIds ?: SmbExternalIds()

            val nextLibraries = linkedMapOf<String, SmbIndexedLibrary>()
            for ((libId, lib) in currentIndex.libraries) {
                var libChanged = false
                val removedFileKeys = mutableSetOf<String>()
                val nextMovies = lib.movies.filter { movie ->
                    if (movie.id == itemId) {
                        displayTitle = displayTitle ?: movie.displayTitle
                        movie.files.forEach { f ->
                            val norm = normalizeSmbRelativePath(f.relativePath)
                            if (norm.isNotEmpty()) {
                                collectedPaths += norm
                                removedFileKeys += f.relativePath
                            }
                        }
                        libChanged = true
                        removedAny = true
                        false
                    } else {
                        true
                    }
                }
                val nextSeries = lib.series.mapNotNull { show ->
                    val isTargetSeries = show.id == itemId || (
                        targetSeries != null && smbSeriesCanMerge(
                            aIds = combinedIds,
                            aTitle = targetSeries!!.displayTitle,
                            aYear = targetSeries!!.displayYear,
                            aSeasons = combinedSeasons,
                            bIds = show.externalIds,
                            bTitle = show.displayTitle,
                            bYear = show.displayYear,
                            bSeasons = show.episodes.mapTo(mutableSetOf()) { it.season },
                        )
                        )
                    if (isTargetSeries) {
                        displayTitle = displayTitle ?: show.displayTitle
                        show.episodes.forEach { ep ->
                            ep.files.forEach { f ->
                                val norm = normalizeSmbRelativePath(f.relativePath)
                                if (norm.isNotEmpty()) {
                                    collectedPaths += norm
                                    removedFileKeys += f.relativePath
                                }
                            }
                        }
                        libChanged = true
                        removedAny = true
                        null
                    } else {
                        val remainingEpisodes = show.episodes.filter { ep ->
                            if (ep.id == itemId) {
                                displayTitle = displayTitle ?: "${show.displayTitle} S${ep.season}E${ep.episode}"
                                ep.files.forEach { f ->
                                    val norm = normalizeSmbRelativePath(f.relativePath)
                                    if (norm.isNotEmpty()) {
                                        collectedPaths += norm
                                        removedFileKeys += f.relativePath
                                    }
                                }
                                libChanged = true
                                removedAny = true
                                false
                            } else {
                                true
                            }
                        }
                        if (remainingEpisodes.isEmpty()) {
                            libChanged = true
                            null
                        } else if (remainingEpisodes.size != show.episodes.size) {
                            show.copy(episodes = remainingEpisodes)
                        } else {
                            show
                        }
                    }
                }
                nextLibraries[libId] = if (libChanged) {
                    val lowerRemoved = removedFileKeys.mapTo(mutableSetOf()) { normalizeSmbRelativePath(it).lowercase() }
                    lib.copy(
                        movies = nextMovies,
                        series = nextSeries,
                        fileFingerprints = lib.fileFingerprints.filterKeys { key ->
                            normalizeSmbRelativePath(key).lowercase() !in lowerRemoved
                        },
                        indexedAtEpochMs = nowMs(),
                    )
                } else {
                    lib
                }
            }

            if (!removedAny) return@withLock null

            val entry = SmbExcludedEntry(
                itemId = itemId,
                title = displayTitle?.takeIf { it.isNotBlank() } ?: itemId,
                filePaths = collectedPaths.toList(),
                excludedAtEpochMs = nowMs(),
            )
            val existingList = loadExclusionListOrNull(connectionId) ?: return@withLock null
            val updatedList = SmbExclusionList(
                entries = existingList.entries.filterNot { it.itemId == itemId } + entry,
            )
            if (!saveExclusionList(connectionId, updatedList)) return@withLock null

            synchronized(lock) {
                localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
            }
            val selectedIds = activeSelectedLibraryIds(repository?.connection(connectionId))
            saveIndex(
                connectionId = connectionId,
                index = currentIndex.copy(indexedAtEpochMs = nowMs(), libraries = nextLibraries),
                selectedLibraryIds = selectedIds,
                computeExactSummary = true,
            )
            repository?.notifyIndexUpdated()
            entry
        }
    }

    internal suspend fun excludedItems(connectionId: String): List<SmbExcludedEntry> = withContext(ioDispatcher) {
        loadExclusionList(connectionId).entries.sortedByDescending { it.excludedAtEpochMs }
    }

    internal suspend fun restoreExcludedItem(connectionId: String, itemId: String): Boolean = withContext(workDispatcher) {
        mutexFor(connectionId).withLock {
            val current = loadExclusionListOrNull(connectionId) ?: return@withLock false
            val filtered = current.entries.filterNot { it.itemId == itemId }
            if (filtered.size == current.entries.size) return@withLock false
            saveExclusionList(connectionId, SmbExclusionList(entries = filtered))
        }
    }

    internal suspend fun restoreAllExcludedItems(connectionId: String): Int = withContext(workDispatcher) {
        mutexFor(connectionId).withLock {
            val current = loadExclusionListOrNull(connectionId) ?: return@withLock 0
            val count = current.entries.size
            if (count == 0) return@withLock 0
            if (saveExclusionList(connectionId, SmbExclusionList())) count else 0
        }
    }

    private suspend fun loadExclusionList(connectionId: String): SmbExclusionList =
        loadExclusionListOrNull(connectionId) ?: SmbExclusionList()

    private suspend fun loadExclusionListOrNull(connectionId: String): SmbExclusionList? {
        synchronized(lock) {
            exclusionLists[connectionId]?.let { return it }
        }
        if (!useStreamingIndexRead) {
            return SmbExclusionList()
        }
        val loaded = withContext(ioDispatcher) {
            try {
                SmbIndexStorage.readExclusionsOrNull(connectionId, json)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                logW("Failed to load exclusions for $connectionId", err)
                null
            }
        } ?: return null
        synchronized(lock) {
            exclusionLists[connectionId] = loaded
        }
        return loaded
    }

    private suspend fun saveExclusionList(connectionId: String, list: SmbExclusionList): Boolean {
        val persisted = if (useStreamingIndexWrite) {
            withContext(ioDispatcher) {
                try {
                    SmbIndexStorage.writeExclusions(connectionId, list, json)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    logW("Failed to save exclusions for $connectionId", err)
                    false
                }
            }
        } else {
            true
        }
        if (!persisted) return false
        synchronized(lock) {
            if (list.entries.isEmpty()) exclusionLists.remove(connectionId)
            else exclusionLists[connectionId] = list
        }
        return true
    }

    private suspend fun excludedFilePathsFor(connectionId: String): Set<String> =
        loadExclusionList(connectionId).entries
            .flatMap { it.filePaths }
            .mapTo(mutableSetOf()) { normalizeSmbRelativePath(it).lowercase() }

    suspend fun refreshSingleItemLocalMetadata(
        connectionId: String,
        itemId: String,
    ): Pair<SmbSingleItemMetadataRefreshResult, MetaPreview?> = withContext(workDispatcher) {
        requireSupported()
        val session = repository?.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED)
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)

        mutexFor(connectionId).withLock {
            val currentIndex = cachedIndexOrLoad(connectionId)
                ?: throw ServerException(ServerFailure.NOT_FOUND, "SMB index not loaded for $connectionId")

            for ((libId, lib) in currentIndex.libraries) {
                val movieIndex = lib.movies.indexOfFirst { it.id == itemId }
                if (movieIndex >= 0) {
                    val outcome = indexer.refreshSingleMovieLocalMetadata(
                        location = location,
                        credentials = credentials,
                        libraryRoot = libId,
                        movie = lib.movies[movieIndex],
                    )
                    val nextMovies = lib.movies.toMutableList().apply { set(movieIndex, outcome.movie) }
                    val nextLib = lib.copy(
                        movies = nextMovies,
                        fileFingerprints = lib.fileFingerprints + outcome.updatedFingerprints,
                        indexedAtEpochMs = nowMs(),
                    )
                    if (useStreamingIndexWrite && outcome.updatedNfoEntries.isNotEmpty()) {
                        withContext(ioDispatcher) {
                            val sidecar = SmbIndexStorage.readNfoCache(connectionId, json).toMutableMap()
                            sidecar[libId] = sidecar[libId].orEmpty() + outcome.updatedNfoEntries
                            SmbIndexStorage.writeNfoCache(connectionId, sidecar, json)
                        }
                    }
                    synchronized(lock) {
                        localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
                    }
                    val updatedIndex = currentIndex.copy(
                        indexedAtEpochMs = nowMs(),
                        libraries = currentIndex.libraries + (libId to nextLib),
                    )
                    saveIndex(connectionId, updatedIndex, activeSelectedLibraryIds(session.connection), computeExactSummary = true)
                    val artPaths = listOfNotNull(
                        outcome.movie.localPosterPath,
                        outcome.movie.localBackdropPath,
                        outcome.movie.localLogoPath,
                    )
                    val preview = mapperFor(session, artPaths, nextLib.fileFingerprints).movieTitle(outcome.movie).preview
                    repository?.notifyIndexUpdated()
                    return@withLock outcome.result to preview
                }

                val seriesIndex = lib.series.indexOfFirst { it.id == itemId || it.episodes.any { ep -> ep.id == itemId } }
                if (seriesIndex >= 0) {
                    val outcome = indexer.refreshSingleSeriesLocalMetadata(
                        location = location,
                        credentials = credentials,
                        libraryRoot = libId,
                        series = lib.series[seriesIndex],
                    )
                    val nextSeries = lib.series.toMutableList().apply { set(seriesIndex, outcome.series) }
                    val nextLib = lib.copy(
                        series = nextSeries,
                        fileFingerprints = lib.fileFingerprints + outcome.updatedFingerprints,
                        indexedAtEpochMs = nowMs(),
                    )
                    if (useStreamingIndexWrite && outcome.updatedNfoEntries.isNotEmpty()) {
                        withContext(ioDispatcher) {
                            val sidecar = SmbIndexStorage.readNfoCache(connectionId, json).toMutableMap()
                            sidecar[libId] = sidecar[libId].orEmpty() + outcome.updatedNfoEntries
                            SmbIndexStorage.writeNfoCache(connectionId, sidecar, json)
                        }
                    }
                    synchronized(lock) {
                        localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
                    }
                    val updatedIndex = currentIndex.copy(
                        indexedAtEpochMs = nowMs(),
                        libraries = currentIndex.libraries + (libId to nextLib),
                    )
                    saveIndex(connectionId, updatedIndex, activeSelectedLibraryIds(session.connection), computeExactSummary = true)
                    val artPaths = buildList {
                        outcome.series.localPosterPath?.let(::add)
                        outcome.series.localBackdropPath?.let(::add)
                        outcome.series.localLogoPath?.let(::add)
                        addAll(outcome.series.localSeasonPosterPaths.values)
                    }
                    val preview = mapperFor(session, artPaths, nextLib.fileFingerprints).seriesTitle(outcome.series).preview
                    repository?.notifyIndexUpdated()
                    return@withLock outcome.result to preview
                }
            }

            throw ServerException(ServerFailure.NOT_FOUND, "SMB item $itemId not found")
        }
    }

    suspend fun reindexLibrary(
        connectionId: String,
        libraryId: String,
        forceRebuildMetadata: Boolean = false,
        retryMissingMetadata: Boolean = true,
    ): SmbIndexSummary = withContext(workDispatcher) {
        requireSupported()
        val session = repository?.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED)
        val normTarget = normalizeSmbRelativePath(libraryId)
        val targetLibrary = session.connection.libraries.firstOrNull {
            !it.browseOnly && normalizeSmbRelativePath(it.id).equals(normTarget, ignoreCase = true)
        } ?: throw ServerException(ServerFailure.NOT_FOUND, "Library '$libraryId' not found on ${session.connection.name}")
        if (forceRebuildMetadata) {
            synchronized(lock) {
                localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
            }
        }
        ensureLibraryIndexed(
            session = session,
            library = targetLibrary,
            forceRefresh = true,
            forceRebuildMetadata = forceRebuildMetadata,
            retryMissingMetadata = retryMissingMetadata,
        )
        val updatedIndex = cachedIndexOrLoad(connectionId) ?: SmbConnectionIndex()
        safeSummary(updatedIndex, activeSelectedLibraryIds(session.connection), preferExact = true)
    }

    private suspend fun pruneMissingFilesFromCachedIndex(
        session: ServerSession,
        index: SmbConnectionIndex,
    ): Pair<SmbConnectionIndex, Int> {
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        var totalRemoved = 0
        val nextLibraries = linkedMapOf<String, SmbIndexedLibrary>()

        for ((libId, lib) in index.libraries) {
            val libRoot = normalizeSmbRelativePath(libId)
            val rootEntries = transport.listDirectory(location, credentials, libRoot)

            val allParentDirs = linkedSetOf<String>()
            lib.movies.forEach { m ->
                m.files.forEach { f ->
                    allParentDirs += normalizeSmbRelativePath(f.relativePath).substringBeforeLast('/', "")
                }
            }
            lib.series.forEach { s ->
                s.episodes.forEach { ep ->
                    ep.files.forEach { f ->
                        allParentDirs += normalizeSmbRelativePath(f.relativePath).substringBeforeLast('/', "")
                    }
                }
            }

            val existingPathsByDir = HashMap<String, Set<String>>(allParentDirs.size)
            if (libRoot in allParentDirs) {
                existingPathsByDir[libRoot] = rootEntries
                    .asSequence()
                    .filterNot { it.isDirectory }
                    .map { normalizeSmbRelativePath(it.relativePath).lowercase() }
                    .toSet()
            }
            val dirsList = allParentDirs.filter { it != libRoot }
            if (dirsList.isNotEmpty()) {
                val dirResultsLock = Any()
                val nextDirIndex = AtomicInteger(0)
                val workerCount = minOf(CLEAN_DIR_WORKERS, dirsList.size)
                coroutineScope {
                    repeat(workerCount) {
                        launch {
                            while (true) {
                                val idx = nextDirIndex.getAndIncrement()
                                if (idx >= dirsList.size) break
                                val dir = dirsList[idx]
                                val filePaths: Set<String>? = try {
                                    val entries = transport.listDirectory(location, credentials, dir)
                                    entries
                                        .asSequence()
                                        .filterNot { it.isDirectory }
                                        .map { normalizeSmbRelativePath(it.relativePath).lowercase() }
                                        .toSet()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (se: ServerException) {
                                    when (se.failure) {
                                        ServerFailure.UNREACHABLE, ServerFailure.AUTH_REQUIRED -> throw se
                                        ServerFailure.NOT_FOUND -> emptySet()
                                        else -> null
                                    }
                                }
                                if (filePaths != null) {
                                    synchronized(dirResultsLock) {
                                        existingPathsByDir[dir] = filePaths
                                    }
                                }
                            }
                        }
                    }
                }
            }

            fun fileStillExists(file: SmbMediaFile): Boolean {
                val norm = normalizeSmbRelativePath(file.relativePath)
                val parent = norm.substringBeforeLast('/', "")
                val present = existingPathsByDir[parent] ?: return true
                return norm.lowercase() in present
            }

            var libRemoved = 0
            val removedPaths = mutableSetOf<String>()
            val nextMovies = lib.movies.mapNotNull { movie ->
                if (movie.files.isEmpty()) return@mapNotNull movie
                val kept = movie.files.filter { file ->
                    val ok = fileStillExists(file)
                    if (!ok) {
                        libRemoved++
                        removedPaths += file.relativePath
                    }
                    ok
                }
                when {
                    kept.isEmpty() -> null
                    kept.size == movie.files.size -> movie
                    else -> movie.copy(files = kept)
                }
            }
            val nextSeries = lib.series.mapNotNull { show ->
                val nextEpisodes = show.episodes.mapNotNull { ep ->
                    if (ep.files.isEmpty()) return@mapNotNull ep
                    val kept = ep.files.filter { file ->
                        val ok = fileStillExists(file)
                        if (!ok) {
                            libRemoved++
                            removedPaths += file.relativePath
                        }
                        ok
                    }
                    when {
                        kept.isEmpty() -> null
                        kept.size == ep.files.size -> ep
                        else -> ep.copy(files = kept)
                    }
                }
                when {
                    nextEpisodes.isEmpty() -> null
                    nextEpisodes == show.episodes -> show
                    else -> show.copy(episodes = nextEpisodes)
                }
            }
            if (libRemoved > 0) {
                totalRemoved += libRemoved
                nextLibraries[libId] = lib.copy(
                    movies = nextMovies,
                    series = nextSeries,
                    fileFingerprints = lib.fileFingerprints - removedPaths,
                    indexedAtEpochMs = nowMs(),
                )
            } else {
                nextLibraries[libId] = lib
            }
        }

        return if (totalRemoved > 0) {
            index.copy(indexedAtEpochMs = nowMs(), libraries = nextLibraries) to totalRemoved
        } else {
            index to 0
        }
    }

    fun indexSummary(connectionId: String): SmbIndexSummary? {
        _summaries.value[connectionId]?.let { return it }
        synchronized(lock) { getMemoryIndexLocked(connectionId) }?.let { cached ->
            val summary = safeSummary(cached, activeSelectedLibraryIds(repository?.connection(connectionId)), preferExact = !AppMemoryPressure.isConstrainedHeap())
            _summaries.update { it + (connectionId to summary) }
            return summary
        }
        val selectedIds = activeSelectedLibraryIds(repository?.connection(connectionId))
        if (useStreamingIndexRead) {
            val sidecar = runCatching { SmbIndexStorage.readSummary(connectionId, json) }
                .getOrNull()
                ?.takeIf { it.version == SMB_INDEX_VERSION && sidecarMatchesSelection(it, selectedIds) }
            if (sidecar != null) {
                val summary = sidecar.toSummary()
                _summaries.update { it + (connectionId to summary) }
                return summary
            }
        }
        val loaded = loadIndexFromCache(connectionId) ?: return null
        _summaries.value[connectionId]?.let { return it }
        val summary = safeSummary(loaded, selectedIds, preferExact = !AppMemoryPressure.isConstrainedHeap())
        _summaries.update { it + (connectionId to summary) }
        return summary
    }

    suspend fun onConnectionStateChanged(connectionId: String) = withContext(workDispatcher) {
        val repo = repository ?: return@withContext
        val connection = repo.connection(connectionId)
        val session = repo.session(connectionId)
        if (connection == null || !connection.enabled || session == null) return@withContext
        mutexFor(connectionId).withLock {
            val latestConn = repo.connection(connectionId) ?: return@withLock
            val current = cachedIndexOrLoad(connectionId) ?: return@withLock
            val selectedIds = activeSelectedLibraryIds(latestConn)
            val selectedKindById = latestConn.selectedLibraries.associate { it.id to it.kind }
            val keepLibrary: (String, SmbIndexedLibrary) -> Boolean = { id, lib ->
                selectedIds == null || (id in selectedIds && (selectedKindById[id]?.let { it == lib.kind } ?: true))
            }
            val pruned = if (current.libraries.any { (id, lib) -> !keepLibrary(id, lib) }) {
                current.copy(libraries = current.libraries.filter { (id, lib) -> keepLibrary(id, lib) }).also {
                    saveIndex(connectionId, it, selectedIds)
                    repo.notifyIndexUpdated()
                }
            } else {
                current
            }
            _summaries.update { it + (connectionId to safeSummary(pruned, selectedIds, preferExact = true)) }
        }
    }

    suspend fun reindex(
        connectionId: String,
        forceRebuildMetadata: Boolean = false,
        retryMissingMetadata: Boolean = forceRebuildMetadata,
    ): SmbIndexSummary = withContext(workDispatcher) {
        requireSupported()
        val session = repository?.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED)
        if (forceRebuildMetadata) {
            synchronized(lock) {
                localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
            }
        }
        val index = ensureAllSelectedLibrariesIndexed(
            session = session,
            forceRefresh = true,
            forceRebuildMetadata = forceRebuildMetadata,
            retryMissingMetadata = retryMissingMetadata,
        )
        safeSummary(index, activeSelectedLibraryIds(session.connection), preferExact = true)
    }

    internal suspend fun ensureLibraryIndexed(
        session: ServerSession,
        library: ServerLibrary,
        forceRefresh: Boolean,
        forceRebuildMetadata: Boolean = false,
        retryMissingMetadata: Boolean = forceRebuildMetadata,
    ): SmbIndexedLibrary {
        if (library.browseOnly) {
            return SmbIndexedLibrary(libraryId = library.id, name = library.name, kind = library.kind)
        }
        val connectionId = session.connection.id
        if (!forceRefresh) {
            val warmHit = synchronized(lock) {
                getMemoryIndexLocked(connectionId)?.libraries?.get(library.id)?.takeIf { it.kind == library.kind }
            }
            if (warmHit != null) return warmHit
        }
        return withContext(workDispatcher) {
            val startedGeneration = generationOf(connectionId)
            val mutex = mutexFor(connectionId)
            if (!forceRefresh) {
                val cachedIndex = loadOrCreateIndex(connectionId)
                val cachedLib = cachedIndex.libraries[library.id]
                if (cachedLib != null && cachedLib.kind == library.kind) {
                    return@withContext cachedLib
                }
            }
            mutex.withLock {
                val activeJob = currentCoroutineContext()[Job]
                if (activeJob != null) {
                    synchronized(lock) {
                        activeScanJobs.getOrPut(connectionId) { mutableSetOf() }.add(activeJob)
                    }
                }
                var scanStarted = false
                try {
                    var current = loadOrCreateIndex(connectionId)
                    val existing = current.libraries[library.id]
                    if (!forceRefresh && existing != null && existing.kind == library.kind) {
                        return@withLock existing
                    }
                    val location = SmbLocation.parse(session.connection.address).location
                    val credentials = SmbCredentials.decode(session.token)
                    val selectedIds = activeSelectedLibraryIds(session.connection)
                    val excludedPaths = browseOnlyPathsFor(session.connection)
                    val sidecarNfoMap = if (useStreamingIndexRead) {
                        withContext(ioDispatcher) { SmbIndexStorage.readNfoCache(connectionId, json) }.toMutableMap()
                    } else {
                        mutableMapOf()
                    }
                    val excludedFiles = excludedFilePathsFor(connectionId)
                    val previousLibNfo = sidecarNfoMap[library.id]?.takeIf { it.isNotEmpty() }
                    val partialSaveMutex = Mutex()
                    var savedPartially = false
                    var lastProgressEmitMs = 0L
                    var lastProgressPhase: SmbIndexPhase? = null
                    scanStarted = true
                    _indexFailures.update { it - connectionId }
                    try {
                        val rawUpdatedLibrary = indexer.indexLibrary(
                            connectionId = connectionId,
                            location = location,
                            credentials = credentials,
                            library = library,
                            previous = existing,
                            forceRefresh = forceRebuildMetadata,
                            excludedPaths = excludedPaths,
                            onProgress = { progressUpdate ->
                                if (generationOf(connectionId) == startedGeneration) {
                                    val now = nowMs()
                                    val phaseChanged = progressUpdate.phase != lastProgressPhase
                                    val finished = progressUpdate.phase == SmbIndexPhase.ENRICHING &&
                                        progressUpdate.totalToEnrich > 0 &&
                                        progressUpdate.enrichedItems >= progressUpdate.totalToEnrich
                                    if (phaseChanged || finished || now - lastProgressEmitMs >= PROGRESS_THROTTLE_MS) {
                                        lastProgressEmitMs = now
                                        lastProgressPhase = progressUpdate.phase
                                        _progress.update { it + (connectionId to progressUpdate) }
                                    }
                                }
                            },
                            onScanComplete = null,
                            onPartialSave = { partialRaw ->
                                if (generationOf(connectionId) == startedGeneration) {
                                    withContext(NonCancellable) {
                                        partialSaveMutex.withLock {
                                            if (generationOf(connectionId) != startedGeneration) return@withLock
                                            val partialToStore = if (useStreamingIndexWrite) {
                                                val nextNfo = partialRaw.nfoCache
                                                val existingNfo = sidecarNfoMap[library.id].orEmpty()
                                                val mergedNfo = if (nextNfo.isNotEmpty()) existingNfo + nextNfo else existingNfo
                                                if (nextNfo.isNotEmpty() && mergedNfo != existingNfo) {
                                                    sidecarNfoMap[library.id] = mergedNfo
                                                    val nfoSnapshot = sidecarNfoMap.toMap()
                                                    withContext(ioDispatcher) {
                                                        SmbIndexStorage.writeNfoCache(connectionId, nfoSnapshot, json)
                                                    }
                                                }
                                                if (nextNfo.isNotEmpty()) partialRaw.copy(nfoCache = emptyMap()) else partialRaw
                                            } else {
                                                partialRaw
                                            }
                                            current = current.copy(
                                                indexedAtEpochMs = nowMs(),
                                                libraries = current.libraries + (library.id to partialToStore),
                                                negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                                            )
                                            saveIndex(connectionId, current, selectedIds, computeExactSummary = false)
                                            savedPartially = true
                                        }
                                    }
                                }
                            },
                            previousNfoCacheOverride = previousLibNfo,
                            retryNegativeCache = retryMissingMetadata,
                            forceRebuildMetadata = forceRebuildMetadata,
                            excludedFilePaths = excludedFiles,
                        )
                        val updatedLibrary = if (useStreamingIndexWrite) {
                            if (rawUpdatedLibrary.nfoCache.isNotEmpty()) {
                                sidecarNfoMap[library.id] = rawUpdatedLibrary.nfoCache
                                rawUpdatedLibrary.copy(nfoCache = emptyMap())
                            } else {
                                sidecarNfoMap.remove(library.id)
                                rawUpdatedLibrary
                            }
                        } else {
                            rawUpdatedLibrary
                        }
                        if (generationOf(connectionId) == startedGeneration) {
                            val libraryChanged = existing == null ||
                                updatedLibrary.kind != existing.kind ||
                                updatedLibrary.metadataSchemaVersion != existing.metadataSchemaVersion ||
                                updatedLibrary.metadataPolicyKey != existing.metadataPolicyKey ||
                                updatedLibrary.fileFingerprints != existing.fileFingerprints ||
                                updatedLibrary.movies != existing.movies ||
                                updatedLibrary.series != existing.series
                            if (libraryChanged || savedPartially) {
                                if (useStreamingIndexWrite) {
                                    val nfoSnapshot = partialSaveMutex.withLock { sidecarNfoMap.toMap() }
                                    withContext(ioDispatcher) {
                                        SmbIndexStorage.writeNfoCache(connectionId, nfoSnapshot, json)
                                    }
                                }
                                val updatedIndex = current.copy(
                                    indexedAtEpochMs = nowMs(),
                                    libraries = current.libraries + (library.id to updatedLibrary),
                                    negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                                )
                                saveIndex(connectionId, updatedIndex, selectedIds)
                                repository?.notifyIndexUpdated()
                            }
                        }
                        updatedLibrary
                    } catch (error: Throwable) {
                        if (error !is CancellationException) {
                            val failure = (error as? ServerException)?.failure ?: ServerFailure.FAILED
                            _indexFailures.update { it + (connectionId to failure) }
                            AppDiagnostics.recordError("SmbProvider", "Failed indexing ${library.name}: ${error.message}", error)
                        } else if (savedPartially && generationOf(connectionId) == startedGeneration) {
                            withContext(NonCancellable) {
                                repository?.notifyIndexUpdated()
                            }
                        }
                        throw error
                    }
                } finally {
                    if (activeJob != null) {
                        synchronized(lock) {
                            activeScanJobs[connectionId]?.let { set ->
                                set.remove(activeJob)
                                if (set.isEmpty()) activeScanJobs.remove(connectionId)
                            }
                            demoteIdleMemoryIndexLocked(connectionId)
                        }
                    }
                    if (scanStarted) {
                        _progress.update { it - connectionId }
                    }
                }
            }
        }
    }

    private suspend fun ensureAllSelectedLibrariesIndexed(
        session: ServerSession,
        forceRefresh: Boolean,
        forceRebuildMetadata: Boolean = false,
        retryMissingMetadata: Boolean = forceRebuildMetadata,
    ): SmbConnectionIndex {
        val connectionId = session.connection.id
        val selected = session.connection.selectedLibraries
        if (!forceRefresh) {
            val warmHit = synchronized(lock) {
                val cached = getMemoryIndexLocked(connectionId)
                if (cached != null &&
                    selected.none { lib ->
                        val c = cached.libraries[lib.id]
                        c == null || c.kind != lib.kind
                    }
                ) {
                    cached
                } else {
                    null
                }
            }
            if (warmHit != null) return warmHit
        }
        return withContext(workDispatcher) {
            val startedGeneration = generationOf(connectionId)
            val selectedIds = activeSelectedLibraryIds(session.connection)
            val mutex = mutexFor(connectionId)

            if (!forceRefresh) {
                val current = loadOrCreateIndex(connectionId)
                val needsScan = selected.any { lib ->
                    val cached = current.libraries[lib.id]
                    cached == null || cached.kind != lib.kind
                }
                if (!needsScan) return@withContext current
                if (mutex.isLocked && current.libraries.isNotEmpty()) {
                    return@withContext current
                }
            }

            mutex.withLock {
                val activeJob = currentCoroutineContext()[Job]
                if (activeJob != null) {
                    synchronized(lock) {
                        activeScanJobs.getOrPut(connectionId) { mutableSetOf() }.add(activeJob)
                    }
                }
                var scanStarted = false
                try {
                    var index = loadOrCreateIndex(connectionId)
                    if (!forceRefresh && selected.none { lib ->
                        val cached = index.libraries[lib.id]
                        cached == null || cached.kind != lib.kind
                    }) {
                        return@withLock index
                    }
                    val location = SmbLocation.parse(session.connection.address).location
                    val credentials = SmbCredentials.decode(session.token)
                    val excludedPaths = browseOnlyPathsFor(session.connection)
                    val excludedFiles = excludedFilePathsFor(connectionId)
                    val sidecarNfoMap = if (useStreamingIndexRead) {
                        withContext(ioDispatcher) { SmbIndexStorage.readNfoCache(connectionId, json) }.toMutableMap()
                    } else {
                        mutableMapOf()
                    }
                    var nfoSidecarDirty = false
                    var needsFinalPersist = false
                    var savedPartially = false
                    val partialSaveMutex = Mutex()
                    val selectedKeySet = selected.mapTo(mutableSetOf()) { it.id }
                    val updatedLibs = index.libraries
                        .filterKeys { it in selectedKeySet }
                        .toMutableMap()
                    var lastProgressEmitMs = 0L
                    var lastProgressPhase: SmbIndexPhase? = null
                    scanStarted = true
                    _indexFailures.update { it - connectionId }
                    try {
                        val hadStaleLibraries = index.libraries.keys.any { it !in selectedKeySet }
                        if (hadStaleLibraries && useStreamingIndexWrite) {
                            if (sidecarNfoMap.keys.retainAll(selectedKeySet)) {
                                nfoSidecarDirty = true
                            }
                        }
                        var lastPersistAtMs = nowMs()
                        selected.forEachIndexed { libIdx, library ->
                            if (generationOf(connectionId) != startedGeneration) return@forEachIndexed
                            val existing = updatedLibs[library.id]
                            if (!forceRefresh && existing != null && existing.kind == library.kind) return@forEachIndexed
                            val previousLibNfo = sidecarNfoMap[library.id]?.takeIf { it.isNotEmpty() }
                            var libSavedPartially = false
                            val rawScanned = indexer.indexLibrary(
                                connectionId = connectionId,
                                location = location,
                                credentials = credentials,
                                library = library,
                                previous = existing,
                                forceRefresh = forceRebuildMetadata,
                                excludedPaths = excludedPaths,
                                onProgress = { progressUpdate ->
                                    if (generationOf(connectionId) == startedGeneration) {
                                        val now = nowMs()
                                        val phaseChanged = progressUpdate.phase != lastProgressPhase
                                        val finished = progressUpdate.phase == SmbIndexPhase.ENRICHING &&
                                            progressUpdate.totalToEnrich > 0 &&
                                            progressUpdate.enrichedItems >= progressUpdate.totalToEnrich
                                        if (phaseChanged || finished || now - lastProgressEmitMs >= PROGRESS_THROTTLE_MS) {
                                            lastProgressEmitMs = now
                                            lastProgressPhase = progressUpdate.phase
                                            _progress.update { it + (connectionId to progressUpdate) }
                                        }
                                    }
                                },
                                onScanComplete = null,
                                onPartialSave = { partialRaw ->
                                    if (generationOf(connectionId) == startedGeneration) {
                                        withContext(NonCancellable) {
                                            partialSaveMutex.withLock {
                                                if (generationOf(connectionId) != startedGeneration) return@withLock
                                                val partialToStore = if (useStreamingIndexWrite) {
                                                    val nextNfo = partialRaw.nfoCache
                                                    val existingNfo = sidecarNfoMap[library.id].orEmpty()
                                                    val mergedNfo = if (nextNfo.isNotEmpty()) existingNfo + nextNfo else existingNfo
                                                    if (nextNfo.isNotEmpty() && mergedNfo != existingNfo) {
                                                        sidecarNfoMap[library.id] = mergedNfo
                                                        val nfoSnapshot = sidecarNfoMap.toMap()
                                                        withContext(ioDispatcher) {
                                                            SmbIndexStorage.writeNfoCache(connectionId, nfoSnapshot, json)
                                                        }
                                                        nfoSidecarDirty = false
                                                    }
                                                    if (nextNfo.isNotEmpty()) partialRaw.copy(nfoCache = emptyMap()) else partialRaw
                                                } else {
                                                    partialRaw
                                                }
                                                updatedLibs[library.id] = partialToStore
                                                index = index.copy(
                                                    indexedAtEpochMs = nowMs(),
                                                    libraries = updatedLibs.toMap(),
                                                    negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                                                )
                                                saveIndex(connectionId, index, selectedIds, computeExactSummary = false)
                                                savedPartially = true
                                                libSavedPartially = true
                                                lastPersistAtMs = nowMs()
                                                needsFinalPersist = false
                                            }
                                        }
                                    }
                                },
                                previousNfoCacheOverride = previousLibNfo,
                                retryNegativeCache = retryMissingMetadata,
                                forceRebuildMetadata = forceRebuildMetadata,
                                excludedFilePaths = excludedFiles,
                            )
                            val scanned = if (useStreamingIndexWrite) {
                                val nextNfo = rawScanned.nfoCache
                                if (nextNfo != sidecarNfoMap[library.id].orEmpty()) {
                                    if (nextNfo.isNotEmpty()) sidecarNfoMap[library.id] = nextNfo
                                    else sidecarNfoMap.remove(library.id)
                                    nfoSidecarDirty = true
                                }
                                if (nextNfo.isNotEmpty()) rawScanned.copy(nfoCache = emptyMap()) else rawScanned
                            } else {
                                rawScanned
                            }
                            val libraryChanged = existing == null ||
                                scanned.kind != existing.kind ||
                                scanned.metadataSchemaVersion != existing.metadataSchemaVersion ||
                                scanned.metadataPolicyKey != existing.metadataPolicyKey ||
                                scanned.fileFingerprints != existing.fileFingerprints ||
                                scanned.movies != existing.movies ||
                                scanned.series != existing.series
                            if (libraryChanged || libSavedPartially) {
                                needsFinalPersist = true
                                updatedLibs[library.id] = scanned
                                index = index.copy(
                                    indexedAtEpochMs = nowMs(),
                                    libraries = updatedLibs.toMap(),
                                    negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                                )
                                if (generationOf(connectionId) == startedGeneration && selected.size > 1) {
                                    val isNotLast = libIdx < selected.lastIndex
                                    val itemCount = scanned.movies.size + scanned.series.size
                                    val elapsedSincePersist = (nowMs() - lastPersistAtMs).coerceAtLeast(0L)
                                    if (isNotLast &&
                                        (elapsedSincePersist >= PROGRESSIVE_PERSIST_INTERVAL_MS || itemCount >= PROGRESSIVE_PERSIST_ITEM_THRESHOLD)
                                    ) {
                                        if (useStreamingIndexWrite && nfoSidecarDirty) {
                                            val nfoSnapshot = partialSaveMutex.withLock { sidecarNfoMap.toMap() }
                                            withContext(ioDispatcher) {
                                                SmbIndexStorage.writeNfoCache(connectionId, nfoSnapshot, json)
                                            }
                                            nfoSidecarDirty = false
                                        }
                                        saveIndex(connectionId, index, selectedIds, computeExactSummary = false)
                                        savedPartially = true
                                        lastPersistAtMs = nowMs()
                                        needsFinalPersist = false
                                    } else {
                                        synchronized(lock) { putMemoryIndexLocked(connectionId, index) }
                                        _summaries.update { it + (connectionId to fastSummary(index, selectedIds)) }
                                    }
                                }
                            }
                        }
                        if (generationOf(connectionId) == startedGeneration) {
                            if (needsFinalPersist || hadStaleLibraries) {
                                if (useStreamingIndexWrite && nfoSidecarDirty) {
                                    val nfoSnapshot = partialSaveMutex.withLock { sidecarNfoMap.toMap() }
                                    withContext(ioDispatcher) {
                                        SmbIndexStorage.writeNfoCache(connectionId, nfoSnapshot, json)
                                    }
                                }
                                index = index.copy(
                                    indexedAtEpochMs = nowMs(),
                                    libraries = updatedLibs.toMap(),
                                    negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                                )
                                saveIndex(connectionId, index, selectedIds, computeExactSummary = true)
                                repository?.notifyIndexUpdated()
                            } else if (savedPartially) {
                                if (useStreamingIndexWrite && nfoSidecarDirty) {
                                    val nfoSnapshot = partialSaveMutex.withLock { sidecarNfoMap.toMap() }
                                    withContext(ioDispatcher) {
                                        SmbIndexStorage.writeNfoCache(connectionId, nfoSnapshot, json)
                                    }
                                }
                                val finalSummary = safeSummary(index, selectedIds, preferExact = true)
                                _summaries.update { it + (connectionId to finalSummary) }
                                if (useStreamingIndexWrite) {
                                    withContext(ioDispatcher) {
                                        runCatching {
                                            SmbIndexStorage.writeSummary(
                                                connectionId,
                                                buildSummarySidecar(index, finalSummary),
                                                json,
                                            )
                                        }
                                    }
                                }
                                repository?.notifyIndexUpdated()
                            }
                        }
                        index
                    } catch (error: Throwable) {
                        if (error is CancellationException) {
                            if (generationOf(connectionId) == startedGeneration && (needsFinalPersist || nfoSidecarDirty || savedPartially)) {
                                withContext(NonCancellable) {
                                    if (useStreamingIndexWrite && nfoSidecarDirty) {
                                        val nfoSnapshot = partialSaveMutex.withLock { sidecarNfoMap.toMap() }
                                        withContext(ioDispatcher) {
                                            SmbIndexStorage.writeNfoCache(connectionId, nfoSnapshot, json)
                                        }
                                    }
                                    if (needsFinalPersist) {
                                        index = index.copy(
                                            indexedAtEpochMs = nowMs(),
                                            libraries = updatedLibs.toMap(),
                                            negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                                        )
                                        saveIndex(connectionId, index, selectedIds)
                                        repository?.notifyIndexUpdated()
                                    } else if (savedPartially) {
                                        repository?.notifyIndexUpdated()
                                    }
                                }
                            }
                        } else {
                            val failure = (error as? ServerException)?.failure ?: ServerFailure.FAILED
                            _indexFailures.update { it + (connectionId to failure) }
                            AppDiagnostics.recordError("SmbProvider", "SMB indexing failed for ${session.connection.name}: ${error.message}", error)
                            if (savedPartially && generationOf(connectionId) == startedGeneration) {
                                withContext(NonCancellable) {
                                    repository?.notifyIndexUpdated()
                                }
                            }
                        }
                        throw error
                    }
                } finally {
                    if (activeJob != null) {
                        synchronized(lock) {
                            activeScanJobs[connectionId]?.let { set ->
                                set.remove(activeJob)
                                if (set.isEmpty()) activeScanJobs.remove(connectionId)
                            }
                            demoteIdleMemoryIndexLocked(connectionId)
                        }
                    }
                    if (scanStarted) {
                        _progress.update { it - connectionId }
                    }
                }
            }
        }
    }

    private suspend fun enrichSeriesEpisodesIfNeeded(
        session: ServerSession,
        library: SmbIndexedLibrary,
        series: SmbIndexedSeries,
    ): SmbIndexedSeries {
        val settings = metadataSettingsProvider()
        if (settings.mode == LocalMetadataMode.LOCAL_ONLY) return series
        val tmdbId = series.externalIds.tmdb ?: return series
        if (!enricher.isConfigured()) return series
        val preferLocal = settings.mode == LocalMetadataMode.LOCAL_FIRST
        val seasonsNeeded = if (preferLocal) {
            series.episodes
                .groupBy { it.season }
                .filter { (seasonNum, eps) ->
                    seasonNum !in series.enrichedSeasons && eps.any { ep ->
                        val hasThumb = (settings.preferLocalArtwork && !ep.localThumbnailPath.isNullOrBlank()) ||
                            !ep.thumbnailUrl.isNullOrBlank()
                        !ep.hasLocalNfo ||
                            ep.title.isNullOrBlank() ||
                            ep.overview.isNullOrBlank() ||
                            !hasThumb
                    }
                }
                .keys
                .toList()
        } else {
            series.episodes.map { it.season }.distinct().filterNot { it in series.enrichedSeasons }
        }
        if (seasonsNeeded.isEmpty()) return series

        val connectionId = session.connection.id
        val startedGeneration = generationOf(connectionId)
        val seasonData = mutableMapOf<Int, Map<Int, SmbEpisodeMetadata>>()
        for (seasonNum in seasonsNeeded) {
            val fetched = runCatching { enricher.fetchSeasonEpisodes(tmdbId, seasonNum) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
                .orEmpty()
            if (fetched.isNotEmpty()) {
                seasonData[seasonNum] = fetched
            }
        }
        if (seasonData.isEmpty()) return series

        val updatedEpisodes = series.episodes.map { ep ->
            val meta = seasonData[ep.season]?.get(ep.episode) ?: return@map ep
            if (preferLocal) {
                ep.copy(
                    title = ep.title?.takeIf { it.isNotBlank() } ?: meta.title,
                    overview = ep.overview?.takeIf { it.isNotBlank() } ?: meta.overview,
                    airDate = ep.airDate?.takeIf { it.isNotBlank() } ?: meta.airDate,
                    thumbnailUrl = ep.thumbnailUrl?.takeIf { it.isNotBlank() } ?: meta.thumbnailUrl,
                    runtimeMinutes = ep.runtimeMinutes ?: meta.runtimeMinutes,
                    rating = ep.rating ?: meta.rating,
                )
            } else {
                ep.copy(
                    title = meta.title ?: ep.title,
                    overview = meta.overview ?: ep.overview,
                    airDate = meta.airDate ?: ep.airDate,
                    thumbnailUrl = meta.thumbnailUrl ?: ep.thumbnailUrl,
                    runtimeMinutes = meta.runtimeMinutes ?: ep.runtimeMinutes,
                    rating = meta.rating ?: ep.rating,
                )
            }
        }
        val updatedSeries = series.copy(
            episodes = updatedEpisodes,
            enrichedSeasons = series.enrichedSeasons + seasonData.keys,
        )

        mutexFor(connectionId).withLock {
            if (generationOf(connectionId) != startedGeneration) return@withLock
            val current = loadOrCreateIndex(connectionId)
            val lib = current.libraries[library.libraryId] ?: return@withLock
            val nextLib = lib.copy(
                series = lib.series.map { if (it.id == series.id) updatedSeries else it },
            )
            saveIndex(connectionId, current.copy(libraries = current.libraries + (library.libraryId to nextLib)))
        }
        return updatedSeries
    }

    private suspend fun autoDiscoverFolders(
        location: SmbLocation,
        credentials: SmbCredentials,
    ): List<SmbFolderConfig> {
        val entries = transport.listDirectory(location, credentials, relativePath = "")
        val dirs = entries
            .filter { it.isDirectory && !SmbFilenameParser.isIgnoredDirectory(it.name) }
            .sortedBy { it.name.lowercase() }
        val directVideos = entries.filter {
            !it.isDirectory && SmbFilenameParser.isVideoFile(it.name) && !SmbFilenameParser.isJunkVideoFile(it.name, it.sizeBytes)
        }

        val hasSeasonDir = dirs.any { SmbFilenameParser.parseSeasonFolderNumber(it.name) != null }
        val hasSeasonHintDir = dirs.any {
            val (stripped, seasonHint) = SmbFilenameParser.extractShowTitleAndSeasonHint(it.name)
            val hasYear = SmbFilenameParser.parseTitleAndYear(it.name).second != null
            (seasonHint != null && stripped.isNotBlank()) ||
                (!hasYear && SmbFilenameParser.stripBareTrailingSeriesMarker(it.name).second)
        }
        val hasLibraryNamedDir = dirs.any { dir ->
            val trimmedName = dir.name.trim()
            val (stripped, seasonHint) = SmbFilenameParser.extractShowTitleAndSeasonHint(trimmedName)
            val hasSeasonHint = SmbFilenameParser.parseSeasonFolderNumber(trimmedName) != null ||
                seasonHint != null ||
                SmbFilenameParser.stripBareTrailingSeriesMarker(trimmedName).second ||
                (stripped.isNotBlank() && stripped.length < trimmedName.length)
            val looksLikeMediaFolder = SmbFilenameParser.parseTitleAndYear(trimmedName).second != null ||
                SmbFilenameParser.extractExternalIds(trimmedName).hasAny
            !hasSeasonHint &&
                !looksLikeMediaFolder &&
                SmbFilenameParser.inferLibraryKindFromFolderName(trimmedName) != ServerMediaKind.MIXED
        }
        val rootKind = SmbFilenameParser.inferLibraryKindFromFolderName(location.defaultLibraryName)
        val movieYearFolderCount = dirs.count { dir ->
            SmbFilenameParser.parseTitleAndYear(dir.name).second != null
        }
        val looksLikeTitleListing = !hasLibraryNamedDir && (
            rootKind != ServerMediaKind.MIXED ||
                hasSeasonHintDir ||
                (dirs.isNotEmpty() && movieYearFolderCount * 2 >= dirs.size) ||
                dirs.size > 12
            )

        if (dirs.isEmpty() || directVideos.isNotEmpty() || hasSeasonDir || looksLikeTitleListing) {
            val resolvedRootKind = if (hasSeasonHintDir && rootKind == ServerMediaKind.MIXED) {
                ServerMediaKind.SERIES
            } else {
                rootKind
            }
            return listOf(
                SmbFolderConfig(
                    path = "",
                    name = location.defaultLibraryName,
                    kind = resolvedRootKind,
                    selected = true,
                ),
            )
        }

        return dirs.map { dir ->
            SmbFolderConfig(
                path = dir.relativePath,
                name = dir.name,
                kind = SmbFilenameParser.inferLibraryKindFromFolderName(dir.name),
                selected = true,
            )
        }
    }

    private suspend fun mapperFor(
        session: ServerSession,
        localArtPaths: List<String> = emptyList(),
        fileFingerprints: Map<String, SmbFileFingerprint> = emptyMap(),
    ): SmbMapper {
        val connectionId = session.connection.id
        val preferLocalArtwork = metadataSettingsProvider().preferLocalArtwork
        val authFingerprint = "${session.connection.address}|${session.token}"
        val credentialsChanged = synchronized(lock) {
            val previous = connectionAuthFingerprints[connectionId]
            if (previous != null && previous != authFingerprint) {
                localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
                connectionAuthFingerprints[connectionId] = authFingerprint
                true
            } else {
                connectionAuthFingerprints[connectionId] = authFingerprint
                false
            }
        }
        if (credentialsChanged) {
            transport.releaseConnectionStreams(connectionId)
        }

        fun versionFor(localPath: String): String? {
            if (fileFingerprints.isEmpty()) return null
            val fp = fileFingerprints[localPath]
                ?: fileFingerprints[normalizeSmbRelativePath(localPath)]
                ?: return null
            if (fp.sizeBytes <= 0L && fp.lastModifiedEpochMs <= 0L) return null
            return "${fp.sizeBytes}_${fp.lastModifiedEpochMs}"
        }

        val location = runCatching { SmbLocation.parse(session.connection.address).location }.getOrNull()
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull()

        if (location != null && credentials != null) {
            val probePath = localArtPaths.firstOrNull() ?: "poster.jpg"
            val supportsStateless = runCatching {
                transport.buildArtworkUrl(connectionId, location, credentials, probePath) != null
            }.getOrDefault(false)
            if (supportsStateless) {
                return SmbMapper(
                    connectionId = connectionId,
                    preferLocalArtwork = preferLocalArtwork,
                ) { localPath ->
                    if (localPath.isNullOrBlank()) return@SmbMapper null
                    runCatching {
                        val url = transport.buildArtworkUrl(connectionId, location, credentials, localPath)
                        if (url != null) SmbArtworkLink.withVersion(url, versionFor(localPath)) else null
                    }.getOrNull()
                }
            }
        }

        val batchResolvedUrls = if (localArtPaths.isNotEmpty() && location != null && credentials != null) {
            val distinctPaths = localArtPaths.distinct()
            val resolved = HashMap<String, String>(distinctPaths.size)
            for (artPath in distinctPaths) {
                val cacheKey = "$connectionId|$artPath"
                val existing = synchronized(lock) { localArtUrls[cacheKey]?.second }
                if (existing != null) {
                    resolved[artPath] = existing
                } else {
                    runCatching {
                        transport.openStreamUrl(
                            connectionId = connectionId,
                            location = location,
                            credentials = credentials,
                            relativePath = artPath,
                            fileName = artPath.substringAfterLast('/'),
                            sizeBytes = null,
                        )
                    }.getOrNull()?.let { handle ->
                        resolved[artPath] = handle.url
                        synchronized(lock) {
                            localArtUrls[cacheKey] = handle.token to handle.url
                        }
                    }
                }
            }
            resolved
        } else {
            emptyMap()
        }
        return SmbMapper(
            connectionId = connectionId,
            preferLocalArtwork = preferLocalArtwork,
        ) { localPath ->
            if (localPath.isNullOrBlank()) return@SmbMapper null
            val base = batchResolvedUrls[localPath] ?: synchronized(lock) { localArtUrls["$connectionId|$localPath"]?.second }
            if (base != null) SmbArtworkLink.withVersion(base, versionFor(localPath)) else null
        }
    }

    private sealed interface PageItem {
        val id: String
        val sortName: String

        data class Movie(val movie: SmbIndexedMovie) : PageItem {
            override val id: String get() = movie.id
            override val sortName: String get() = movie.displayTitle.lowercase()
        }

        data class Series(val series: SmbIndexedSeries) : PageItem {
            override val id: String get() = series.id
            override val sortName: String get() = series.displayTitle.lowercase()
        }
    }

    private fun orderedPageItems(
        indexed: SmbIndexedLibrary,
        kind: ServerMediaKind,
    ): List<PageItem> = when (kind) {
        ServerMediaKind.MOVIE -> indexed.movies.map(PageItem::Movie)
        ServerMediaKind.SERIES -> indexed.series.map(PageItem::Series)
        else -> (indexed.movies.map(PageItem::Movie) + indexed.series.map(PageItem::Series))
            .sortedBy { it.sortName }
    }

    private fun findMediaFile(
        index: SmbConnectionIndex,
        itemId: String,
        mediaSourceId: String?,
    ): SmbMediaFile? {
        for (lib in index.libraries.values) {
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                return movie.files.firstOrNull { it.relativePath == mediaSourceId } ?: movie.files.firstOrNull()
            }
            for (series in lib.series) {
                series.episodes.firstOrNull { it.id == itemId }?.let { ep ->
                    return ep.files.firstOrNull { it.relativePath == mediaSourceId } ?: ep.files.firstOrNull()
                }
            }
        }
        return null
    }

    private fun scoreSearchMatch(
        normQuery: String,
        queryTokens: List<String>,
        title: String,
        originalTitle: String?,
        parsedTitle: String,
        year: Int?,
    ): Int {
        val candidates = listOfNotNull(title, originalTitle, parsedTitle)
            .map(SmbFilenameParser::normalizeTitleKey)
            .filter { it.isNotEmpty() }
            .distinct()
        var best = 0
        for (candidate in candidates) {
            val score = when {
                candidate == normQuery -> 100
                candidate.startsWith(normQuery) -> 80
                candidate.contains(normQuery) -> 60
                queryTokens.all { token -> candidate.contains(token) || (year != null && token == year.toString()) } -> 40
                else -> 0
            }
            if (score > best) best = score
        }
        return best
    }

    private sealed interface DecodedIndexResult {
        data class Loaded(val index: SmbConnectionIndex, val migrated: Boolean) : DecodedIndexResult
        data object NotFound : DecodedIndexResult
        data class Failed(val error: Throwable, val message: String) : DecodedIndexResult
    }

    internal fun cachedIndexOrLoad(connectionId: String): SmbConnectionIndex? {
        synchronized(lock) { getMemoryIndexLocked(connectionId) }?.let { return it }
        return loadIndexFromCache(connectionId)
    }

    internal fun hasIncompleteLibrary(
        connectionId: String,
        selectedLibraryIds: Set<String>? = null,
    ): Boolean {
        if (_indexFailures.value[connectionId] != null) return true
        val hasActiveScan = synchronized(lock) { !activeScanJobs[connectionId].isNullOrEmpty() }
        if (hasActiveScan) return true
        val index = cachedIndexOrLoad(connectionId) ?: return true
        val targetIds = selectedLibraryIds?.takeIf { it.isNotEmpty() }
        if (targetIds != null) {
            for (libId in targetIds) {
                val lib = index.libraries[libId] ?: return true
                if (lib.metadataSchemaVersion == 0 && lib.fileFingerprints.isEmpty()) return true
            }
            return false
        }
        return index.libraries.values.any { it.metadataSchemaVersion == 0 && it.fileFingerprints.isEmpty() }
    }

    internal fun activeSavedIdentities(connection: ServerConnection): Set<String>? {
        val selectedLibs = connection.selectedLibraries.filter { it.kind != ServerMediaKind.COLLECTION }
        if (selectedLibs.isEmpty()) return null
        val selectedIds = selectedLibs.mapTo(mutableSetOf()) { it.id }
        if (hasIncompleteLibrary(connection.id, selectedIds)) return null
        val index = cachedIndexOrLoad(connection.id) ?: return null
        val identities = HashSet<String>()
        for (selectedLib in selectedLibs) {
            val lib = index.libraries[selectedLib.id] ?: return null
            if (lib.kind != selectedLib.kind) return null
            if (lib.kind != ServerMediaKind.SERIES) {
                for (movie in lib.movies) {
                    identities.add(
                        librarySyncIdentity(
                            ServerItemRef(connection.id, movie.id).encode(),
                            ServerMediaKind.MOVIE.contentType,
                        )
                    )
                }
            }
            if (lib.kind != ServerMediaKind.MOVIE) {
                for (series in lib.series) {
                    identities.add(
                        librarySyncIdentity(
                            ServerItemRef(connection.id, series.id).encode(),
                            ServerMediaKind.SERIES.contentType,
                        )
                    )
                }
            }
        }
        return identities.takeIf { it.isNotEmpty() }
    }

    private fun loadOrCreateIndex(connectionId: String): SmbConnectionIndex {
        synchronized(lock) { getMemoryIndexLocked(connectionId) }?.let { return it }
        return when (val result = loadIndexFromCacheResult(connectionId)) {
            is SmbIndexLoadResult.Loaded -> result.index
            SmbIndexLoadResult.NotFound -> SmbConnectionIndex()
            is SmbIndexLoadResult.Failed -> throw ServerException(
                failure = ServerFailure.FAILED,
                message = result.message,
                cause = result.error,
            )
        }
    }

    private fun loadIndexFromCache(connectionId: String): SmbConnectionIndex? =
        (loadIndexFromCacheResult(connectionId) as? SmbIndexLoadResult.Loaded)?.index

    private fun loadIndexFromCacheResult(connectionId: String): SmbIndexLoadResult {
        val perConnLock = synchronized(lock) {
            connectionLoadLocks.getOrPut(connectionId) { Any() }
        }
        return synchronized(perConnLock) {
            synchronized(lock) { getMemoryIndexLocked(connectionId) }?.let {
                return@synchronized SmbIndexLoadResult.Loaded(it)
            }
            val (decoded, migrated) = when (val decodeResult = decodeAndMigrateIndex(connectionId)) {
                is DecodedIndexResult.Loaded -> decodeResult.index to decodeResult.migrated
                DecodedIndexResult.NotFound -> return@synchronized SmbIndexLoadResult.NotFound
                is DecodedIndexResult.Failed -> return@synchronized SmbIndexLoadResult.Failed(
                    error = decodeResult.error,
                    message = decodeResult.message,
                )
            }
            synchronized(lock) { putMemoryIndexLocked(connectionId, decoded) }
            if (migrated) {
                runCatching {
                    if (useStreamingIndexWrite) {
                        SmbIndexStorage.writeIndex(connectionId, decoded, json)
                    } else {
                        indexStorageWrite(connectionId, json.encodeToString(SmbConnectionIndex.serializer(), decoded))
                    }
                }.onFailure { err ->
                    logW("Failed to persist migrated SMB index for $connectionId: ${err.message}")
                }
            }
            val selectedIds = activeSelectedLibraryIds(repository?.connection(connectionId))
            val existingMemSummary = _summaries.value[connectionId]
            val memSummaryValid = !migrated &&
                existingMemSummary != null &&
                (decoded.indexedAtEpochMs == 0L || existingMemSummary.indexedAtEpochMs == decoded.indexedAtEpochMs)
            if (!memSummaryValid) {
                val diskSidecar = if (useStreamingIndexRead && !migrated) {
                    runCatching { SmbIndexStorage.readSummary(connectionId, json) }
                        .getOrNull()
                        ?.takeIf {
                            it.version == SMB_INDEX_VERSION &&
                                (decoded.indexedAtEpochMs == 0L || it.indexedAtEpochMs == decoded.indexedAtEpochMs) &&
                                sidecarMatchesSelection(it, selectedIds)
                        }
                } else {
                    null
                }
                if (diskSidecar != null) {
                    _summaries.update { it + (connectionId to diskSidecar.toSummary()) }
                } else {
                    val summary = safeSummary(
                        index = decoded,
                        selectedLibraryIds = selectedIds,
                        preferExact = !AppMemoryPressure.isConstrainedHeap(),
                    )
                    _summaries.update { it + (connectionId to summary) }
                    if (useStreamingIndexWrite) {
                        runCatching {
                            SmbIndexStorage.writeSummary(
                                connectionId,
                                buildSummarySidecar(decoded, summary),
                                json,
                            )
                        }
                    }
                }
            }
            SmbIndexLoadResult.Loaded(decoded)
        }
    }

    private fun decodeAndMigrateIndex(connectionId: String): DecodedIndexResult {
        val loadResult: SmbIndexLoadResult = if (useStreamingIndexRead) {
            SmbIndexStorage.readIndexResult(connectionId, json)
        } else {
            try {
                val raw = indexStorageRead(connectionId)
                if (raw == null) {
                    SmbIndexLoadResult.NotFound
                } else {
                    SmbIndexLoadResult.Loaded(json.decodeFromString(SmbConnectionIndex.serializer(), raw))
                }
            } catch (err: SerializationException) {
                logW("Discarding corrupt SMB index cache for $connectionId: ${err.message}")
                AppDiagnostics.recordError("SmbProvider", "Corrupt SMB index cache for $connectionId", err)
                SmbIndexLoadResult.NotFound
            } catch (err: IllegalArgumentException) {
                logW("Discarding malformed SMB index cache for $connectionId: ${err.message}")
                AppDiagnostics.recordError("SmbProvider", "Malformed SMB index cache for $connectionId", err)
                SmbIndexLoadResult.NotFound
            } catch (err: Throwable) {
                logW("Failed to decode SMB index cache for $connectionId: ${err.message}")
                AppDiagnostics.recordError("SmbProvider", "Failed to load SMB index cache for $connectionId", err)
                SmbIndexLoadResult.Failed(
                    error = err,
                    message = "Failed to load SMB index cache for $connectionId: ${err.message ?: err.javaClass.simpleName}",
                )
            }
        }
        val rawDecoded = when (loadResult) {
            is SmbIndexLoadResult.Loaded -> loadResult.index
            SmbIndexLoadResult.NotFound -> return DecodedIndexResult.NotFound
            is SmbIndexLoadResult.Failed -> return DecodedIndexResult.Failed(loadResult.error, loadResult.message)
        }
        if (rawDecoded.version !in 1..SMB_INDEX_VERSION) return DecodedIndexResult.NotFound
        val needsVersionMigration = rawDecoded.version < SMB_INDEX_VERSION
        val needsNfoSpill = useStreamingIndexWrite && rawDecoded.libraries.values.any { it.nfoCache.isNotEmpty() }
        val needsNegCacheReset = rawDecoded.negativeCacheEpoch < SMB_NEGATIVE_CACHE_EPOCH &&
            rawDecoded.libraries.values.any { lib ->
                lib.movies.any { !it.metadata.tmdbEnriched && it.metadata.tmdbLastAttemptEpochMs != null } ||
                    lib.series.any { !it.metadata.tmdbEnriched && it.metadata.tmdbLastAttemptEpochMs != null }
            }
        val migrated = needsVersionMigration || needsNfoSpill || needsNegCacheReset
        if (!migrated) return DecodedIndexResult.Loaded(rawDecoded, migrated = false)

        return try {
            if (needsNfoSpill) {
                val spilled = linkedMapOf<String, Map<String, ParsedNfoMetadata>>()
                rawDecoded.libraries.forEach { (libId, lib) ->
                    if (lib.nfoCache.isNotEmpty()) spilled[libId] = lib.nfoCache
                }
                if (spilled.isNotEmpty()) {
                    runCatching { SmbIndexStorage.writeNfoCache(connectionId, spilled, json) }
                }
            }
            val baseIndexedAt = rawDecoded.indexedAtEpochMs
            val pendingLibs = LinkedHashMap(rawDecoded.libraries)
            val migratedLibs = linkedMapOf<String, SmbIndexedLibrary>()
            val iterator = pendingLibs.entries.iterator()
            while (iterator.hasNext()) {
                val (libId, lib) = iterator.next()
                iterator.remove()
                var movies = if (needsVersionMigration) {
                    SmbIndexer.mergeEnrichedMovies(lib.movies).sortedBy { it.displayTitle.lowercase() }
                } else {
                    lib.movies
                }
                var series = if (needsVersionMigration) {
                    SmbIndexer.mergeEnrichedSeries(lib.series).sortedBy { it.displayTitle.lowercase() }
                } else {
                    lib.series
                }
                if (needsNegCacheReset) {
                    movies = movies.map { m ->
                        if (!m.metadata.tmdbEnriched && m.metadata.tmdbLastAttemptEpochMs != null) {
                            m.copy(metadata = m.metadata.copy(tmdbLastAttemptEpochMs = null))
                        } else {
                            m
                        }
                    }
                    series = series.map { s ->
                        if (!s.metadata.tmdbEnriched && s.metadata.tmdbLastAttemptEpochMs != null) {
                            s.copy(metadata = s.metadata.copy(tmdbLastAttemptEpochMs = null))
                        } else {
                            s
                        }
                    }
                }
                migratedLibs[libId] = lib.copy(
                    movies = movies,
                    series = series,
                    nfoCache = if (useStreamingIndexWrite) emptyMap() else lib.nfoCache,
                )
            }
            DecodedIndexResult.Loaded(
                index = SmbConnectionIndex(
                    version = SMB_INDEX_VERSION,
                    indexedAtEpochMs = baseIndexedAt,
                    libraries = migratedLibs,
                    negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                ),
                migrated = true,
            )
        } catch (err: Throwable) {
            logW("Failed to migrate SMB index cache for $connectionId: ${err.message}")
            AppDiagnostics.recordError("SmbProvider", "Failed to migrate SMB index cache for $connectionId", err)
            DecodedIndexResult.Failed(
                error = err,
                message = "Failed to migrate SMB index cache for $connectionId: ${err.message ?: err.javaClass.simpleName}",
            )
        }
    }

    private fun safeSummary(
        index: SmbConnectionIndex,
        selectedLibraryIds: Set<String>?,
        preferExact: Boolean,
    ): SmbIndexSummary {
        if (!preferExact) return fastSummary(index, selectedLibraryIds)
        return try {
            index.summary(selectedLibraryIds)
        } catch (err: Throwable) {
            AppDiagnostics.recordError("SmbProvider", "Falling back to fast SMB summary", err)
            fastSummary(index, selectedLibraryIds)
        }
    }

    private fun sidecarMatchesSelection(
        sidecar: SmbIndexSummarySidecar,
        selectedIds: Set<String>?,
    ): Boolean = selectedIds == null || sidecar.libraryIds.all { it in selectedIds }

    private fun buildSummarySidecar(
        index: SmbConnectionIndex,
        summary: SmbIndexSummary,
    ): SmbIndexSummarySidecar = SmbIndexSummarySidecar(
        version = SMB_INDEX_VERSION,
        indexedAtEpochMs = index.indexedAtEpochMs,
        movieCount = summary.movieCount,
        seriesCount = summary.seriesCount,
        episodeCount = summary.episodeCount,
        fileCount = summary.fileCount,
        localMetadataCount = summary.localMetadataCount,
        hybridMetadataCount = summary.hybridMetadataCount,
        tmdbMetadataCount = summary.tmdbMetadataCount,
        libraryIds = index.libraries.keys.toList(),
        libraryItemCounts = index.libraries.mapValues { (_, lib) -> lib.movies.size + lib.series.size },
    )

    private fun fastSummary(
        index: SmbConnectionIndex,
        selectedLibraryIds: Set<String>?,
    ): SmbIndexSummary {
        var movieCount = 0
        var seriesCount = 0
        var episodeCount = 0
        var fileCount = 0
        var localMetadataCount = 0
        var hybridMetadataCount = 0
        var tmdbMetadataCount = 0
        index.libraries.forEach { (libId, lib) ->
            if (selectedLibraryIds != null && libId !in selectedLibraryIds) return@forEach
            movieCount += lib.movies.size
            lib.movies.forEach { movie ->
                fileCount += movie.files.size.coerceAtLeast(1)
                when (movie.metadata.effectiveMetadataSource) {
                    SmbMetadataSource.LOCAL -> localMetadataCount++
                    SmbMetadataSource.LOCAL_TMDB -> hybridMetadataCount++
                    SmbMetadataSource.TMDB -> tmdbMetadataCount++
                    SmbMetadataSource.FILENAME -> Unit
                }
            }
            seriesCount += lib.series.size
            lib.series.forEach { show ->
                episodeCount += show.episodes.size
                when (show.metadata.effectiveMetadataSource) {
                    SmbMetadataSource.LOCAL -> localMetadataCount++
                    SmbMetadataSource.LOCAL_TMDB -> hybridMetadataCount++
                    SmbMetadataSource.TMDB -> tmdbMetadataCount++
                    SmbMetadataSource.FILENAME -> Unit
                }
                show.episodes.forEach { ep ->
                    fileCount += ep.files.size.coerceAtLeast(1)
                }
            }
        }
        return SmbIndexSummary(
            movieCount = movieCount,
            seriesCount = seriesCount,
            episodeCount = episodeCount,
            fileCount = fileCount,
            indexedAtEpochMs = index.indexedAtEpochMs.takeIf { it > 0L },
            localMetadataCount = localMetadataCount,
            hybridMetadataCount = hybridMetadataCount,
            tmdbMetadataCount = tmdbMetadataCount,
        )
    }

    private suspend fun saveIndex(
        connectionId: String,
        index: SmbConnectionIndex,
        selectedLibraryIds: Set<String>? = null,
        computeExactSummary: Boolean = true,
    ) {
        synchronized(lock) { putMemoryIndexLocked(connectionId, index) }
        val summary = safeSummary(index, selectedLibraryIds, preferExact = computeExactSummary)
        _summaries.update { it + (connectionId to summary) }
        withContext(ioDispatcher) {
            try {
                if (useStreamingIndexWrite) {
                    SmbIndexStorage.writeIndex(connectionId, index, json)
                    SmbIndexStorage.writeSummary(
                        connectionId,
                        buildSummarySidecar(index, summary),
                        json,
                    )
                } else {
                    indexStorageWrite(connectionId, json.encodeToString(SmbConnectionIndex.serializer(), index))
                }
            } catch (err: Throwable) {
                logW("Failed to persist SMB index for $connectionId: ${err.message}")
                AppDiagnostics.recordError("SmbProvider", "Failed to persist SMB index for $connectionId", err)
            }
        }
    }

    private fun activeSelectedLibraryIds(connection: ServerConnection?): Set<String>? =
        connection?.takeIf { it.libraries.isNotEmpty() }?.selectedLibraries?.mapTo(mutableSetOf()) { it.id }

    private fun browseOnlyPathsFor(connection: ServerConnection): Set<String> =
        connection.browseOnlyLibraries.mapTo(mutableSetOf()) { normalizeSmbRelativePath(it.id) }

    private fun generationOf(connectionId: String): Long = synchronized(lock) {
        connectionGenerations[connectionId] ?: 0L
    }

    private fun mutexFor(connectionId: String): Mutex = synchronized(lock) {
        connectionMutexes.getOrPut(connectionId) { Mutex() }
    }

    private fun requireSupported() {
        if (!transport.isSupported) {
            throw ServerException(ServerFailure.UNSUPPORTED, "SMB is not supported on this platform")
        }
    }

    companion object {
        const val ID = "smb"
        private const val TAG = "SmbProvider"
        private const val PROGRESS_THROTTLE_MS = 400L
        private const val PROGRESSIVE_PERSIST_INTERVAL_MS = 4_000L
        private const val PROGRESSIVE_PERSIST_ITEM_THRESHOLD = 20
        private const val CLEAN_DIR_WORKERS = 2
        private const val CONSTRAINED_STRONG_IDLE_CACHE_LIMIT = 1
        private val DEFAULT_INDEX_READ: (String) -> String? = { SmbIndexStorage.read(it) }
        private val DEFAULT_INDEX_WRITE: (String, String?) -> Unit = { id, raw -> SmbIndexStorage.write(id, raw) }

        @Volatile
        var sharedOrNull: SmbProvider? = null
    }
}
