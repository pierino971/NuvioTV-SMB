package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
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
}
