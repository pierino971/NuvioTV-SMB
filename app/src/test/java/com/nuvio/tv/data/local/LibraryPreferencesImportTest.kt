package com.nuvio.tv.data.local

import android.content.Context
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryPreferencesImportTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun withPreferences(block: suspend (LibraryPreferences, ProfileDataStoreFactory) -> Unit) = runBlocking {
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { filesDir } returns folder.root
        }
        val factory = ProfileDataStoreFactory(context)
        val profileManager = mockk<ProfileManager>(relaxed = true) {
            every { activeProfileId } returns MutableStateFlow(1)
        }
        try {
            block(LibraryPreferences(factory, profileManager), factory)
        } finally {
            factory.clearProfile(1)
            factory.clearProfile(2)
        }
    }

    private fun saved(
        id: String,
        type: String = "movie",
        name: String = id,
        addedAt: Long = 0L
    ) = SavedLibraryItem(
        id = id,
        type = type,
        name = name,
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null,
        addedAt = addedAt
    )

    @Test
    fun `merge imports new items, skips duplicates and blanks, preserves timestamp and excludes server items from pending upserts`() =
        withPreferences { prefs, _ ->
            prefs.addItem(saved("tt01", "movie", "Existing", addedAt = 100L), profileId = 2)

            val added = prefs.importItems(
                items = listOf(
                    saved("tt01", "MOVIE", "Duplicate"),
                    saved("   ", "movie", "Blank id"),
                    saved("tt02", "series", "New Show", addedAt = 200L),
                    saved("tt02", "SERIES", "Duplicate in payload"),
                    saved("srv1:c1:m42", "movie", "SMB Movie", addedAt = 300L)
                ),
                replace = false,
                profileId = 2
            )

            assertEquals(2, added)
            val profile1 = prefs.getAllItems(profileId = 1)
            assertTrue(profile1.isEmpty())

            val state = prefs.getSyncState(profileId = 2)
            assertEquals(3, state.items.size)
            assertEquals(100L, state.items.first { it.id == "tt01" }.addedAt)
            assertEquals("Existing", state.items.first { it.id == "tt01" }.name)
            assertEquals(200L, state.items.first { it.id == "tt02" }.addedAt)
            assertEquals(300L, state.items.first { it.id == "srv1:c1:m42" }.addedAt)
            assertEquals(setOf("tt01", "tt02"), state.pendingUpsertKeys.map { it.contentId }.toSet())
            assertFalse(state.pendingUpsertKeys.any { it.contentId == "srv1:c1:m42" })
        }

    @Test
    fun `replace clears existing items and tracks pending deletes without deleting reimported items`() =
        withPreferences { prefs, _ ->
            prefs.addItem(saved("tt_old", "movie", "Old"), profileId = 2)
            prefs.addItem(saved("tt_keep", "movie", "Keep Old"), profileId = 2)
            prefs.importItems(listOf(saved("srv1:c1:m_old", "movie", "Old Server Movie")), replace = false, profileId = 2)

            val added = prefs.importItems(
                items = listOf(
                    saved("tt_keep", "movie", "Keep New", addedAt = 500L),
                    saved("tt_new", "series", "Brand New", addedAt = 600L),
                    saved("tt_new", "series", "Brand New Dup", addedAt = 700L),
                    saved("srv1:c1:m_new", "movie", "New Server Movie", addedAt = 800L)
                ),
                replace = true,
                profileId = 2
            )

            assertEquals(3, added)
            val state = prefs.getSyncState(profileId = 2)
            assertEquals(setOf("tt_keep", "tt_new", "srv1:c1:m_new"), state.items.map { it.id }.toSet())
            assertEquals("Keep New", state.items.first { it.id == "tt_keep" }.name)
            assertEquals(500L, state.items.first { it.id == "tt_keep" }.addedAt)
            assertEquals(setOf("tt_old"), state.pendingDeleteKeys.map { it.contentId }.toSet())
            assertFalse(state.pendingDeleteKeys.any { it.contentId == "tt_keep" })
            assertFalse(state.pendingDeleteKeys.any { it.contentId == "srv1:c1:m_old" })
            assertEquals(setOf("tt_keep", "tt_new"), state.pendingUpsertKeys.map { it.contentId }.toSet())
        }

    @Test
    fun `replace with empty list removes all items in target profile`() =
        withPreferences { prefs, _ ->
            prefs.addItem(saved("tt1"), profileId = 1)
            prefs.addItem(saved("tt2"), profileId = 2)

            val added = prefs.importItems(emptyList(), replace = true, profileId = 2)

            assertEquals(0, added)
            assertEquals(listOf("tt1"), prefs.getAllItems(profileId = 1).map { it.id })
            assertTrue(prefs.getAllItems(profileId = 2).isEmpty())
            assertEquals(listOf("tt2"), prefs.getSyncState(profileId = 2).pendingDeleteKeys.map { it.contentId })
        }

    @Test
    fun `pruneServerItems removes only matching server refs in target profile without queuing pending deletes`() =
        withPreferences { prefs, _ ->
            prefs.addItem(saved("srv1:c_removed:m1", "movie", "Orphaned Movie"), profileId = 1)
            prefs.addItem(saved("tt123456", "movie", "Keep Saved"), profileId = 2)
            prefs.addItem(saved("srv1:c_active:m1", "movie", "Active Server Movie"), profileId = 2)
            prefs.addItem(saved("srv1:c_removed:m2", "movie", "Removed Server Movie"), profileId = 2)

            val removed = prefs.pruneServerItems(
                predicate = { ref -> ref.connectionId == "c_removed" },
                profileId = 2
            )

            assertEquals(1, removed)
            assertEquals(listOf("srv1:c_removed:m1"), prefs.getAllItems(profileId = 1).map { it.id })
            val state = prefs.getSyncState(profileId = 2)
            assertEquals(setOf("tt123456", "srv1:c_active:m1"), state.items.map { it.id }.toSet())
            assertTrue(state.pendingDeleteKeys.isEmpty())
            assertFalse(state.pendingUpsertKeys.any { it.contentId == "srv1:c_removed:m2" })
            assertTrue(state.pendingUpsertKeys.any { it.contentId == "tt123456" })
        }

    @Test
    fun `shared decode cache reuses list across observers and invalidates on write or clear`() =
        withPreferences { prefs, _ ->
            prefs.addItem(saved("tt100", "movie", "Cached Movie", addedAt = 10L), profileId = 2)

            val firstRead = prefs.observeItems(2).first()
            val secondRead = prefs.observeItems(2).first()
            assertSame(firstRead, secondRead)

            val identities = prefs.getExistingItemIdentities(2)
            assertEquals(setOf("movie:tt100"), identities)

            prefs.clearDecodeCache()
            val afterClear = prefs.observeItems(2).first()
            assertNotSame(firstRead, afterClear)
            assertEquals(firstRead, afterClear)

            prefs.addItem(saved("tt101", "movie", "New Movie", addedAt = 20L), profileId = 2)
            val afterWrite = prefs.observeItems(2).first()
            assertEquals(setOf("tt100", "tt101"), afterWrite.map { it.id }.toSet())
        }

    @Test
    fun `fast incremental import appends cleanly and falls back when pending deletes exist`() =
        withPreferences { prefs, _ ->
            prefs.addItem(saved("tt_existing", "movie", "Existing", addedAt = 50L), profileId = 2)
            val revBefore = prefs.getSyncState(2).mutationRevision

            val addedFast = prefs.importItems(
                items = listOf(
                    saved("tt_existing", "movie", "Dup"),
                    saved("tt_new_local", "series", "Local Show"),
                    saved("srv1:c1:m9", "movie", "Server Movie"),
                ),
                replace = false,
                profileId = 2,
            )
            assertEquals(2, addedFast)

            val afterFast = prefs.getSyncState(2)
            assertEquals(revBefore + 1L, afterFast.mutationRevision)
            assertEquals(setOf("tt_existing", "tt_new_local", "srv1:c1:m9"), afterFast.items.map { it.id }.toSet())
            assertEquals(50L, afterFast.items.first { it.id == "tt_existing" }.addedAt)
            assertEquals(setOf("tt_existing", "tt_new_local"), afterFast.pendingUpsertKeys.map { it.contentId }.toSet())
            assertTrue(afterFast.pendingDeleteKeys.isEmpty())

            // Re-importing a deleted local item forces the reducer fallback because pendingDeletes is non-empty.
            prefs.removeItem("tt_new_local", "series", profileId = 2)
            assertTrue(prefs.getSyncState(2).pendingDeleteKeys.any { it.contentId == "tt_new_local" })

            val readded = prefs.importItems(
                items = listOf(saved("tt_new_local", "series", "Restored Show", addedAt = 99L)),
                replace = false,
                profileId = 2,
            )
            assertEquals(1, readded)
            val afterFallback = prefs.getSyncState(2)
            assertTrue(afterFallback.items.any { it.id == "tt_new_local" && it.name == "Restored Show" })
            assertTrue(afterFallback.pendingDeleteKeys.none { it.contentId == "tt_new_local" })
            assertTrue(afterFallback.pendingUpsertKeys.any { it.contentId == "tt_new_local" })
        }

    @Test
    fun `compactBloatedServerItems strips description and background only on server items`() =
        withPreferences { prefs, _ ->
            val bloatedServer = SavedLibraryItem(
                id = "srv1:c1:m1",
                type = "movie",
                name = "SMB Film",
                poster = "https://img/poster.jpg",
                posterShape = PosterShape.POSTER,
                background = "https://img/bg.jpg",
                description = "Long overview",
                releaseInfo = "2024",
                imdbRating = 7.9f,
                genres = listOf("Sci-Fi"),
                addonBaseUrl = "nuvio-server://c1",
                logo = "https://img/logo.png",
                addedAt = 123L,
            )
            val bloatedLocal = bloatedServer.copy(id = "tt999", addonBaseUrl = null)
            prefs.importItems(listOf(bloatedServer, bloatedLocal), replace = false, profileId = 2)

            val firstCompacted = prefs.compactBloatedServerItems(profileId = 2)
            assertEquals(1, firstCompacted)
            assertEquals(0, prefs.compactBloatedServerItems(profileId = 2))

            val items = prefs.observeItems(2).first()
            val serverAfter = items.first { it.id == "srv1:c1:m1" }
            assertNull(serverAfter.description)
            assertNull(serverAfter.background)
            assertEquals("https://img/poster.jpg", serverAfter.poster)
            assertEquals("https://img/logo.png", serverAfter.logo)
            assertEquals(7.9f, serverAfter.imdbRating)
            assertEquals(listOf("Sci-Fi"), serverAfter.genres)
            assertEquals("nuvio-server://c1", serverAfter.addonBaseUrl)

            val localAfter = items.first { it.id == "tt999" }
            assertEquals("Long overview", localAfter.description)
            assertEquals("https://img/bg.jpg", localAfter.background)
        }
}
