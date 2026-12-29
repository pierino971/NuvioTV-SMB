package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerSession
import com.nuvio.tv.data.mediaserver.formatMediaFileDetailsReport
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import com.nuvio.tv.domain.model.MetadataSource
import java.util.concurrent.CopyOnWriteArrayList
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

class SmbLocalFirstIndexerAndProviderTest {

    @After
    fun tearDown() {
        LocalMetadataConfigHolder.resetForTest()
    }

    private object NoOpSmbDiscovery : SmbNetworkDiscovery {
        override val isSupported: Boolean = false
        override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = emptyFlow()
    }

    private class InMemorySmbTransport(
        private val dirs: MutableMap<String, List<SmbFileEntry>> = linkedMapOf(),
        private val texts: MutableMap<String, String> = linkedMapOf(),
        private val statelessArtwork: Boolean = true,
    ) : SmbTransport {
        override val isSupported: Boolean = true
        val nfoReads = CopyOnWriteArrayList<String>()

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            SmbConnectionCheck("NAS")

        override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials): List<SmbDiscoveredShare> =
            emptyList()

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): List<SmbFileEntry> = dirs[normalizeSmbRelativePath(relativePath)].orEmpty()

        override suspend fun readTextFile(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            maxBytes: Int,
        ): String? {
            val norm = normalizeSmbRelativePath(relativePath)
            nfoReads += norm
            return texts[norm]
        }

        override fun buildArtworkUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): String? {
            if (!statelessArtwork) return null
            return SmbArtworkLink.buildUrl(
                port = 45678,
                connectionId = connectionId,
                relativePath = relativePath,
                sessionToken = "tok123",
            )
        }

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle = SmbStreamHandle("t-$relativePath", "http://127.0.0.1:45678/smb/t/$fileName")

        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    private fun dirEntry(path: String, name: String = path.substringAfterLast('/')) = SmbFileEntry(
        relativePath = path,
        name = name,
        isDirectory = true,
        sizeBytes = 0L,
        lastModifiedEpochMs = 0L,
    )

    private fun fileEntry(
        path: String,
        size: Long = 100_000_000L,
        mtime: Long = 1_700_000_000_000L,
    ) = SmbFileEntry(
        relativePath = path,
        name = path.substringAfterLast('/'),
        isDirectory = false,
        sizeBytes = size,
        lastModifiedEpochMs = mtime,
    )

    private fun testSession(libraries: List<ServerLibrary>): ServerSession {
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
                libraries = libraries,
            ),
            token = creds.encode(),
        )
    }

    private fun fakeTmdbEnricher(
        calls: MutableList<String>,
        responses: Map<String, String> = emptyMap(),
    ): SmbMetadataEnricher = SmbMetadataEnricher(
        httpGet = { url ->
            calls += url
            responses.entries.firstOrNull { (needle, _) -> url.contains(needle) }?.value
                ?: throw IllegalStateException("Unexpected TMDB URL $url")
        },
        apiKeyProvider = { "test-key" },
        languageProvider = { "en-US" },
        minRequestIntervalMs = 0L,
    )

    @Test
    fun `local-first skips TMDB when rich nfo and local cover exist and serves versioned local artwork`() = runBlocking {
        val transport = InMemorySmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(dirEntry("Movies/Inception (2010)")),
                "Movies/Inception (2010)" to listOf(
                    fileEntry("Movies/Inception (2010)/Inception.2010.mkv", size = 5_000_000_000L, mtime = 1000L),
                    fileEntry("Movies/Inception (2010)/movie.nfo", size = 1200L, mtime = 2000L),
                    fileEntry("Movies/Inception (2010)/poster.jpg", size = 45_000L, mtime = 3000L),
                    fileEntry("Movies/Inception (2010)/cover.jpg", size = 40_000L, mtime = 3000L),
                    fileEntry("Movies/Inception (2010)/fanart.jpg", size = 90_000L, mtime = 4000L),
                    fileEntry("Movies/Inception (2010)/clearlogo.png", size = 20_000L, mtime = 5000L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/Inception (2010)/movie.nfo" to """
                    <movie>
                        <title>Inception Local</title>
                        <year>2010</year>
                        <plot>A local dream heist plot.</plot>
                        <runtime>148 min</runtime>
                        <status>Released</status>
                        <country>USA</country>
                        <language>en</language>
                        <mpaa>PG-13</mpaa>
                        <genre>Sci-Fi</genre>
                        <genre>Action</genre>
                        <studio>Syncopy</studio>
                        <director>Christopher Nolan</director>
                        <credits>Christopher Nolan</credits>
                        <rating>8.8</rating>
                        <uniqueid type="tmdb">27205</uniqueid>
                        <uniqueid type="imdb">tt1375666</uniqueid>
                        <actor><name>Leonardo DiCaprio</name><role>Cobb</role></actor>
                    </movie>
                """.trimIndent(),
            ),
        )
        val tmdbCalls = CopyOnWriteArrayList<String>()
        var storedJson: String? = null
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(tmdbCalls),
            indexStorageRead = { storedJson },
            indexStorageWrite = { _, raw -> storedJson = raw },
            indexStorageClear = { storedJson = null },
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )

        val session = testSession(listOf(lib))
        val page = provider.libraryPage(session, lib, 0, 20)

        assertTrue("Expected zero TMDB calls when rich local NFO + local poster exist, got $tmdbCalls", tmdbCalls.isEmpty())
        assertEquals(1, page.items.size)
        val preview = page.items.single().preview
        assertEquals("Inception Local", preview.name)
        assertEquals("A local dream heist plot.", preview.description)
        assertEquals("148 min", preview.runtime)
        assertEquals("Released", preview.status)
        assertEquals("PG-13", preview.ageRating)
        assertEquals("USA", preview.country)
        assertEquals("en", preview.language)
        assertEquals(listOf("Christopher Nolan"), preview.director)
        assertEquals(listOf("Christopher Nolan"), preview.writer)
        assertEquals(MetadataSource.LOCAL, preview.metadataSource)
        val posterUrl = preview.poster!!
        assertTrue("Poster should be local loopback URL", SmbArtworkLink.isLoopbackArtworkUrl(posterUrl))
        assertTrue("Poster should prefer poster.jpg over cover.jpg", posterUrl.contains("poster.jpg"))
        assertTrue("Poster should include cache-busting fingerprint version", posterUrl.contains("v=45000_3000"))
        assertTrue("Backdrop should be local fanart.jpg", preview.background!!.contains("fanart.jpg"))
        assertTrue("Logo should be local clearlogo.png", preview.logo!!.contains("clearlogo.png"))

        val itemId = preview.id.substringAfterLast(':')
        val details = provider.details(session, itemId)
        assertEquals(MetadataSource.LOCAL, details.meta.metadataSource)
        assertEquals("USA", details.meta.country)
        assertEquals("en", details.meta.language)
        assertEquals(listOf("Syncopy"), details.meta.productionCompanies.map { it.name })

        val fileDetails = provider.fileDetails(session, itemId, null, null)!!
        assertEquals(MetadataSource.LOCAL, fileDetails.metadataSource)
        assertEquals("Movies/Inception (2010)/movie.nfo", fileDetails.nfoPath)
        assertEquals("Local", fileDetails.artworkSource)
        val report = formatMediaFileDetailsReport(listOf(fileDetails))
        assertTrue(report.contains("Metadata Source: Local"))
        assertTrue(report.contains("NFO File: Movies/Inception (2010)/movie.nfo"))
        assertTrue(report.contains("Artwork Source: Local"))

        val summary = provider.indexSummary("c1")!!
        assertEquals(1, summary.localMetadataCount)
        assertEquals(0, summary.hybridMetadataCount)
        assertEquals(0, summary.tmdbMetadataCount)
    }

    @Test
    fun `local-first fills ONLY missing fields from TMDB, preserves local NFO values, and marks LOCAL_TMDB`() = runBlocking {
        val transport = InMemorySmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    dirEntry("Movies/Dune (2021)"),
                    dirEntry("Movies/Interstellar (2014)"),
                ),
                "Movies/Dune (2021)" to listOf(
                    fileEntry("Movies/Dune (2021)/Dune.2021.mkv"),
                    fileEntry("Movies/Dune (2021)/custom-name.nfo", size = 300L, mtime = 100L),
                    fileEntry("Movies/Dune (2021)/folder.tbn", size = 25_000L, mtime = 900L),
                ),
                "Movies/Interstellar (2014)" to listOf(
                    fileEntry("Movies/Interstellar (2014)/Interstellar.2014.mkv"),
                    fileEntry("Movies/Interstellar (2014)/movie.nfo", size = 400L, mtime = 100L),
                ),
            ),
            texts = linkedMapOf(
                // Case A: Single-NFO fallback with title + tmdb id + local .tbn cover, but missing overview/genres/rating/cast
                "Movies/Dune (2021)/custom-name.nfo" to """
                    <movie>
                        <title>Dune Local Title</title>
                        <year>2021</year>
                        <uniqueid type="tmdb">438631</uniqueid>
                    </movie>
                """.trimIndent(),
                // Case B: Rich NFO with title + plot + genres, but NO local cover on disk -> TMDB fills poster/backdrop only
                "Movies/Interstellar (2014)/movie.nfo" to """
                    <movie>
                        <title>Interstellar Local</title>
                        <year>2014</year>
                        <plot>Local wormhole plot.</plot>
                        <genre>LocalSpace</genre>
                        <uniqueid type="tmdb">157336</uniqueid>
                    </movie>
                """.trimIndent(),
            ),
        )
        val tmdbCalls = CopyOnWriteArrayList<String>()
        val tmdbDuneJson = """
            {
              "id": 438631,
              "title": "Dune TMDB Title",
              "overview": "Paul Atreides arrives on Arrakis.",
              "release_date": "2021-10-22",
              "runtime": 155,
              "vote_average": 7.8,
              "poster_path": "/tmdb-poster.jpg",
              "backdrop_path": "/tmdb-backdrop.jpg",
              "genres": [{"name": "Science Fiction"}],
              "production_companies": [{"name": "Legendary Pictures"}],
              "production_countries": [{"name": "United States"}],
              "original_language": "en"
            }
        """.trimIndent()
        val tmdbInterstellarJson = """
            {
              "id": 157336,
              "title": "Interstellar TMDB",
              "overview": "TMDB overview must NOT overwrite local plot.",
              "release_date": "2014-11-05",
              "runtime": 169,
              "vote_average": 8.6,
              "poster_path": "/interstellar-poster.jpg",
              "backdrop_path": "/interstellar-backdrop.jpg",
              "genres": [{"name": "Adventure"}]
            }
        """.trimIndent()
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        var settings = LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true)
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(
                tmdbCalls,
                mapOf(
                    "movie/438631" to tmdbDuneJson,
                    "movie/157336" to tmdbInterstellarJson,
                ),
            ),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { settings },
        )

        val session = testSession(listOf(lib))
        val page = provider.libraryPage(session, lib, 0, 20)
        assertEquals(2, tmdbCalls.size)

        val dune = page.items.first { it.preview.name.contains("Dune") }.preview
        assertEquals("Local NFO title must not be overwritten by TMDB", "Dune Local Title", dune.name)
        assertEquals("Missing genres should be filled from TMDB", listOf("Science Fiction"), dune.genres)
        assertEquals("Missing overview should be filled from TMDB", "Paul Atreides arrives on Arrakis.", dune.description)
        assertEquals("Missing runtime should be filled from TMDB", "155 min", dune.runtime)
        assertEquals(MetadataSource.LOCAL_TMDB, dune.metadataSource)
        assertTrue("Local .tbn poster must win over TMDB poster", dune.poster!!.contains("folder.tbn"))
        assertTrue("Missing local backdrop should fall back to TMDB", dune.background!!.contains("tmdb-backdrop.jpg"))
        assertTrue(SmbArtworkLink.isArtworkExtension("folder.tbn"))
        assertEquals("image/jpeg", SmbHttpStreamServer.mimeTypeFor("folder.tbn"))

        val interstellar = page.items.first { it.preview.name.contains("Interstellar") }.preview
        assertEquals("Local NFO title must not be overwritten", "Interstellar Local", interstellar.name)
        assertEquals("Local NFO plot must not be overwritten", "Local wormhole plot.", interstellar.description)
        assertEquals("Local NFO genres must not be overwritten", listOf("LocalSpace"), interstellar.genres)
        assertEquals("Missing runtime should be filled from TMDB", "169 min", interstellar.runtime)
        assertTrue("Missing local poster should fall back to TMDB", interstellar.poster!!.contains("interstellar-poster.jpg"))
        assertEquals(MetadataSource.LOCAL_TMDB, interstellar.metadataSource)

        // Flipping preferLocalArtwork = false should immediately prefer TMDB poster on cached index
        settings = settings.copy(preferLocalArtwork = false)
        val pageRemoteArt = provider.libraryPage(session, lib, 0, 20)
        val duneRemote = pageRemoteArt.items.first { it.preview.name.contains("Dune") }.preview
        assertTrue(duneRemote.poster!!.contains("tmdb-poster.jpg"))
    }

    @Test
    fun `tmdb-first prefers TMDB metadata over rich local nfo while respecting preferLocalArtwork`() = runBlocking {
        val transport = InMemorySmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(dirEntry("Movies/Matrix (1999)")),
                "Movies/Matrix (1999)" to listOf(
                    fileEntry("Movies/Matrix (1999)/Matrix.1999.mkv"),
                    fileEntry("Movies/Matrix (1999)/movie.nfo", size = 500L, mtime = 100L),
                    fileEntry("Movies/Matrix (1999)/poster.jpg", size = 20_000L, mtime = 100L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/Matrix (1999)/movie.nfo" to """
                    <movie>
                        <title>Matrix Local</title>
                        <year>1999</year>
                        <plot>Local plot.</plot>
                        <genre>LocalGenre</genre>
                        <uniqueid type="tmdb">603</uniqueid>
                    </movie>
                """.trimIndent(),
            ),
        )
        val tmdbCalls = CopyOnWriteArrayList<String>()
        val tmdbMatrixJson = """
            {
              "id": 603,
              "title": "The Matrix TMDB",
              "overview": "TMDB plot wins under TMDB_FIRST.",
              "release_date": "1999-03-31",
              "poster_path": "/matrix-tmdb.jpg",
              "genres": [{"name": "Sci-Fi"}]
            }
        """.trimIndent()
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(tmdbCalls, mapOf("movie/603" to tmdbMatrixJson)),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = {
                LocalMetadataSettings(mode = LocalMetadataMode.TMDB_FIRST, preferLocalArtwork = false)
            },
        )
        val session = testSession(listOf(lib))
        val preview = provider.libraryPage(session, lib, 0, 20).items.single().preview
        assertEquals(1, tmdbCalls.size)
        assertEquals("The Matrix TMDB", preview.name)
        assertEquals("TMDB plot wins under TMDB_FIRST.", preview.description)
        assertEquals(listOf("Sci-Fi"), preview.genres)
        assertTrue(preview.poster!!.contains("matrix-tmdb.jpg"))
        assertEquals(MetadataSource.TMDB, preview.metadataSource)
    }

    @Test
    fun `local-only makes zero TMDB calls for movies, series, and episode details and forceRebuild drops stale TMDB`() = runBlocking {
        val transport = InMemorySmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    fileEntry("Movies/Unknown.Movie.2022.mkv"),
                ),
            ),
        )
        val tmdbCalls = CopyOnWriteArrayList<String>()
        var storedJson: String? = null
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)

        // First seed a stale TMDB-enriched v4 index
        val staleIndex = SmbConnectionIndex(
            version = SMB_INDEX_VERSION,
            indexedAtEpochMs = 1000L,
            libraries = mapOf(
                "Movies" to SmbIndexedLibrary(
                    libraryId = "Movies",
                    name = "Movies",
                    kind = ServerMediaKind.MOVIE,
                    metadataSchemaVersion = SMB_METADATA_SCHEMA_VERSION,
                    metadataPolicyKey = LocalMetadataSettings(mode = LocalMetadataMode.TMDB_FIRST).policyKey(),
                    movies = listOf(
                        SmbIndexedMovie(
                            id = SmbIndexer.stableItemId("mov", "Movies", "unknown movie|2022"),
                            libraryId = "Movies",
                            parsedTitle = "Unknown Movie",
                            parsedYear = 2022,
                            metadata = SmbRichMetadata(
                                title = "Stale TMDB Movie",
                                overview = "Old TMDB plot",
                                posterUrl = "https://image.tmdb.org/t/p/w500/old.jpg",
                                tmdbEnriched = true,
                                metadataSource = SmbMetadataSource.TMDB,
                            ),
                            files = listOf(
                                SmbMediaFile(
                                    relativePath = "Movies/Unknown.Movie.2022.mkv",
                                    fileName = "Unknown.Movie.2022.mkv",
                                    sizeBytes = 100_000_000L,
                                    lastModifiedEpochMs = 1_700_000_000_000L,
                                    container = "mkv",
                                )
                            ),
                        )
                    ),
                )
            ),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        storedJson = json.encodeToString(SmbConnectionIndex.serializer(), staleIndex)

        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(tmdbCalls),
            indexStorageRead = { storedJson },
            indexStorageWrite = { _, raw -> storedJson = raw },
            indexStorageClear = { storedJson = null },
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val session = testSession(listOf(lib))

        val rebuilt = provider.ensureLibraryIndexed(
            session = session,
            library = lib,
            forceRefresh = true,
            forceRebuildMetadata = true,
            retryMissingMetadata = true,
        )
        assertTrue("LOCAL_ONLY must make 0 TMDB calls", tmdbCalls.isEmpty())
        val movie = rebuilt.movies.single()
        assertFalse("forceRebuild under LOCAL_ONLY must drop stale tmdbEnriched flag", movie.metadata.tmdbEnriched)
        assertNull("forceRebuild must not retain stale TMDB overview", movie.metadata.overview)
        assertNull("forceRebuild must not retain stale TMDB posterUrl", movie.metadata.posterUrl)
        assertEquals(SmbMetadataSource.FILENAME, movie.metadata.effectiveMetadataSource)
    }

    @Test
    fun `nfo-driven episode classification, local season posters, local episode thumbs, and selective episode TMDB fallback`() = runBlocking {
        val transport = InMemorySmbTransport(
            dirs = linkedMapOf(
                "Shows" to listOf(dirEntry("Shows/My Show")),
                "Shows/My Show" to listOf(
                    fileEntry("Shows/My Show/tvshow.nfo", size = 500L, mtime = 100L),
                    fileEntry("Shows/My Show/poster.jpg", size = 10_000L, mtime = 100L),
                    fileEntry("Shows/My Show/season01-poster.jpg", size = 11_000L, mtime = 100L),
                    fileEntry("Shows/My Show/season-specials-poster.jpg", size = 12_000L, mtime = 100L),
                    dirEntry("Shows/My Show/Season 1"),
                    dirEntry("Shows/My Show/Season 2"),
                ),
                "Shows/My Show/Season 1" to listOf(
                    // Filename has NO S01E01 pattern — classified purely via episodedetails .nfo!
                    fileEntry("Shows/My Show/Season 1/Pilot.mkv", size = 500_000_000L, mtime = 100L),
                    fileEntry("Shows/My Show/Season 1/Pilot.nfo", size = 400L, mtime = 100L),
                    fileEntry("Shows/My Show/Season 1/Pilot-thumb.jpg", size = 9_000L, mtime = 100L),
                ),
                "Shows/My Show/Season 2" to listOf(
                    fileEntry("Shows/My Show/Season 2/poster.jpg", size = 13_000L, mtime = 100L),
                    fileEntry("Shows/My Show/Season 2/My.Show.S02E01.mkv", size = 500_000_000L, mtime = 100L),
                ),
            ),
            texts = linkedMapOf(
                "Shows/My Show/tvshow.nfo" to """
                    <tvshow>
                        <title>My Local Show</title>
                        <year>2020</year>
                        <plot>Show overview from tvshow.nfo</plot>
                        <status>Continuing</status>
                        <studio>LocalNet</studio>
                        <season>2</season>
                        <episode>2</episode>
                        <uniqueid type="tmdb">99999</uniqueid>
                    </tvshow>
                """.trimIndent(),
                "Shows/My Show/Season 1/Pilot.nfo" to """
                    <episodedetails>
                        <title>Local Pilot Title</title>
                        <showtitle>My Local Show</showtitle>
                        <season>1</season>
                        <episode>1</episode>
                        <plot>Local pilot plot.</plot>
                        <aired>2020-01-01</aired>
                        <rating>9.1</rating>
                    </episodedetails>
                """.trimIndent(),
            ),
        )
        val tmdbCalls = CopyOnWriteArrayList<String>()
        val season2Json = """
            {
              "episodes": [
                {
                  "episode_number": 1,
                  "name": "TMDB S2 Premiere",
                  "overview": "TMDB S2 overview",
                  "air_date": "2021-01-01",
                  "still_path": "/s2e1-still.jpg",
                  "runtime": 45,
                  "vote_average": 8.4
                }
              ]
            }
        """.trimIndent()
        val lib = ServerLibrary("Shows", "Shows", ServerMediaKind.MIXED, selected = true)
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(tmdbCalls, mapOf("tv/99999/season/2" to season2Json)),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )

        val session = testSession(listOf(lib))
        val page = provider.libraryPage(session, lib, 0, 20)
        // Pilot.mkv was classified via NFO as series episode, NOT as a movie
        assertEquals(1, page.items.size)
        val seriesPreview = page.items.single().preview
        assertEquals("My Local Show", seriesPreview.name)
        assertEquals(2, seriesPreview.seasonCount)
        assertEquals(MetadataSource.LOCAL, seriesPreview.metadataSource)
        assertTrue("Show scan must not query TMDB when tvshow.nfo + poster.jpg exist", tmdbCalls.isEmpty())

        val seriesId = seriesPreview.id.substringAfterLast(':')
        val details = provider.details(session, seriesId)

        // Under LOCAL_FIRST, Season 1 already has local NFO + thumb so ONLY Season 2 should be fetched from TMDB!
        assertEquals(1, tmdbCalls.size)
        assertTrue("Only Season 2 should be queried on TMDB, got $tmdbCalls", tmdbCalls.single().contains("/season/2"))

        // Local season posters: season 0 (specials), season 1 (show dir), season 2 (season subfolder fallback)
        assertTrue(details.meta.seasonPosters[0]!!.contains("season-specials-poster.jpg"))
        assertTrue(details.meta.seasonPosters[1]!!.contains("season01-poster.jpg"))
        assertTrue(details.meta.seasonPosters[2]!!.contains("Season%202/poster.jpg") || details.meta.seasonPosters[2]!!.contains("poster.jpg"))
        assertEquals(listOf("LocalNet"), details.meta.networks.map { it.name })

        val ep1 = details.meta.videos.first { it.season == 1 && it.episode == 1 }
        assertEquals("Local Pilot Title", ep1.title)
        assertEquals("Local pilot plot.", ep1.overview)
        assertEquals(9.1, ep1.rating!!, 0.001)
        assertTrue("Episode 1 should use local -thumb.jpg", ep1.thumbnail!!.contains("Pilot-thumb.jpg"))
        assertEquals(details.meta.seasonPosters[1], ep1.seasonPoster)

        val ep2 = details.meta.videos.first { it.season == 2 && it.episode == 1 }
        assertEquals("TMDB S2 Premiere", ep2.title)
        assertEquals("TMDB S2 overview", ep2.overview)
        assertTrue(ep2.thumbnail!!.contains("s2e1-still.jpg"))
        assertEquals(details.meta.seasonPosters[2], ep2.seasonPoster)
    }

    @Test
    fun `v3 migration preserves data offline and next rescan bypasses old slim cache to load full local nfo`() = runBlocking {
        val transport = InMemorySmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(dirEntry("Movies/Alien (1979)")),
                "Movies/Alien (1979)" to listOf(
                    fileEntry("Movies/Alien (1979)/Alien.1979.mkv", size = 1000L, mtime = 10L),
                    fileEntry("Movies/Alien (1979)/movie.nfo", size = 500L, mtime = 20L),
                    fileEntry("Movies/Alien (1979)/poster.jpg", size = 300L, mtime = 30L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/Alien (1979)/movie.nfo" to """
                    <movie>
                        <title>Alien</title>
                        <year>1979</year>
                        <plot>In space no one can hear you scream.</plot>
                        <genre>Horror</genre>
                        <rating>8.5</rating>
                    </movie>
                """.trimIndent(),
            ),
        )
        // Old v3 index with identical fingerprints AND old slim (fullCached = false) nfoCache
        val oldV3 = SmbConnectionIndex(
            version = 3,
            indexedAtEpochMs = 500L,
            libraries = mapOf(
                "Movies" to SmbIndexedLibrary(
                    libraryId = "Movies",
                    name = "Movies",
                    kind = ServerMediaKind.MOVIE,
                    metadataSchemaVersion = 0,
                    metadataPolicyKey = "",
                    fileFingerprints = mapOf(
                        "Movies/Alien (1979)/Alien.1979.mkv" to SmbFileFingerprint(1000L, 10L),
                        "Movies/Alien (1979)/movie.nfo" to SmbFileFingerprint(500L, 20L),
                        "Movies/Alien (1979)/poster.jpg" to SmbFileFingerprint(300L, 30L),
                    ),
                    nfoCache = mapOf(
                        "Movies/Alien (1979)/movie.nfo" to ParsedNfoMetadata(
                            title = "Alien",
                            year = 1979,
                            overview = null, // stripped by old slimForCache()
                            fullCached = false,
                        )
                    ),
                    movies = listOf(
                        SmbIndexedMovie(
                            id = SmbIndexer.stableItemId("mov", "Movies", "alien|1979"),
                            libraryId = "Movies",
                            parsedTitle = "Alien",
                            parsedYear = 1979,
                            metadata = SmbRichMetadata(title = "Alien"),
                            files = listOf(
                                SmbMediaFile("Movies/Alien (1979)/Alien.1979.mkv", "Alien.1979.mkv", 1000L, 10L, container = "mkv")
                            ),
                        )
                    ),
                )
            ),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        var storedJson: String? = json.encodeToString(SmbConnectionIndex.serializer(), oldV3)
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val tmdbCalls = CopyOnWriteArrayList<String>()
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(tmdbCalls),
            indexStorageRead = { storedJson },
            indexStorageWrite = { _, raw -> storedJson = raw },
            indexStorageClear = { storedJson = null },
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST) },
        )
        val session = testSession(listOf(lib))

        // Offline browse loads migrated v3 -> v4 non-destructively without wiping movies
        val cachedPage = provider.libraryPageFromCacheOnly(session, lib, 0, 20)
        assertEquals(1, cachedPage.items.size)
        assertEquals("Alien", cachedPage.items.single().preview.name)

        // Incremental rescan (forceRefresh = true, forceRebuildMetadata = false) sees metadataSchemaVersion == 0
        // and fullCached == false -> re-reads movie.nfo and picks up overview + genres + poster.jpg!
        val rescanned = provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        assertEquals(SMB_METADATA_SCHEMA_VERSION, rescanned.metadataSchemaVersion)
        assertEquals(LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST).policyKey(), rescanned.metadataPolicyKey)
        assertTrue("movie.nfo must be re-read when cached fullCached == false", transport.nfoReads.contains("Movies/Alien (1979)/movie.nfo"))
        val movie = rescanned.movies.single()
        assertEquals("In space no one can hear you scream.", movie.metadata.overview)
        assertEquals(listOf("Horror"), movie.metadata.genres)
        assertEquals("Movies/Alien (1979)/poster.jpg", movie.localPosterPath)
        assertTrue("Cached NFO entry must now have fullCached == true", rescanned.nfoCache["Movies/Alien (1979)/movie.nfo"]?.fullCached == true)
        assertTrue("No TMDB calls needed once full local NFO + poster loaded", tmdbCalls.isEmpty())

        // Subsequent incremental rescan hits fast path (0 extra NFO reads)
        transport.nfoReads.clear()
        provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        assertTrue("Second rescan with matching schema/policy/fingerprints should hit fast path", transport.nfoReads.isEmpty())
    }

    @Test
    fun `incremental rescan drops deleted nfo and deleted episode thumbnail, and re-evaluates when switching policy mode`() = runBlocking {
        val dirs = linkedMapOf(
            "Movies" to listOf(dirEntry("Movies/Blade Runner (1982)")),
            "Movies/Blade Runner (1982)" to listOf(
                fileEntry("Movies/Blade Runner (1982)/Blade.Runner.1982.mkv", size = 2000L, mtime = 10L),
                fileEntry("Movies/Blade Runner (1982)/movie.nfo", size = 400L, mtime = 20L),
                fileEntry("Movies/Blade Runner (1982)/poster.jpg", size = 500L, mtime = 30L),
            ),
        )
        val texts = linkedMapOf(
            "Movies/Blade Runner (1982)/movie.nfo" to """
                <movie>
                    <title>Blade Runner Local</title>
                    <year>1982</year>
                    <plot>Local dystopian plot.</plot>
                    <uniqueid type="tmdb">78</uniqueid>
                </movie>
            """.trimIndent(),
        )
        val transport = InMemorySmbTransport(dirs = dirs, texts = texts)
        val tmdbCalls = CopyOnWriteArrayList<String>()
        val tmdbJson = """
            {
              "id": 78,
              "title": "Blade Runner TMDB",
              "overview": "TMDB dystopian overview.",
              "release_date": "1982-06-25",
              "poster_path": "/br-tmdb.jpg",
              "genres": [{"name": "Sci-Fi"}]
            }
        """.trimIndent()
        var settings = LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true)
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        var storedJson: String? = null
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(tmdbCalls, mapOf("movie/78" to tmdbJson)),
            indexStorageRead = { storedJson },
            indexStorageWrite = { _, raw -> storedJson = raw },
            indexStorageClear = { storedJson = null },
            metadataSettingsProvider = { settings },
        )
        val session = testSession(listOf(lib))

        // Initial LOCAL_FIRST scan -> 0 TMDB calls, LOCAL source
        val initial = provider.ensureLibraryIndexed(session, lib, forceRefresh = false)
        assertTrue(tmdbCalls.isEmpty())
        assertEquals("Blade Runner Local", initial.movies.single().displayTitle)
        assertEquals(SmbMetadataSource.LOCAL, initial.movies.single().metadata.effectiveMetadataSource)

        // Switch mode to TMDB_FIRST -> policyKey mismatch bypasses fast path -> TMDB wins
        settings = LocalMetadataSettings(mode = LocalMetadataMode.TMDB_FIRST, preferLocalArtwork = false)
        val afterPolicySwitch = provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        assertEquals(1, tmdbCalls.size)
        assertEquals("Blade Runner TMDB", afterPolicySwitch.movies.single().displayTitle)
        assertEquals(SmbMetadataSource.TMDB, afterPolicySwitch.movies.single().metadata.effectiveMetadataSource)

        // Now delete movie.nfo and poster.jpg from NAS and switch to LOCAL_ONLY -> stale NFO/TMDB/poster must disappear!
        dirs["Movies/Blade Runner (1982)"] = listOf(
            fileEntry("Movies/Blade Runner (1982)/Blade.Runner.1982.mkv", size = 2000L, mtime = 10L),
        )
        texts.remove("Movies/Blade Runner (1982)/movie.nfo")
        settings = LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY, preferLocalArtwork = true)
        val afterDelete = provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        val movieAfterDelete = afterDelete.movies.single()
        assertEquals("Blade Runner", movieAfterDelete.displayTitle)
        assertNull(movieAfterDelete.nfoPath)
        assertNull(movieAfterDelete.localPosterPath)
        assertNull(movieAfterDelete.metadata.overview)
        assertFalse(movieAfterDelete.metadata.hasLocalNfo)
        assertEquals(SmbMetadataSource.FILENAME, movieAfterDelete.metadata.effectiveMetadataSource)
    }

    @Test
    fun `deleting movie nfo from LOCAL_TMDB item under LOCAL_FIRST drops deleted NFO title and cleanly re-enriches from TMDB`() = runBlocking {
        val dirs = linkedMapOf(
            "Movies" to listOf(dirEntry("Movies/Arrival (2016)")),
            "Movies/Arrival (2016)" to listOf(
                fileEntry("Movies/Arrival (2016)/Arrival.2016.mkv", size = 3000L, mtime = 10L),
                fileEntry("Movies/Arrival (2016)/movie.nfo", size = 400L, mtime = 20L),
            ),
        )
        val texts = linkedMapOf(
            "Movies/Arrival (2016)/movie.nfo" to """
                <movie>
                    <title>Arrival Custom Local Title</title>
                    <year>2016</year>
                    <plot>Local arrival plot.</plot>
                    <uniqueid type="tmdb">329865</uniqueid>
                </movie>
            """.trimIndent(),
        )
        val transport = InMemorySmbTransport(dirs = dirs, texts = texts)
        val tmdbCalls = CopyOnWriteArrayList<String>()
        val tmdbJson = """
            {
              "id": 329865,
              "title": "Arrival",
              "overview": "TMDB arrival overview.",
              "release_date": "2016-11-11",
              "poster_path": "/arrival-tmdb.jpg",
              "genres": [{"name": "Drama"}]
            }
        """.trimIndent()
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        var storedJson: String? = null
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(tmdbCalls, mapOf("movie/329865" to tmdbJson)),
            indexStorageRead = { storedJson },
            indexStorageWrite = { _, raw -> storedJson = raw },
            indexStorageClear = { storedJson = null },
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )
        val session = testSession(listOf(lib))

        // Scan 1: rich NFO but no poster.jpg -> TMDB fills poster, local title wins -> LOCAL_TMDB
        val scan1 = provider.ensureLibraryIndexed(session, lib, forceRefresh = false)
        val m1 = scan1.movies.single()
        assertEquals("Arrival Custom Local Title", m1.displayTitle)
        assertEquals(SmbMetadataSource.LOCAL_TMDB, m1.metadata.effectiveMetadataSource)
        assertEquals(1, tmdbCalls.size)

        // Scan 2: user deletes movie.nfo under LOCAL_FIRST -> must NOT resurrect "Arrival Custom Local Title"
        dirs["Movies/Arrival (2016)"] = listOf(
            fileEntry("Movies/Arrival (2016)/Arrival.2016.mkv", size = 3000L, mtime = 10L),
        )
        texts.remove("Movies/Arrival (2016)/movie.nfo")
        val scan2 = provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        val m2 = scan2.movies.single()
        assertEquals("Arrival", m2.displayTitle)
        assertEquals("TMDB arrival overview.", m2.metadata.overview)
        assertFalse(m2.metadata.hasLocalNfo)
        assertEquals(SmbMetadataSource.TMDB, m2.metadata.effectiveMetadataSource)
        assertEquals(2, tmdbCalls.size)
    }

    @Test
    fun `episode enrichedSeasons invalidates on deleted episode nfo, mode switch, and preferLocalArtwork=false`() = runBlocking {
        val dirs = linkedMapOf(
            "Shows" to listOf(dirEntry("Shows/Dark")),
            "Shows/Dark" to listOf(
                fileEntry("Shows/Dark/tvshow.nfo", size = 400L, mtime = 10L),
                fileEntry("Shows/Dark/poster.jpg", size = 1000L, mtime = 10L),
                dirEntry("Shows/Dark/Season 1"),
            ),
            "Shows/Dark/Season 1" to listOf(
                fileEntry("Shows/Dark/Season 1/Dark.S01E01.mkv", size = 1000L, mtime = 10L),
                fileEntry("Shows/Dark/Season 1/Dark.S01E01.nfo", size = 300L, mtime = 10L),
                fileEntry("Shows/Dark/Season 1/Dark.S01E01-thumb.jpg", size = 500L, mtime = 10L),
                fileEntry("Shows/Dark/Season 1/Dark.S01E02.mkv", size = 1000L, mtime = 10L),
            ),
        )
        val texts = linkedMapOf(
            "Shows/Dark/tvshow.nfo" to """
                <tvshow>
                    <title>Dark</title>
                    <plot>Time travel mystery.</plot>
                    <uniqueid type="tmdb">70523</uniqueid>
                </tvshow>
            """.trimIndent(),
            "Shows/Dark/Season 1/Dark.S01E01.nfo" to """
                <episodedetails>
                    <title>Local Secrets</title>
                    <season>1</season>
                    <episode>1</episode>
                    <plot>Local E1 plot.</plot>
                </episodedetails>
            """.trimIndent(),
        )
        val transport = InMemorySmbTransport(dirs = dirs, texts = texts)
        val tmdbCalls = CopyOnWriteArrayList<String>()
        val season1Json = """
            {
              "episodes": [
                {
                  "episode_number": 1,
                  "name": "TMDB Secrets",
                  "overview": "TMDB E1 overview",
                  "still_path": "/dark-s1e1.jpg"
                },
                {
                  "episode_number": 2,
                  "name": "TMDB Lies",
                  "overview": "TMDB E2 overview",
                  "still_path": "/dark-s1e2.jpg"
                }
              ]
            }
        """.trimIndent()
        val tvJson = """
            {
              "id": 70523,
              "name": "Dark TMDB",
              "overview": "TMDB Dark overview",
              "poster_path": "/dark-poster.jpg"
            }
        """.trimIndent()
        var settings = LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true)
        val lib = ServerLibrary("Shows", "Shows", ServerMediaKind.SERIES, selected = true)
        var storedJson: String? = null
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(
                tmdbCalls,
                mapOf(
                    "tv/70523/season/1" to season1Json,
                    "tv/70523" to tvJson,
                ),
            ),
            indexStorageRead = { storedJson },
            indexStorageWrite = { _, raw -> storedJson = raw },
            indexStorageClear = { storedJson = null },
            metadataSettingsProvider = { settings },
        )
        val session = testSession(listOf(lib))

        // Initial LOCAL_FIRST details: Season 1 fetched because E2 lacks NFO; E1 keeps local title & local thumb
        val initialSeriesId = provider.libraryPage(session, lib, 0, 10).items.single().preview.id.substringAfterLast(':')
        val details1 = provider.details(session, initialSeriesId)
        assertEquals("Local Secrets", details1.meta.videos.first { it.episode == 1 }.title)
        assertEquals("TMDB Lies", details1.meta.videos.first { it.episode == 2 }.title)
        assertTrue(details1.meta.videos.first { it.episode == 1 }.thumbnail!!.contains("Dark.S01E01-thumb.jpg"))

        // Switch mode to TMDB_FIRST + incremental rescan -> enrichedSeasons must invalidate so TMDB E1 title wins!
        settings = LocalMetadataSettings(mode = LocalMetadataMode.TMDB_FIRST, preferLocalArtwork = false)
        provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        val detailsTmdb = provider.details(session, initialSeriesId)
        assertEquals("TMDB Secrets", detailsTmdb.meta.videos.first { it.episode == 1 }.title)
        assertTrue(detailsTmdb.meta.videos.first { it.episode == 1 }.thumbnail!!.contains("dark-s1e1.jpg"))

        // Switch back to LOCAL_FIRST, enrich, then DELETE E1.nfo -> E1 must drop "Local Secrets" and re-enrich cleanly!
        settings = LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true)
        provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        val detailsLocal = provider.details(session, initialSeriesId)
        assertEquals("Local Secrets", detailsLocal.meta.videos.first { it.episode == 1 }.title)

        dirs["Shows/Dark/Season 1"] = listOf(
            fileEntry("Shows/Dark/Season 1/Dark.S01E01.mkv", size = 1000L, mtime = 10L),
            fileEntry("Shows/Dark/Season 1/Dark.S01E02.mkv", size = 1000L, mtime = 10L),
        )
        texts.remove("Shows/Dark/Season 1/Dark.S01E01.nfo")
        val afterDeleteEpNfo = provider.ensureLibraryIndexed(session, lib, forceRefresh = true, forceRebuildMetadata = false)
        assertFalse("Season 1 must be evicted from enrichedSeasons when E1 loses its local NFO", 1 in afterDeleteEpNfo.series.single().enrichedSeasons)
        val detailsAfterDelete = provider.details(session, initialSeriesId)
        assertEquals("TMDB Secrets", detailsAfterDelete.meta.videos.first { it.episode == 1 }.title)
    }

    @Test
    fun `mixed directory containing episodes and a bonus clip is not treated as a dedicated movie folder`() = runBlocking {
        val transport = InMemorySmbTransport(
            dirs = linkedMapOf(
                "Mixed" to listOf(dirEntry("Mixed/ShowFolder")),
                "Mixed/ShowFolder" to listOf(
                    fileEntry("Mixed/ShowFolder/MyShow.S01E01.mkv", size = 500_000_000L, mtime = 10L),
                    fileEntry("Mixed/ShowFolder/BonusClip.mkv", size = 200_000_000L, mtime = 10L),
                    fileEntry("Mixed/ShowFolder/poster.jpg", size = 20_000L, mtime = 10L),
                ),
            ),
        )
        val lib = ServerLibrary("Mixed", "Mixed", ServerMediaKind.MIXED, selected = true)
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeTmdbEnricher(CopyOnWriteArrayList()),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val session = testSession(listOf(lib))
        val indexed = provider.ensureLibraryIndexed(session, lib, forceRefresh = true)
        assertEquals(1, indexed.series.size)
        assertEquals(1, indexed.movies.size)
        assertEquals("Mixed/ShowFolder/poster.jpg", indexed.series.single().localPosterPath)
        assertNull("Bonus clip in episode directory must NOT inherit the show's poster.jpg", indexed.movies.single().localPosterPath)
    }

    @Test
    fun `merging duplicate movies under TMDB_FIRST preserves TMDB source instead of mislabeling LOCAL_TMDB`() {
        val withNfo = SmbIndexedMovie(
            id = "m1",
            libraryId = "Movies",
            parsedTitle = "Matrix",
            parsedYear = 1999,
            externalIds = SmbExternalIds(tmdb = 603L),
            metadata = SmbRichMetadata(
                title = "The Matrix",
                tmdbEnriched = true,
                hasLocalNfo = true,
                metadataSource = SmbMetadataSource.TMDB,
            ),
            files = listOf(SmbMediaFile("Movies/Matrix.1080p.mkv", "Matrix.1080p.mkv", 1000L, 1L, container = "mkv")),
        )
        val withoutNfo = SmbIndexedMovie(
            id = "m2",
            libraryId = "Movies",
            parsedTitle = "Matrix 4K",
            parsedYear = 1999,
            externalIds = SmbExternalIds(tmdb = 603L),
            metadata = SmbRichMetadata(
                title = "The Matrix",
                tmdbEnriched = true,
                hasLocalNfo = false,
                metadataSource = SmbMetadataSource.TMDB,
            ),
            files = listOf(SmbMediaFile("Movies/Matrix.4K.mkv", "Matrix.4K.mkv", 2000L, 1L, container = "mkv")),
        )
        val merged = SmbIndexer.mergeEnrichedMovies(listOf(withNfo, withoutNfo), preferLocal = false)
        assertEquals(1, merged.size)
        assertEquals(SmbMetadataSource.TMDB, merged.single().metadata.effectiveMetadataSource)
    }
}
