package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerSession
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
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
