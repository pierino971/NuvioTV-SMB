package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerPersistence
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerSession
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbHttpAndProviderTest {

    @Test
    fun updateLibrarySelectionDeOverlapsIndexedButPreservesBrowseOnly() {
        val provider = SmbProvider(
            transportProvider = { FakeSmbTransport() },
            discoveryProvider = { EmptySmbDiscovery },
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {}
        )
        val libs = listOf(
            ServerLibrary(id = "", name = "Root", kind = ServerMediaKind.MIXED, selected = true, browseOnly = false),
            ServerLibrary(id = "Films", name = "Films", kind = ServerMediaKind.MOVIE, selected = false, browseOnly = false),
            ServerLibrary(id = "Books", name = "Books", kind = ServerMediaKind.MIXED, selected = false, browseOnly = true)
        )
        val updated = provider.updateLibrarySelection(libs, "Films", selected = true)
        assertFalse(updated.first { it.id == "" }.selected)
        assertTrue(updated.first { it.id == "Films" }.selected)
        assertTrue(updated.first { it.id == "Books" }.browseOnly)
    }

    @Test
    fun browseOnlyFolderIsExcludedFromLibraryPageAndSearch() = runBlocking {
        val provider = SmbProvider(
            transportProvider = { FakeSmbTransport() },
            discoveryProvider = { EmptySmbDiscovery },
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {}
        )
        val creds = SmbCredentials.fromInputs("", "", "", guest = true, autoAddToSaved = false)
        val browseLib = ServerLibrary(id = "Unsorted", name = "Unsorted", kind = ServerMediaKind.MIXED, selected = false, browseOnly = true)
        val session = ServerSession(
            ServerConnection(
                id = "c1",
                providerId = SmbProvider.ID,
                name = "NAS",
                address = "smb://192.168.1.2/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = listOf(browseLib)
            ),
            creds.encode()
        )
        val page = provider.libraryPage(session, browseLib, 0, 20)
        assertTrue(page.items.isEmpty())
        assertEquals(0, page.totalCount)

        val searchResults = provider.search(session, ServerMediaKind.MIXED, listOf(browseLib), "movie", 20)
        assertTrue(searchResults.isEmpty())

        val extIndex = provider.externalIdIndex(session, browseLib, 0, 50)
        assertTrue(extIndex.items.isEmpty())
    }

    @Test
    fun evictMemoryIndexesAndTimeoutPreservationHelpersWork() {
        val timeout = SocketTimeoutException("disk spinning up")
        assertTrue(JvmSmbTransport.isTimeoutError(timeout))
        assertTrue(JvmSmbTransport.shouldPreserveSharedHandleOnTimeout(timeout, activeUsers = 2, evicted = false, handleAlive = true))
        assertFalse(JvmSmbTransport.shouldPreserveSharedHandleOnTimeout(timeout, activeUsers = 1, evicted = false, handleAlive = true))
        assertTrue(JvmSmbTransport.isStaleSessionError(IOException("reset")))
    }

    @Test
    fun defaultsAreDeviceLocalAndOutOfSavedLibrary() {
        val provider = SmbProvider(
            transportProvider = { FakeSmbTransport() },
            discoveryProvider = { EmptySmbDiscovery },
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {}
        )
        assertFalse(provider.syncsSignIn)
        assertTrue(provider.supportsManualAdd)
        assertFalse(provider.preservesLibrarySelectionOnReconnect)
        assertFalse(SmbCredentials.fromInputs("", "", "", guest = true).autoAddToSaved)
    }

    @Test
    fun readAheadUsesSixSlotsPacksShortReadsAndStreamsFullRange() {
        assertEquals(6, SmbHttpStreamServer.READ_AHEAD_SLOTS)

        val totalSize = 3 * 1024 * 1024 // 3 MB
        val maxRead = 64 * 1024 // Simulate NAS negotiating 64 KB SMB2 maxReadSize
        val chunkSize = SmbHttpStreamServer.ANDROID_STREAM_CHUNK_SIZE // 512 KB
        val payload = ByteArray(totalSize) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val sequentialCalls = AtomicInteger(0)
        val readAtCalls = AtomicInteger(0)

        val reader = object : SmbByteReader {
            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                readAtCalls.incrementAndGet()
                val start = offset.toInt()
                if (start >= payload.size) return -1
                val count = minOf(length, maxRead, payload.size - start)
                System.arraycopy(payload, start, buffer, 0, count)
                return count
            }

            override fun readSequential(
                expectedOffset: Long,
                buffer: ByteArray,
                bufferOffset: Int,
                length: Int,
            ): Int {
                sequentialCalls.incrementAndGet()
                val start = expectedOffset.toInt()
                if (start >= payload.size) return -1
                val count = minOf(length, maxRead, payload.size - start)
                System.arraycopy(payload, start, buffer, bufferOffset, count)
                return count
            }

            override fun close() = Unit
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val chunks = mutableListOf<Int>()
            val collected = ByteArray(totalSize)
            var pos = 0
            SmbSequentialReadAhead(
                reader = reader,
                startOffset = 0L,
                length = totalSize.toLong(),
                totalSize = totalSize.toLong(),
                chunkSize = chunkSize,
                readAheadSlots = SmbHttpStreamServer.READ_AHEAD_SLOTS,
                executor = executor,
            ).use { readAhead ->
                while (true) {
                    val chunk = readAhead.takeNext()
                    chunk.error?.let { throw it }
                    if (chunk.length <= 0) break
                    chunks += chunk.length
                    System.arraycopy(chunk.buffer, 0, collected, pos, chunk.length)
                    pos += chunk.length
                    readAhead.recycle(chunk.buffer)
                }
            }
            assertEquals(totalSize, pos)
            assertArrayEquals(payload, collected)
            assertTrue("Expected readSequential to be used", sequentialCalls.get() > 0)
            assertEquals("Expected readAt not to be used during sequential read-ahead", 0, readAtCalls.get())
            assertEquals("First chunk should emit immediately after 1 short read", maxRead, chunks.first())
            assertEquals("Second chunk should be packed to full chunkSize", chunkSize, chunks[1])
            assertTrue("Expected all middle chunks packed to full chunkSize, got $chunks", chunks.drop(1).dropLast(1).all { it == chunkSize })
        } finally {
            executor.shutdownNow()
        }

        val server = SmbHttpStreamServer()
        try {
            val handle = server.register(
                connectionId = "c1",
                fileName = "movie.mkv",
                source = object : SmbRandomAccessSource {
                    override fun sizeBytes(): Long = totalSize.toLong()
                    override fun openReader(): SmbByteReader = object : SmbByteReader {
                        override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                            val start = offset.toInt()
                            if (start >= payload.size) return -1
                            val count = minOf(length, maxRead, payload.size - start)
                            System.arraycopy(payload, start, buffer, 0, count)
                            return count
                        }

                        override fun readSequential(
                            expectedOffset: Long,
                            buffer: ByteArray,
                            bufferOffset: Int,
                            length: Int,
                        ): Int {
                            val start = expectedOffset.toInt()
                            if (start >= payload.size) return -1
                            val count = minOf(length, maxRead, payload.size - start)
                            System.arraycopy(payload, start, buffer, bufferOffset, count)
                            return count
                        }

                        override fun close() = Unit
                    }
                },
            )
            val rangeStart = 1024
            val rangeEnd = 2 * 1024 * 1024 + 511
            val conn = (URL(handle.url).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
                connectTimeout = 5_000
                readTimeout = 5_000
            }
            try {
                assertEquals(206, conn.responseCode)
                val body = conn.inputStream.use { it.readBytes() }
                assertArrayEquals(payload.copyOfRange(rangeStart, rangeEnd + 1), body)
            } finally {
                conn.disconnect()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun suppressesMidScanNotifyIndexUpdatedAndDemotesIdleIndexOnConstrainedHeap() = runBlocking {
        val now = AtomicLong(1_000L)
        val storageWrites = AtomicInteger(0)
        val storedRaw = mutableMapOf<String, String?>()
        val movieFiles = (1..60).map { idx ->
            SmbFileEntry(
                relativePath = "Movies/Film $idx (2020).mkv",
                name = "Film $idx (2020).mkv",
                isDirectory = false,
                sizeBytes = 1_000_000_000L,
                lastModifiedEpochMs = 100L + idx,
            )
        }
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> =
                if (normalizeSmbRelativePath(relativePath) == "Movies") movieFiles else emptyList()
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
            override suspend fun readBinaryFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): ByteArray? = null
            override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?): SmbStreamHandle =
                SmbStreamHandle("tok", "http://127.0.0.1:1234/smb/tok/$fileName")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }

        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            AppMemoryPressure.apiLevelProvider = { 28 }
            AppMemoryPressure.heapProvider = {
                AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 224L * 1024 * 1024)
            }

            lateinit var repo: ServerRepository
            var initialRevision = 0
            val revisionsSeenMidEnrich = mutableListOf<Int>()
            val enrichCalls = AtomicInteger(0)
            val enricher = SmbMetadataEnricher(
                apiKeyProvider = { "test-key" },
                minRequestIntervalMs = 0L,
                nowMs = now::get,
                maxConcurrency = 1,
                httpRawGet = { _ ->
                    val call = enrichCalls.incrementAndGet()
                    // Advance past constrained partial-save interval (20s) after item 50 triggers partial save.
                    if (call >= 50) {
                        now.addAndGet(25_000L)
                    }
                    revisionsSeenMidEnrich += repo.uiState.value.revision
                    SmbHttpResponse(status = 404, body = "{}")
                },
            )
            val provider = SmbProvider(
                transportProvider = { transport },
                discoveryProvider = { EmptySmbDiscovery },
                enricher = enricher,
                indexStorageRead = { id -> storedRaw[id] },
                indexStorageWrite = { id, raw ->
                    storageWrites.incrementAndGet()
                    storedRaw[id] = raw
                },
                indexStorageClear = { storedRaw.clear() },
                nowMs = now::get,
                workDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            val moviesLib = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE, selected = true)
            val seriesLib = ServerLibrary(id = "Series", name = "Series", kind = ServerMediaKind.SERIES, selected = true)
            val creds = SmbCredentials.fromInputs("", "", "", guest = true, customFolders = listOf(
                SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
            ))
            val conn = ServerConnection(
                id = "c1",
                providerId = SmbProvider.ID,
                name = "NAS",
                address = "smb://192.168.1.2/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = listOf(moviesLib),
                enabled = true,
            )
            val persistence = object : ServerPersistence {
                private val saved = mutableMapOf<Int, String?>()
                override fun read(profileId: Int): String? = saved[profileId]
                override fun write(profileId: Int, value: String?) {
                    saved[profileId] = value
                }
                override fun clear() {
                    saved.clear()
                }
            }
            repo = ServerRepository(persistence = persistence, providers = listOf(provider), scope = repoScope, initialProfileId = 1)
            provider.attachRepository(repo)
            repo.store(conn, creds.encode())
            initialRevision = repo.uiState.value.revision

            provider.reindex("c1")

            assertTrue("Expected at least one partial save write plus final write, got ${storageWrites.get()}", storageWrites.get() >= 2)
            assertTrue("Expected notifyIndexUpdated() not to fire mid-scan, got $revisionsSeenMidEnrich vs initial=$initialRevision",
                revisionsSeenMidEnrich.all { it == initialRevision })
            assertEquals("Expected exactly one notifyIndexUpdated() on completion", initialRevision + 1, repo.uiState.value.revision)
            assertEquals("Expected strong index cache cleared when idle on constrained heap", 0, provider.strongMemoryIndexCountForTest())
            assertEquals("Expected soft index cache retained when idle on constrained heap", 1, provider.softMemoryIndexCountForTest())

            // Verify direct MOVIE and SERIES slicing matches pagination offsets and totalCount.
            val session = repo.session("c1")!!
            val page0 = provider.libraryPage(session, moviesLib, start = 0, limit = 15)
            val page1 = provider.libraryPage(session, moviesLib, start = 15, limit = 15)
            assertEquals(60, page0.totalCount)
            assertEquals(15, page0.items.size)
            assertEquals(60, page1.totalCount)
            assertEquals(15, page1.items.size)
            assertTrue(page0.items.map { it.preview.id }.intersect(page1.items.map { it.preview.id }.toSet()).isEmpty())
            val emptySeriesPage = provider.libraryPageFromCacheOnly(session, seriesLib, start = 0, limit = 15)
            assertEquals(0, emptySeriesPage.totalCount)

            // Verify cancellation via cancelActiveScans still triggers notifyIndexUpdated() once.
            val cancelRevisionBefore = repo.uiState.value.revision
            lateinit var cancelProvider: SmbProvider
            val cancelEnricher = SmbMetadataEnricher(
                apiKeyProvider = { "test-key" },
                minRequestIntervalMs = 0L,
                nowMs = now::get,
                maxConcurrency = 1,
                httpRawGet = { _ ->
                    cancelProvider.cancelActiveScans("c1")
                    SmbHttpResponse(status = 404, body = "{}")
                },
            )
            cancelProvider = SmbProvider(
                transportProvider = { transport },
                discoveryProvider = { EmptySmbDiscovery },
                enricher = cancelEnricher,
                indexStorageRead = { id -> storedRaw[id] },
                indexStorageWrite = { id, raw -> storedRaw[id] = raw },
                indexStorageClear = { storedRaw.clear() },
                nowMs = now::get,
                workDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            cancelProvider.attachRepository(repo)
            var cancelled = false
            try {
                cancelProvider.reindex("c1", forceRebuildMetadata = true)
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals("Expected notifyIndexUpdated() on cancel", cancelRevisionBefore + 1, repo.uiState.value.revision)
        } finally {
            repoScope.cancel()
            AppMemoryPressure.resetForTest()
        }
    }

    private object EmptySmbDiscovery : SmbNetworkDiscovery {
        override val isSupported: Boolean = false
        override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = emptyFlow()
    }

    private class FakeSmbTransport : SmbTransport {
        override val isSupported: Boolean = true
        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) =
            SmbConnectionCheck("NAS")
        override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) =
            emptyList<SmbFileEntry>()
        override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
        override suspend fun readBinaryFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): ByteArray? = null
        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?
        ): SmbStreamHandle = SmbStreamHandle("tok", "http://127.0.0.1:1234/smb/tok/$fileName")
        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }
}
