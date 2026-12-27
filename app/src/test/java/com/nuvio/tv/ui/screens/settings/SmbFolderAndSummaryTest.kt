package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.smb.SmbFolderConfig
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmbFolderAndSummaryTest {

    private fun connection(
        providerId: String,
        address: String,
        libraries: List<ServerLibrary> = emptyList()
    ) = ServerConnection(
        id = "c1",
        providerId = providerId,
        name = "My Server",
        address = address,
        remoteServerId = "s1",
        remoteUserId = "u1",
        userName = "Guest",
        credentialRef = "k1",
        libraries = libraries
    )

    @Test
    fun `folderSummary distinguishes SMB shares, basePath, and nested folders`() {
        val shareWithFolders = connection(
            providerId = SmbProvider.ID,
            address = "smb://192.168.1.10/Media",
            libraries = listOf(
                ServerLibrary("Film", "Film", ServerMediaKind.MOVIE),
                ServerLibrary("Serie TV", "Serie TV", ServerMediaKind.SERIES)
            )
        )
        assertEquals("Media (Film, Serie TV)", shareWithFolders.folderSummary())

        val shareWithBasePathRoot = connection(
            providerId = SmbProvider.ID,
            address = "smb://192.168.1.10/Media/Film",
            libraries = listOf(ServerLibrary("", "Film", ServerMediaKind.MOVIE))
        )
        assertEquals("Media/Film", shareWithBasePathRoot.folderSummary())

        val shareWithNestedFolders = connection(
            providerId = SmbProvider.ID,
            address = "smb://192.168.1.10/Media",
            libraries = listOf(
                ServerLibrary("Downloads/Film", "Film", ServerMediaKind.MOVIE),
                ServerLibrary("Downloads/Serie TV", "Serie TV", ServerMediaKind.SERIES)
            )
        )
        assertEquals("Media (Downloads/Film, Downloads/Serie TV)", shareWithNestedFolders.folderSummary())

        val shareWithManyFolders = connection(
            providerId = SmbProvider.ID,
            address = "smb://192.168.1.10/Media",
            libraries = listOf(
                ServerLibrary("A", "A", ServerMediaKind.MOVIE),
                ServerLibrary("B", "B", ServerMediaKind.SERIES),
                ServerLibrary("C", "C", ServerMediaKind.MIXED, selected = false, browseOnly = true),
                ServerLibrary("D", "D", ServerMediaKind.MOVIE),
                ServerLibrary("E", "E", ServerMediaKind.SERIES)
            )
        )
        assertEquals("Media (A, B, C +2)", shareWithManyFolders.folderSummary())

        val emptyShare = connection(
            providerId = SmbProvider.ID,
            address = "smb://192.168.1.10/Archive"
        )
        assertEquals("Archive", emptyShare.folderSummary())

        val invalidAddress = connection(
            providerId = SmbProvider.ID,
            address = "",
            libraries = listOf(ServerLibrary("Film", "Film", ServerMediaKind.MOVIE))
        )
        assertEquals("Film", invalidAddress.folderSummary())
    }

    @Test
    fun `folderSummary formats non-SMB server libraries`() {
        val jellyfin = connection(
            providerId = "jellyfin",
            address = "https://jf.local",
            libraries = listOf(
                ServerLibrary("1", "Movies", ServerMediaKind.MOVIE),
                ServerLibrary("2", "TV Shows", ServerMediaKind.SERIES)
            )
        )
        assertEquals("Movies, TV Shows", jellyfin.folderSummary())

        val emptyJellyfin = connection(providerId = "jellyfin", address = "https://jf.local")
        assertNull(emptyJellyfin.folderSummary())
    }

    @Test
    fun `splitting mixed folders into subfolders and restoring preserves siblings and nesting`() {
        val mixed = SmbFolderConfig("Downloads", "Downloads", ServerMediaKind.MIXED)
        val books = SmbFolderConfig("Books", "Books", ServerMediaKind.MIXED, selected = false, browseOnly = true)
        val film = SmbFolderConfig("Downloads/Film", "Film", ServerMediaKind.MOVIE)
        val series = SmbFolderConfig("Downloads/Serie TV", "Serie TV", ServerMediaKind.SERIES)

        val afterSplit = replaceFolderWithSubfolders(
            folders = listOf(mixed, books),
            targetPath = "Downloads",
            children = listOf(film, series, film.copy(path = "downloads/film"))
        )
        assertEquals(listOf("Downloads/Film", "Downloads/Serie TV", "Books"), afterSplit.map { it.path })

        val nested4k = SmbFolderConfig("Downloads/Film/4K", "4K", ServerMediaKind.MOVIE)
        val nested1080p = SmbFolderConfig("Downloads/Film/1080p", "1080p", ServerMediaKind.MOVIE)
        val afterNestedSplit = replaceFolderWithSubfolders(
            folders = afterSplit,
            targetPath = "Downloads/Film",
            children = listOf(nested4k, nested1080p)
        )
        assertEquals(
            listOf("Downloads/Film/4K", "Downloads/Film/1080p", "Downloads/Serie TV", "Books"),
            afterNestedSplit.map { it.path }
        )

        val history = listOf(mixed, film)
        val afterRestoreFilm = restoreSplitParent(afterNestedSplit, film)
        assertEquals(listOf("Downloads/Film", "Downloads/Serie TV", "Books"), afterRestoreFilm.map { it.path })
        assertEquals(listOf(mixed), dropRestoredSplitHistory(history, film))

        val afterRestoreDownloads = restoreSplitParent(afterNestedSplit, mixed)
        assertEquals(listOf("Downloads", "Books"), afterRestoreDownloads.map { it.path })
        assertEquals(emptyList<SmbFolderConfig>(), dropRestoredSplitHistory(history, mixed))

        assertEquals(afterSplit, replaceFolderWithSubfolders(afterSplit, "Downloads/Film", emptyList()))

        val root = SmbFolderConfig("", "Media", ServerMediaKind.MIXED)
        val rootSplit = replaceFolderWithSubfolders(listOf(root), "", listOf(film, series))
        assertEquals(listOf("Downloads/Film", "Downloads/Serie TV"), rootSplit.map { it.path })
        assertEquals(listOf(root), restoreSplitParent(rootSplit, root))
        assertEquals(emptyList<SmbFolderConfig>(), dropRestoredSplitHistory(listOf(root, film), root))
    }
}
