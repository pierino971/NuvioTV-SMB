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
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1^ stagione"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1^ serie"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1 ^ stagione"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1 ^ serie"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1^a stagione"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1^ª serie"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1ˆ stagione"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1＾ serie"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1^stagione,"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("1\u00A0^\u00A0serie:"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("Stagione 1^"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("Serie 1^"))
        assertEquals(2, SmbFilenameParser.parseSeasonFolderNumber("Stagione 2°"))
        assertEquals(3, SmbFilenameParser.parseSeasonFolderNumber("Serie 3ª"))
        assertEquals("Gomorra", SmbFilenameParser.stripSeasonMarkersFromShowTitle("Gomorra - Stagione 1^"))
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
        assertTrue(SmbFilenameParser.isSeasonOnlyLabel("1^ stagione"))
        assertTrue(SmbFilenameParser.isSeasonOnlyLabel("1^ serie"))
        assertTrue(SmbFilenameParser.isSeasonOnlyLabel("Stagione"))
        assertEquals("", SmbFilenameParser.stripSeasonMarkersFromShowTitle("1^ stagione"))
        assertEquals("", SmbFilenameParser.stripSeasonMarkersFromShowTitle("1^ serie"))
        assertEquals("Gomorra", SmbFilenameParser.stripSeasonMarkersFromShowTitle("Gomorra - 1^ stagione"))
    }

    @Test
    fun parsesEpisodeInsideItalianSeasonFolder() {
        val parsed = SmbFilenameParser.parseMediaFile(
            "Serie TV/Gomorra/ 1' stagione/01 - Il clan dei Savastano.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertTrue(parsed.isEpisode)
        assertEquals("Gomorra", parsed.title)
        assertEquals(1, parsed.season)
        assertEquals(1, parsed.episode)

        val caretSeason = SmbFilenameParser.parseMediaFile(
            "Serie TV/Gomorra/1^ stagione/01 - Pilot.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertEquals("Gomorra", caretSeason.title)
        assertEquals(1, caretSeason.season)

        val nestedWrapper = SmbFilenameParser.parseMediaFile(
            "Serie TV/Suburra/ITA/1^ serie/02.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertTrue(nestedWrapper.isEpisode)
        assertEquals("Suburra", nestedWrapper.title)
        assertEquals(1, nestedWrapper.season)
        assertEquals(2, nestedWrapper.episode)

        val nestedDisc = SmbFilenameParser.parseMediaFile(
            "Serie TV/Suburra/1^ serie/Disc 1/03.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertTrue(nestedDisc.isEpisode)
        assertEquals("Suburra", nestedDisc.title)
        assertEquals(1, nestedDisc.season)
        assertEquals(3, nestedDisc.episode)

        val libraryRootFallback = SmbFilenameParser.parseMediaFile(
            "1^ stagione/01 - Pilot.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES,
            libraryName = "Romanzo Criminale"
        )
        assertTrue(libraryRootFallback.isEpisode)
        assertEquals("Romanzo Criminale", libraryRootFallback.title)
        assertEquals(1, libraryRootFallback.season)
        assertEquals(1, libraryRootFallback.episode)

        val noSeasonTitleMovieFallback = SmbFilenameParser.parseMediaFile(
            "1^ serie/UnmarkedEpisode.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES,
            libraryName = "Gomorra"
        )
        assertFalse(SmbFilenameParser.isSeasonOnlyLabel(noSeasonTitleMovieFallback.title))
        assertEquals("UnmarkedEpisode", noSeasonTitleMovieFallback.title)

        // Multi-level wrapper dirs between season folder and video
        val multiWrapper = SmbFilenameParser.parseMediaFile(
            "Breaking Bad/1^ stagione/1080p/ITA/01 - Pilot.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertTrue(multiWrapper.isEpisode)
        assertEquals("Breaking Bad", multiWrapper.title)
        assertEquals(1, multiWrapper.season)
        assertEquals(1, multiWrapper.episode)

        // Show literally named a year must not be skipped as a wrapper dir
        val yearShow = SmbFilenameParser.parseMediaFile(
            "Serie TV/1923/1^ stagione/01 - Pilot.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertTrue(yearShow.isEpisode)
        assertEquals("1923", yearShow.title)
        assertEquals(1, yearShow.season)
        assertEquals(1, yearShow.episode)
        assertEquals("Serie TV/1923", SmbFilenameParser.resolveShowDirRelativePath("Serie TV/1923/1^ stagione"))

        // Redundant year wrapper under a real show title should still resolve to the show title
        val redundantYear = SmbFilenameParser.parseMediaFile(
            "Serie TV/Show (2020)/2020/1^ stagione/01 - Pilot.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertEquals("Show", redundantYear.title)
        assertEquals(2020, redundantYear.year)
        assertEquals(1, redundantYear.season)

        // Season-prefixed folder with NO ancestor extracts the show title
        val seasonPrefixed = SmbFilenameParser.parseMediaFile(
            "Serie TV/1^ stagione - Gomorra/01.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertTrue(seasonPrefixed.isEpisode)
        assertEquals("Gomorra", seasonPrefixed.title)
        assertEquals(1, seasonPrefixed.season)
        assertEquals(1, seasonPrefixed.episode)

        // Season folder with subtitle UNDER an actual show folder keeps the show folder title
        val seasonWithSubtitle = SmbFilenameParser.parseMediaFile(
            "Lost/1^ stagione - Il Risveglio/01.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES
        )
        assertEquals("Lost", seasonWithSubtitle.title)
        assertEquals(1, seasonWithSubtitle.season)

        // Season-prefixed folder with only tags must NOT leak as a show title
        val tagOnlySeason = SmbFilenameParser.parseMediaFile(
            "Serie TV/1^ stagione - 1080p ITA/01.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES,
            libraryName = "Serie TV"
        )
        assertTrue(tagOnlySeason.isEpisode)
        assertEquals("", tagOnlySeason.title)
        assertNull(SmbFilenameParser.extractSeasonPrefixAndShowTitle("1^ stagione - 1080p ITA"))

        // Roman numeral ordinal prefixes
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("I^ stagione"))
        assertEquals(2, SmbFilenameParser.parseSeasonFolderNumber("II^ serie"))
        assertEquals(4, SmbFilenameParser.parseSeasonFolderNumber("IV^ stagione"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("I stagione"))

        // Season-only file inside season-only dir with generic library must never return "1^ serie"
        val bareSeasonFile = SmbFilenameParser.parseMediaFile(
            "Serie TV/1^ serie/1^ serie.mkv",
            com.nuvio.tv.data.mediaserver.ServerMediaKind.MIXED,
            libraryName = "Serie TV"
        )
        assertFalse(SmbFilenameParser.isSeasonOnlyLabel(bareSeasonFile.title))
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
