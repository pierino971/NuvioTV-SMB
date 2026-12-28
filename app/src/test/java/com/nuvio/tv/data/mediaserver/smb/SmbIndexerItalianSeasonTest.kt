package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbIndexerItalianSeasonTest {

    private class FakeSmbTransport(
        private val dirs: Map<String, List<SmbFileEntry>>,
        private val textFiles: Map<String, String> = emptyMap(),
    ) : SmbTransport {
        override val isSupported: Boolean = true

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) =
            SmbConnectionCheck("Test NAS")

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String
        ): List<SmbFileEntry> = dirs[normalizeSmbRelativePath(relativePath)].orEmpty()

        override suspend fun readTextFile(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            maxBytes: Int
        ): String? = textFiles[normalizeSmbRelativePath(relativePath)]

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?
        ): SmbStreamHandle = error("unused")

        override fun releaseStream(token: String) = Unit

        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    private fun dir(path: String, name: String = path.substringAfterLast('/')) =
        SmbFileEntry(path, name, isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 1L)

    private fun file(path: String, size: Long = 500_000_000L, mtime: Long = 100L) =
        SmbFileEntry(path, path.substringAfterLast('/'), isDirectory = false, sizeBytes = size, lastModifiedEpochMs = mtime)

    private val location = SmbLocation(host = "192.168.1.10", share = "Media")
    private val creds = SmbCredentials.fromInputs(username = "", password = "", guest = true)
    private val noEnricher = SmbMetadataEnricher(apiKeyProvider = { "" })

    @Test
    fun `invalidates stale cached item whose metadata title is 1^ stagione`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = mapOf(
                "Serie" to listOf(dir("Serie/Gomorra")),
                "Serie/Gomorra" to listOf(dir("Serie/Gomorra/1^ stagione")),
                "Serie/Gomorra/1^ stagione" to listOf(file("Serie/Gomorra/1^ stagione/01 - Pilot.mkv")),
            )
        )
        val indexer = SmbIndexer(transport = transport, enricher = noEnricher, nowMs = { 1_000L })
        val library = ServerLibrary(id = "Serie", name = "Serie", kind = ServerMediaKind.SERIES)

        val stale = SmbIndexedLibrary(
            libraryId = "Serie",
            name = "Serie",
            kind = ServerMediaKind.SERIES,
            series = listOf(
                SmbIndexedSeries(
                    id = "stale-id",
                    libraryId = "Serie",
                    parsedTitle = "Unknown Series",
                    metadata = SmbRichMetadata(title = "1^ stagione"),
                )
            ),
            fileFingerprints = mapOf(
                "Serie/Gomorra/1^ stagione/01 - Pilot.mkv" to SmbFileFingerprint(500_000_000L, 100L)
            ),
            indexedAtEpochMs = 500L,
        )

        val indexed = indexer.indexLibrary("c1", location, creds, library, previous = stale)
        assertEquals(1, indexed.series.size)
        assertEquals("Gomorra", indexed.series.single().displayTitle)
        assertFalse(SmbFilenameParser.isSeasonOnlyLabel(indexed.series.single().parsedTitle))
    }

    @Test
    fun `resolves year-titled show folder and loads its tvshow nfo`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = mapOf(
                "Serie" to listOf(dir("Serie/1923")),
                "Serie/1923" to listOf(
                    dir("Serie/1923/1^ stagione"),
                    file("Serie/1923/tvshow.nfo", size = 200L, mtime = 10L)
                ),
                "Serie/1923/1^ stagione" to listOf(file("Serie/1923/1^ stagione/01 - Pilot.mkv")),
            ),
            textFiles = mapOf(
                "Serie/1923/tvshow.nfo" to "<tvshow><title>1923</title><year>2022</year></tvshow>"
            )
        )
        val indexer = SmbIndexer(transport = transport, enricher = noEnricher, nowMs = { 1_000L })
        val library = ServerLibrary(id = "Serie", name = "Serie", kind = ServerMediaKind.SERIES)

        val indexed = indexer.indexLibrary("c1", location, creds, library, previous = null)
        assertEquals(1, indexed.series.size)
        assertEquals("1923", indexed.series.single().displayTitle)
        assertEquals(2022, indexed.series.single().displayYear)
    }

    @Test
    fun `never emits 1^ serie as series title when nested directly under generic library root`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = mapOf(
                "Serie TV" to listOf(dir("Serie TV/1^ serie")),
                "Serie TV/1^ serie" to listOf(file("Serie TV/1^ serie/01 - Pilot.mkv")),
            )
        )
        val indexer = SmbIndexer(transport = transport, enricher = noEnricher, nowMs = { 1_000L })
        val library = ServerLibrary(id = "Serie TV", name = "Serie TV", kind = ServerMediaKind.SERIES)

        val indexed = indexer.indexLibrary("c1", location, creds, library, previous = null)
        assertEquals(1, indexed.series.size)
        val series = indexed.series.single()
        assertFalse(SmbFilenameParser.isSeasonOnlyLabel(series.parsedTitle))
        assertFalse(SmbFilenameParser.isSeasonOnlyLabel(series.displayTitle))
        assertTrue(series.displayTitle.isNotBlank())
    }

    @Test
    fun `detects un-enriched bare trailing serie or stagione item as stale for auto-healing`() {
        val indexer = SmbIndexer(transport = FakeSmbTransport(emptyMap()), enricher = noEnricher, nowMs = { 1_000L })
        val staleLib = SmbIndexedLibrary(
            libraryId = "Serie TV",
            name = "Serie TV",
            kind = ServerMediaKind.SERIES,
            series = listOf(
                SmbIndexedSeries(
                    id = "s1",
                    libraryId = "Serie TV",
                    parsedTitle = "Gomorra serie",
                    metadata = SmbRichMetadata(title = "Gomorra serie", tmdbEnriched = false),
                )
            ),
            indexedAtEpochMs = 100L,
        )
        assertTrue(indexer.hasStaleSeasonTitledItem(staleLib))

        val healedLib = staleLib.copy(
            series = listOf(
                staleLib.series.single().copy(
                    parsedTitle = "Gomorra",
                    metadata = SmbRichMetadata(title = "Gomorra", tmdbEnriched = false),
                )
            )
        )
        assertFalse(indexer.hasStaleSeasonTitledItem(healedLib))
    }

    @Test
    fun `preserves partial progress when cancelled during TMDB enrichment`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = mapOf(
                "Movies" to listOf(
                    file("Movies/Alpha (2020).mkv", size = 500_000_000L, mtime = 1L),
                    file("Movies/Beta (2021).mkv", size = 500_000_000L, mtime = 2L),
                )
            )
        )
        val alphaEnriched = kotlinx.coroutines.CompletableDeferred<Unit>()
        val jobRef = arrayOfNulls<kotlinx.coroutines.Job>(1)
        val cancellingEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "fake-key" },
            httpRawGet = { url ->
                if (url.contains("search/movie") && url.contains("Beta")) {
                    alphaEnriched.await()
                    kotlinx.coroutines.delay(50)
                }
                if (url.contains("search/movie")) {
                    SmbHttpResponse(200, """{"results":[{"id":1,"title":"Alpha","release_date":"2020-01-01","popularity":50.0}]}""")
                } else {
                    SmbHttpResponse(200, """{"id":1,"title":"Alpha","release_date":"2020-01-01"}""")
                }
            },
            maxConcurrency = 2,
        )
        val savedSnapshots = mutableListOf<SmbIndexedLibrary>()
        val indexer = SmbIndexer(transport = transport, enricher = cancellingEnricher, nowMs = { 1_000L })
        val library = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE)

        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            indexer.indexLibrary(
                connectionId = "c1",
                location = location,
                credentials = creds,
                library = library,
                previous = null,
                onProgress = { progress ->
                    if (progress.phase == SmbIndexPhase.ENRICHING && progress.enrichedItems >= 1) {
                        alphaEnriched.complete(Unit)
                        jobRef[0]?.cancel()
                    }
                },
                onPartialSave = { savedSnapshots += it },
            )
        }
        jobRef[0] = job
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(savedSnapshots.isNotEmpty())
        val last = savedSnapshots.last()
        assertEquals(2, last.movies.size)
        assertTrue(last.movies.any { it.metadata.tmdbEnriched })
    }

    @Test
    fun `walk-phase cancel preserves existing items merges with stable ids and does not fast-path next scan`() = runBlocking {
        val libId = "Media"
        val gomorraKey = "${SmbFilenameParser.normalizeSeriesTitleKey("Gomorra")}|"
        val existingSeriesId = SmbIndexer.stableItemId("s", libId, gomorraKey)
        val alphaKey = "${SmbFilenameParser.normalizeTitleKey("Alpha")}|2020"
        val existingMovieId = SmbIndexer.stableItemId("m", libId, alphaKey)
        val betaKey = "${SmbFilenameParser.normalizeTitleKey("Beta")}|2021"
        val expectedBetaId = SmbIndexer.stableItemId("m", libId, betaKey)

        val previous = SmbIndexedLibrary(
            libraryId = libId,
            name = "Media",
            kind = ServerMediaKind.MIXED,
            movies = listOf(
                SmbIndexedMovie(
                    id = existingMovieId,
                    libraryId = libId,
                    parsedTitle = "Alpha",
                    parsedYear = 2020,
                    externalIds = SmbExternalIds(tmdb = 100L),
                    metadata = SmbRichMetadata(title = "Alpha", tmdbEnriched = true),
                    files = listOf(SmbMediaFile("Media/Alpha (2020).mkv", "Alpha (2020).mkv", 500_000_000L, 10L, "MKV")),
                )
            ),
            series = listOf(
                SmbIndexedSeries(
                    id = existingSeriesId,
                    libraryId = libId,
                    parsedTitle = "Gomorra",
                    metadata = SmbRichMetadata(title = "Gomorra", tmdbEnriched = true),
                    episodes = listOf(
                        SmbIndexedEpisode(
                            id = "$existingSeriesId:s1e1",
                            seriesId = existingSeriesId,
                            season = 1,
                            episode = 1,
                            title = "Pilot",
                            files = listOf(SmbMediaFile("Media/Gomorra/S01E01.mkv", "S01E01.mkv", 400_000_000L, 11L, "MKV")),
                        )
                    ),
                    enrichedSeasons = setOf(1),
                )
            ),
            fileFingerprints = mapOf(
                "Media/Alpha (2020).mkv" to SmbFileFingerprint(500_000_000L, 10L),
                "Media/Gomorra/S01E01.mkv" to SmbFileFingerprint(400_000_000L, 11L),
            ),
            indexedAtEpochMs = 500L,
        )

        var shouldCancelOnGamma = true
        val gomorraScanned = kotlinx.coroutines.CompletableDeferred<Unit>()
        val jobRef = arrayOfNulls<kotlinx.coroutines.Job>(1)
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) =
                SmbConnectionCheck("Test NAS")

            override suspend fun listDirectory(
                location: SmbLocation,
                credentials: SmbCredentials,
                relativePath: String
            ): List<SmbFileEntry> = when (normalizeSmbRelativePath(relativePath)) {
                "Media" -> listOf(
                    file("Media/Beta (2021).mkv", size = 600_000_000L, mtime = 20L),
                    dir("Media/Gomorra"),
                    dir("Media/GammaDir"),
                )
                "Media/Gomorra" -> listOf(
                    file("Media/Gomorra/S01E02.mkv", size = 410_000_000L, mtime = 21L),
                )
                "Media/GammaDir" -> {
                    if (shouldCancelOnGamma) {
                        gomorraScanned.await()
                        jobRef[0]?.cancel()
                        kotlinx.coroutines.delay(50)
                    }
                    listOf(file("Media/GammaDir/Gamma (2022).mkv", size = 700_000_000L, mtime = 22L))
                }
                else -> emptyList()
            }

            override suspend fun readTextFile(
                location: SmbLocation,
                credentials: SmbCredentials,
                relativePath: String,
                maxBytes: Int
            ): String? = null

            override suspend fun openStreamUrl(
                connectionId: String,
                location: SmbLocation,
                credentials: SmbCredentials,
                relativePath: String,
                fileName: String,
                sizeBytes: Long?
            ): SmbStreamHandle = error("unused")

            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }

        val savedSnapshots = mutableListOf<SmbIndexedLibrary>()
        val indexer = SmbIndexer(transport = transport, enricher = noEnricher, nowMs = { 2_000L })
        val library = ServerLibrary(id = libId, name = "Media", kind = ServerMediaKind.MIXED)

        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            indexer.indexLibrary(
                connectionId = "c1",
                location = location,
                credentials = creds,
                library = library,
                previous = previous,
                onProgress = { progress ->
                    if (progress.foundVideos >= 2) gomorraScanned.complete(Unit)
                },
                onPartialSave = { savedSnapshots += it },
            )
        }
        jobRef[0] = job
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(1, savedSnapshots.size)
        val partial = savedSnapshots.single()

        // Must never poison fileFingerprints on a cancelled walk snapshot.
        assertTrue(partial.fileFingerprints.isEmpty())

        // Existing movie preserved + new movie added with real stableItemId (not "movie:...").
        assertEquals(2, partial.movies.size)
        assertTrue(partial.movies.any { it.id == existingMovieId && it.metadata.tmdbEnriched })
        assertTrue(partial.movies.any { it.id == expectedBetaId && it.parsedTitle == "Beta" })
        assertTrue(partial.movies.none { it.id.startsWith("movie:") })

        // Existing series preserved with S01E01 + new S01E02 merged in (no duplicate series entry).
        assertEquals(1, partial.series.size)
        val gomorra = partial.series.single()
        assertEquals(existingSeriesId, gomorra.id)
        assertTrue(gomorra.metadata.tmdbEnriched)
        assertEquals(listOf(1, 2), gomorra.episodes.map { it.episode })
        assertTrue(gomorra.episodes.all { it.seriesId == existingSeriesId })
        assertFalse(1 in gomorra.enrichedSeasons)

        // Next non-cancelled scan must NOT falsely fast-path and must discover Gamma.
        shouldCancelOnGamma = false
        val full = indexer.indexLibrary(
            connectionId = "c1",
            location = location,
            credentials = creds,
            library = library,
            previous = partial,
        )
        assertTrue(full.movies.any { it.parsedTitle == "Gamma" })
        assertTrue(full.fileFingerprints.containsKey("Media/GammaDir/Gamma (2022).mkv"))
        assertTrue(full.fileFingerprints.containsKey("Media/Beta (2021).mkv"))
        assertTrue(full.fileFingerprints.containsKey("Media/Gomorra/S01E02.mkv"))
    }
}
