package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.util.FocusMetaPrefetcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryFocusPrefetchTest {
    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    @After
    fun tearDown() {
        AppMemoryPressure.resetForTest()
    }

    private fun setHeap(apiLevel: Int, maxHeapMb: Long, usedHeapMb: Long = 64L) {
        AppMemoryPressure.apiLevelProvider = { apiLevel }
        AppMemoryPressure.heapProvider = {
            AppMemoryPressure.HeapSnapshot(
                usedBytes = usedHeapMb * 1024L * 1024L,
                maxBytes = maxHeapMb * 1024L * 1024L
            )
        }
    }

    private fun newFixture(
        metaRepository: MetaRepository = mockk(relaxed = true),
        watchProgressRepository: ((kotlinx.coroutines.flow.MutableStateFlow<Set<String>>) -> WatchProgressRepository)? = null
    ): LibraryViewModelTestFixture {
        return LibraryViewModelTestFixture(
            metaRepository = metaRepository,
            watchProgressRepositoryFactory = watchProgressRepository ?: { watchedMovies ->
                mockk(relaxed = true) {
                    every { observeWatchedMovieIds() } returns watchedMovies
                    every { getAllEpisodeProgress(any()) } returns flowOf(emptyMap())
                }
            }
        )
    }

    @Test
    fun `skips SMB and server items even on unconstrained heap and cancels pending addon debounce`() = runTest(mainDispatcher.dispatcher) {
        setHeap(apiLevel = 28, maxHeapMb = 512L)
        val metaRepository = mockk<MetaRepository> {
            every { getMetaFromAllAddons(any(), any(), any()) } returns flowOf(
                NetworkResult.Loading,
                NetworkResult.Error("not found")
            )
        }
        val f = newFixture(metaRepository = metaRepository)
        val serverMovieId = ServerItemRef(connectionId = "smb-1", itemId = "movie-42").encode()
        val serverSeriesId = ServerItemRef(connectionId = "smb-1", itemId = "series-7").encode()

        // Start a pending debounce for a normal addon item, then focus a server item before 150ms.
        f.viewModel.prefetchMetaOnFocus("tt1234567", "movie")
        advanceTimeBy(80L)
        f.viewModel.prefetchMetaOnFocus(serverMovieId, "movie")
        f.viewModel.prefetchMetaOnFocus("  $serverMovieId  ", "movie")
        f.viewModel.prefetchMetaOnFocus(serverSeriesId, "series")
        advanceTimeBy(500L)
        runCurrent()

        verify(exactly = 0) { metaRepository.getMetaFromAllAddons(any(), any(), any()) }
        verify(exactly = 0) { f.watchProgressRepository.getAllEpisodeProgress(any()) }
        assertEquals(0, f.viewModel.prefetchedMetaCountForTest())
    }

    @Test
    fun `skips background focus prefetching on TX3MINI constrained heap and legacy API 25`() = runTest(mainDispatcher.dispatcher) {
        val metaRepository = mockk<MetaRepository>()
        val f = newFixture(metaRepository = metaRepository)

        // TX3MINI: API 28 with 224 MB max heap
        setHeap(apiLevel = 28, maxHeapMb = 224L)
        f.viewModel.prefetchMetaOnFocus("tt0133093", "movie")
        advanceTimeBy(500L)
        runCurrent()

        // Legacy API 25 (e.g. VS BB2 PRO): Java-heap bitmaps
        setHeap(apiLevel = 25, maxHeapMb = 512L)
        f.viewModel.prefetchMetaOnFocus("tt0903747", "series")
        advanceTimeBy(500L)
        runCurrent()

        verify(exactly = 0) { metaRepository.getMetaFromAllAddons(any(), any(), any()) }
        verify(exactly = 0) { f.watchProgressRepository.getAllEpisodeProgress(any()) }
        assertEquals(0, f.viewModel.prefetchedMetaCountForTest())
    }

    @Test
    fun `prefetches non-server items on unconstrained heap after debounce and deduplicates`() = runTest(mainDispatcher.dispatcher) {
        setHeap(apiLevel = 28, maxHeapMb = 512L)
        val metaRepository = mockk<MetaRepository> {
            every { getMetaFromAllAddons(any(), any(), any()) } returns flowOf(
                NetworkResult.Loading,
                NetworkResult.Error("not found")
            )
        }
        val f = newFixture(metaRepository = metaRepository)

        f.viewModel.prefetchMetaOnFocus("tt0133093", "movie")
        advanceTimeBy(100L)
        runCurrent()
        verify(exactly = 0) { metaRepository.getMetaFromAllAddons(any(), any(), any()) }

        advanceTimeBy(100L)
        runCurrent()
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons(type = "movie", id = "tt0133093", sourceAddonBaseUrl = null) }
        verify(exactly = 1) { f.watchProgressRepository.getAllEpisodeProgress("tt0133093") }

        // Focusing the same item again should not trigger another fetch.
        f.viewModel.prefetchMetaOnFocus("tt0133093", "movie")
        advanceTimeBy(300L)
        runCurrent()
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons(type = "movie", id = "tt0133093", sourceAddonBaseUrl = null) }
    }

    @Test
    fun `swallows Exception and OutOfMemoryError and trims aggressively on OOM`() = runTest(mainDispatcher.dispatcher) {
        setHeap(apiLevel = 28, maxHeapMb = 512L)
        val metaRepository = mockk<MetaRepository> {
            every { getMetaFromAllAddons("movie", "tt_boom", null) } returns flow {
                throw IllegalStateException("addon error")
            }
            every { getMetaFromAllAddons("movie", "tt_oom", null) } returns flow {
                throw OutOfMemoryError("simulated heap exhaustion")
            }
            every { getMetaFromAllAddons("movie", "tt_wp_err", null) } returns flowOf(
                NetworkResult.Error("ok")
            )
        }
        val f = newFixture(
            metaRepository = metaRepository,
            watchProgressRepository = { watchedMovies ->
                mockk {
                    every { observeWatchedMovieIds() } returns watchedMovies
                    every { getAllEpisodeProgress("tt_wp_err") } returns flow {
                        throw RuntimeException("watch progress read failed")
                    }
                    every { getAllEpisodeProgress(neq("tt_wp_err")) } returns flowOf(emptyMap())
                }
            }
        )

        var aggressiveTrimCalled = false
        AppMemoryPressure.registerTrimHook("test_oom") { aggressive, _ ->
            if (aggressive) aggressiveTrimCalled = true
        }

        f.viewModel.prefetchMetaOnFocus("tt_boom", "movie")
        advanceTimeBy(200L)
        runCurrent()

        f.viewModel.prefetchMetaOnFocus("tt_wp_err", "movie")
        advanceTimeBy(200L)
        runCurrent()

        f.viewModel.prefetchMetaOnFocus("tt_oom", "movie")
        advanceTimeBy(200L)
        runCurrent()

        assertTrue("Expected aggressive AppMemoryPressure trim on OOM", aggressiveTrimCalled)
    }

    @Test
    fun `unmarks id on CancellationException mid-fetch and does not self-cancel on duplicate focus`() = runTest(mainDispatcher.dispatcher) {
        setHeap(apiLevel = 28, maxHeapMb = 512L)
        var attempts = 0
        val releaseFetch = CompletableDeferred<Unit>()
        val metaRepository = mockk<MetaRepository> {
            every { getMetaFromAllAddons("series", "tt_slow", null) } answers {
                val attempt = ++attempts
                if (attempt == 1) {
                    flow { awaitCancellation() }
                } else {
                    flow {
                        releaseFetch.await()
                        emit(NetworkResult.Error("done"))
                    }
                }
            }
        }
        val f = newFixture(metaRepository = metaRepository)

        // Start fetch #1, then cancel it by focusing a server item mid-flight.
        f.viewModel.prefetchMetaOnFocus("tt_slow", "series")
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(1, attempts)

        f.viewModel.prefetchMetaOnFocus(ServerItemRef("smb-1", "m1").encode(), "movie")
        runCurrent()
        assertEquals(0, f.viewModel.prefetchedMetaCountForTest())

        // Focusing tt_slow again should start fetch #2, and a duplicate focus on tt_slow must not cancel it.
        f.viewModel.prefetchMetaOnFocus("tt_slow", "series")
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(2, attempts)

        f.viewModel.prefetchMetaOnFocus("tt_slow", "series")
        runCurrent()
        releaseFetch.complete(Unit)
        runCurrent()
        verify(exactly = 1) { f.watchProgressRepository.getAllEpisodeProgress("tt_slow") }
    }

    @Test
    fun `bounds tracked prefetched ids and ignores blank ids`() = runTest(mainDispatcher.dispatcher) {
        setHeap(apiLevel = 28, maxHeapMb = 512L)
        val metaRepository = mockk<MetaRepository> {
            every { getMetaFromAllAddons(any(), any(), any()) } returns flowOf(NetworkResult.Error("done"))
        }
        val f = newFixture(metaRepository = metaRepository)

        f.viewModel.prefetchMetaOnFocus("", "movie")
        f.viewModel.prefetchMetaOnFocus("   ", "movie")
        advanceTimeBy(300L)
        runCurrent()
        verify(exactly = 0) { metaRepository.getMetaFromAllAddons(any(), any(), any()) }

        val totalToPrefetch = FocusMetaPrefetcher.DEFAULT_MAX_TRACKED_IDS + 20
        for (i in 1..totalToPrefetch) {
            f.viewModel.prefetchMetaOnFocus("tt$i", "movie")
            advanceTimeBy(200L)
            runCurrent()
        }

        assertEquals(FocusMetaPrefetcher.DEFAULT_MAX_TRACKED_IDS, f.viewModel.prefetchedMetaCountForTest())
    }
}
