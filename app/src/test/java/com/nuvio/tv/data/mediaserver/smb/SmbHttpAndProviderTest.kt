package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerPersistence
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerSession
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
            assertEquals("Expected active MRU index kept strong on constrained heap", 1, provider.strongMemoryIndexCountForTest())
            assertEquals("Expected no soft entries for single MRU connection", 0, provider.softMemoryIndexCountForTest())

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

    @Test
    fun constrainedHeapKeepsMruStrongAndDemotesOlderConnectionToSoftReference() = runBlocking {
        try {
            AppMemoryPressure.apiLevelProvider = { 28 }
            AppMemoryPressure.heapProvider = {
                AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 224L * 1024 * 1024)
            }
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
            val index1 = SmbConnectionIndex(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 1_000L,
                libraries = mapOf("Movies" to SmbIndexedLibrary("Movies", "Movies", ServerMediaKind.MOVIE))
            )
            val index2 = SmbConnectionIndex(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 2_000L,
                libraries = mapOf("Series" to SmbIndexedLibrary("Series", "Series", ServerMediaKind.SERIES))
            )
            val stored = mapOf(
                "c1" to json.encodeToString(SmbConnectionIndex.serializer(), index1),
                "c2" to json.encodeToString(SmbConnectionIndex.serializer(), index2),
            )
            val provider = SmbProvider(
                transportProvider = { FakeSmbTransport() },
                discoveryProvider = { EmptySmbDiscovery },
                indexStorageRead = { id -> stored[id] },
                indexStorageWrite = { _, _ -> },
                indexStorageClear = {},
                workDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )

            assertNotNull(provider.cachedIndexOrLoad("c1"))
            assertEquals(1, provider.strongMemoryIndexCountForTest())
            assertEquals(0, provider.softMemoryIndexCountForTest())

            assertNotNull(provider.cachedIndexOrLoad("c2"))
            assertEquals("Only MRU connection should remain strong on constrained heap", 1, provider.strongMemoryIndexCountForTest())
            assertEquals("Older connection should be demoted to soft cache", 1, provider.softMemoryIndexCountForTest())

            provider.evictMemoryIndexes(excludeConnectionId = "c2")
            assertEquals(1, provider.strongMemoryIndexCountForTest())
            assertEquals(0, provider.softMemoryIndexCountForTest())

            provider.evictMemoryIndexes()
            assertEquals(0, provider.strongMemoryIndexCountForTest())
            assertEquals(0, provider.softMemoryIndexCountForTest())
        } finally {
            AppMemoryPressure.resetForTest()
        }
    }

    @Test
    fun oomDuringIndexLoadThrowsFailedWithoutRescanOrDiskOverwrite() = runBlocking {
        val listDirCalls = AtomicInteger(0)
        val writeCalls = AtomicInteger(0)
        val failReadWithOom = AtomicBoolean(true)
        val stored = mutableMapOf("c1" to """{"version":$SMB_INDEX_VERSION,"indexedAtEpochMs":1000,"libraries":{}}""")
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> {
                listDirCalls.incrementAndGet()
                return emptyList()
            }
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
            override suspend fun readBinaryFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): ByteArray? = null
            override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?): SmbStreamHandle =
                SmbStreamHandle("tok", "http://127.0.0.1:1234/smb/tok/$fileName")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { EmptySmbDiscovery },
            indexStorageRead = { id ->
                if (failReadWithOom.get()) throw OutOfMemoryError("Simulated OOM decoding SMB index")
                stored[id]
            },
            indexStorageWrite = { id, raw ->
                writeCalls.incrementAndGet()
                if (raw == null) stored.remove(id) else stored[id] = raw
            },
            indexStorageClear = { stored.clear() },
            workDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)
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
                libraries = listOf(lib),
                enabled = true,
            ),
            creds.encode(),
        )

        try {
            provider.libraryPage(session, lib, start = 0, limit = 20)
            fail("Expected ServerException(FAILED) when index read throws OOM")
        } catch (err: ServerException) {
            assertEquals(ServerFailure.FAILED, err.failure)
            assertTrue("Cause should preserve OutOfMemoryError", err.cause is OutOfMemoryError)
        }

        assertEquals("OOM on index load must NOT trigger a surprise SMB rescan", 0, listDirCalls.get())
        assertEquals("OOM on index load must NOT overwrite intact disk index", 0, writeCalls.get())
        assertTrue("Intact disk index entry must still exist", stored.containsKey("c1"))
    }

    @Test
    fun progressiveSaveFollowedByUnchangedLibraryStillFinalizesSummaryAndNotifies() = runBlocking {
        val now = AtomicLong(10_000L)
        val storedRaw = mutableMapOf<String, String?>()
        val movieFiles = (1..25).map { idx ->
            SmbFileEntry(
                relativePath = "Movies/Film $idx (2022).mkv",
                name = "Film $idx (2022).mkv",
                isDirectory = false,
                sizeBytes = 500_000_000L,
                lastModifiedEpochMs = 100L + idx,
            )
        }
        val showFiles = listOf(
            SmbFileEntry(
                relativePath = "Series/Test Show/Test Show S01E01.mkv",
                name = "Test Show S01E01.mkv",
                isDirectory = false,
                sizeBytes = 300_000_000L,
                lastModifiedEpochMs = 500L,
            )
        )
        val includeMovies = AtomicBoolean(false)
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> =
                when (normalizeSmbRelativePath(relativePath)) {
                    "Movies" -> if (includeMovies.get()) movieFiles else emptyList()
                    "Series" -> listOf(SmbFileEntry("Series/Test Show", "Test Show", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 500L))
                    "Series/Test Show" -> showFiles
                    else -> emptyList()
                }
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
            override suspend fun readBinaryFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): ByteArray? = null
            override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?): SmbStreamHandle =
                SmbStreamHandle("tok", "http://127.0.0.1:1234/smb/tok/$fileName")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val provider = SmbProvider(
                transportProvider = { transport },
                discoveryProvider = { EmptySmbDiscovery },
                enricher = SmbMetadataEnricher(apiKeyProvider = { "" }, nowMs = now::get),
                indexStorageRead = { id -> storedRaw[id] },
                indexStorageWrite = { id, raw -> storedRaw[id] = raw },
                indexStorageClear = { storedRaw.clear() },
                nowMs = now::get,
                workDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            val moviesLib = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE, selected = true)
            val seriesLib = ServerLibrary(id = "Series", name = "Series", kind = ServerMediaKind.SERIES, selected = true)
            val conn = ServerConnection(
                id = "c1",
                providerId = SmbProvider.ID,
                name = "NAS",
                address = "smb://192.168.1.2/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = listOf(moviesLib, seriesLib),
                enabled = true,
            )
            val persistence = object : ServerPersistence {
                private val saved = mutableMapOf<Int, String?>()
                override fun read(profileId: Int): String? = saved[profileId]
                override fun write(profileId: Int, value: String?) { saved[profileId] = value }
                override fun clear() { saved.clear() }
            }
            val repo = ServerRepository(persistence = persistence, providers = listOf(provider), scope = repoScope, initialProfileId = 1)
            provider.attachRepository(repo)
            repo.store(conn, SmbCredentials.fromInputs("", "", "", guest = true).encode())

            // Pass 1: index Series while Movies is empty.
            provider.reindex("c1")
            val revAfterFirst = repo.uiState.value.revision

            // Pass 2: Movies now has 25 files (>= 20 progressive persist threshold) so lib 0 triggers
            // progressive save (savedPartially=true, needsFinalPersist=false), while lib 1 (Series) is unchanged!
            includeMovies.set(true)
            now.addAndGet(10_000L)
            val summary = provider.reindex("c1")

            assertEquals("notifyIndexUpdated must fire even when savedPartially && !needsFinalPersist", revAfterFirst + 1, repo.uiState.value.revision)
            assertEquals(25, summary.movieCount)
            assertEquals(1, summary.seriesCount)
            assertEquals(25, provider.summaries.value["c1"]?.movieCount)
            assertEquals(1, provider.summaries.value["c1"]?.seriesCount)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun loadIndexFromCacheReusesValidOnDiskSummarySidecarWithoutRewriting() {
        val tempDir = createTempDirectory("nuvio-smb-sidecar-test").toFile()
        try {
            SmbIndexStorage.initializeForDirectory(tempDir)
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
            val index = SmbConnectionIndex(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 42_000L,
                negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                libraries = mapOf("Movies" to SmbIndexedLibrary("Movies", "Movies", ServerMediaKind.MOVIE)),
            )
            val sidecar = SmbIndexSummarySidecar(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 42_000L,
                movieCount = 7,
                seriesCount = 3,
                episodeCount = 24,
                fileCount = 31,
                libraryIds = listOf("Movies"),
                libraryItemCounts = mapOf("Movies" to 7),
            )
            SmbIndexStorage.writeIndex("c1", index, json)
            SmbIndexStorage.writeSummary("c1", sidecar, json)

            val summaryFile = File(tempDir, "c1.summary.json")
            assertTrue(summaryFile.isFile)
            val sentinelMtime = 1_600_000_000_000L
            assertTrue(summaryFile.setLastModified(sentinelMtime))
            val recordedMtime = summaryFile.lastModified()

            val provider = SmbProvider(
                transportProvider = { FakeSmbTransport() },
                discoveryProvider = { EmptySmbDiscovery },
                workDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            val loaded = provider.cachedIndexOrLoad("c1")
            assertNotNull(loaded)
            assertEquals(7, provider.summaries.value["c1"]?.movieCount)
            assertEquals(3, provider.summaries.value["c1"]?.seriesCount)
            assertEquals("Valid on-disk summary sidecar must NOT be rewritten on load", recordedMtime, summaryFile.lastModified())

            // Verify SmbIndexStorage.readIndexResult distinguishes NotFound vs Loaded.
            assertTrue(SmbIndexStorage.readIndexResult("missing-conn", json) is SmbIndexLoadResult.NotFound)
            assertTrue(SmbIndexStorage.readIndexResult("c1", json) is SmbIndexLoadResult.Loaded)
        } finally {
            SmbIndexStorage.initializeForDirectory(null)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun loadIndexFromCacheIgnoresStaleSummarySidecarWhenSelectedLibrariesShrank() = runBlocking {
        val tempDir = createTempDirectory("nuvio-smb-stale-sidecar-test").toFile()
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            SmbIndexStorage.initializeForDirectory(tempDir)
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
            val movie = SmbIndexedMovie(
                id = "m1",
                libraryId = "Movies",
                parsedTitle = "Film 1",
                files = listOf(SmbMediaFile("Movies/Film 1.mkv", "Film 1.mkv", 100L, 1L, container = "mkv")),
            )
            val show = SmbIndexedSeries(
                id = "s1",
                libraryId = "Series",
                parsedTitle = "Show 1",
                episodes = listOf(
                    SmbIndexedEpisode(
                        id = "e1",
                        seriesId = "s1",
                        season = 1,
                        episode = 1,
                        title = "Ep 1",
                        files = listOf(SmbMediaFile("Series/Show 1/S01E01.mkv", "S01E01.mkv", 100L, 1L, container = "mkv")),
                    )
                ),
            )
            val index = SmbConnectionIndex(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 55_000L,
                negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                libraries = mapOf(
                    "Movies" to SmbIndexedLibrary("Movies", "Movies", ServerMediaKind.MOVIE, movies = listOf(movie)),
                    "Series" to SmbIndexedLibrary("Series", "Series", ServerMediaKind.SERIES, series = listOf(show)),
                ),
            )
            // Sidecar still reflects both Movies and Series, while connection now only selects Movies.
            val staleSidecar = SmbIndexSummarySidecar(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 55_000L,
                movieCount = 1,
                seriesCount = 1,
                episodeCount = 1,
                fileCount = 2,
                libraryIds = listOf("Movies", "Series"),
                libraryItemCounts = mapOf("Movies" to 1, "Series" to 1),
            )
            SmbIndexStorage.writeIndex("c1", index, json)
            SmbIndexStorage.writeSummary("c1", staleSidecar, json)

            val provider = SmbProvider(
                transportProvider = { FakeSmbTransport() },
                discoveryProvider = { EmptySmbDiscovery },
                workDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            val persistence = object : ServerPersistence {
                private val saved = mutableMapOf<Int, String?>()
                override fun read(profileId: Int): String? = saved[profileId]
                override fun write(profileId: Int, value: String?) { saved[profileId] = value }
                override fun clear() { saved.clear() }
            }
            val repo = ServerRepository(persistence = persistence, providers = listOf(provider), scope = repoScope, initialProfileId = 1)
            provider.attachRepository(repo)
            val conn = ServerConnection(
                id = "c1",
                providerId = SmbProvider.ID,
                name = "NAS",
                address = "smb://192.168.1.2/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = listOf(
                    ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    ServerLibrary("Series", "Series", ServerMediaKind.SERIES, selected = false),
                ),
                enabled = true,
            )
            repo.store(conn, SmbCredentials.fromInputs("", "", "", guest = true).encode())

            val summary = provider.indexSummary("c1")
            assertNotNull(summary)
            assertEquals("Selected Movies count must be preserved", 1, summary!!.movieCount)
            assertEquals("Unselected Series must not leak from stale summary sidecar", 0, summary.seriesCount)
        } finally {
            repoScope.cancel()
            SmbIndexStorage.initializeForDirectory(null)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun streamingIndexStorageIoErrorPreservesDiskFileAndFailsWithoutRescan() = runBlocking {
        val tempDir = createTempDirectory("nuvio-smb-io-err-test").toFile()
        val indexFile = File(tempDir, "c1.json")
        try {
            SmbIndexStorage.initializeForDirectory(tempDir)
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
            val index = SmbConnectionIndex(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 99_000L,
                negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                libraries = mapOf("Movies" to SmbIndexedLibrary("Movies", "Movies", ServerMediaKind.MOVIE)),
            )
            SmbIndexStorage.writeIndex("c1", index, json)
            assertTrue(indexFile.isFile)
            // Revoke read permission to force an IOException (FileNotFoundException) during FileInputStream open.
            assertTrue("Expected setReadable(false) to succeed", indexFile.setReadable(false))
            assertFalse("Expected indexFile to be unreadable", indexFile.canRead())
            val res = SmbIndexStorage.readIndexResult("c1", json)
            assertTrue("Unreadable disk file must return Failed, got $res", res is SmbIndexLoadResult.Failed)
            assertTrue("Disk index file must be preserved on IO error", indexFile.isFile)

            val listCalls = AtomicInteger(0)
            val transport = object : SmbTransport {
                override val isSupported: Boolean = true
                override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = SmbConnectionCheck("NAS")
                override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> {
                    listCalls.incrementAndGet()
                    return emptyList()
                }
                override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? = null
                override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?): SmbStreamHandle =
                    SmbStreamHandle("tok", "http://127.0.0.1:1234/smb/tok/$fileName")
                override fun releaseStream(token: String) = Unit
                override fun releaseConnectionStreams(connectionId: String) = Unit
            }
            val provider = SmbProvider(
                transportProvider = { transport },
                discoveryProvider = { EmptySmbDiscovery },
                workDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
            val creds = SmbCredentials.fromInputs("", "", "", guest = true)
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
                    libraries = listOf(lib),
                    enabled = true,
                ),
                creds.encode(),
            )
            try {
                provider.libraryPage(session, lib, start = 0, limit = 10)
                fail("Expected ServerException(FAILED) on streaming IO failure")
            } catch (err: ServerException) {
                assertEquals(ServerFailure.FAILED, err.failure)
            }
            assertEquals("Streaming IO failure must not trigger surprise rescan", 0, listCalls.get())
            assertTrue("Disk index file must remain intact", indexFile.isFile)
        } finally {
            indexFile.setReadable(true)
            SmbIndexStorage.initializeForDirectory(null)
            tempDir.deleteRecursively()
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
