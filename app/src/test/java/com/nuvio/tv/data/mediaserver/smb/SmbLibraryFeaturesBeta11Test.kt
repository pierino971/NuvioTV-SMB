package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerSession
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import com.nuvio.tv.domain.model.MetadataSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbLibraryFeaturesBeta11Test {

    @After
    fun tearDown() {
        LocalMetadataConfigHolder.resetForTest()
    }

    private object NoOpDiscovery : SmbNetworkDiscovery {
        override val isSupported: Boolean = false
        override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = emptyFlow()
    }

    private class RecordingSmbTransport(
        val dirs: MutableMap<String, List<SmbFileEntry>> = linkedMapOf(),
        val texts: MutableMap<String, String> = linkedMapOf(),
    ) : SmbTransport {
        override val isSupported: Boolean = true
        val listedDirs = CopyOnWriteArrayList<String>()

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
        override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials) = emptyList<SmbDiscoveredShare>()
        override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> {
            val norm = normalizeSmbRelativePath(relativePath)
            listedDirs += norm
            return dirs[norm].orEmpty()
        }

        override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? =
            texts[normalizeSmbRelativePath(relativePath)]

        override fun buildArtworkUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String): String =
            SmbArtworkLink.buildUrl(45678, connectionId, relativePath, "tok")

        override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?) =
            SmbStreamHandle("t-$relativePath", "http://127.0.0.1:45678/smb/t/$fileName")

        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    private fun testSession(libs: List<ServerLibrary>): ServerSession {
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)
        return ServerSession(
            connection = ServerConnection(
                id = "c1",
                providerId = SmbProvider.ID,
                name = "NAS",
                address = "smb://192.168.1.50/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = libs,
            ),
            token = creds.encode(),
        )
    }

    private fun fakeRepo(session: ServerSession): ServerRepository = mockk(relaxed = true) {
        every { session(session.connection.id) } returns session
        every { connection(session.connection.id) } returns session.connection
        coEvery { notifyIndexUpdated() } returns Unit
    }

    @Test
    fun `excluding entry removes only from library index, survives rescan, and restores cleanly`() = runBlocking {
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val session = testSession(listOf(lib))
        val transport = RecordingSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    SmbFileEntry("Movies/Keep (2020).mkv", "Keep (2020).mkv", false, 2000L, 100L),
                    SmbFileEntry("Movies/HideMe (2021).mkv", "HideMe (2021).mkv", false, 3000L, 200L),
                ),
            ),
        )
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpDiscovery },
            enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST) },
        )
        provider.attachRepository(fakeRepo(session))

        val initial = provider.libraryPage(session, lib, 0, 20).items
        assertEquals(2, initial.size)
        val hideRef = ServerItemRef.parse(initial.first { it.preview.name.contains("HideMe") }.preview.id)!!

        val excluded = provider.excludeItemFromLibrary("c1", hideRef.itemId)
        assertNotNull(excluded)
        assertEquals(1, provider.excludedItems("c1").size)
        assertEquals(1, provider.libraryPage(session, lib, 0, 20).items.size)

        // Rescan must keep the excluded file hidden while never touching disk map.
        provider.reindexLibrary("c1", "Movies", forceRebuildMetadata = false)
        val afterRescan = provider.libraryPage(session, lib, 0, 20).items
        assertEquals(1, afterRescan.size)
        assertTrue(afterRescan.single().preview.name.contains("Keep"))
        assertEquals(2, transport.dirs["Movies"]!!.size)

        // Restore brings it back on next scan.
        assertTrue(provider.restoreExcludedItem("c1", hideRef.itemId))
        assertTrue(provider.excludedItems("c1").isEmpty())
        provider.reindexLibrary("c1", "Movies", forceRebuildMetadata = false)
        assertEquals(2, provider.libraryPage(session, lib, 0, 20).items.size)

        // Restore all clears multiple hidden entries.
        val firstId = ServerItemRef.parse(afterRescan.single().preview.id)!!.itemId
        provider.excludeItemFromLibrary("c1", firstId)
        provider.excludeItemFromLibrary("c1", hideRef.itemId)
        assertEquals(2, provider.restoreAllExcludedItems("c1"))
        assertTrue(provider.excludedItems("c1").isEmpty())
    }

    @Test
    fun `single-item local metadata refresh picks up new NFO and poster without scanning sibling folders`() = runBlocking {
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val session = testSession(listOf(lib))
        val transport = RecordingSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    SmbFileEntry("Movies/Target (2022)", "Target (2022)", true, 0L, 0L),
                    SmbFileEntry("Movies/Other (2023)", "Other (2023)", true, 0L, 0L),
                ),
                "Movies/Target (2022)" to mutableListOf(
                    SmbFileEntry("Movies/Target (2022)/Target.mkv", "Target.mkv", false, 4000L, 5000L),
                ),
                "Movies/Other (2023)" to listOf(
                    SmbFileEntry("Movies/Other (2023)/Other.mkv", "Other.mkv", false, 5000L, 6000L),
                ),
            ),
        )
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpDiscovery },
            enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )
        provider.attachRepository(fakeRepo(session))

        val initial = provider.libraryPage(session, lib, 0, 20).items
        val targetItem = initial.first { it.preview.name.contains("Target") }
        assertNull(targetItem.preview.poster)

        // Add local movie.nfo + poster.jpg only to Target folder after initial index.
        transport.dirs["Movies/Target (2022)"] = listOf(
            SmbFileEntry("Movies/Target (2022)/Target.mkv", "Target.mkv", false, 4000L, 5000L),
            SmbFileEntry("Movies/Target (2022)/movie.nfo", "movie.nfo", false, 300L, 7000L),
            SmbFileEntry("Movies/Target (2022)/poster.jpg", "poster.jpg", false, 45000L, 8000L),
        )
        transport.texts["Movies/Target (2022)/movie.nfo"] = "<movie><title>Nuovo Titolo</title><year>2022</year><plot>Trama locale.</plot></movie>"

        transport.listedDirs.clear()
        val targetRef = ServerItemRef.parse(targetItem.preview.id)!!
        val (result, updatedPreview) = provider.refreshSingleItemLocalMetadata("c1", targetRef.itemId)

        assertTrue(result.foundLocalNfo)
        assertTrue(result.foundLocalPoster)
        assertEquals(MetadataSource.LOCAL, result.metadataSource)
        assertNotNull(updatedPreview)
        assertEquals("Nuovo Titolo", updatedPreview!!.name)
        assertTrue(updatedPreview.poster!!.contains("poster.jpg"))
        assertFalse("Sibling folder must NOT be scanned during single-item refresh", transport.listedDirs.any { it.contains("Other") })
    }

    @Test
    fun `reindexLibrary scans only selected library folder and picks up newly added video`() = runBlocking {
        val moviesLib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val showsLib = ServerLibrary("Shows", "Shows", ServerMediaKind.SERIES, selected = true)
        val session = testSession(listOf(moviesLib, showsLib))
        val transport = RecordingSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    SmbFileEntry("Movies/First.mkv", "First.mkv", false, 1000L, 100L),
                ),
                "Shows" to listOf(
                    SmbFileEntry("Shows/MyShow/S01E01.mkv", "S01E01.mkv", false, 2000L, 200L),
                ),
            ),
        )
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpDiscovery },
            enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST) },
        )
        provider.attachRepository(fakeRepo(session))

        assertEquals(1, provider.libraryPage(session, moviesLib, 0, 20).items.size)
        transport.dirs["Movies"] = listOf(
            SmbFileEntry("Movies/First.mkv", "First.mkv", false, 1000L, 100L),
            SmbFileEntry("Movies/Second.mkv", "Second.mkv", false, 3000L, 900L),
        )
        transport.listedDirs.clear()

        provider.reindexLibrary("c1", "Movies", forceRebuildMetadata = false)

        val moviesAfter = provider.libraryPage(session, moviesLib, 0, 20).items
        assertEquals(2, moviesAfter.size)
        assertTrue(transport.listedDirs.any { it == "Movies" })
        assertFalse("Sibling library Shows must NOT be walked", transport.listedDirs.any { it.startsWith("Shows") })
    }

    @Test
    fun `SmbIndexStorage clearCacheFiles preserves exclusions and cleanStaleData keeps disabled server exclusions`() = runBlocking {
        val tempDir = createTempDirectory("nuvio-smb-exclusions-test").toFile()
        val json = Json { ignoreUnknownKeys = true }
        try {
            SmbIndexStorage.initializeForDirectory(tempDir)
            val entry = SmbExcludedEntry(
                itemId = "m1",
                title = "Hidden Film",
                filePaths = listOf("Movies/Hidden.mkv"),
                excludedAtEpochMs = 1234L,
            )
            SmbIndexStorage.write("c1", """{"version":1}""")
            SmbIndexStorage.writeExclusions("c1", SmbExclusionList(listOf(entry)), json)
            SmbIndexStorage.writeExclusions("c2", SmbExclusionList(listOf(entry.copy(itemId = "m2"))), json)
            assertEquals(1, SmbIndexStorage.readExclusions("c1", json).entries.size)

            // clearCacheFiles deletes index cache files while keeping *.exclusions.json.
            SmbIndexStorage.clearCacheFiles()
            assertNull(SmbIndexStorage.read("c1"))
            assertEquals(listOf("m1"), SmbIndexStorage.readExclusions("c1", json).entries.map { it.itemId })

            // cleanStaleData keeps exclusions for disabled-but-existing connection c1, deletes removed c2.
            val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
            val transport = RecordingSmbTransport()
            val provider = SmbProvider(
                transportProvider = { transport },
                discoveryProvider = { NoOpDiscovery },
                enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            )
            val disabledC1 = testSession(listOf(lib)).connection.copy(id = "c1", enabled = false)
            val repo = mockk<ServerRepository>(relaxed = true) {
                every { uiState } returns kotlinx.coroutines.flow.MutableStateFlow(
                    com.nuvio.tv.data.mediaserver.ServersUiState(connections = listOf(disabledC1))
                )
            }
            provider.attachRepository(repo)
            // Seed connectionGenerations for c1 and c2 without touching exclusions.
            provider.clearConnectionLocalState("c1")
            provider.clearConnectionLocalState("c2")
            provider.cleanStaleData(activeConnections = emptyList())
            assertEquals(listOf("m1"), SmbIndexStorage.readExclusions("c1", json).entries.map { it.itemId })
            assertTrue("Removed connection c2 exclusions must be deleted", SmbIndexStorage.readExclusions("c2", json).entries.isEmpty())
            // Explicit allExistingConnectionIds also preserves c1 when disabled.
            SmbIndexStorage.writeExclusions("c2", SmbExclusionList(listOf(entry.copy(itemId = "m2"))), json)
            provider.clearConnectionLocalState("c1")
            provider.clearConnectionLocalState("c2")
            provider.cleanStaleData(
                activeConnections = emptyList(),
                allExistingConnectionIds = setOf(disabledC1.id),
            )
            assertEquals(listOf("m1"), SmbIndexStorage.readExclusions("c1", json).entries.map { it.itemId })
            assertTrue("Removed connection c2 exclusions must be deleted", SmbIndexStorage.readExclusions("c2", json).entries.isEmpty())
            // Verify clearAll wipes exclusions too.
            SmbIndexStorage.clearAll()
            assertTrue(SmbIndexStorage.readExclusions("c1", json).entries.isEmpty())
        } finally {
            SmbIndexStorage.initializeForDirectory(null)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `single-item refresh skips root-level generic NFO and directory-wide art when item sits directly in library root`() = runBlocking {
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val session = testSession(listOf(lib))
        val transport = RecordingSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    SmbFileEntry("Movies/MovieA.mkv", "MovieA.mkv", false, 2000L, 100L),
                    SmbFileEntry("Movies/MovieB.mkv", "MovieB.mkv", false, 3000L, 200L),
                    SmbFileEntry("Movies/movie.nfo", "movie.nfo", false, 150L, 300L),
                    SmbFileEntry("Movies/poster.jpg", "poster.jpg", false, 1000L, 400L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/movie.nfo" to "<movie><title>Wrong Generic Root Title</title></movie>",
            ),
        )
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpDiscovery },
            enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )
        provider.attachRepository(fakeRepo(session))

        val initial = provider.libraryPage(session, lib, 0, 20).items
        val movieA = initial.first { it.preview.name.contains("MovieA") }
        val movieARef = ServerItemRef.parse(movieA.preview.id)!!
        val (result, preview) = provider.refreshSingleItemLocalMetadata("c1", movieARef.itemId)
        assertFalse(result.foundLocalNfo)
        assertFalse(result.foundLocalPoster)
        assertTrue(preview == null || !preview.name.contains("Wrong Generic"))
    }
}
