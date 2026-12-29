package com.nuvio.tv.data.repository

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerLibraryAutoSaver
import com.nuvio.tv.data.mediaserver.ServerLibraryRef
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServersUiState
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.ui.screens.ServerCatalogViewModel
import com.nuvio.tv.ui.screens.library.LibraryServersViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerCallerOomGuardTest {

    @Test
    fun `CatalogRepositoryImpl converts OutOfMemoryError from ServerCatalog into NetworkResult Error`() = runTest {
        val context = mockk<Context>(relaxed = true) {
            every { getString(any()) } returns "Server error"
        }
        val api = mockk<AddonApi>(relaxed = true)
        val prefs = mockk<LayoutPreferenceDataStore>(relaxed = true) {
            every { customPosterUrlPattern } returns flowOf("")
            every { customPosterEnabledScreens } returns flowOf(emptySet())
        }
        val serverCatalog = mockk<ServerCatalog>()
        coEvery {
            serverCatalog.catalog(any(), any(), any(), any(), any(), any(), any(), any())
        } throws OutOfMemoryError("SMB index decode OOM")

        val repo = CatalogRepositoryImpl(context, api, prefs, serverCatalog)
        val result = repo.getCatalog(
            addonBaseUrl = ServerCatalog.baseUrl("c1"),
            addonId = "server.c1",
            addonName = "SMB",
            catalogId = "Movies",
            catalogName = "Movies",
            type = "movie",
            skip = 0,
            skipStep = 100,
            extraArgs = emptyMap(),
            supportsSkip = true
        ).last()

        assertTrue("Expected NetworkResult.Error on OOM, got $result", result is NetworkResult.Error)
    }

    @Test
    fun `MetaRepositoryImpl converts OutOfMemoryError from ServerCatalog into NetworkResult Error`() = runTest {
        val context = mockk<Context>(relaxed = true) {
            every { getString(any()) } returns "Server error"
        }
        val api = mockk<AddonApi>(relaxed = true)
        val addonRepo = mockk<AddonRepository>(relaxed = true)
        val serverCatalog = mockk<ServerCatalog>()
        coEvery { serverCatalog.details(any()) } throws OutOfMemoryError("SMB meta OOM")

        val repo = MetaRepositoryImpl(
            context = context,
            api = api,
            addonRepository = addonRepo,
            serverCatalog = serverCatalog
        )
        val serverId = ServerItemRef(connectionId = "c1", itemId = "m42").encode()
        val result = repo.getMeta(
            addonBaseUrl = ServerCatalog.baseUrl("c1"),
            type = "movie",
            id = serverId
        ).last()

        assertTrue("Expected NetworkResult.Error on OOM, got $result", result is NetworkResult.Error)
    }

    @Test
    fun `LibraryServersViewModel converts OutOfMemoryError from ServerCatalog into failed shelf`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
            val conn = ServerConnection(
                id = "c1",
                providerId = "smb",
                name = "NAS",
                address = "smb://192.168.1.2/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = listOf(lib),
                enabled = true
            )
            val serverCatalog = mockk<ServerCatalog>(relaxed = true) {
                every { browseOnlyLibraries() } returns emptyList()
                every { libraries() } returns listOf(ServerLibraryRef(conn, lib))
                coEvery { row("c1", "Movies") } throws OutOfMemoryError("Shelf OOM")
            }
            val repository = mockk<ServerRepository>(relaxed = true) {
                every { uiState } returns MutableStateFlow(ServersUiState(connections = listOf(conn), revision = 1))
                every { providers } returns emptyList()
            }
            val vm = LibraryServersViewModel(
                serverCatalog = serverCatalog,
                repository = repository,
                serverMatcher = mockk<ServerMatcher>(relaxed = true),
                libraryPreferences = mockk<LibraryPreferences>(relaxed = true),
                serverLibraryAutoSaver = mockk<ServerLibraryAutoSaver>(relaxed = true),
                profileManager = mockk<ProfileManager>(relaxed = true),
                context = mockk<Context>(relaxed = true)
            )

            vm.load()

            val shelves = vm.shelves.value
            assertEquals(1, shelves?.size)
            assertNull(shelves!!.single().row)
            assertEquals(ServerFailure.FAILED, shelves.single().failure)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `ServerCatalogViewModel converts OutOfMemoryError from ServerCatalog into failed state`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val serverCatalog = mockk<ServerCatalog>()
            coEvery { serverCatalog.row("c1", "Movies") } throws OutOfMemoryError("SeeAll OOM")

            val savedState = SavedStateHandle(
                mapOf(
                    "addonId" to ServerCatalog.addonId("c1"),
                    "catalogId" to "Movies"
                )
            )
            val vm = ServerCatalogViewModel(savedState, serverCatalog)

            assertNull(vm.row.value)
            assertTrue("Expected failed=true when ServerCatalog.row throws OOM", vm.failed.value)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
