package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.data.local.isValidFavoriteBrowseFolderRef
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerLibraryRef
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.resolvePinnedBrowseFolder
import com.nuvio.tv.domain.model.FavoriteBrowseFolderRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoriteBrowseFolderTest {

    private val conn = ServerConnection(
        id = "c1",
        providerId = "smb",
        name = "NAS Living Room",
        address = "smb://192.168.1.10/Media",
        remoteServerId = "s1",
        remoteUserId = "guest",
        userName = "Guest",
        credentialRef = "k1",
        libraries = listOf(
            ServerLibrary("Temp", "Temporary Shelf", ServerMediaKind.MIXED, selected = false, browseOnly = true),
            ServerLibrary("Films", "Films", ServerMediaKind.MOVIE, selected = true, browseOnly = false)
        ),
        enabled = true
    )

    @Test
    fun `resolves only matching enabled browse-only folder and refreshes display names`() {
        val available = listOf(ServerLibraryRef(conn, conn.libraries.first()))
        val pinned = FavoriteBrowseFolderRef("c1", "Temp", "Old Name", "Old Server")

        val resolved = resolvePinnedBrowseFolder(pinned, available)
        assertEquals(FavoriteBrowseFolderRef("c1", "Temp", "Temporary Shelf", "NAS Living Room"), resolved)

        val indexedAttempt = FavoriteBrowseFolderRef("c1", "Films", "Films", "NAS Living Room")
        assertNull(resolvePinnedBrowseFolder(indexedAttempt, available))

        val missingConn = FavoriteBrowseFolderRef("c2", "Temp", "Temp", "Other")
        assertNull(resolvePinnedBrowseFolder(missingConn, available))
    }

    @Test
    fun `builds modern home carousel item with FavoriteBrowseFolder payload`() {
        val ref = FavoriteBrowseFolderRef("c1", "Temp", "Temporary Shelf", "NAS Living Room")
        val item = buildFavoriteBrowseFolderItem(ref)
        val payload = item.payload as ModernPayload.FavoriteBrowseFolder
        assertEquals("c1", payload.connectionId)
        assertEquals("Temp", payload.path)
        assertEquals("Temporary Shelf", payload.title)
        assertEquals("NAS Living Room", payload.serverName)
        assertTrue(item.heroPreview.contentTypeText == "Browse-Only Folder")
    }

    @Test
    fun `allows pinning root browse-only share with blank libraryId`() {
        val rootLib = ServerLibrary("", "Share Root", ServerMediaKind.MIXED, selected = false, browseOnly = true)
        val rootConn = conn.copy(libraries = listOf(rootLib))
        val available = listOf(ServerLibraryRef(rootConn, rootLib))
        val pinned = FavoriteBrowseFolderRef("c1", "", "Old Root", "Old Server")

        assertTrue(isValidFavoriteBrowseFolderRef(pinned))
        val resolved = resolvePinnedBrowseFolder(pinned, available)
        assertEquals(FavoriteBrowseFolderRef("c1", "", "Share Root", "NAS Living Room"), resolved)

        val item = buildFavoriteBrowseFolderItem(resolved!!)
        val payload = item.payload as ModernPayload.FavoriteBrowseFolder
        assertEquals("c1", payload.connectionId)
        assertEquals("", payload.path)
        assertEquals("Share Root", payload.title)
    }
}
