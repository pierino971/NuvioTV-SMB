package com.nuvio.tv.data.mediaserver.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbFilenameAndItalianSeasonTest {

    @Test
    fun parsesItalianSeasonFoldersAndVariants() {
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1' stagione"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1' Serie"))
        assertEquals(2, SmbFilenameParser.parseSeasonFolderNumber("2ª stagione"))
        assertEquals(3, SmbFilenameParser.parseSeasonFolderNumber("3º Serie"))
        assertEquals(4, SmbFilenameParser.parseSeasonFolderNumber("4° Stagione"))
        assertEquals(2, SmbFilenameParser.parseSeasonFolderNumber("Stagione II"))
        assertEquals(5, SmbFilenameParser.parseSeasonFolderNumber("Stag. 5"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1’ stagione"))
        assertEquals(3, SmbFilenameParser.parseSeasonFolderNumber("S03"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("Temporada 1"))
        assertEquals(0, SmbFilenameParser.parseSeasonFolderNumber("Extras"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Documentari"))
    }

    @Test
    fun parsesEpisodeInsideItalianSeasonFolder() {
        val parsed = SmbFilenameParser.parseMediaFile(
            "Serie TV/Gomorra/ 1' stagione/01 - Il clan dei Savastano.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertTrue(parsed.isEpisode)
        assertEquals(1, parsed.season)
        assertEquals(1, parsed.episode)
    }

    @Test
    fun parsesMovieTitleYearAndExternalIds() {
        val parsed = SmbFilenameParser.parseMediaFile(
            "Films/Inception (2010) [imdb-tt1375666] [tmdb-27205]/Inception.2010.1080p.BluRay.x265.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.MOVIE
        )
        assertFalse(parsed.isEpisode)
        assertEquals(2010, parsed.year)
        assertEquals("tt1375666", parsed.externalIds.imdb)
        assertEquals(27205L, parsed.externalIds.tmdb)
        assertEquals("1080p", parsed.quality.resolution)
    }

    @Test
    fun matchesSidecarSubtitlesAndFiltersJunkVideos() {
        assertTrue(SmbFilenameParser.isVideoFile("film.avi"))
        assertTrue(SmbFilenameParser.isVideoFile("film.divx"))
        assertTrue(SmbFilenameParser.isJunkVideoFile("sample.mkv", 10L * 1024 * 1024))
        assertFalse(SmbFilenameParser.isJunkVideoFile("Movie.2024.1080p.mkv", 1_500L * 1024 * 1024))

        val subs = SmbFilenameParser.matchSidecarSubtitles(
            videoFileName = "Dune.2021.1080p.mkv",
            siblingSubtitles = listOf(
                SmbFileEntry("Dune.2021.1080p.it.srt", "Dune.2021.1080p.it.srt", false, 1000L, 0L),
                SmbFileEntry("Other.en.srt", "Other.en.srt", false, 1000L, 0L)
            ),
            subDirSubtitles = emptyList(),
            singleVideoInDir = false
        )
        assertEquals(1, subs.size)
        assertEquals("it", subs.first().language)
    }

    @Test
    fun smbArtworkLinkRoundTripsItalianPaths() {
        val relPath = "Serie TV/1' stagione/locandina caffè.jpg"
        val url = SmbArtworkLink.buildUrl(
            port = 45678,
            connectionId = "c12345",
            relativePath = relPath,
            sessionToken = "tok1"
        )
        assertTrue(SmbArtworkLink.isLoopbackArtworkUrl(url))
        val parsed = SmbArtworkLink.parse(url)
        assertNotNull(parsed)
        assertEquals("c12345", parsed!!.first)
        assertEquals(relPath, parsed.second)
        assertEquals("tok1", SmbArtworkLink.extractQueryParam(url, "t"))
        assertFalse(SmbArtworkLink.isLoopbackArtworkUrl("https://image.tmdb.org/t/p/w500/abc.jpg"))
    }
}
