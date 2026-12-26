package com.nuvio.tv.data.local

import android.content.Context
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `merge imports new items, skips duplicates and blanks, preserves timestamp and server items`() =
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

            val profile2 = prefs.getAllItems(profileId = 2)
            assertEquals(3, profile2.size)
            assertEquals(100L, profile2.first { it.id == "tt01" }.addedAt)
            assertEquals("Existing", profile2.first { it.id == "tt01" }.name)
            assertEquals(200L, profile2.first { it.id == "tt02" }.addedAt)
            assertEquals(300L, profile2.first { it.id == "srv1:c1:m42" }.addedAt)
        }

    @Test
    fun `replace clears existing items and tracks pending deletes without deleting reimported items`() =
        withPreferences { prefs, _ ->
            prefs.addItem(saved("tt_old", "movie", "Old"), profileId = 2)
            prefs.addItem(saved("tt_keep", "movie", "Keep Old"), profileId = 2)

            val added = prefs.importItems(
                items = listOf(
                    saved("tt_keep", "movie", "Keep New", addedAt = 500L),
                    saved("tt_new", "series", "Brand New", addedAt = 600L),
                    saved("tt_new", "series", "Brand New Dup", addedAt = 700L)
                ),
                replace = true,
                profileId = 2
            )

            assertEquals(2, added)
            val state = prefs.getSyncState(profileId = 2)
            assertEquals(setOf("tt_keep", "tt_new"), state.items.map { it.id }.toSet())
            assertEquals("Keep New", state.items.first { it.id == "tt_keep" }.name)
            assertEquals(500L, state.items.first { it.id == "tt_keep" }.addedAt)
            assertEquals(setOf("tt_old"), state.pendingDeleteKeys.map { it.contentId }.toSet())
            assertFalse(state.pendingDeleteKeys.any { it.contentId == "tt_keep" })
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
}
