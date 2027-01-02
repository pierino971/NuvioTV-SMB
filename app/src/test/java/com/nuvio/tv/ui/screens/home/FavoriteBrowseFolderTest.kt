package com.nuvio.tv.ui.screens.home

import com.google.gson.Gson
import com.nuvio.tv.data.local.isValidFavoriteBrowseFolderRef
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerLibraryRef
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.resolvePinnedBrowseFolder
import com.nuvio.tv.data.mediaserver.resolvePinnedHomeDirectory
import com.nuvio.tv.domain.model.FavoriteBrowseFolderRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(item.heroPreview.contentTypeText == "Browse Folder")
    }

    @Test
    fun `resolvePinnedHomeDirectory supports indexed library root, subfolder, downgrade, and legacy JSON`() {
        val indexedRef = FavoriteBrowseFolderRef(
            connectionId = "c1",
            libraryId = "Films",
            title = "Films",
            serverName = "NAS",
            openAsCatalog = true
        )
        val resolvedIndexed = resolvePinnedHomeDirectory(indexedRef, listOf(conn))!!
        assertTrue(resolvedIndexed.openAsCatalog)
        assertEquals("movie", resolvedIndexed.catalogApiType)
        assertEquals("Films", resolvedIndexed.effectivePath)
        val indexedCard = buildFavoriteBrowseFolderItem(resolvedIndexed)
        val indexedPayload = indexedCard.payload as ModernPayload.FavoriteBrowseFolder
        assertTrue(indexedPayload.openAsCatalog)
        assertEquals("server.c1", indexedPayload.catalogAddonId)
        assertEquals("movie", indexedPayload.catalogApiType)
        assertEquals("Library Directory", indexedCard.heroPreview.contentTypeText)

        // Subfolder inside an indexed library always opens folder browser (openAsCatalog = false).
        val subRef = indexedRef.copy(relativePath = "Films/Classici", title = "Classici", openAsCatalog = true)
        val resolvedSub = resolvePinnedHomeDirectory(subRef, listOf(conn))!!
        assertFalse(resolvedSub.openAsCatalog)
        assertEquals("Films/Classici", resolvedSub.effectivePath)

        // Switching library to browseOnly downgrades openAsCatalog cleanly instead of dropping pin.
        val browseOnlyConn = conn.copy(
            libraries = listOf(conn.libraries.first(), conn.libraries[1].copy(browseOnly = true, selected = false))
        )
        val downgraded = resolvePinnedHomeDirectory(indexedRef, listOf(browseOnlyConn))!!
        assertFalse(downgraded.openAsCatalog)
        assertNull(downgraded.catalogApiType)

        // Legacy JSON without new fields deserializes cleanly.
        val legacyJson = """{"connectionId":"c1","libraryId":"Temp","title":"Temp","serverName":"NAS"}"""
        val decoded = Gson().fromJson(legacyJson, FavoriteBrowseFolderRef::class.java)
        assertTrue(isValidFavoriteBrowseFolderRef(decoded))
        assertNull(decoded.relativePath)
        assertFalse(decoded.openAsCatalog)
        assertEquals("Temp", decoded.effectivePath)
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

    @Test
    fun `handles legacy FavoriteBrowseFolderRef JSON with omitted fields without NPE`() {
        val gson = Gson()
        val onlyConn = gson.fromJson("""{"connectionId":"c1"}""", FavoriteBrowseFolderRef::class.java)
        assertFalse(isValidFavoriteBrowseFolderRef(onlyConn))
        assertEquals("", onlyConn.effectivePath)
        val builtOnlyConn = buildFavoriteBrowseFolderItem(onlyConn)
        assertEquals("", (builtOnlyConn.payload as ModernPayload.FavoriteBrowseFolder).path)

        val missingTitle = gson.fromJson("""{"connectionId":"c1","libraryId":"Temp"}""", FavoriteBrowseFolderRef::class.java)
        assertFalse(isValidFavoriteBrowseFolderRef(missingTitle))
        assertEquals("Temp", missingTitle.effectivePath)
        val resolvedMissingTitle = resolvePinnedHomeDirectory(missingTitle, listOf(conn))!!
        assertEquals("Temporary Shelf", resolvedMissingTitle.title)
        assertFalse(resolvedMissingTitle.openAsCatalog)

        val blankRootCatalog = gson.fromJson(
            """{"connectionId":"c1","libraryId":"","title":"Root","openAsCatalog":true}""",
            FavoriteBrowseFolderRef::class.java
        )
        assertTrue(isValidFavoriteBrowseFolderRef(blankRootCatalog))
        assertEquals("", blankRootCatalog.effectivePath)
        val rootConn = conn.copy(
            libraries = listOf(ServerLibrary("", "Share Root", ServerMediaKind.MOVIE, selected = true, browseOnly = false))
        )
        val resolvedRoot = resolvePinnedHomeDirectory(blankRootCatalog, listOf(rootConn))!!
        assertFalse("Blank libraryId must never openAsCatalog", resolvedRoot.openAsCatalog)
        assertNull(resolvedRoot.catalogApiType)
        val rootItem = buildFavoriteBrowseFolderItem(blankRootCatalog)
        assertFalse((rootItem.payload as ModernPayload.FavoriteBrowseFolder).openAsCatalog)
        val normalized = com.nuvio.tv.data.local.normalizeFavoriteBrowseFolderRef(blankRootCatalog)!!
        assertFalse(normalized.openAsCatalog)
        assertNull(normalized.catalogApiType)
    }
}
