package com.nuvio.tv.data.mediaserver

import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerLibraryAutoSaverTest {

    private fun meta(
        id: String,
        type: String = "movie",
        name: String = id
    ) = MetaPreview(
        id = id,
        type = ContentType.fromString(type),
        rawType = type,
        name = name,
        poster = "https://img/$id.jpg",
        posterShape = PosterShape.POSTER,
        background = "https://bg/$id.jpg",
        logo = "https://logo/$id.png",
        description = "desc $id",
        releaseInfo = "2024",
        imdbRating = 8.1f,
        genres = listOf("Drama")
    )

    private fun row(
        libraryId: String,
        items: List<MetaPreview>,
        hasMore: Boolean = false,
        nextSkip: Int = 0
    ) = CatalogRow(
        addonId = "server.c1",
        addonName = "SMB · NAS",
        addonBaseUrl = "nuvio-server://c1",
        catalogId = libraryId,
        catalogName = libraryId,
        type = ContentType.MOVIE,
        rawType = "movie",
        items = items,
        hasMore = hasMore,
        nextSkip = nextSkip
    )

    private fun connection(
        enabled: Boolean = true,
        libraries: List<ServerLibrary>
    ) = ServerConnection(
        id = "c1",
        providerId = "smb",
        name = "NAS",
        address = "smb://192.168.1.10/Media",
        remoteServerId = "s1",
        remoteUserId = "guest",
        userName = "Guest",
        credentialRef = "k1",
        libraries = libraries,
        enabled = enabled
    )

    @Test
    fun `syncs all pages in batches and skips browse-only, collections, unselected, and blank items`() =
        runBlocking {
            val conn = connection(
                libraries = listOf(
                    ServerLibrary("movies", "Movies", ServerMediaKind.MOVIE, selected = true, browseOnly = false),
                    ServerLibrary("mixed", "Mixed", ServerMediaKind.MIXED, selected = true, browseOnly = false),
                    ServerLibrary("books", "Books", ServerMediaKind.MIXED, selected = false, browseOnly = true),
                    ServerLibrary("cols", "Collections", ServerMediaKind.COLLECTION, selected = true, browseOnly = false),
                    ServerLibrary("off", "Disabled Folder", ServerMediaKind.MOVIE, selected = false, browseOnly = false)
                )
            )
            val loadedLibraries = mutableListOf<String>()
            val importedBatches = mutableListOf<List<SavedLibraryItem>>()

            val added = syncServerLibraryItemsToSaved(
                connection = conn,
                isStillActive = { true },
                loadFirstPage = { libId ->
                    loadedLibraries += libId
                    when (libId) {
                        "movies" -> row(
                            libId,
                            listOf(
                                meta("srv1:c1:m1", "movie", "Movie 1"),
                                meta("srv1:c1:m2", "movie", "Movie 2"),
                                meta("   ", "movie", "Blank")
                            ),
                            hasMore = true,
                            nextSkip = 2
                        )
                        "mixed" -> row(
                            libId,
                            listOf(
                                meta("srv1:c1:col1", "collection", "Collection Item"),
                                meta("srv1:c1:s1", "series", "Show 1")
                            ),
                            hasMore = false
                        )
                        else -> error("Unexpected library $libId")
                    }
                },
                loadNextPage = { _, skip ->
                    assertEquals(2, skip)
                    row("movies", listOf(meta("srv1:c1:m3", "movie", "Movie 3")), hasMore = false)
                },
                importItems = { batch ->
                    importedBatches += batch
                    batch.size
                },
                batchSize = 2
            )

            assertEquals(listOf("movies", "mixed"), loadedLibraries)
            assertEquals(4, added)
            assertEquals(listOf(2, 1, 1), importedBatches.map { it.size })
            val allSaved = importedBatches.flatten()
            assertEquals(
                listOf("srv1:c1:m1", "srv1:c1:m2", "srv1:c1:m3", "srv1:c1:s1"),
                allSaved.map { it.id }
            )
            val first = allSaved.first()
            assertEquals("nuvio-server://c1", first.addonBaseUrl)
            assertEquals("https://img/srv1:c1:m1.jpg", first.poster)
            assertEquals("https://logo/srv1:c1:m1.png", first.logo)
            assertEquals(8.1f, first.imdbRating)
            assertEquals(listOf("Drama"), first.genres)
            assertNull(first.description)
            assertNull(first.background)
        }

    @Test
    fun `defaultAutoSaveBatchSize drops on constrained heap`() {
        try {
            AppMemoryPressure.apiLevelProvider = { 28 }
            AppMemoryPressure.heapProvider = {
                AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 224L * 1024 * 1024)
            }
            assertEquals(SERVER_AUTO_SAVE_CONSTRAINED_BATCH_SIZE, defaultAutoSaveBatchSize())
            assertEquals(1500, defaultAutoSaveBatchSize())

            AppMemoryPressure.heapProvider = {
                AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 512L * 1024 * 1024)
            }
            assertEquals(SERVER_AUTO_SAVE_BATCH_SIZE, defaultAutoSaveBatchSize())
        } finally {
            AppMemoryPressure.resetForTest()
        }
    }

    @Test
    fun `passes excludeConnectionId to AppMemoryPressure trimIfPressured between libraries`() = runBlocking {
        try {
            var now = 10_000L
            val seenExcludeIds = mutableListOf<String?>()
            AppMemoryPressure.nowMsProvider = { now }
            AppMemoryPressure.apiLevelProvider = { 28 }
            AppMemoryPressure.heapProvider = {
                AppMemoryPressure.HeapSnapshot(usedBytes = 180L * 1024 * 1024, maxBytes = 224L * 1024 * 1024)
            }
            AppMemoryPressure.registerTrimHook("capture_exclude") { _, excludeId ->
                seenExcludeIds += excludeId
            }

            val conn = connection(
                libraries = listOf(
                    ServerLibrary("movies", "Movies", ServerMediaKind.MOVIE),
                    ServerLibrary("series", "Series", ServerMediaKind.SERIES)
                )
            )
            syncServerLibraryItemsToSaved(
                connection = conn,
                isStillActive = { true },
                loadFirstPage = { libId ->
                    now += 5_000L
                    row(libId, listOf(meta("srv1:c1:$libId")))
                },
                loadNextPage = { _, _ -> row("movies", emptyList()) },
                importItems = { it.size }
            )

            assertEquals(listOf("c1", "c1"), seenExcludeIds)
        } finally {
            AppMemoryPressure.resetForTest()
        }
    }

    @Test
    fun `stops pagination when nextSkip does not advance`() = runBlocking {
        val conn = connection(
            libraries = listOf(ServerLibrary("movies", "Movies", ServerMediaKind.MOVIE))
        )
        var nextCalls = 0
        val added = syncServerLibraryItemsToSaved(
            connection = conn,
            isStillActive = { true },
            loadFirstPage = { row("movies", listOf(meta("m1")), hasMore = true, nextSkip = 0) },
            loadNextPage = { _, _ ->
                nextCalls++
                row("movies", listOf(meta("m2")), hasMore = true, nextSkip = 0)
            },
            importItems = { it.size }
        )
        assertEquals(0, nextCalls)
        assertEquals(1, added)
    }

    @Test
    fun `returns zero when connection is disabled or stops when deactivated mid-sync`() = runBlocking {
        val disabled = connection(
            enabled = false,
            libraries = listOf(ServerLibrary("movies", "Movies", ServerMediaKind.MOVIE))
        )
        var calls = 0
        assertEquals(
            0,
            syncServerLibraryItemsToSaved(
                connection = disabled,
                isStillActive = { true },
                loadFirstPage = { calls++; row("movies", listOf(meta("m1"))) },
                loadNextPage = { _, _ -> row("movies", emptyList()) },
                importItems = { it.size }
            )
        )
        assertEquals(0, calls)

        val enabled = disabled.copy(enabled = true)
        var active = true
        val unflushedAdded = syncServerLibraryItemsToSaved(
            connection = enabled,
            isStillActive = { active },
            loadFirstPage = { row("movies", listOf(meta("m1")), hasMore = true, nextSkip = 1) },
            loadNextPage = { _, _ ->
                active = false
                row("movies", listOf(meta("m2")))
            },
            importItems = { it.size }
        )
        assertEquals(0, unflushedAdded)

        active = true
        val flushedBeforeDeactivation = syncServerLibraryItemsToSaved(
            connection = enabled,
            isStillActive = { active },
            loadFirstPage = { row("movies", listOf(meta("m1")), hasMore = true, nextSkip = 1) },
            loadNextPage = { _, _ ->
                active = false
                row("movies", listOf(meta("m2")))
            },
            importItems = { it.size },
            batchSize = 1
        )
        assertEquals(1, flushedBeforeDeactivation)

        active = true
        val deactivatedMidPage = syncServerLibraryItemsToSaved(
            connection = enabled,
            isStillActive = { active },
            loadFirstPage = {
                row("movies", listOf(meta("m1"), meta("m2"))).also {
                    active = false
                }
            },
            loadNextPage = { _, _ -> row("movies", emptyList()) },
            importItems = { it.size },
            batchSize = 1
        )
        assertEquals(0, deactivatedMidPage)
    }

    @Test
    fun `continues past single library error and records it`() = runBlocking {
        val conn = connection(
            libraries = listOf(
                ServerLibrary("bad", "Bad", ServerMediaKind.MOVIE),
                ServerLibrary("good", "Good", ServerMediaKind.MOVIE)
            )
        )
        val errors = mutableListOf<String>()
        val added = syncServerLibraryItemsToSaved(
            connection = conn,
            isStillActive = { true },
            loadFirstPage = { libId ->
                if (libId == "bad") throw IllegalStateException("offline")
                row(libId, listOf(meta("m1")))
            },
            loadNextPage = { _, _ -> row("good", emptyList()) },
            importItems = { it.size },
            onLibraryError = { lib, _ -> errors += lib.id }
        )
        assertEquals(listOf("bad"), errors)
        assertEquals(1, added)
    }

    @Test
    fun `skips already existing identities and makes zero importItems calls on unchanged rescan`() = runBlocking {
        val conn = connection(
            libraries = listOf(ServerLibrary("movies", "Movies", ServerMediaKind.MOVIE))
        )
        var importCalls = 0
        val added = syncServerLibraryItemsToSaved(
            connection = conn,
            isStillActive = { true },
            loadFirstPage = { row("movies", listOf(meta("m1", "movie"), meta("m2", "movie"))) },
            loadNextPage = { _, _ -> row("movies", emptyList()) },
            existingIdentities = { setOf("movie:m1", "movie:m2") },
            importItems = {
                importCalls++
                it.size
            }
        )
        assertEquals(0, added)
        assertEquals(0, importCalls)
    }

    @Test(expected = CancellationException::class)
    fun `rethrows CancellationException`() = runBlocking {
        val conn = connection(
            libraries = listOf(ServerLibrary("movies", "Movies", ServerMediaKind.MOVIE))
        )
        syncServerLibraryItemsToSaved(
            connection = conn,
            isStillActive = { true },
            loadFirstPage = { throw CancellationException("cancelled") },
            loadNextPage = { _, _ -> row("movies", emptyList()) },
            importItems = { it.size }
        )
        Unit
    }
}
