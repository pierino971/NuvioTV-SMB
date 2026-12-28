package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.mediaserver.MemoryServerPersistence
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.ServerLibraryAutoSaver
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.smb.EmptySmbNetworkDiscovery
import com.nuvio.tv.data.mediaserver.smb.SmbConnectionCheck
import com.nuvio.tv.data.mediaserver.smb.SmbCredentials
import com.nuvio.tv.data.mediaserver.smb.SmbFileEntry
import com.nuvio.tv.data.mediaserver.smb.SmbFolderConfig
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbMetadataEnricher
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.smb.SmbStreamHandle
import com.nuvio.tv.data.mediaserver.smb.SmbTransport
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaServersViewModelSmbTest {
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class StubTransport : SmbTransport {
        override val isSupported: Boolean = true
        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) =
            SmbConnectionCheck("NAS")
        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String
        ): List<SmbFileEntry> = emptyList()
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

    @Test
    fun `SMB selected, browseOnly, kind, and subfolder changes persist across refreshLibraries`() = runTest {
        val provider = SmbProvider(
            transportProvider = { StubTransport() },
            discoveryProvider = { EmptySmbNetworkDiscovery },
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            workDispatcher = testDispatcher,
            ioDispatcher = testDispatcher
        )
        val repository = ServerRepository(
            persistence = MemoryServerPersistence(),
            providers = listOf(provider),
            scope = CoroutineScope(testDispatcher)
        )
        val profileManager = mockk<ProfileManager>(relaxed = true) {
            every { activeProfileId } returns MutableStateFlow(1)
        }
        val autoSaver = ServerLibraryAutoSaver(
            repository = repository,
            serverCatalog = mockk<ServerCatalog>(relaxed = true),
            libraryPreferences = mockk<LibraryPreferences>(relaxed = true),
            profileManager = profileManager
        )
        val layoutPrefs = mockk<LayoutPreferenceDataStore>(relaxed = true) {
            every { favoriteBrowseFolder } returns MutableStateFlow(null)
        }
        val viewModel = MediaServersViewModel(
            repository = repository,
            serverLibraryAutoSaver = autoSaver,
            layoutPreferenceDataStore = layoutPrefs
        )

        val connection = viewModel.connectSmb(
            provider = provider,
            address = "smb://192.168.1.10/Media",
            username = "",
            password = "",
            domain = "",
            guest = true,
            displayName = "NAS",
            customFolders = listOf(
                SmbFolderConfig("Film", "Film", ServerMediaKind.MOVIE, selected = true, browseOnly = false),
                SmbFolderConfig("Mixed", "Mixed", ServerMediaKind.MIXED, selected = true, browseOnly = false)
            )
        )

        viewModel.setLibrarySelected(connection.id, "Film", selected = false)
        viewModel.setLibraryBrowseOnly(connection.id, "Mixed", browseOnly = true)
        repository.refreshLibraries(connection.id)

        val afterToggleRefresh = repository.connection(connection.id)!!.libraries.associateBy { it.id }
        assertFalse(afterToggleRefresh.getValue("Film").selected)
        assertFalse(afterToggleRefresh.getValue("Film").browseOnly)
        assertFalse(afterToggleRefresh.getValue("Mixed").selected)
        assertTrue(afterToggleRefresh.getValue("Mixed").browseOnly)

        // Turning browseOnly back off persists selected=true
        viewModel.setLibraryBrowseOnly(connection.id, "Mixed", browseOnly = false)
        viewModel.setLibraryKind(connection.id, "Mixed", ServerMediaKind.SERIES)
        repository.refreshLibraries(connection.id)
        val afterKindRefresh = repository.connection(connection.id)!!.libraries.associateBy { it.id }
        assertTrue(afterKindRefresh.getValue("Mixed").selected)
        assertFalse(afterKindRefresh.getValue("Mixed").browseOnly)
        assertEquals(ServerMediaKind.SERIES, afterKindRefresh.getValue("Mixed").kind)

        // Splitting Mixed into subfolders persists across refreshLibraries
        viewModel.replaceSmbLibraryWithSubfolders(
            connectionId = connection.id,
            parentLibraryId = "Mixed",
            subfolders = listOf(
                SmbFolderConfig("Mixed/Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                SmbFolderConfig("Mixed/Shows", "Shows", ServerMediaKind.SERIES, selected = true)
            )
        )
        repository.refreshLibraries(connection.id)
        val finalLibs = repository.connection(connection.id)!!.libraries
        assertEquals(listOf("Film", "Mixed/Movies", "Mixed/Shows"), finalLibs.map { it.id })
        assertEquals(
            listOf(ServerMediaKind.MOVIE, ServerMediaKind.MOVIE, ServerMediaKind.SERIES),
            finalLibs.map { it.kind }
        )
    }
}
