package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryMaintenanceTest {

    @After
    fun tearDown() {
        AppDiagnostics.resetForTest()
    }

    private fun connection(
        id: String,
        providerId: String,
        name: String = id,
        libraries: List<ServerLibrary> = emptyList(),
        enabled: Boolean = true
    ) = ServerConnection(
        id = id,
        providerId = providerId,
        name = name,
        address = "smb://host/share",
        remoteServerId = "srv-$id",
        remoteUserId = "u1",
        userName = "user",
        credentialRef = "k-$id",
        libraries = libraries,
        enabled = enabled
    )

    @Test
    fun `updateAllLibrarySources refreshes saved, cloud, non-SMB and indexed SMB while skipping browse-only SMB`() =
        runBlocking {
            val events = mutableListOf<String>()
            val smbIndexed = connection(
                id = "smb1",
                providerId = SmbProvider.ID,
                libraries = listOf(
                    ServerLibrary(id = "movies", name = "Movies", kind = ServerMediaKind.MOVIE, selected = true, browseOnly = false)
                )
            )
            val smbBrowseOnly = connection(
                id = "smb2",
                providerId = SmbProvider.ID,
                libraries = listOf(
                    ServerLibrary(id = "temp", name = "Temp", kind = ServerMediaKind.MIXED, selected = false, browseOnly = true)
                )
            )
            val jellyfin = connection(id = "jf1", providerId = "jellyfin")

            val result = updateAllLibrarySources(
                pullSaved = { events += "saved" },
                isCloudEnabled = { true },
                refreshCloud = { events += "cloud" },
                enabledServers = { listOf(smbIndexed, smbBrowseOnly, jellyfin) },
                latestConnection = { id ->
                    listOf(smbIndexed, smbBrowseOnly, jellyfin).firstOrNull { it.id == id }
                },
                refreshServerLibraries = { id -> events += "refresh:$id" },
                reindexSmb = { id -> events += "reindex:$id" },
                syncServerToSaved = { id -> events += "sync:$id" },
                notifyServersUpdated = { events += "notify" }
            )

            assertEquals(LibraryUpdateAllResult(updatedSources = 5, failedSources = 0), result)
            assertEquals(
                listOf(
                    "saved",
                    "cloud",
                    "refresh:smb1",
                    "reindex:smb1",
                    "sync:smb1",
                    "refresh:smb2",
                    "sync:smb2",
                    "refresh:jf1",
                    "sync:jf1",
                    "notify"
                ),
                events
            )
        }

    @Test
    fun `updateAllLibrarySources skips cloud when disabled and continues after partial failure`() =
        runBlocking {
            AppDiagnostics.resetForTest()
            val events = mutableListOf<String>()
            val failingSmb = connection(id = "smb_fail", providerId = SmbProvider.ID, name = "Offline NAS")
            val healthyServer = connection(id = "jf_ok", providerId = "jellyfin", name = "Home Jellyfin")

            val result = updateAllLibrarySources(
                pullSaved = { events += "saved" },
                isCloudEnabled = { false },
                refreshCloud = { events += "cloud_should_not_run" },
                enabledServers = { listOf(failingSmb, healthyServer) },
                refreshServerLibraries = { id ->
                    events += "refresh:$id"
                    if (id == "smb_fail") throw IllegalStateException("Host unreachable")
                },
                reindexSmb = { id -> events += "reindex:$id" },
                syncServerToSaved = { id -> events += "sync:$id" },
                notifyServersUpdated = { events += "notify" }
            )

            assertEquals(LibraryUpdateAllResult(updatedSources = 2, failedSources = 1), result)
            assertEquals(listOf("saved", "refresh:smb_fail", "refresh:jf_ok", "sync:jf_ok", "notify"), events)
            assertTrue(AppDiagnostics.recentErrors.value.any { it.tag == "LibraryMaintenance" && it.message.contains("Offline NAS") })
        }

    @Test(expected = CancellationException::class)
    fun `updateAllLibrarySources rethrows CancellationException`() = runBlocking {
        updateAllLibrarySources(
            pullSaved = { throw CancellationException("cancelled") },
            isCloudEnabled = { false },
            refreshCloud = {},
            enabledServers = { emptyList() },
            refreshServerLibraries = {},
            reindexSmb = {},
            notifyServersUpdated = {}
        )
        Unit
    }

    @Test
    fun `cleanLibrary prunes orphaned server items, cleans SMB caches, clears matcher and notifies when cleaned`() =
        runBlocking {
            val active = connection(id = "c_active", providerId = SmbProvider.ID)
            var matcherCleared = false
            var notified = false
            var capturedConnections: List<ServerConnection> = emptyList()
            val evaluatedOrphans = mutableListOf<Pair<String, Boolean>>()

            val result = cleanLibrary(
                enabledServers = { listOf(active) },
                pruneOrphanedSavedServerItems = { predicate ->
                    val refs = listOf(ServerItemRef("c_active", "m1"), ServerItemRef("c_removed", "m2"))
                    refs.count { ref ->
                        predicate(ref).also { evaluatedOrphans += ref.connectionId to it }
                    }
                },
                cleanSmbProvider = { conns ->
                    capturedConnections = conns
                    3
                },
                clearServerMatcher = { matcherCleared = true },
                notifyServersUpdated = { notified = true }
            )

            assertEquals(LibraryCleanResult(removedSavedItems = 1, cleanedSmbEntries = 3), result)
            assertEquals(4, result.totalCleaned)
            assertEquals(listOf("c_active" to false, "c_removed" to true), evaluatedOrphans)
            assertEquals(listOf(active), capturedConnections)
            assertTrue(matcherCleared)
            assertTrue(notified)
        }

    @Test
    fun `cleanLibrary clears matcher without notifying when already clean`() = runBlocking {
        var matcherCleared = false
        var notified = false

        val result = cleanLibrary(
            enabledServers = { emptyList() },
            pruneOrphanedSavedServerItems = { 0 },
            cleanSmbProvider = { 0 },
            clearServerMatcher = { matcherCleared = true },
            notifyServersUpdated = { notified = true }
        )

        assertEquals(0, result.totalCleaned)
        assertTrue(matcherCleared)
        assertFalse(notified)
    }

    @Test
    fun `updateAllLibrarySources isolates syncServerToSaved failure`() = runBlocking {
        AppDiagnostics.resetForTest()
        val events = mutableListOf<String>()
        val s1 = connection(id = "jf1", providerId = "jellyfin", name = "JF 1")
        val s2 = connection(id = "jf2", providerId = "jellyfin", name = "JF 2")

        val result = updateAllLibrarySources(
            pullSaved = { events += "saved" },
            isCloudEnabled = { false },
            refreshCloud = {},
            enabledServers = { listOf(s1, s2) },
            refreshServerLibraries = { id -> events += "refresh:$id" },
            reindexSmb = {},
            syncServerToSaved = { id ->
                events += "sync:$id"
                if (id == "jf1") throw IllegalStateException("Sync boom")
            },
            notifyServersUpdated = { events += "notify" }
        )

        assertEquals(LibraryUpdateAllResult(updatedSources = 2, failedSources = 1), result)
        assertEquals(listOf("saved", "refresh:jf1", "sync:jf1", "refresh:jf2", "sync:jf2", "notify"), events)
    }
}
