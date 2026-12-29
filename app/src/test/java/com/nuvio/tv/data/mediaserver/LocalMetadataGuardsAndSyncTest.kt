package com.nuvio.tv.data.mediaserver

import android.content.Context
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.poster.withCustomPosterArt
import com.nuvio.tv.core.poster.withCustomPosterUrl
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.MetaPreviewEnricher
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.LocalMetadataSettingsDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.mediaserver.smb.SmbArtworkLink
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.repository.MDBListRepository
import com.nuvio.tv.data.repository.MetaRepositoryImpl
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import com.nuvio.tv.domain.model.MDBListSettings
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.MetadataSource
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.TmdbSettings
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.stableKey
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import com.nuvio.tv.ui.screens.home.HeroCarouselRow
import com.nuvio.tv.ui.screens.home.ModernCarouselRowBuildCache
import com.nuvio.tv.ui.screens.home.ModernCatalogRowBuildCacheEntry
import com.nuvio.tv.ui.screens.home.NextUpInfo
import com.nuvio.tv.ui.screens.home.buildCatalogItem
import com.nuvio.tv.ui.util.StableList
import com.nuvio.tv.ui.screens.settings.LocalMetadataSettingsEvent
import com.nuvio.tv.ui.screens.settings.LocalMetadataSettingsViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalMetadataGuardsAndSyncTest {

    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun tearDown() {
        LocalMetadataConfigHolder.resetForTest()
    }

    @Test
    fun `custom poster overlay preserves local SMB loopback covers across all models`() {
        val localPoster = SmbArtworkLink.buildUrl(49999, "c1", "Movies/Test/poster.jpg", "tok")
        val pattern = "https://api.rpdb.test/poster/{imdb}.jpg?shape={shape}"

        val preview = MetaPreview(
            id = "srv1:c1:m1",
            type = ContentType.MOVIE,
            name = "Test",
            poster = localPoster,
            posterShape = PosterShape.POSTER,
            background = null,
            logo = null,
            description = null,
            releaseInfo = "2024",
            imdbRating = null,
            genres = emptyList(),
            imdbId = "tt1234567"
        )
        assertSame(preview, preview.withCustomPosterUrl(pattern))

        val meta = Meta(
            id = "srv1:c1:m1",
            type = ContentType.MOVIE,
            name = "Test",
            poster = localPoster,
            posterShape = PosterShape.POSTER,
            background = null,
            logo = null,
            description = null,
            releaseInfo = "2024",
            imdbRating = null,
            genres = emptyList(),
            runtime = null,
            director = emptyList(),
            cast = emptyList(),
            videos = emptyList(),
            country = null,
            awards = null,
            language = null,
            links = emptyList(),
            imdbId = "tt1234567"
        )
        assertSame(meta, meta.withCustomPosterUrl(pattern))

        val entry = LibraryEntry(
            id = "tt1234567",
            type = "movie",
            name = "Test",
            poster = localPoster,
            posterShape = PosterShape.POSTER,
            background = null,
            logo = null,
            description = null,
            releaseInfo = "2024",
            imdbRating = null,
            genres = emptyList(),
            addonBaseUrl = "nuvio-server://c1",
            imdbId = "tt1234567"
        )
        assertSame(entry, entry.withCustomPosterUrl(pattern))

        val progress = WatchProgress(
            contentId = "tt1234567",
            contentType = "movie",
            name = "Test",
            poster = localPoster,
            backdrop = null,
            logo = null,
            videoId = "srv1:c1:m1",
            season = null,
            episode = null,
            episodeTitle = null,
            position = 100L,
            duration = 1000L,
            lastWatched = 1L
        )
        assertSame(progress, progress.withCustomPosterArt(pattern))

        val cwInProgress = ContinueWatchingItem.InProgress(progress = progress)
        assertSame(cwInProgress, cwInProgress.withCustomPosterUrl(pattern))

        val cwNextUp = ContinueWatchingItem.NextUp(
            info = NextUpInfo(
                contentId = "tt1234567",
                contentType = "series",
                name = "Show",
                poster = localPoster,
                backdrop = null,
                logo = null,
                videoId = "v1",
                season = 1,
                episode = 2,
                episodeTitle = "Ep 2",
                thumbnail = null,
                lastWatched = 1L,
                sortTimestamp = 1L
            )
        )
        assertSame(cwNextUp, cwNextUp.withCustomPosterUrl(pattern))
    }

    @Test
    fun `MetaRepositoryImpl invalidates serverMetaCache immediately when serverCatalog revision changes`() = runBlocking {
        val context = mockk<Context>(relaxed = true)
        val api = mockk<AddonApi>(relaxed = true)
        val addonRepo = mockk<AddonRepository>(relaxed = true)
        val revision = AtomicInteger(1)
        val fetchCount = AtomicInteger(0)
        val serverCatalog = mockk<ServerCatalog>()
        val ref = ServerItemRef("c1", "m1")

        every { serverCatalog.currentRevision() } answers { revision.get() }
        coEvery { serverCatalog.details(ref) } answers {
            val n = fetchCount.incrementAndGet()
            ServerItemDetails(
                meta = Meta(
                    id = ref.encode(),
                    type = ContentType.MOVIE,
                    name = "Title v$n",
                    poster = null,
                    posterShape = PosterShape.POSTER,
                    background = null,
                    logo = null,
                    description = null,
                    releaseInfo = null,
                    imdbRating = null,
                    genres = emptyList(),
                    runtime = null,
                    director = emptyList(),
                    cast = emptyList(),
                    videos = emptyList(),
                    country = null,
                    awards = null,
                    language = null,
                    links = emptyList(),
                    metadataSource = if (n == 1) MetadataSource.TMDB else MetadataSource.LOCAL
                ),
                externalIds = TrackingExternalIds()
            )
        }

        val repo = MetaRepositoryImpl(context, api, addonRepo, serverCatalog)

        val first = repo.getMetaFromAllAddons("movie", ref.encode())
            .first { it is NetworkResult.Success } as NetworkResult.Success
        assertEquals("Title v1", first.data.name)
        assertEquals(MetadataSource.TMDB, first.data.metadataSource)
        assertEquals(1, fetchCount.get())

        // Same revision -> cache hit
        val cached = repo.getCachedMeta("movie", ref.encode())
        assertEquals("Title v1", cached?.name)
        val second = repo.getMetaFromAllAddons("movie", ref.encode())
            .first { it is NetworkResult.Success } as NetworkResult.Success
        assertEquals("Title v1", second.data.name)
        assertEquals(1, fetchCount.get())

        // Bump revision -> immediate cache invalidation
        revision.incrementAndGet()
        assertNull(repo.getCachedMeta("movie", ref.encode()))
        val refreshed = repo.getMetaFromAllAddons("movie", ref.encode())
            .first { it is NetworkResult.Success } as NetworkResult.Success
        assertEquals("Title v2", refreshed.data.name)
        assertEquals(MetadataSource.LOCAL, refreshed.data.metadataSource)
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun `LibraryPreferences and ServerLibraryAutoSaver update changed server display fields without bloat or remote sync upserts`() = runBlocking {
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { filesDir } returns folder.root
        }
        val factory = ProfileDataStoreFactory(context)
        val profileManager = mockk<ProfileManager>(relaxed = true) {
            every { activeProfileId } returns MutableStateFlow(1)
        }
        val prefs = LibraryPreferences(factory, profileManager)

        try {
            val initialItem = SavedLibraryItem(
                id = "srv1:c1:m1",
                type = "movie",
                name = "Old TMDB Title",
                poster = "https://image.tmdb.org/old.jpg",
                posterShape = PosterShape.POSTER,
                background = null,
                description = null,
                releaseInfo = "2020",
                imdbRating = 7.0f,
                genres = listOf("Drama"),
                addonBaseUrl = "nuvio-server://c1",
                addedAt = 12345L
            )
            prefs.importItems(listOf(initialItem), replace = false, profileId = 1)

            val conn = ServerConnection(
                id = "c1",
                providerId = "smb",
                name = "NAS",
                address = "smb://192.168.1.2/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = listOf(ServerLibrary("movies", "Movies", ServerMediaKind.MOVIE, selected = true))
            )

            // Sync with updated local NFO title + local loopback poster
            val updatedPreview = MetaPreview(
                id = "srv1:c1:m1",
                type = ContentType.MOVIE,
                name = "New Local Title",
                poster = "http://127.0.0.1:49999/smb-art/c1/abc/poster.jpg?t=tok&v=100_200",
                posterShape = PosterShape.POSTER,
                background = "http://127.0.0.1:49999/smb-art/c1/abc/fanart.jpg?t=tok",
                logo = "http://127.0.0.1:49999/smb-art/c1/abc/clearlogo.png?t=tok",
                description = "Huge plot that must NOT be persisted in SavedLibraryItem",
                releaseInfo = "2021",
                imdbRating = 8.9f,
                genres = listOf("Sci-Fi")
            )
            val updateCalls = AtomicInteger(0)
            val added = syncServerLibraryItemsToSaved(
                connection = conn,
                isStillActive = { true },
                loadFirstPage = {
                    CatalogRow(
                        addonId = "server.c1",
                        addonName = "SMB · NAS",
                        addonBaseUrl = "nuvio-server://c1",
                        catalogId = "movies",
                        catalogName = "Movies",
                        type = ContentType.MOVIE,
                        items = listOf(updatedPreview)
                    )
                },
                loadNextPage = { r, _ -> r },
                importItems = { prefs.importItems(it, replace = false, profileId = 1) },
                existingIdentities = { prefs.getExistingItemIdentities(profileId = 1) },
                existingServerItems = { prefs.getExistingServerItems(profileId = 1) },
                updateExistingItems = { items ->
                    updateCalls.incrementAndGet()
                    prefs.upsertServerDisplayItems(items, profileId = 1)
                }
            )
            assertEquals(0, added)
            assertEquals(1, updateCalls.get())

            val state = prefs.getSyncState(profileId = 1)
            val stored = state.items.single { it.id == "srv1:c1:m1" }
            assertEquals("New Local Title", stored.name)
            assertEquals(updatedPreview.poster, stored.poster)
            assertEquals(updatedPreview.logo, stored.logo)
            assertEquals("2021", stored.releaseInfo)
            assertEquals(8.9f, stored.imdbRating)
            assertEquals(listOf("Sci-Fi"), stored.genres)
            assertEquals("Original addedAt must be preserved", 12345L, stored.addedAt)
            assertNull("OOM guardrail: background must stay null for srv1 items", stored.background)
            assertNull("OOM guardrail: description must stay null for srv1 items", stored.description)
            assertTrue("srv1 items must never enter pendingUpsertKeys", state.pendingUpsertKeys.isEmpty())

            // Re-running with identical data must make ZERO update calls!
            updateCalls.set(0)
            syncServerLibraryItemsToSaved(
                connection = conn,
                isStillActive = { true },
                loadFirstPage = {
                    CatalogRow(
                        addonId = "server.c1",
                        addonName = "SMB · NAS",
                        addonBaseUrl = "nuvio-server://c1",
                        catalogId = "movies",
                        catalogName = "Movies",
                        type = ContentType.MOVIE,
                        items = listOf(updatedPreview)
                    )
                },
                loadNextPage = { r, _ -> r },
                importItems = { prefs.importItems(it, replace = false, profileId = 1) },
                existingIdentities = { prefs.getExistingItemIdentities(profileId = 1) },
                existingServerItems = { prefs.getExistingServerItems(profileId = 1) },
                updateExistingItems = { items ->
                    updateCalls.incrementAndGet()
                    prefs.upsertServerDisplayItems(items, profileId = 1)
                }
            )
            assertEquals("Unchanged rescan must perform zero updates", 0, updateCalls.get())
        } finally {
            factory.clearProfile(1)
        }
    }

    @Test
    fun `LocalMetadataConfigHolder updates configRevision only when settings actually change`() {
        LocalMetadataConfigHolder.resetForTest()
        assertEquals(0L, LocalMetadataConfigHolder.configRevision)
        assertEquals(LocalMetadataMode.LOCAL_FIRST, LocalMetadataConfigHolder.mode)
        assertTrue(LocalMetadataConfigHolder.preferLocalArtwork)
        assertTrue(LocalMetadataConfigHolder.showSourceBadge)

        // Updating with identical defaults does not bump configRevision
        LocalMetadataConfigHolder.update(LocalMetadataSettings())
        assertEquals(0L, LocalMetadataConfigHolder.configRevision)

        // Changing mode bumps revision
        LocalMetadataConfigHolder.update(LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY))
        assertEquals(1L, LocalMetadataConfigHolder.configRevision)
        assertEquals(LocalMetadataMode.LOCAL_ONLY, LocalMetadataConfigHolder.mode)

        // Changing preferLocalArtwork bumps revision
        LocalMetadataConfigHolder.update(LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY, preferLocalArtwork = false))
        assertEquals(2L, LocalMetadataConfigHolder.configRevision)
        assertFalse(LocalMetadataConfigHolder.preferLocalArtwork)

        // Toggling UI-only showSourceBadge must NOT churn catalog configRevision
        LocalMetadataConfigHolder.update(
            LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY, preferLocalArtwork = false, showSourceBadge = false)
        )
        assertEquals(2L, LocalMetadataConfigHolder.configRevision)
        assertFalse(LocalMetadataConfigHolder.showSourceBadge)
    }

    @Test
    fun `MetaPreviewEnricher skips srv1 server items completely even when imdbId is present from local nfo`() = runBlocking {
        val tmdbService = mockk<TmdbService>(relaxed = true)
        val tmdbMetadataService = mockk<TmdbMetadataService>(relaxed = true)
        val mdbListRepository = mockk<MDBListRepository>(relaxed = true) {
            every { isAvailable(any()) } returns true
        }
        val enricher = MetaPreviewEnricher(tmdbService, tmdbMetadataService, mdbListRepository)

        val localServerItem = MetaPreview(
            id = "srv1:c1:m-123",
            type = ContentType.MOVIE,
            name = "Inception Local",
            poster = "http://127.0.0.1:45678/smb-art/c1/abc/poster.jpg?t=tok",
            posterShape = PosterShape.POSTER,
            background = "http://127.0.0.1:45678/smb-art/c1/abc/fanart.jpg?t=tok",
            logo = null,
            description = "Local plot",
            releaseInfo = "2010",
            imdbRating = 8.8f,
            genres = listOf("Sci-Fi"),
            imdbId = "tt1375666",
            metadataSource = MetadataSource.LOCAL
        )

        val result = enricher.enrich(
            items = listOf(localServerItem),
            settings = TmdbSettings(enabled = true, useArtwork = true, useBasicInfo = true, useDetails = true),
            mdbSettings = MDBListSettings(enabled = true, apiKey = "k", showOnHero = true)
        )
        assertEquals(listOf(localServerItem), result)
        coVerify(exactly = 0) { tmdbService.ensureTmdbId(any(), any(), any()) }
        coVerify(exactly = 0) { tmdbMetadataService.fetchEnrichment(any(), any(), any()) }
        coVerify(exactly = 0) { mdbListRepository.getRatingsForMeta(any(), any(), any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `LocalMetadataSettingsDataStore and ViewModel persist rapid updates without clobbering and invalidate caches on policy changes`() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { filesDir } returns folder.root
        }
        val factory = ProfileDataStoreFactory(context)
        val profileManager = mockk<ProfileManager>(relaxed = true) {
            every { activeProfileId } returns MutableStateFlow(1)
        }
        val dataStore = LocalMetadataSettingsDataStore(factory, profileManager)
        val serverRepo = mockk<ServerRepository>(relaxed = true)
        val metaRepo = mockk<MetaRepository>(relaxed = true)
        val vm = LocalMetadataSettingsViewModel(dataStore, serverRepo, metaRepo)

        try {
            // Rapid sequential updates must not clobber each other in LocalMetadataConfigHolder
            dataStore.setMode(LocalMetadataMode.LOCAL_ONLY)
            dataStore.setPreferLocalArtwork(false)
            dataStore.setShowSourceBadge(false)
            assertEquals(LocalMetadataMode.LOCAL_ONLY, LocalMetadataConfigHolder.mode)
            assertFalse(LocalMetadataConfigHolder.preferLocalArtwork)
            assertFalse(LocalMetadataConfigHolder.showSourceBadge)

            // ViewModel events: SetMode & TogglePreferLocalArtwork clear caches & notify index; ToggleShowSourceBadge does not
            vm.onEvent(LocalMetadataSettingsEvent.SetMode(LocalMetadataMode.TMDB_FIRST))
            verify(timeout = 2_000L, exactly = 1) { metaRepo.clearCache() }
            verify(timeout = 2_000L, exactly = 1) { serverRepo.notifyIndexUpdated() }
            dataStore.settings.first { it.mode == LocalMetadataMode.TMDB_FIRST }

            vm.onEvent(LocalMetadataSettingsEvent.TogglePreferLocalArtwork(true))
            verify(timeout = 2_000L, exactly = 2) { metaRepo.clearCache() }
            verify(timeout = 2_000L, exactly = 2) { serverRepo.notifyIndexUpdated() }
            dataStore.settings.first { it.preferLocalArtwork }

            vm.onEvent(LocalMetadataSettingsEvent.ToggleShowSourceBadge(true))
            dataStore.settings.first { it.showSourceBadge }
            verify(exactly = 2) { metaRepo.clearCache() }
            verify(exactly = 2) { serverRepo.notifyIndexUpdated() }
        } finally {
            factory.clearProfile(1)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `ModernCarouselRowBuildCache clears server rows and buildCatalogItem never freezes stale server backdrop or logo`() {
        val serverRow = CatalogRow(
            addonId = "server.c1",
            addonName = "SMB · NAS",
            addonBaseUrl = "nuvio-server://c1",
            catalogId = "movies",
            catalogName = "Movies",
            type = ContentType.MOVIE,
            items = emptyList()
        )
        val addonRow = CatalogRow(
            addonId = "cinemeta",
            addonName = "Cinemeta",
            addonBaseUrl = "https://v3-cinemeta.strem.io",
            catalogId = "top",
            catalogName = "Popular",
            type = ContentType.MOVIE,
            items = emptyList()
        )
        val cache = ModernCarouselRowBuildCache()
        val serverKey = serverRow.stableKey()
        val addonKey = addonRow.stableKey()
        cache.catalogRows[serverKey] = ModernCatalogRowBuildCacheEntry(
            source = serverRow,
            useLandscapePosters = false,
            showCatalogTypeSuffix = true,
            showImdbRatings = true,
            localeTag = "en",
            mappedRow = HeroCarouselRow(key = serverKey, title = "Movies", globalRowIndex = 0, items = StableList(emptyList()))
        )
        cache.catalogRows[addonKey] = ModernCatalogRowBuildCacheEntry(
            source = addonRow,
            useLandscapePosters = false,
            showCatalogTypeSuffix = true,
            showImdbRatings = true,
            localeTag = "en",
            mappedRow = HeroCarouselRow(key = addonKey, title = "Popular", globalRowIndex = 1, items = StableList(emptyList()))
        )
        cache.catalogItemCache[serverKey] = mutableMapOf()
        cache.catalogItemCache[addonKey] = mutableMapOf()

        cache.clearServerRows()
        assertFalse("Server catalog row cache must be cleared", cache.catalogRows.containsKey(serverKey))
        assertFalse("Server catalog item cache must be cleared", cache.catalogItemCache.containsKey(serverKey))
        assertTrue("Non-server addon catalog row cache must remain intact", cache.catalogRows.containsKey(addonKey))
        assertTrue("Non-server addon catalog item cache must remain intact", cache.catalogItemCache.containsKey(addonKey))

        // buildCatalogItem must refresh backdrop & logo for srv1: items instead of carrying stale frozen URLs
        val oldServerPreview = MetaPreview(
            id = "srv1:c1:m1",
            type = ContentType.MOVIE,
            name = "Film",
            poster = "https://tmdb/old-poster.jpg",
            posterShape = PosterShape.POSTER,
            background = "https://tmdb/old-bg.jpg",
            logo = "https://tmdb/old-logo.png",
            description = null,
            releaseInfo = "2020",
            imdbRating = null,
            genres = emptyList(),
            metadataSource = MetadataSource.TMDB
        )
        val newServerPreview = oldServerPreview.copy(
            poster = "http://127.0.0.1:45678/smb-art/c1/x/poster.jpg?t=t&v=1",
            background = "http://127.0.0.1:45678/smb-art/c1/x/fanart.jpg?t=t&v=1",
            logo = "http://127.0.0.1:45678/smb-art/c1/x/clearlogo.png?t=t&v=1",
            metadataSource = MetadataSource.LOCAL
        )
        val firstBuilt = buildCatalogItem(oldServerPreview, serverRow, useLandscapePosters = true, occurrence = 0)
        val rebuilt = buildCatalogItem(
            item = newServerPreview,
            row = serverRow,
            useLandscapePosters = true,
            occurrence = 0,
            previousCachedItem = firstBuilt
        )
        assertEquals(newServerPreview.background, rebuilt.heroPreview.frozenBackdropUrl)
        assertEquals(newServerPreview.logo, rebuilt.heroPreview.frozenLogoUrl)
        assertEquals(MetadataSource.LOCAL, rebuilt.heroPreview.metadataSource)
    }
}
