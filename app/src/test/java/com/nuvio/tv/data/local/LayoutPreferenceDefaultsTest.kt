package com.nuvio.tv.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutPreferenceDefaultsTest {

    @Test
    fun `default hidden catalogs hide only both Cinemeta Featured rows`() {
        assertEquals(
            listOf(
                "com.linvo.cinemeta_movie_imdbRating",
                "com.linvo.cinemeta_series_imdbRating"
            ),
            DEFAULT_HIDDEN_HOME_CATALOG_KEYS
        )
        assertFalse(DEFAULT_HIDDEN_HOME_CATALOG_KEYS.any { it.endsWith("_top") })
        assertFalse(DEFAULT_HIDDEN_HOME_CATALOG_KEYS.any { it.startsWith("server.") })
    }

    @Test
    fun `mergeDefaultDisabledHomeCatalogKeys preserves existing keys and deduplicates`() {
        val merged = mergeDefaultDisabledHomeCatalogKeys(
            existing = listOf("  custom_row  ", "com.linvo.cinemeta_movie_imdbRating", "")
        )
        assertEquals(
            listOf(
                "custom_row",
                "com.linvo.cinemeta_movie_imdbRating",
                "com.linvo.cinemeta_series_imdbRating"
            ),
            merged
        )
        assertTrue(merged.containsAll(DEFAULT_HIDDEN_HOME_CATALOG_KEYS))
    }
}
