package com.nuvio.tv.data.mediaserver

import android.content.Context
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.mediaserver.smb.DiscoveredSmbServer
import com.nuvio.tv.data.mediaserver.smb.SMB_INDEX_VERSION
import coil3.intercept.Interceptor
import coil3.request.ImageRequest
import coil3.request.ImageResult
import com.nuvio.tv.data.mediaserver.smb.SMB_METADATA_SCHEMA_VERSION
import com.nuvio.tv.data.mediaserver.smb.SmbArtworkInterceptor
import com.nuvio.tv.data.mediaserver.smb.SmbArtworkLink
import com.nuvio.tv.data.mediaserver.smb.SmbFileFingerprint
import com.nuvio.tv.ui.screens.library.ServerSortOrder
import com.nuvio.tv.ui.screens.library.cleanLibrary
import com.nuvio.tv.ui.screens.library.sortServerItems
import com.nuvio.tv.data.mediaserver.smb.SmbConnectionCheck
import com.nuvio.tv.data.mediaserver.smb.SmbConnectionIndex
import com.nuvio.tv.data.mediaserver.smb.SmbCredentials
import com.nuvio.tv.data.mediaserver.smb.SmbDiscoveredShare
import com.nuvio.tv.data.mediaserver.smb.SmbFileEntry
import com.nuvio.tv.data.mediaserver.smb.SmbIndexedLibrary
import com.nuvio.tv.data.mediaserver.smb.SmbIndexedMovie
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbMetadataEnricher
import com.nuvio.tv.data.mediaserver.smb.SmbNetworkDiscovery
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.smb.SmbStreamHandle
import com.nuvio.tv.data.mediaserver.smb.SmbTransport
import com.nuvio.tv.data.mediaserver.smb.normalizeSmbRelativePath
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.MetadataSource
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedLibrarySmbReconciliationTest {

    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun tearDown() {
        LocalMetadataConfigHolder.resetForTest()
    }

    private object NoOpDiscovery : SmbNetworkDiscovery {
        override val isSupported: Boolean = false
        override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = emptyFlow()
    }

    private fun createPrefs(): Pair<ProfileDataStoreFactory, LibraryPreferences> {
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { filesDir } returns folder.root
        }
        val factory = ProfileDataStoreFactory(context)
        val profileManager = mockk<ProfileManager>(relaxed = true) {
            every { activeProfileId } returns MutableStateFlow(1)
        }
        return factory to LibraryPreferences(factory, profileManager)
    }

    private fun smbConnection(id: String = "c1", libs: List<ServerLibrary> = listOf(ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true))) =
        ServerConnection(
            id = id,
            providerId = SmbProvider.ID,
            name = "NAS",
            address = "smb://192.168.1.50/Media",
            remoteServerId = "s1",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k1",
            libraries = libs,
        )

    @Test
    fun `full rescan sync prunes superseded srv1 IDs for that connection only, refreshes compact display fields, and ignores ephemeral port changes`() = runBlocking {
        val (factory, prefs) = createPrefs()
        try {
            val port1Poster = SmbArtworkLink.withVersion(
                SmbArtworkLink.buildUrl(41111, "c1", "Movies/Keep/poster.jpg", "tokA"),
                "5000_100",
            )
            // Seed:
            // 1) An old filename-hashed movie on c1 that will be superseded by a TMDB-hashed ID after NFO fix
            // 2) An existing movie on c1 whose ID stayed the same and has a loopback poster on port 41111
            // 3) An item from ANOTHER server connection c2 (must NEVER be touched)
            // 4) A non-server Stremio/Trakt item (must NEVER be touched)
            prefs.importItems(
                items = listOf(
                    SavedLibraryItem(
                        id = "srv1:c1:m-old-orphan",
                        type = "movie",
                        name = "Old Orphan Without Cover",
                        poster = null,
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = null,
                        imdbRating = null,
                        genres = emptyList(),
                        addonBaseUrl = "nuvio-server://c1",
                        addedAt = 1000L,
                    ),
                    SavedLibraryItem(
                        id = "srv1:c1:m-keep",
                        type = "movie",
                        name = "Keep Movie",
                        poster = port1Poster,
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = "2020",
                        imdbRating = 8.1f,
                        genres = listOf("Drama"),
                        addonBaseUrl = "nuvio-server://c1",
                        addedAt = 2000L,
                    ),
                    SavedLibraryItem(
                        id = "srv1:c2:m-other-conn",
                        type = "movie",
                        name = "Other Server Movie",
                        poster = "https://art.example/c2.jpg",
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = "2021",
                        imdbRating = null,
                        genres = emptyList(),
                        addonBaseUrl = "nuvio-server://c2",
                        addedAt = 3000L,
                    ),
                    SavedLibraryItem(
                        id = "tt1375666",
                        type = "movie",
                        name = "Inception",
                        poster = "https://art.example/inception.jpg",
                        posterShape = PosterShape.POSTER,
                        background = "https://art.example/inception-bg.jpg",
                        description = "Non-server item keeps its fields.",
                        releaseInfo = "2010",
                        imdbRating = 8.8f,
                        genres = listOf("Sci-Fi"),
                        addonBaseUrl = "https://addon.example",
                        addedAt = 4000L,
                    ),
                ),
                replace = false,
                profileId = 1,
            )

            // Same poster file & version, but new ephemeral port 52222 and session token tokB after restart
            val port2PosterSameFile = SmbArtworkLink.withVersion(
                SmbArtworkLink.buildUrl(52222, "c1", "Movies/Keep/poster.jpg", "tokB"),
                "5000_100",
            )
            val newFixedPoster = SmbArtworkLink.withVersion(
                SmbArtworkLink.buildUrl(52222, "c1", "Movies/Fixed/poster.jpg", "tokB"),
                "9000_200",
            )
            val conn = smbConnection("c1")
            val updateCalls = AtomicInteger(0)
            val pruneCalls = AtomicInteger(0)

            val added = syncServerLibraryItemsToSaved(
                connection = conn,
                isStillActive = { true },
                loadFirstPage = {
                    CatalogRow(
                        addonId = "server.c1",
                        addonName = "SMB · NAS",
                        addonBaseUrl = "nuvio-server://c1",
                        catalogId = "Movies",
                        catalogName = "Movies",
                        type = ContentType.MOVIE,
                        hasMore = false,
                        items = listOf(
                            MetaPreview(
                                id = "srv1:c1:m-keep",
                                type = ContentType.MOVIE,
                                name = "Keep Movie",
                                poster = port2PosterSameFile,
                                posterShape = PosterShape.POSTER,
                                background = "http://127.0.0.1:52222/smb-art/c1/bg.jpg?t=tokB",
                                logo = null,
                                description = "Must NOT be stored on SavedLibraryItem",
                                releaseInfo = "2020",
                                imdbRating = 8.1f,
                                genres = listOf("Drama"),
                            ),
                            MetaPreview(
                                id = "srv1:c1:m-new-tmdb",
                                type = ContentType.MOVIE,
                                name = "Fixed Movie With NFO",
                                poster = newFixedPoster,
                                posterShape = PosterShape.POSTER,
                                background = "http://127.0.0.1:52222/smb-art/c1/fixed-bg.jpg?t=tokB",
                                logo = null,
                                description = "Large plot must NOT be persisted in SavedLibraryItem",
                                releaseInfo = "1972",
                                imdbRating = 9.2f,
                                genres = listOf("Crime"),
                            ),
                        ),
                    )
                },
                loadNextPage = { r, _ -> r },
                importItems = { prefs.importItems(it, replace = false, profileId = 1) },
                existingIdentities = { prefs.getExistingItemIdentities(profileId = 1) },
                existingServerItems = { prefs.getExistingServerItems(profileId = 1) },
                updateExistingItems = {
                    updateCalls.incrementAndGet()
                    prefs.upsertServerDisplayItems(it, profileId = 1)
                },
                pruneStaleServerItems = { connId, active ->
                    pruneCalls.incrementAndGet()
                    prefs.pruneOrphanedServerItemsForConnection(connId, active, profileId = 1)
                },
            )

            assertEquals(1, added)
            assertEquals("Ephemeral port/token change for unchanged file must perform zero display updates", 0, updateCalls.get())
            assertEquals(1, pruneCalls.get())

            val items = prefs.getAllItems(profileId = 1)
            assertFalse("Orphaned srv1:c1:m-old-orphan must be pruned", items.any { it.id == "srv1:c1:m-old-orphan" })
            assertTrue("New fixed movie must exist", items.any { it.id == "srv1:c1:m-new-tmdb" })
            assertTrue("Kept movie must exist", items.any { it.id == "srv1:c1:m-keep" })
            assertTrue("Other connection c2 item must be untouched", items.any { it.id == "srv1:c2:m-other-conn" })
            assertTrue("Non-server item must be untouched", items.any { it.id == "tt1375666" })

            val fixed = items.first { it.id == "srv1:c1:m-new-tmdb" }
            assertEquals("Fixed Movie With NFO", fixed.name)
            assertEquals(newFixedPoster, fixed.poster)
            assertNull("Low-RAM guardrail: srv1 SavedLibraryItem must never persist background", fixed.background)
            assertNull("Low-RAM guardrail: srv1 SavedLibraryItem must never persist description", fixed.description)

            val syncState = prefs.getSyncState(profileId = 1)
            assertTrue("Server pruning must not queue cloud deletes", syncState.pendingDeleteKeys.isEmpty())

            // Now change poster version on m-keep (user updated poster.jpg on NAS) -> MUST update!
            val updatedVersionPoster = SmbArtworkLink.withVersion(
                SmbArtworkLink.buildUrl(52222, "c1", "Movies/Keep/poster.jpg", "tokB"),
                "7500_999",
            )
            syncServerLibraryItemsToSaved(
                connection = conn,
                isStillActive = { true },
                loadFirstPage = {
                    CatalogRow(
                        addonId = "server.c1",
                        addonName = "SMB · NAS",
                        addonBaseUrl = "nuvio-server://c1",
                        catalogId = "Movies",
                        catalogName = "Movies",
                        type = ContentType.MOVIE,
                        hasMore = false,
                        items = listOf(
                            MetaPreview(
                                id = "srv1:c1:m-keep",
                                type = ContentType.MOVIE,
                                name = "Keep Movie",
                                poster = updatedVersionPoster,
                                posterShape = PosterShape.POSTER,
                                background = null,
                                logo = null,
                                description = null,
                                releaseInfo = "2020",
                                imdbRating = 8.1f,
                                genres = listOf("Drama"),
                            ),
                            MetaPreview(
                                id = "srv1:c1:m-new-tmdb",
                                type = ContentType.MOVIE,
                                name = "Fixed Movie With NFO",
                                poster = newFixedPoster,
                                posterShape = PosterShape.POSTER,
                                background = null,
                                logo = null,
                                description = null,
                                releaseInfo = "1972",
                                imdbRating = 9.2f,
                                genres = listOf("Crime"),
                            ),
                        ),
                    )
                },
                loadNextPage = { r, _ -> r },
                importItems = { prefs.importItems(it, replace = false, profileId = 1) },
                existingIdentities = { prefs.getExistingItemIdentities(profileId = 1) },
                existingServerItems = { prefs.getExistingServerItems(profileId = 1) },
                updateExistingItems = {
                    updateCalls.incrementAndGet()
                    prefs.upsertServerDisplayItems(it, profileId = 1)
                },
                pruneStaleServerItems = { connId, active ->
                    prefs.pruneOrphanedServerItemsForConnection(connId, active, profileId = 1)
                },
            )

            assertEquals("Version change must trigger update", 1, updateCalls.get())
            val keepAfter = prefs.getAllItems(profileId = 1).first { it.id == "srv1:c1:m-keep" }
            assertEquals(updatedVersionPoster, keepAfter.poster)
            assertEquals(2000L, keepAfter.addedAt)
        } finally {
            factory.clearProfile(1)
        }
    }

    @Test
    fun `pruning is strictly skipped on library error, inactive state, broken pagination, empty scan, or incomplete SMB walk`() = runBlocking {
        val conn = smbConnection(
            id = "c1",
            libs = listOf(
                ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                ServerLibrary("Shows", "Shows", ServerMediaKind.SERIES, selected = true),
            ),
        )
        val pruneCalls = AtomicInteger(0)

        // 1. One library throws an error -> must NOT prune!
        syncServerLibraryItemsToSaved(
            connection = conn,
            isStillActive = { true },
            loadFirstPage = { libId ->
                if (libId == "Shows") throw IllegalStateException("NAS offline")
                CatalogRow(
                    addonId = "server.c1",
                    addonName = "SMB",
                    addonBaseUrl = "nuvio-server://c1",
                    catalogId = libId,
                    catalogName = libId,
                    type = ContentType.MOVIE,
                    hasMore = false,
                    items = listOf(
                        MetaPreview(
                            id = "srv1:c1:m1",
                            type = ContentType.MOVIE,
                            name = "M1",
                            poster = null,
                            posterShape = PosterShape.POSTER,
                            background = null,
                            logo = null,
                            description = null,
                            releaseInfo = null,
                            imdbRating = null,
                            genres = emptyList(),
                        )
                    ),
                )
            },
            loadNextPage = { r, _ -> r },
            importItems = { 0 },
            pruneStaleServerItems = { _, _ -> pruneCalls.incrementAndGet() },
        )
        assertEquals("Must NOT prune when any library fails", 0, pruneCalls.get())

        // 2. Broken pagination (hasMore=true with non-advancing nextSkip) -> must NOT prune!
        syncServerLibraryItemsToSaved(
            connection = smbConnection("c1"),
            isStillActive = { true },
            loadFirstPage = {
                CatalogRow(
                    addonId = "server.c1",
                    addonName = "SMB",
                    addonBaseUrl = "nuvio-server://c1",
                    catalogId = "Movies",
                    catalogName = "Movies",
                    type = ContentType.MOVIE,
                    items = listOf(
                        MetaPreview(
                            id = "srv1:c1:m1",
                            type = ContentType.MOVIE,
                            name = "M1",
                            poster = null,
                            posterShape = PosterShape.POSTER,
                            background = null,
                            logo = null,
                            description = null,
                            releaseInfo = null,
                            imdbRating = null,
                            genres = emptyList(),
                        )
                    ),
                    hasMore = true,
                    nextSkip = 0,
                )
            },
            loadNextPage = { r, _ -> r },
            importItems = { 0 },
            pruneStaleServerItems = { _, _ -> pruneCalls.incrementAndGet() },
        )
        assertEquals("Must NOT prune when pagination fails to advance", 0, pruneCalls.get())

        // 3. Empty scan (0 seen items) -> must NOT prune!
        syncServerLibraryItemsToSaved(
            connection = smbConnection("c1"),
            isStillActive = { true },
            loadFirstPage = {
                CatalogRow(
                    addonId = "server.c1",
                    addonName = "SMB",
                    addonBaseUrl = "nuvio-server://c1",
                    catalogId = "Movies",
                    catalogName = "Movies",
                    type = ContentType.MOVIE,
                    hasMore = false,
                    items = emptyList(),
                )
            },
            loadNextPage = { r, _ -> r },
            importItems = { 0 },
            pruneStaleServerItems = { _, _ -> pruneCalls.incrementAndGet() },
        )
        assertEquals("Must NOT prune when 0 items were seen", 0, pruneCalls.get())

        // 4. Incomplete SMB walk snapshot (metadataSchemaVersion = 0 && fileFingerprints.isEmpty())
        val partialIndex = SmbConnectionIndex(
            version = SMB_INDEX_VERSION,
            indexedAtEpochMs = 1000L,
            libraries = mapOf(
                "Movies" to SmbIndexedLibrary(
                    libraryId = "Movies",
                    name = "Movies",
                    kind = ServerMediaKind.MOVIE,
                    metadataSchemaVersion = 0,
                    fileFingerprints = emptyMap(),
                    movies = listOf(SmbIndexedMovie(id = "m1", libraryId = "Movies", parsedTitle = "Partial")),
                )
            ),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        val encoded = json.encodeToString(SmbConnectionIndex.serializer(), partialIndex)
        val provider = SmbProvider(
            transportProvider = {
                object : SmbTransport {
                    override val isSupported: Boolean = true
                    override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
                    override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials) = emptyList<SmbDiscoveredShare>()
                    override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) = emptyList<SmbFileEntry>()
                    override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
                    override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?) =
                        SmbStreamHandle("t", "http://127.0.0.1:1/t")
                    override fun releaseStream(token: String) = Unit
                    override fun releaseConnectionStreams(connectionId: String) = Unit
                }
            },
            discoveryProvider = { NoOpDiscovery },
            enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            indexStorageRead = { encoded },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )
        assertTrue(
            "Cancelled partial walk snapshot must report incomplete library",
            provider.hasIncompleteLibrary("c1", setOf("Movies")),
        )
    }

    @Test
    fun `MediaFileDetailsLoader loads local Kodi NFO details for reconciled srv1 Saved Library card`() = runBlocking {
        val dirs = linkedMapOf(
            "Movies" to listOf(
                SmbFileEntry("Movies/Il Padrino (1972)", "Il Padrino (1972)", true, 0L, 0L)
            ),
            "Movies/Il Padrino (1972)" to listOf(
                SmbFileEntry("Movies/Il Padrino (1972)/Il Padrino.mkv", "Il Padrino.mkv", false, 4_000_000_000L, 100L),
                SmbFileEntry("Movies/Il Padrino (1972)/movie.nfo", "movie.nfo", false, 400L, 200L),
                SmbFileEntry("Movies/Il Padrino (1972)/locandina.jpg", "locandina.jpg", false, 50_000L, 300L),
            ),
        )
        val texts = linkedMapOf(
            "Movies/Il Padrino (1972)/movie.nfo" to """
                <movie>
                    <title>Il Padrino</title>
                    <year>1972</year>
                    <plot>La storia della famiglia Corleone.</plot>
                    <uniqueid type="tmdb">238</uniqueid>
                </movie>
            """.trimIndent()
        )
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
            override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials) = emptyList<SmbDiscoveredShare>()
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) =
                dirs[normalizeSmbRelativePath(relativePath)].orEmpty()
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int) =
                texts[normalizeSmbRelativePath(relativePath)]
            override fun buildArtworkUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String) =
                SmbArtworkLink.buildUrl(45678, connectionId, relativePath, "tok")
            override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?) =
                SmbStreamHandle("t", "http://127.0.0.1:45678/smb/t/$fileName")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val conn = smbConnection("c1", listOf(lib))
        val session = ServerSession(conn, SmbCredentials.fromInputs("", "", "", guest = true).encode())
        val smbProvider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpDiscovery },
            enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )

        val preview = smbProvider.libraryPage(session, lib, 0, 20).items.single().preview
        assertTrue(ServerItemRef.isServerId(preview.id))
        assertTrue(preview.poster!!.contains("locandina.jpg"))

        val fakeRepo = mockk<ServerRepository>(relaxed = true)
        coEvery {
            fakeRepo.call<ServerItemFileDetails?>(eq("c1"), any())
        } coAnswers {
            val block = secondArg<suspend (ServerProvider, ServerSession) -> ServerItemFileDetails?>()
            block(smbProvider, session)
        }

        val details = loadMediaFileDetails(
            request = MediaFileDetailsRequest.CatalogItem(
                type = "movie",
                metaId = preview.id,
                title = preview.name,
            ),
            serverRepository = fakeRepo,
            smbProvider = smbProvider,
        )
        assertEquals(1, details.size)
        val detail = details.single()
        assertEquals("Il Padrino", detail.displayTitle)
        assertEquals(MetadataSource.LOCAL, detail.metadataSource)
        assertEquals("Movies/Il Padrino (1972)/movie.nfo", detail.nfoPath)
        assertEquals("Local", detail.artworkSource)
        assertNotNull(detail.files.singleOrNull())
        assertEquals("Movies/Il Padrino (1972)/Il Padrino.mkv", detail.files.single().relativePath)
    }

    @Test
    fun `cleanLibrary prunes orphaned srv1 Saved Library items for complete active SMB connections and skips incomplete ones`() = runBlocking {
        val (factory, prefs) = createPrefs()
        try {
            val completeLib = SmbIndexedLibrary(
                libraryId = "Movies",
                name = "Movies",
                kind = ServerMediaKind.MOVIE,
                metadataSchemaVersion = SMB_METADATA_SCHEMA_VERSION,
                fileFingerprints = mapOf("Movies/Keep.mkv" to SmbFileFingerprint(1000L, 10L)),
                movies = listOf(SmbIndexedMovie(id = "m-keep", libraryId = "Movies", parsedTitle = "Keep")),
            )
            val incompleteLib = SmbIndexedLibrary(
                libraryId = "Movies",
                name = "Movies",
                kind = ServerMediaKind.MOVIE,
                metadataSchemaVersion = 0,
                fileFingerprints = emptyMap(),
                movies = listOf(SmbIndexedMovie(id = "m-partial", libraryId = "Movies", parsedTitle = "Partial")),
            )
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
            val indexByConn = mapOf(
                "c1" to json.encodeToString(
                    SmbConnectionIndex.serializer(),
                    SmbConnectionIndex(
                        version = SMB_INDEX_VERSION,
                        indexedAtEpochMs = 1000L,
                        libraries = mapOf("Movies" to completeLib),
                    )
                ),
                "c2" to json.encodeToString(
                    SmbConnectionIndex.serializer(),
                    SmbConnectionIndex(
                        version = SMB_INDEX_VERSION,
                        indexedAtEpochMs = 1000L,
                        libraries = mapOf("Movies" to incompleteLib),
                    )
                ),
            )
            val smbProvider = SmbProvider(
                transportProvider = {
                    object : SmbTransport {
                        override val isSupported: Boolean = true
                        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
                        override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials) = emptyList<SmbDiscoveredShare>()
                        override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) = emptyList<SmbFileEntry>()
                        override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
                        override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?) =
                            SmbStreamHandle("t", "http://127.0.0.1:1/t")
                        override fun releaseStream(token: String) = Unit
                        override fun releaseConnectionStreams(connectionId: String) = Unit
                    }
                },
                discoveryProvider = { NoOpDiscovery },
                enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
                indexStorageRead = { id -> indexByConn[id] },
                indexStorageWrite = { _, _ -> },
                indexStorageClear = {},
            )

            prefs.importItems(
                items = listOf(
                    SavedLibraryItem(
                        id = "srv1:c1:m-keep",
                        type = "movie",
                        name = "Keep",
                        poster = null,
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = null,
                        imdbRating = null,
                        genres = emptyList(),
                        addonBaseUrl = "nuvio-server://c1",
                    ),
                    SavedLibraryItem(
                        id = "srv1:c1:m-deleted",
                        type = "movie",
                        name = "Deleted On NAS",
                        poster = null,
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = null,
                        imdbRating = null,
                        genres = emptyList(),
                        addonBaseUrl = "nuvio-server://c1",
                    ),
                    SavedLibraryItem(
                        id = "srv1:c2:m-must-not-prune",
                        type = "movie",
                        name = "Incomplete Share Item",
                        poster = null,
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = null,
                        imdbRating = null,
                        genres = emptyList(),
                        addonBaseUrl = "nuvio-server://c2",
                    ),
                ),
                replace = false,
                profileId = 1,
            )

            val conn1 = smbConnection("c1")
            val conn2 = smbConnection("c2")
            val conn1MismatchedKind = smbConnection(
                id = "c1",
                libs = listOf(ServerLibrary("Movies", "Movies", ServerMediaKind.SERIES, selected = true)),
            )
            assertNotNull(smbProvider.activeSavedIdentities(conn1))
            assertNull("Incomplete SMB library must never produce prune identities", smbProvider.activeSavedIdentities(conn2))
            assertNull("Stale library kind mismatch must never produce prune identities", smbProvider.activeSavedIdentities(conn1MismatchedKind))

            val cleanResult = cleanLibrary(
                enabledServers = { listOf(conn1, conn2) },
                pruneOrphanedSavedServerItems = { predicate -> prefs.pruneServerItems(predicate, profileId = 1) },
                cleanSmbProvider = { 0 },
                clearServerMatcher = {},
                notifyServersUpdated = {},
                pruneStaleActiveServerItems = { conns ->
                    var pruned = 0
                    for (conn in conns) {
                        val active = smbProvider.activeSavedIdentities(conn) ?: continue
                        pruned += prefs.pruneOrphanedServerItemsForConnection(conn.id, active, profileId = 1)
                    }
                    pruned
                },
            )

            assertEquals(1, cleanResult.removedSavedItems)
            val remainingIds = prefs.getAllItems(profileId = 1).map { it.id }.toSet()
            assertTrue("srv1:c1:m-keep" in remainingIds)
            assertFalse("srv1:c1:m-deleted" in remainingIds)
            assertTrue("srv1:c2:m-must-not-prune" in remainingIds)
        } finally {
            factory.clearProfile(1)
        }
    }

    @Test
    fun `SmbArtworkInterceptor rewrites stale cold-start loopback URL via live resolver while keeping stable cache keys`() = runBlocking {
        val staleUrl = SmbArtworkLink.withVersion(
            SmbArtworkLink.buildUrl(41111, "c1", "Movies/Il Padrino (1972)/poster.jpg", "oldTok"),
            "12345_678",
        )
        val liveBaseUrl = SmbArtworkLink.buildUrl(59999, "c1", "Movies/Il Padrino (1972)/poster.jpg", "newTok")
        val interceptor = SmbArtworkInterceptor(
            resolveLiveUrl = { connId, relPath ->
                assertEquals("c1", connId)
                assertEquals("Movies/Il Padrino (1972)/poster.jpg", relPath)
                liveBaseUrl
            },
        )
        val context = mockk<Context>(relaxed = true)
        val initialRequest = ImageRequest.Builder(context).data(staleUrl).build()
        var forwardedRequest: ImageRequest? = null
        val dummyResult = mockk<ImageResult>(relaxed = true)
        val chain = object : Interceptor.Chain {
            override val request: ImageRequest = initialRequest
            override val size = coil3.size.Size.ORIGINAL
            override fun withRequest(request: ImageRequest): Interceptor.Chain {
                forwardedRequest = request
                return this
            }
            override fun withSize(size: coil3.size.Size): Interceptor.Chain = this
            override suspend fun proceed(): ImageResult = dummyResult
        }

        interceptor.intercept(chain)

        val rewritten = forwardedRequest
        assertNotNull(rewritten)
        assertEquals(SmbArtworkLink.withVersion(liveBaseUrl, "12345_678"), rewritten!!.data)
        val expectedKey = SmbArtworkLink.cacheKey("c1", "Movies/Il Padrino (1972)/poster.jpg", "12345_678")
        assertEquals(expectedKey, rewritten.memoryCacheKey)
        assertEquals(expectedKey, rewritten.diskCacheKey)
    }

    @Test
    fun `propagates disk addedAtEpochMs into SavedLibraryItem backfill and sorts newest or oldest with undated items last`() = runBlocking {
        val (factory, prefs) = createPrefs()
        try {
            prefs.importItems(
                items = listOf(
                    SavedLibraryItem(
                        id = "srv1:c1:m-old",
                        type = "movie",
                        name = "Old Disk Movie",
                        poster = null,
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = "2020",
                        imdbRating = null,
                        genres = emptyList(),
                        addonBaseUrl = "nuvio-server://c1",
                        addedAt = 0L,
                    ),
                ),
                replace = false,
                profileId = 1,
            )

            val updatedCount = prefs.upsertServerDisplayItems(
                items = listOf(
                    SavedLibraryItem(
                        id = "srv1:c1:m-old",
                        type = "movie",
                        name = "Old Disk Movie",
                        poster = null,
                        posterShape = PosterShape.POSTER,
                        background = null,
                        description = null,
                        releaseInfo = "2020",
                        imdbRating = null,
                        genres = emptyList(),
                        addonBaseUrl = "nuvio-server://c1",
                        addedAt = 1_700_000_100_000L,
                    ),
                ),
                profileId = 1,
            )
            assertEquals(1, updatedCount)
            assertEquals(1_700_000_100_000L, prefs.getAllItems(1).single().addedAt)

            val pOld = MetaPreview(
                id = "m1", type = ContentType.MOVIE, name = "Old", poster = null,
                posterShape = PosterShape.POSTER, background = null, logo = null,
                description = null, releaseInfo = null, imdbRating = null, genres = emptyList(),
                addedAtEpochMs = 1_000L
            )
            val pNew = MetaPreview(
                id = "m2", type = ContentType.MOVIE, name = "New", poster = null,
                posterShape = PosterShape.POSTER, background = null, logo = null,
                description = null, releaseInfo = null, imdbRating = null, genres = emptyList(),
                addedAtEpochMs = 5_000L
            )
            val pNone = MetaPreview(
                id = "m3", type = ContentType.MOVIE, name = "Undated", poster = null,
                posterShape = PosterShape.POSTER, background = null, logo = null,
                description = null, releaseInfo = null, imdbRating = null, genres = emptyList(),
                addedAtEpochMs = null
            )

            assertEquals(listOf("m2", "m1", "m3"), sortServerItems(listOf(pOld, pNone, pNew), ServerSortOrder.ADDED_DESC).map { it.id })
            assertEquals(listOf("m1", "m2", "m3"), sortServerItems(listOf(pNew, pNone, pOld), ServerSortOrder.ADDED_ASC).map { it.id })
        } finally {
            factory.clearProfile(1)
        }
    }
}
