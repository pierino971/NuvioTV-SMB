package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerSession
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbKodiNfoAndArtworkCompatibilityTest {

    @After
    fun tearDown() {
        LocalMetadataConfigHolder.resetForTest()
    }

    private object NoOpSmbDiscovery : SmbNetworkDiscovery {
        override val isSupported: Boolean = false
        override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = emptyFlow()
    }

    private class FakeSmbTransport(
        private val dirs: MutableMap<String, List<SmbFileEntry>> = linkedMapOf(),
        private val texts: MutableMap<String, String> = linkedMapOf(),
        private val failNfoPredicate: (String) -> Boolean = { false },
    ) : SmbTransport {
        override val isSupported: Boolean = true
        val nfoReads = CopyOnWriteArrayList<String>()

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            SmbConnectionCheck("NAS")

        override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials): List<SmbDiscoveredShare> =
            emptyList()

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): List<SmbFileEntry> = dirs[normalizeSmbRelativePath(relativePath)].orEmpty()

        override suspend fun readTextFile(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            maxBytes: Int,
        ): String? {
            val norm = normalizeSmbRelativePath(relativePath)
            nfoReads += norm
            if (failNfoPredicate(norm)) {
                throw IllegalStateException("Transient SMB read timeout for $norm")
            }
            return texts[norm]
        }

        override fun buildArtworkUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): String = SmbArtworkLink.buildUrl(
            port = 45678,
            connectionId = connectionId,
            relativePath = relativePath,
            sessionToken = "tok-test",
        )

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle = SmbStreamHandle("t-$relativePath", "http://127.0.0.1:45678/smb/t/$fileName")

        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    private fun dirEntry(path: String, name: String = path.substringAfterLast('/')) = SmbFileEntry(
        relativePath = path,
        name = name,
        isDirectory = true,
        sizeBytes = 0L,
        lastModifiedEpochMs = 0L,
    )

    private fun fileEntry(
        path: String,
        size: Long = 500_000_000L,
        mtime: Long = 1_700_000_000_000L,
    ) = SmbFileEntry(
        relativePath = path,
        name = path.substringAfterLast('/'),
        isDirectory = false,
        sizeBytes = size,
        lastModifiedEpochMs = mtime,
    )

    private fun fakeEnricher(
        calls: MutableList<String> = CopyOnWriteArrayList(),
        language: String = "en-US",
        fallbackLanguage: String? = null,
        responses: Map<String, String> = emptyMap(),
    ): SmbMetadataEnricher = SmbMetadataEnricher(
        httpGet = { url ->
            calls += url
            responses.entries.firstOrNull { (needle, _) -> url.contains(needle) }?.value
                ?: """{"results":[]}"""
        },
        apiKeyProvider = { "test-key" },
        languageProvider = { language },
        fallbackLanguageProvider = { fallbackLanguage },
        minRequestIntervalMs = 0L,
    )

    private fun testSession(libraries: List<ServerLibrary>): ServerSession {
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)
        return ServerSession(
            connection = ServerConnection(
                id = "c1",
                providerId = SmbProvider.ID,
                name = "NAS",
                address = "smb://192.168.1.50/Media",
                remoteServerId = "s1",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "k1",
                libraries = libraries,
            ),
            token = creds.encode(),
        )
    }

    @Test
    fun `kodi self-closing TinyXML tags never swallow subsequent tags`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes" ?>
            <movie>
                <plot />
                <outline>Recovered outline after self-closing plot.</outline>
                <title>La Vita è Bella</title>
                <originaltitle>La vita è bella</originaltitle>
                <year>1997</year>
                <set />
                <actor />
                <director />
                <director>Roberto Benigni</director>
                <fileinfo />
                <uniqueid type="tmdb" />
                <uniqueid type="imdb" default="true">tt0118799</uniqueid>
                <uniqueid type="tmdb">637</uniqueid>
                <thumb aspect="poster" />
                <fanart />
                <thumb aspect="poster" preview="https://image.tmdb.org/t/p/w500/lv.jpg">https://image.tmdb.org/t/p/original/lv.jpg</thumb>
                <fanart>
                    <thumb>https://image.tmdb.org/t/p/original/lv-bg.jpg</thumb>
                </fanart>
                <actor>
                    <name>Roberto Benigni</name>
                    <role>Guido Orefice</role>
                </actor>
            </movie>
        """.trimIndent()

        val parsed = SmbNfoParser.parse(xml)
        assertEquals(NfoKind.MOVIE, parsed.kind)
        assertEquals("La Vita è Bella", parsed.title)
        assertEquals("Recovered outline after self-closing plot.", parsed.overview)
        assertEquals(listOf("Roberto Benigni"), parsed.directors)
        assertEquals(637L, parsed.externalIds.tmdb)
        assertEquals("tt0118799", parsed.externalIds.imdb)
        assertEquals("https://image.tmdb.org/t/p/w500/lv.jpg", parsed.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w1280/lv-bg.jpg", parsed.backdropUrl)
        assertEquals(listOf("Roberto Benigni"), parsed.cast.map { it.name })
        assertTrue(parsed.hasRichMetadata)
    }

    @Test
    fun `kodi art block parses HTTP, local paths, percent-encoded image URIs, ignores season subblocks and virtual URIs`() {
        val xml = """
            <tvshow>
                <title>Gomorra</title>
                <plot>Serie ambientata a Napoli.</plot>
                <art>
                    <season1>
                        <poster>https://art.example/season1-only.jpg</poster>
                    </season1>
                    <poster>image://smb%3a%2f%2f192.168.1.50%2fSerie%2fGomorra%2fcustom-locandina.jpg/</poster>
                    <fanart>image://https%3a%2f%2fimage.tmdb.org%2ft%2fp%2foriginal%2fgomorra-bg.jpg/</fanart>
                    <clearlogo>/mnt/nas/Serie/Gomorra/gomorra-clearlogo.png</clearlogo>
                    <thumb>image://video@smb%3a%2f%2f192.168.1.50%2fep1.mkv/</thumb>
                </art>
            </tvshow>
        """.trimIndent()

        val parsed = SmbNfoParser.parse(xml)
        assertEquals(NfoKind.TVSHOW, parsed.kind)
        assertNull("Season1 subblock must NOT hijack show HTTP poster", parsed.posterUrl)
        assertEquals("custom-locandina.jpg", parsed.localPosterFile)
        assertEquals("https://image.tmdb.org/t/p/w1280/gomorra-bg.jpg", parsed.backdropUrl)
        assertEquals("gomorra-clearlogo.png", parsed.localLogoFile)
    }

    @Test
    fun `kodi tvshow nfo accepts season -1 primary poster, rejects season 1, strips set thumb, joins fanart base url, drops dead legacy urls`() {
        val tvShowXml = """
            <tvshow>
                <title>Breaking Bad</title>
                <plot>Chemistry teacher turns cook.</plot>
                <thumb aspect="poster" type="season" season="1">https://art.example/s1.jpg</thumb>
                <thumb aspect="poster" type="season" season="-1">https://image.tmdb.org/t/p/original/bb-main.jpg</thumb>
                <fanart url="https://image.tmdb.org/t/p/original">
                    <thumb>/bb-backdrop.jpg</thumb>
                </fanart>
                <episodeguide>{"tmdb":"1396","tvdb":"81189"}</episodeguide>
            </tvshow>
        """.trimIndent()

        val tvParsed = SmbNfoParser.parse(tvShowXml)
        assertEquals("https://image.tmdb.org/t/p/w500/bb-main.jpg", tvParsed.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w1280/bb-backdrop.jpg", tvParsed.backdropUrl)
        assertEquals(1396L, tvParsed.externalIds.tmdb)
        assertEquals(81189L, tvParsed.externalIds.tvdb)

        val movieXml = """
            <movie>
                <title>Il Padrino</title>
                <plot>La famiglia Corleone.</plot>
                <id>238</id>
                <set>
                    <name>Il Padrino - Collezione</name>
                    <thumb>https://art.example/collection-must-not-win.jpg</thumb>
                </set>
                <thumb aspect="poster">http://cf2.imgobject.com/t/p/original/dead-legacy.jpg</thumb>
                <thumb aspect="keyart">https://art.example/real-keyart.jpg</thumb>
            </movie>
        """.trimIndent()

        val movieParsed = SmbNfoParser.parse(movieXml)
        assertEquals(238L, movieParsed.externalIds.tmdb)
        assertEquals("https://art.example/real-keyart.jpg", movieParsed.posterUrl)

        val deadOnlyXml = """
            <tvshow>
                <title>Legacy Show</title>
                <id>121361</id>
                <thumb aspect="poster">http://thetvdb.com/banners/posters/121361-1.jpg</thumb>
            </tvshow>
        """.trimIndent()
        val deadParsed = SmbNfoParser.parse(deadOnlyXml)
        assertEquals(121361L, deadParsed.externalIds.tvdb)
        assertNull("Dead legacy thetvdb banner URL must be dropped so TMDB fallback can supply a cover", deadParsed.posterUrl)

        val unknownUniqueIdMovie = SmbNfoParser.parse(
            """<movie><title>T</title><uniqueid type="unknown">27205</uniqueid></movie>"""
        )
        assertEquals(27205L, unknownUniqueIdMovie.externalIds.tmdb)

        val epGuideUrlShow = SmbNfoParser.parse(
            """<tvshow><title>Dark</title><episodeguide><url>https://api.themoviedb.org/3/tv/70523?api_key=abc</url></episodeguide></tvshow>"""
        )
        assertEquals(70523L, epGuideUrlShow.externalIds.tmdb)
    }

    @Test
    fun `decodeSmbTextBytes handles ISO-8859-1 XML declaration, Windows-1252 fallback, and UTF-8 or UTF-16 BOM`() {
        val isoXml = """<?xml version="1.0" encoding="ISO-8859-1"?><movie><title>Città proibita: è così, più lì</title></movie>"""
        val isoBytes = isoXml.toByteArray(Charset.forName("ISO-8859-1"))
        val decodedIso = decodeSmbTextBytes(isoBytes)
        assertTrue(decodedIso.contains("Città proibita: è così, più lì"))
        assertFalse(decodedIso.contains('\uFFFD'))

        val win1252Raw = "<movie><title>Però l\u2019amore è già qui</title></movie>"
            .toByteArray(Charset.forName("windows-1252"))
        val decodedWin = decodeSmbTextBytes(win1252Raw)
        assertTrue(decodedWin.contains("Però"))
        assertTrue(decodedWin.contains("è già qui"))
        assertFalse(decodedWin.contains('\uFFFD'))

        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "<movie><title>Àèéìòù</title></movie>".toByteArray(Charsets.UTF_8)
        assertEquals("<movie><title>Àèéìòù</title></movie>", decodeSmbTextBytes(utf8Bom))

        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "<movie><title>Élite</title></movie>".toByteArray(Charsets.UTF_16LE)
        assertEquals("<movie><title>Élite</title></movie>", decodeSmbTextBytes(utf16Le))
    }

    @Test
    fun `normalizeSmbRelativePath and SmbArtworkLink preserve spaces inside segments while rejecting traversal`() {
        assertEquals("Serie/ 1' stagione / Ep 01 .mkv", normalizeSmbRelativePath("/Serie/ 1' stagione / Ep 01 .mkv/"))
        assertEquals("", normalizeSmbRelativePath("   "))

        val artUrl1 = SmbArtworkLink.buildUrl(41111, "c1", "Serie/ 1' stagione /poster.jpg", "tok1")
        val parsed1 = SmbArtworkLink.parse(artUrl1)
        assertEquals("c1" to "Serie/ 1' stagione /poster.jpg", parsed1)

        val artUrl1v1 = SmbArtworkLink.withVersion(artUrl1, "100_200")
        val artUrl2v1 = SmbArtworkLink.withVersion(
            SmbArtworkLink.buildUrl(52222, "c1", "Serie/ 1' stagione /poster.jpg", "tok2"),
            "100_200",
        )
        val artUrl2v2 = SmbArtworkLink.withVersion(artUrl2v1.substringBefore("&v="), "100_300")
        assertEquals(SmbArtworkLink.semanticKey(artUrl1v1), SmbArtworkLink.semanticKey(artUrl2v1))
        assertFalse(SmbArtworkLink.semanticKey(artUrl1v1) == SmbArtworkLink.semanticKey(artUrl2v2))

        var threw = false
        try {
            normalizeSmbRelativePath("Serie/ .. /secret.mkv")
        } catch (e: com.nuvio.tv.data.mediaserver.ServerException) {
            threw = true
        }
        assertTrue("Parent traversal with spaces must still throw", threw)
    }

    @Test
    fun `ancestor tvshow nfo discovery handles nested Italian season folders, year-titled shows, 1-dot-01 episodes, and missing-season episodedetails`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Mixed" to listOf(
                    dirEntry("Mixed/Gomorra"),
                    dirEntry("Mixed/1992"),
                    dirEntry("Mixed/Miniserie Show"),
                    dirEntry("Mixed/DotEpShow"),
                ),
                "Mixed/Gomorra" to listOf(
                    fileEntry("Mixed/Gomorra/tvshow.nfo", size = 500L),
                    fileEntry("Mixed/Gomorra/tvshow-poster.jpg", size = 10_000L),
                    dirEntry("Mixed/Gomorra/Gomorra serie"),
                ),
                "Mixed/Gomorra/Gomorra serie" to listOf(
                    dirEntry("Mixed/Gomorra/Gomorra serie/1' stagione"),
                ),
                "Mixed/Gomorra/Gomorra serie/1' stagione" to listOf(
                    fileEntry("Mixed/Gomorra/Gomorra serie/1' stagione/Episodio 01.mkv"),
                    fileEntry("Mixed/Gomorra/Gomorra serie/1' stagione/Puntata 02.mkv"),
                ),
                "Mixed/1992" to listOf(
                    fileEntry("Mixed/1992/tvshow.nfo", size = 400L),
                    fileEntry("Mixed/1992/season01-poster.jpg", size = 12_000L),
                    fileEntry("Mixed/1992/1992 01.mkv"),
                    fileEntry("Mixed/1992/1992_02.mkv"),
                    fileEntry("Mixed/1992/1992.03.mkv"),
                    fileEntry("Mixed/1992/1992 S01.04.mkv"),
                    fileEntry("Mixed/1992/1992 Parte 05.mkv"),
                ),
                "Mixed/Miniserie Show" to listOf(
                    fileEntry("Mixed/Miniserie Show/tvshow.nfo", size = 400L),
                    fileEntry("Mixed/Miniserie Show/locandina.jpg", size = 11_000L),
                    dirEntry("Mixed/Miniserie Show/Stagione Unica"),
                ),
                "Mixed/Miniserie Show/Stagione Unica" to listOf(
                    fileEntry("Mixed/Miniserie Show/Stagione Unica/Opening.mkv"),
                    fileEntry("Mixed/Miniserie Show/Stagione Unica/Opening.nfo", size = 300L),
                ),
                "Mixed/DotEpShow" to listOf(
                    fileEntry("Mixed/DotEpShow/tvshow.nfo", size = 400L),
                    fileEntry("Mixed/DotEpShow/tvshow.tbn", size = 9_000L),
                    dirEntry("Mixed/DotEpShow/01 - Prima Stagione"),
                ),
                "Mixed/DotEpShow/01 - Prima Stagione" to listOf(
                    fileEntry("Mixed/DotEpShow/01 - Prima Stagione/1.01 - Primo.mkv"),
                    fileEntry("Mixed/DotEpShow/01 - Prima Stagione/1.02 - Secondo.mkv"),
                    fileEntry("Mixed/DotEpShow/01 - Prima Stagione/1.03 - Terzo.mkv"),
                ),
            ),
            texts = linkedMapOf(
                "Mixed/Gomorra/tvshow.nfo" to """
                    <tvshow><title>Gomorra</title><year>2014</year><plot>Camorra a Scampia.</plot><uniqueid type="tmdb">61068</uniqueid></tvshow>
                """.trimIndent(),
                "Mixed/1992/tvshow.nfo" to """
                    <tvshow><title>1992</title><year>2015</year><plot>Mani Pulite a Milano.</plot><uniqueid type="tmdb">62605</uniqueid></tvshow>
                """.trimIndent(),
                "Mixed/Miniserie Show/tvshow.nfo" to """
                    <tvshow><title>La Miniserie</title><plot>Breve miniserie.</plot></tvshow>
                """.trimIndent(),
                "Mixed/Miniserie Show/Stagione Unica/Opening.nfo" to """
                    <episodedetails><title>Inizio</title><season>-1</season><episode>1</episode><plot>Primo episodio.</plot></episodedetails>
                """.trimIndent(),
                "Mixed/DotEpShow/tvshow.nfo" to """
                    <tvshow><title>Dot Show</title><plot>Numerazione 1.01.</plot></tvshow>
                """.trimIndent(),
            ),
        )

        val indexer = SmbIndexer(
            transport = transport,
            enricher = fakeEnricher(),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val indexed = indexer.indexLibrary(
            connectionId = "c1",
            location = SmbLocation.parse("smb://192.168.1.50/Media").location,
            credentials = SmbCredentials.fromInputs("", "", "", guest = true),
            library = ServerLibrary("Mixed", "Mixed", ServerMediaKind.MIXED, selected = true),
            previous = null,
        )

        assertTrue("All items under tvshow.nfo must be classified as series, got movies=${indexed.movies.map { it.displayTitle }}", indexed.movies.isEmpty())
        assertEquals(4, indexed.series.size)

        val gomorra = indexed.series.first { it.displayTitle == "Gomorra" }
        assertEquals("Mixed/Gomorra/tvshow-poster.jpg", gomorra.localPosterPath)
        assertEquals(listOf(1 to 1, 1 to 2), gomorra.episodes.map { it.season to it.episode })

        val show1992 = indexed.series.first { it.displayTitle == "1992" }
        assertEquals("season01-poster.jpg should serve as fallback show poster", "Mixed/1992/season01-poster.jpg", show1992.localPosterPath)
        assertEquals(listOf(1 to 1, 1 to 2, 1 to 3, 1 to 4, 1 to 5), show1992.episodes.map { it.season to it.episode })

        val mini = indexed.series.first { it.displayTitle == "La Miniserie" }
        assertEquals("Mixed/Miniserie Show/locandina.jpg", mini.localPosterPath)
        assertEquals(1, mini.episodes.single().season)
        assertEquals(1, mini.episodes.single().episode)
        assertEquals("Inizio", mini.episodes.single().title)

        val dotShow = indexed.series.first { it.displayTitle == "Dot Show" }
        assertEquals("Mixed/DotEpShow/tvshow.tbn", dotShow.localPosterPath)
        assertEquals(listOf(1 to 1, 1 to 2, 1 to 3), dotShow.episodes.map { it.season to it.episode })
    }

    @Test
    fun `explicit movie nfo overrides false-positive episode patterns, preserves Vol and Parte titles, merges non-rich nfo, handles stacked multi-edition extras VIDEO_TS and NFD accents`() = runBlocking {
        val nfdCity = Normalizer.normalize("Città", Normalizer.Form.NFD)
        val nfcCity = Normalizer.normalize("Città", Normalizer.Form.NFC)

        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    dirEntry("Movies/4x4 (2019)"),
                    dirEntry("Movies/Kill Bill Vol. 1 (2003)"),
                    dirEntry("Movies/Il Padrino - Parte II (1974)"),
                    dirEntry("Movies/Apocalypse Now (1979)"),
                    dirEntry("Movies/Titanic (1997)"),
                    dirEntry("Movies/DvdFilm (2001)"),
                    dirEntry("Movies/$nfdCity (2010)"),
                    fileEntry("Movies/FlatMovie.mkv"),
                    fileEntry("Movies/FlatMovie-thumb.jpg", size = 8_000L),
                ),
                "Movies/4x4 (2019)" to listOf(
                    fileEntry("Movies/4x4 (2019)/4x4.mkv"),
                    fileEntry("Movies/4x4 (2019)/movie.nfo", size = 300L),
                    fileEntry("Movies/4x4 (2019)/movie-poster.jpg", size = 10_000L),
                ),
                "Movies/Kill Bill Vol. 1 (2003)" to listOf(
                    fileEntry("Movies/Kill Bill Vol. 1 (2003)/Kill Bill Vol. 1 (2003).mkv"),
                    fileEntry("Movies/Kill Bill Vol. 1 (2003)/Kill Bill Vol. 1 (2003).nfo", size = 80L),
                    fileEntry("Movies/Kill Bill Vol. 1 (2003)/movie.nfo", size = 450L),
                    fileEntry("Movies/Kill Bill Vol. 1 (2003)/copertina.jpg", size = 10_000L),
                ),
                "Movies/Il Padrino - Parte II (1974)" to listOf(
                    fileEntry("Movies/Il Padrino - Parte II (1974)/Il Padrino - Parte II (1974).mkv"),
                    fileEntry("Movies/Il Padrino - Parte II (1974)/Il Padrino - Parte II-poster.jpg", size = 10_000L),
                ),
                "Movies/Apocalypse Now (1979)" to listOf(
                    fileEntry("Movies/Apocalypse Now (1979)/Apocalypse Now (1979).mkv"),
                    fileEntry("Movies/Apocalypse Now (1979)/Apocalypse Now - Final Cut (1979).mkv"),
                    fileEntry("Movies/Apocalypse Now (1979)/Making Of.mkv"),
                    fileEntry("Movies/Apocalypse Now (1979)/Apocalypse Now (1979).nfo", size = 450L),
                    fileEntry("Movies/Apocalypse Now (1979)/other-notes.nfo", size = 50L),
                    fileEntry("Movies/Apocalypse Now (1979)/custom-art-from-nfo.jpg", size = 10_000L),
                ),
                "Movies/Titanic (1997)" to listOf(
                    fileEntry("Movies/Titanic (1997)/Titanic - CD1.mkv"),
                    fileEntry("Movies/Titanic (1997)/Titanic - CD2.mkv"),
                    fileEntry("Movies/Titanic (1997)/Titanic.nfo", size = 350L),
                    fileEntry("Movies/Titanic (1997)/Titanic-keyart.jpg", size = 10_000L),
                ),
                "Movies/DvdFilm (2001)" to listOf(
                    dirEntry("Movies/DvdFilm (2001)/VIDEO_TS"),
                    fileEntry("Movies/DvdFilm (2001)/movie.nfo", size = 350L),
                    fileEntry("Movies/DvdFilm (2001)/front.jpg", size = 10_000L),
                ),
                "Movies/DvdFilm (2001)/VIDEO_TS" to listOf(
                    fileEntry("Movies/DvdFilm (2001)/VIDEO_TS/VTS_01_1.VOB"),
                ),
                "Movies/$nfdCity (2010)" to listOf(
                    fileEntry("Movies/$nfdCity (2010)/$nfdCity.mkv"),
                    fileEntry("Movies/$nfdCity (2010)/$nfcCity.nfo", size = 350L),
                    fileEntry("Movies/$nfdCity (2010)/$nfcCity-poster.jpg", size = 10_000L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/4x4 (2019)/movie.nfo" to "<movie><title>4x4</title><year>2019</year><plot>Trapped in a 4x4.</plot></movie>",
                // URL-only video NFO carries IMDb ID, while movie.nfo carries rich metadata -> must merge both!
                "Movies/Kill Bill Vol. 1 (2003)/Kill Bill Vol. 1 (2003).nfo" to "https://www.imdb.com/title/tt0266697/",
                "Movies/Kill Bill Vol. 1 (2003)/movie.nfo" to "<movie><title>Kill Bill: Volume 1</title><year>2003</year><plot>La Sposa cerca vendetta.</plot><uniqueid type=\"tmdb\">24</uniqueid></movie>",
                "Movies/Apocalypse Now (1979)/Apocalypse Now (1979).nfo" to """
                    <movie>
                        <title>Apocalypse Now</title>
                        <year>1979</year>
                        <plot>Viaggio sul fiume Nung.</plot>
                        <art><poster>image://smb%3a%2f%2fnas%2fMovies%2fApocalypse%20Now%20(1979)%2fcustom-art-from-nfo.jpg/</poster></art>
                    </movie>
                """.trimIndent(),
                "Movies/Apocalypse Now (1979)/other-notes.nfo" to "random text",
                "Movies/Titanic (1997)/Titanic.nfo" to "<movie><title>Titanic</title><year>1997</year><plot>Il transatlantico.</plot></movie>",
                "Movies/DvdFilm (2001)/movie.nfo" to "<movie><title>DVD Classic</title><year>2001</year><plot>Rip da DVD.</plot></movie>",
                "Movies/$nfdCity (2010)/$nfcCity.nfo" to "<movie><title>La Città</title><year>2010</year><plot>Accenti NFC/NFD.</plot></movie>",
            ),
        )

        val indexer = SmbIndexer(
            transport = transport,
            enricher = fakeEnricher(),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val indexed = indexer.indexLibrary(
            connectionId = "c1",
            location = SmbLocation.parse("smb://192.168.1.50/Media").location,
            credentials = SmbCredentials.fromInputs("", "", "", guest = true),
            library = ServerLibrary("Movies", "Movies", ServerMediaKind.MIXED, selected = true),
            previous = null,
        )

        assertTrue("No movie should be misclassified as a series: ${indexed.series.map { it.displayTitle }}", indexed.series.isEmpty())

        val fourByFour = indexed.movies.first { it.displayTitle == "4x4" }
        assertEquals("Movies/4x4 (2019)/movie-poster.jpg", fourByFour.localPosterPath)

        val killBill = indexed.movies.first { it.displayTitle == "Kill Bill: Volume 1" }
        assertEquals("URL-only file NFO must not shadow rich movie.nfo", "La Sposa cerca vendetta.", killBill.metadata.overview)
        assertEquals("tt0266697", killBill.externalIds.imdb)
        assertEquals(24L, killBill.externalIds.tmdb)
        assertEquals("Movies/Kill Bill Vol. 1 (2003)/copertina.jpg", killBill.localPosterPath)

        val padrino = indexed.movies.first { it.displayTitle == "Il Padrino - Parte II" }
        assertEquals("Movies/Il Padrino - Parte II (1974)/Il Padrino - Parte II-poster.jpg", padrino.localPosterPath)

        val apocalypse = indexed.movies.first { it.displayTitle == "Apocalypse Now" }
        assertEquals("Sibling Making Of extra must be excluded while keeping both main cuts", 2, apocalypse.files.size)
        assertEquals("Movies/Apocalypse Now (1979)/custom-art-from-nfo.jpg", apocalypse.localPosterPath)
        assertTrue("Making Of must not appear as a separate movie", indexed.movies.none { it.displayTitle.contains("Making Of", ignoreCase = true) })

        val titanic = indexed.movies.first { it.displayTitle == "Titanic" }
        assertEquals(2, titanic.files.size)
        assertEquals("Movies/Titanic (1997)/Titanic-keyart.jpg", titanic.localPosterPath)

        val dvd = indexed.movies.first { it.displayTitle == "DVD Classic" }
        assertEquals("Movies/DvdFilm (2001)/front.jpg", dvd.localPosterPath)

        val citta = indexed.movies.first { it.displayTitle == "La Città" }
        assertEquals("Movies/$nfdCity (2010)/$nfcCity-poster.jpg", citta.localPosterPath)

        val flat = indexed.movies.first { it.displayTitle == "FlatMovie" }
        assertEquals("Movies/FlatMovie-thumb.jpg", flat.localPosterPath)
    }

    @Test
    fun `transient NFO read failure is not frozen in fingerprints and recovers cleanly on next scan`() = runBlocking {
        val failNfo = AtomicBoolean(true)
        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(dirEntry("Movies/Matrix (1999)")),
                "Movies/Matrix (1999)" to listOf(
                    fileEntry("Movies/Matrix (1999)/Matrix.1999.mkv", size = 1000L, mtime = 10L),
                    fileEntry("Movies/Matrix (1999)/movie.nfo", size = 400L, mtime = 20L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/Matrix (1999)/movie.nfo" to """
                    <movie><title>Matrix Locale</title><year>1999</year><plot>Trama recuperata dopo errore SMB.</plot></movie>
                """.trimIndent(),
            ),
            failNfoPredicate = { failNfo.get() },
        )
        val indexer = SmbIndexer(
            transport = transport,
            enricher = fakeEnricher(),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val loc = SmbLocation.parse("smb://192.168.1.50/Media").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)

        // Scan 1: movie.nfo transiently fails -> must NOT record movie.nfo in fileFingerprints
        val scan1 = indexer.indexLibrary("c1", loc, creds, lib, previous = null)
        assertNull(scan1.fileFingerprints["Movies/Matrix (1999)/movie.nfo"])
        assertNull(scan1.movies.single().metadata.overview)

        // Scan 2: movie.nfo succeeds -> fast-path must NOT swallow it; metadata must populate!
        failNfo.set(false)
        val scan2 = indexer.indexLibrary("c1", loc, creds, lib, previous = scan1)
        assertNotNull(scan2.fileFingerprints["Movies/Matrix (1999)/movie.nfo"])
        assertEquals("Matrix Locale", scan2.movies.single().displayTitle)
        assertEquals("Trama recuperata dopo errore SMB.", scan2.movies.single().metadata.overview)
    }

    @Test
    fun `schema upgrade re-reads old fullCached NFOs, clears dead legacy URLs and negative cache, and enriches Italian titles via originalTitle and localized fallback`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    dirEntry("Movies/Il Padrino (1972)"),
                    dirEntry("Movies/Nuovo Cinema Paradiso (1988)"),
                ),
                "Movies/Il Padrino (1972)" to listOf(
                    fileEntry("Movies/Il Padrino (1972)/Il Padrino (1972).mkv", size = 1000L, mtime = 10L),
                    fileEntry("Movies/Il Padrino (1972)/movie.nfo", size = 500L, mtime = 20L),
                ),
                "Movies/Nuovo Cinema Paradiso (1988)" to listOf(
                    fileEntry("Movies/Nuovo Cinema Paradiso (1988)/Nuovo Cinema Paradiso (1988).mkv", size = 1000L, mtime = 10L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/Il Padrino (1972)/movie.nfo" to """
                    <movie>
                        <title>Il Padrino</title>
                        <originaltitle>The Godfather</originaltitle>
                        <year>1972</year>
                        <plot>Don Vito Corleone.</plot>
                        <thumb aspect="poster">http://cf2.imgobject.com/t/p/original/dead.jpg</thumb>
                    </movie>
                """.trimIndent(),
            ),
        )
        val calls = CopyOnWriteArrayList<String>()
        val enricher = fakeEnricher(
            calls = calls,
            language = "en-US",
            fallbackLanguage = "it-IT",
            responses = mapOf(
                "query=Il%20Padrino&language=en-US" to """
                    {"results":[{"id":238,"title":"The Godfather","original_title":"The Godfather","release_date":"1972-03-14","popularity":120.0,"vote_count":19000}]}
                """.trimIndent(),
                "movie/238?" to """
                    {"id":238,"title":"The Godfather","overview":"TMDB overview","release_date":"1972-03-14","poster_path":"/godfather.jpg","genres":[{"name":"Crime"}]}
                """.trimIndent(),
                "query=Nuovo%20Cinema%20Paradiso&language=en-US" to """
                    {"results":[{"id":11216,"title":"Cinema Paradiso","original_title":"Nuovo Cinema Paradiso","release_date":"1988-11-17","popularity":60.0,"vote_count":4200}]}
                """.trimIndent(),
                "movie/11216?" to """
                    {"id":11216,"title":"Cinema Paradiso","overview":"A filmmaker recalls his childhood.","release_date":"1988-11-17","poster_path":"/paradiso.jpg","genres":[{"name":"Drama"}]}
                """.trimIndent(),
            ),
        )

        val now = 2_000_000_000L
        val oldBeta9Lib = SmbIndexedLibrary(
            libraryId = "Movies",
            name = "Movies",
            kind = ServerMediaKind.MOVIE,
            metadataSchemaVersion = 1, // older schema -> triggers upgrade re-read & negative cache clear
            metadataPolicyKey = LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST).policyKey(),
            fileFingerprints = mapOf(
                "Movies/Il Padrino (1972)/Il Padrino (1972).mkv" to SmbFileFingerprint(1000L, 10L),
                "Movies/Il Padrino (1972)/movie.nfo" to SmbFileFingerprint(500L, 20L),
                "Movies/Nuovo Cinema Paradiso (1988)/Nuovo Cinema Paradiso (1988).mkv" to SmbFileFingerprint(1000L, 10L),
            ),
            nfoCache = mapOf(
                "Movies/Il Padrino (1972)/movie.nfo" to ParsedNfoMetadata(
                    kind = NfoKind.MOVIE,
                    title = "Il Padrino",
                    posterUrl = "http://cf2.imgobject.com/t/p/original/dead.jpg",
                    hasRichMetadata = true,
                    fullCached = true,
                )
            ),
            movies = listOf(
                SmbIndexedMovie(
                    id = SmbIndexer.stableItemId("m", "Movies", "il padrino|1972"),
                    libraryId = "Movies",
                    parsedTitle = "Il Padrino",
                    parsedYear = 1972,
                    metadata = SmbRichMetadata(
                        title = "Il Padrino",
                        posterUrl = "http://cf2.imgobject.com/t/p/original/dead.jpg",
                        tmdbEnriched = false,
                        tmdbLastAttemptEpochMs = now - 60_000L, // recent negative cache!
                        hasLocalNfo = true,
                        metadataSource = SmbMetadataSource.LOCAL,
                    ),
                    files = listOf(SmbMediaFile("Movies/Il Padrino (1972)/Il Padrino (1972).mkv", "Il Padrino (1972).mkv", 1000L, 10L, container = "mkv")),
                ),
                SmbIndexedMovie(
                    id = SmbIndexer.stableItemId("m", "Movies", "nuovo cinema paradiso|1988"),
                    libraryId = "Movies",
                    parsedTitle = "Nuovo Cinema Paradiso",
                    parsedYear = 1988,
                    metadata = SmbRichMetadata(
                        tmdbEnriched = false,
                        tmdbLastAttemptEpochMs = now - 60_000L,
                    ),
                    files = listOf(SmbMediaFile("Movies/Nuovo Cinema Paradiso (1988)/Nuovo Cinema Paradiso (1988).mkv", "Nuovo Cinema Paradiso (1988).mkv", 1000L, 10L, container = "mkv")),
                ),
            ),
        )

        val indexer = SmbIndexer(
            transport = transport,
            enricher = enricher,
            nowMs = { now },
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )
        val upgraded = indexer.indexLibrary(
            connectionId = "c1",
            location = SmbLocation.parse("smb://192.168.1.50/Media").location,
            credentials = SmbCredentials.fromInputs("", "", "", guest = true),
            library = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
            previous = oldBeta9Lib,
            retryNegativeCache = false,
        )

        assertEquals(SMB_METADATA_SCHEMA_VERSION, upgraded.metadataSchemaVersion)
        assertTrue("Schema upgrade must re-read movie.nfo even if fullCached == true", transport.nfoReads.contains("Movies/Il Padrino (1972)/movie.nfo"))

        val padrino = upgraded.movies.first { it.displayTitle == "Il Padrino" }
        assertEquals(238L, padrino.externalIds.tmdb)
        assertEquals("Don Vito Corleone.", padrino.metadata.overview)
        assertTrue("Dead cf2.imgobject URL must be replaced by TMDB poster", padrino.metadata.posterUrl!!.contains("godfather.jpg"))

        val paradiso = upgraded.movies.first { it.externalIds.tmdb == 11216L }
        assertTrue(paradiso.metadata.posterUrl!!.contains("paradiso.jpg"))
    }

    @Test
    fun `enricher localized Italian search retries secondary locale and accepts year-verified rank-1 match while rejecting wrong-year mismatch`() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val enricher = fakeEnricher(
            calls = calls,
            language = "en-US",
            fallbackLanguage = "it-IT",
            responses = mapOf(
                // en-US returns only English title without original_title matching Italian query
                "query=La%20Vita%20e%20Bella&language=en-US" to """
                    {"results":[{"id":637,"title":"Life Is Beautiful","original_title":"Life Is Beautiful","release_date":"1997-12-20","popularity":70.0,"vote_count":13000}]}
                """.trimIndent(),
                // it-IT retry returns Italian localized title -> exact match!
                "query=La%20Vita%20e%20Bella&language=it-IT" to """
                    {"results":[{"id":637,"title":"La vita è bella","original_title":"La vita è bella","release_date":"1997-12-20","popularity":70.0,"vote_count":13000}]}
                """.trimIndent(),
                "movie/637?" to """
                    {"id":637,"title":"Life Is Beautiful","overview":"Plot","release_date":"1997-12-20","poster_path":"/lv.jpg"}
                """.trimIndent(),
                // Rank-1 localized match with year verification when secondary locale returns empty
                "query=Mamma%20ho%20perso%20l%27aereo&language=en-US" to """
                    {"results":[{"id":771,"title":"Home Alone","original_title":"Home Alone","release_date":"1990-11-16","popularity":90.0,"vote_count":11000}]}
                """.trimIndent(),
                "query=Mamma%20ho%20perso%20l%27aereo&language=it-IT" to """
                    {"results":[]}
                """.trimIndent(),
                "movie/771?" to """
                    {"id":771,"title":"Home Alone","overview":"Kevin defends his home.","release_date":"1990-11-16","poster_path":"/homealone.jpg"}
                """.trimIndent(),
                // Wrong year mismatch must still be rejected
                "query=Titolo%20Inesistente&language=en-US" to """
                    {"results":[{"id":999,"title":"Unrelated Film","original_title":"Unrelated Film","release_date":"2022-01-01","popularity":5.0,"vote_count":10}]}
                """.trimIndent(),
            ),
        )

        val vita = enricher.enrichMovieAttempt(
            title = "La Vita e Bella",
            year = 1997,
            existingIds = SmbExternalIds(),
            existingMetadata = SmbRichMetadata(),
        )
        assertTrue(vita is SmbEnrichAttempt.Enriched)
        assertEquals(637L, (vita as SmbEnrichAttempt.Enriched).result.externalIds.tmdb)
        assertTrue("Expected secondary locale retry (it-IT), calls=$calls", calls.any { it.contains("language=it-IT") })

        val homeAlone = enricher.enrichMovieAttempt(
            title = "Mamma ho perso l'aereo",
            year = 1990,
            existingIds = SmbExternalIds(),
            existingMetadata = SmbRichMetadata(),
        )
        assertTrue(homeAlone is SmbEnrichAttempt.Enriched)
        assertEquals(771L, (homeAlone as SmbEnrichAttempt.Enriched).result.externalIds.tmdb)

        val wrongYear = enricher.enrichMovieAttempt(
            title = "Titolo Inesistente",
            year = 1985,
            existingIds = SmbExternalIds(),
            existingMetadata = SmbRichMetadata(),
        )
        assertEquals(SmbEnrichAttempt.NotFound, wrongYear)
    }

    @Test
    fun `negativeCacheEpoch bump resets stale negative cache during SmbProvider index load`() = runBlocking {
        val staleIndex = SmbConnectionIndex(
            version = SMB_INDEX_VERSION,
            indexedAtEpochMs = 1000L,
            negativeCacheEpoch = 1, // older than SMB_NEGATIVE_CACHE_EPOCH (2)
            libraries = mapOf(
                "Movies" to SmbIndexedLibrary(
                    libraryId = "Movies",
                    name = "Movies",
                    kind = ServerMediaKind.MOVIE,
                    movies = listOf(
                        SmbIndexedMovie(
                            id = "m1",
                            libraryId = "Movies",
                            parsedTitle = "Test",
                            metadata = SmbRichMetadata(tmdbEnriched = false, tmdbLastAttemptEpochMs = 999_999L),
                        )
                    ),
                )
            ),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        var stored: String? = json.encodeToString(SmbConnectionIndex.serializer(), staleIndex)
        val provider = SmbProvider(
            transportProvider = { FakeSmbTransport() },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeEnricher(),
            indexStorageRead = { stored },
            indexStorageWrite = { _, raw -> stored = raw },
            indexStorageClear = { stored = null },
        )
        val loaded = provider.cachedIndexOrLoad("c1")!!
        assertEquals(SMB_NEGATIVE_CACHE_EPOCH, loaded.negativeCacheEpoch)
        assertNull(
            "Negative cache timestamp must be cleared when negativeCacheEpoch upgrades",
            loaded.libraries["Movies"]!!.movies.single().metadata.tmdbLastAttemptEpochMs,
        )
    }

    @Test
    fun `kodi double-encoded SMB image URIs, classic TVDB episodeguide URLs, empty tags, w300 backdrop guard, and untyped id with imdbid`() = runBlocking {
        // 1. Double-encoded Kodi SMB image:// URI (accented Italian filename + spaces), raw smb://%20 URI,
        //    empty tag preceding populated tag, <art><season number="1">, truncated <actor>, w300 backdrop guard,
        //    and untyped scraper <id> alongside authoritative <imdbid>.
        val movieXml = """
            <movie>
                <title></title>
                <title>La vita è bella</title>
                <plot></plot>
                <plot>Trama reale dopo tag vuoto.</plot>
                <id>999999</id>
                <imdbid>tt0118799</imdbid>
                <fanart>
                    <thumb preview="https://image.tmdb.org/t/p/w300/bg.jpg">https://image.tmdb.org/t/p/original/bg.jpg</thumb>
                </fanart>
                <art>
                    <season number="1"><poster>https://art.example/must-not-win.jpg</poster></season>
                    <poster>image://smb%3a%2f%2f192.168.1.50%2fFilm%2fLa%2520vita%2520%25c3%25a8%2520bella%2fLa%2520vita%2520%25c3%25a8%2520bella-poster.jpg/</poster>
                    <clearlogo>smb://192.168.1.50/Film/La%20vita%20%c3%a8%20bella/Once..Upon..logo.png</clearlogo>
                </art>
                <actor>
                    <name>Truncated Actor</name>
                    <thumb>https://image.tmdb.org/t/p/original/actor-headshot.jpg</thumb>
        """.trimIndent()

        val parsedMovie = SmbNfoParser.parse(movieXml)
        assertEquals("La vita è bella", parsedMovie.title)
        assertEquals("Trama reale dopo tag vuoto.", parsedMovie.overview)
        assertEquals("tt0118799", parsedMovie.externalIds.imdb)
        assertNull("Untyped legacy <id> must NOT override authoritative <imdbid>", parsedMovie.externalIds.tmdb)
        assertNull("Truncated unclosed actor thumb and season subblock must NOT hijack posterUrl", parsedMovie.posterUrl)
        assertEquals("La vita è bella-poster.jpg", parsedMovie.localPosterFile)
        assertEquals("Once..Upon..logo.png", parsedMovie.localLogoFile)
        assertEquals(
            "Blurry w300 preview must NOT downgrade TMDB w1280 backdrop",
            "https://image.tmdb.org/t/p/w1280/bg.jpg",
            parsedMovie.backdropUrl,
        )

        // 2. Classic Kodi TVDB v1/v2 API URL and v3/v4 login JSON inside <episodeguide>, plus HTML-escaped JSON.
        val tvdbApiGuide = SmbNfoParser.parse(
            """
            <tvshow>
                <title>Lost</title>
                <episodeguide><url cache="73739.xml">http://www.thetvdb.com/api/1D62F2F90030C444/series/73739/all/it.zip</url></episodeguide>
            </tvshow>
            """.trimIndent()
        )
        assertEquals(73739L, tvdbApiGuide.externalIds.tvdb)

        val tvdbLoginGuide = SmbNfoParser.parse(
            """
            <tvshow>
                <title>Breaking Bad</title>
                <episodeguide><url post="yes" cache="auth.json">https://api.thetvdb.com/login?{&quot;apikey&quot;:&quot;439DFEBA&quot;,&quot;id&quot;:81189}|Content-Type=application/json</url></episodeguide>
            </tvshow>
            """.trimIndent()
        )
        assertEquals(81189L, tvdbLoginGuide.externalIds.tvdb)

        val escapedJsonGuide = SmbNfoParser.parse(
            """<tvshow><title>Dark</title><episodeguide>{&quot;tmdb&quot;:&quot;70523&quot;}</episodeguide></tvshow>"""
        )
        assertEquals(70523L, escapedJsonGuide.externalIds.tmdb)

        // 3. End-to-end SMB indexing resolves the decoded double-encoded local artwork filename!
        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Film" to listOf(dirEntry("Film/La vita è bella (1997)")),
                "Film/La vita è bella (1997)" to listOf(
                    fileEntry("Film/La vita è bella (1997)/movie.mkv"),
                    fileEntry("Film/La vita è bella (1997)/movie.nfo", size = 600L),
                    fileEntry("Film/La vita è bella (1997)/La vita è bella-poster.jpg", size = 12_000L),
                ),
            ),
            texts = linkedMapOf("Film/La vita è bella (1997)/movie.nfo" to movieXml),
        )
        val indexer = SmbIndexer(
            transport = transport,
            enricher = fakeEnricher(),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val indexed = indexer.indexLibrary(
            connectionId = "c1",
            location = SmbLocation.parse("smb://192.168.1.50/Media").location,
            credentials = SmbCredentials.fromInputs("", "", "", guest = true),
            library = ServerLibrary("Film", "Film", ServerMediaKind.MOVIE, selected = true),
            previous = null,
        )
        assertEquals(
            "Film/La vita è bella (1997)/La vita è bella-poster.jpg",
            indexed.movies.single().localPosterPath,
        )
    }

    @Test
    fun `single-movie Part 2 folders keep title intact, distinct Part NFOs stay separate, real Interview movies are never dropped as extras, and 10x10 without NFO stays a movie`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Mixed" to listOf(
                    dirEntry("Mixed/The Godfather Part 2 (1974)"),
                    dirEntry("Mixed/Harry Potter e i Doni della Morte - Parte 2 (2011)"),
                    dirEntry("Mixed/Dune Collection"),
                    dirEntry("Mixed/StackedMovie (1999)"),
                    dirEntry("Mixed/Fellini"),
                    dirEntry("Mixed/The Interview (2014)"),
                    dirEntry("Mixed/10x10 (2018)"),
                    fileEntry("Mixed/10x10.2018.1080p.mkv"),
                ),
                "Mixed/The Godfather Part 2 (1974)" to listOf(
                    fileEntry("Mixed/The Godfather Part 2 (1974)/The Godfather Part 2 (1974).mkv"),
                ),
                "Mixed/Harry Potter e i Doni della Morte - Parte 2 (2011)" to listOf(
                    fileEntry("Mixed/Harry Potter e i Doni della Morte - Parte 2 (2011)/Harry Potter e i Doni della Morte - Parte 2 (2011).mkv"),
                ),
                // Two distinct sequels in one folder with their own NFOs -> MUST remain 2 separate movies!
                "Mixed/Dune Collection" to listOf(
                    fileEntry("Mixed/Dune Collection/Dune - Part 1.mkv"),
                    fileEntry("Mixed/Dune Collection/Dune - Part 1.nfo", size = 300L),
                    fileEntry("Mixed/Dune Collection/Dune - Part 2.mkv"),
                    fileEntry("Mixed/Dune Collection/Dune - Part 2.nfo", size = 300L),
                    fileEntry("Mixed/Dune Collection/folder.jpg", size = 10_000L),
                ),
                // True 2-part stacked movie -> MUST collapse to single movie "StackedMovie"!
                "Mixed/StackedMovie (1999)" to listOf(
                    fileEntry("Mixed/StackedMovie (1999)/StackedMovie - Parte 1.mkv"),
                    fileEntry("Mixed/StackedMovie (1999)/StackedMovie - Parte 2.mkv"),
                    fileEntry("Mixed/StackedMovie (1999)/poster.jpg", size = 10_000L),
                ),
                // Two real movies in one folder where one is literally titled "Intervista (1987)" -> MUST keep BOTH!
                "Mixed/Fellini" to listOf(
                    fileEntry("Mixed/Fellini/La Dolce Vita (1960).mkv"),
                    fileEntry("Mixed/Fellini/Intervista (1987).mkv"),
                ),
                // Movie literally titled "The Interview (2014)" alongside a Making Of clip -> keep main, skip extra!
                "Mixed/The Interview (2014)" to listOf(
                    fileEntry("Mixed/The Interview (2014)/The Interview (2014).mkv"),
                    fileEntry("Mixed/The Interview (2014)/Making Of.mkv"),
                    fileEntry("Mixed/The Interview (2014)/poster.jpg", size = 10_000L),
                ),
                "Mixed/10x10 (2018)" to listOf(
                    fileEntry("Mixed/10x10 (2018)/10x10.mkv"),
                ),
            ),
            texts = linkedMapOf(
                "Mixed/Dune Collection/Dune - Part 1.nfo" to "<movie><title>Dune: Part One</title><year>2021</year><uniqueid type=\"tmdb\">438631</uniqueid></movie>",
                "Mixed/Dune Collection/Dune - Part 2.nfo" to "<movie><title>Dune: Part Two</title><year>2024</year><uniqueid type=\"tmdb\">693134</uniqueid></movie>",
            ),
        )

        val indexer = SmbIndexer(
            transport = transport,
            enricher = fakeEnricher(),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val indexed = indexer.indexLibrary(
            connectionId = "c1",
            location = SmbLocation.parse("smb://192.168.1.50/Media").location,
            credentials = SmbCredentials.fromInputs("", "", "", guest = true),
            library = ServerLibrary("Mixed", "Mixed", ServerMediaKind.MIXED, selected = true),
            previous = null,
        )

        assertTrue("10x10 must NOT be misclassified as a series: ${indexed.series.map { it.displayTitle }}", indexed.series.isEmpty())
        val titles = indexed.movies.map { it.displayTitle }
        assertTrue("Single-file Part 2 movie must NOT lose 'Part 2': $titles", "The Godfather Part 2" in titles)
        assertTrue("Single-file Parte 2 movie must NOT lose '- Parte 2': $titles", "Harry Potter e i Doni della Morte - Parte 2" in titles)
        assertTrue("Dune Part One must stay separate: $titles", "Dune: Part One" in titles)
        assertTrue("Dune Part Two must stay separate: $titles", "Dune: Part Two" in titles)
        assertNull(
            "Non-dedicated collection folder.jpg must NOT leak onto separate Dune movies",
            indexed.movies.first { it.displayTitle == "Dune: Part One" }.localPosterPath,
        )
        val stacked = indexed.movies.first { it.displayTitle == "StackedMovie" }
        assertEquals(2, stacked.files.size)
        assertEquals("Mixed/StackedMovie (1999)/poster.jpg", stacked.localPosterPath)

        assertTrue("La Dolce Vita must be kept: $titles", "La Dolce Vita" in titles)
        assertTrue("Real movie Intervista (1987) must NOT be dropped as an extra: $titles", "Intervista" in titles)

        val theInterview = indexed.movies.first { it.displayTitle == "The Interview" }
        assertEquals(1, theInterview.files.size)
        assertEquals("Mixed/The Interview (2014)/poster.jpg", theInterview.localPosterPath)
        assertTrue("Making Of must be excluded: $titles", titles.none { it.contains("Making Of", ignoreCase = true) })

        val tenByTen = indexed.movies.first { it.displayTitle == "10x10" }
        assertEquals(2018, tenByTen.displayYear)
        assertEquals(2, tenByTen.files.size)
    }

    @Test
    fun `per-episode Italian subfolders inherit season and show, Season 1 beats Specials as fallback poster, and banner never overrides NFO portrait poster`() = runBlocking {
        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Shows" to listOf(
                    dirEntry("Shows/Gomorra"),
                    dirEntry("Shows/ShowWithBanner"),
                ),
                "Shows/Gomorra" to listOf(
                    dirEntry("Shows/Gomorra/00 - Speciali"),
                    dirEntry("Shows/Gomorra/01 - Prima Stagione"),
                ),
                "Shows/Gomorra/00 - Speciali" to listOf(
                    fileEntry("Shows/Gomorra/00 - Speciali/poster.jpg", size = 10_000L),
                    fileEntry("Shows/Gomorra/00 - Speciali/01 - Speciale.mkv"),
                ),
                "Shows/Gomorra/01 - Prima Stagione" to listOf(
                    fileEntry("Shows/Gomorra/01 - Prima Stagione/poster.jpg", size = 10_000L),
                    dirEntry("Shows/Gomorra/01 - Prima Stagione/Episodio 01"),
                ),
                "Shows/Gomorra/01 - Prima Stagione/Episodio 01" to listOf(
                    fileEntry("Shows/Gomorra/01 - Prima Stagione/Episodio 01/Episodio 01.mkv"),
                ),
                "Shows/ShowWithBanner" to listOf(
                    fileEntry("Shows/ShowWithBanner/tvshow.nfo", size = 500L),
                    fileEntry("Shows/ShowWithBanner/banner.jpg", size = 9_000L),
                    dirEntry("Shows/ShowWithBanner/ShowWithBanner.1x01.ITA"),
                ),
                "Shows/ShowWithBanner/ShowWithBanner.1x01.ITA" to listOf(
                    fileEntry("Shows/ShowWithBanner/ShowWithBanner.1x01.ITA/ShowWithBanner.1x01.mkv"),
                ),
            ),
            texts = linkedMapOf(
                "Shows/ShowWithBanner/tvshow.nfo" to """
                    <tvshow>
                        <title>Banner Show</title>
                        <plot>Ha un vero poster verticale nell'NFO.</plot>
                        <thumb aspect="poster">https://image.tmdb.org/t/p/original/real-portrait.jpg</thumb>
                    </tvshow>
                """.trimIndent(),
            ),
        )

        val indexer = SmbIndexer(
            transport = transport,
            enricher = fakeEnricher(),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val indexed = indexer.indexLibrary(
            connectionId = "c1",
            location = SmbLocation.parse("smb://192.168.1.50/Media").location,
            credentials = SmbCredentials.fromInputs("", "", "", guest = true),
            library = ServerLibrary("Shows", "Shows", ServerMediaKind.MIXED, selected = true),
            previous = null,
        )

        assertTrue(indexed.movies.isEmpty())
        val gomorra = indexed.series.first { it.displayTitle == "Gomorra" }
        assertEquals(listOf(0 to 1, 1 to 1), gomorra.episodes.map { it.season to it.episode })
        assertEquals(
            "Season 1 poster must win over 00 - Speciali poster regardless of alphabetical walk order",
            "Shows/Gomorra/01 - Prima Stagione/poster.jpg",
            gomorra.localPosterPath,
        )

        val bannerShow = indexed.series.first { it.displayTitle == "Banner Show" }
        assertEquals(listOf(1 to 1), bannerShow.episodes.map { it.season to it.episode })
        assertNull(
            "Ultra-wide banner.jpg must NOT override a real portrait posterUrl from tvshow.nfo",
            bannerShow.localPosterPath,
        )
        assertEquals("https://image.tmdb.org/t/p/w500/real-portrait.jpg", bannerShow.metadata.posterUrl)
    }

    @Test
    fun `transient NFO failure on rescan preserves previous local metadata and conflicting NFO external ID discards wrong cached TMDB data`() = runBlocking {
        val failMatrixNfo = AtomicBoolean(false)
        val texts = linkedMapOf(
            "Movies/Matrix (1999)/movie.nfo" to """
                <movie><title>Matrix Locale</title><year>1999</year><plot>Trama locale da preservare.</plot></movie>
            """.trimIndent(),
            "Movies/Padrino (1972)/movie.nfo" to """
                <movie><title>Il Padrino</title><year>1972</year><plot>Famiglia Corleone.</plot><uniqueid type="tmdb">238</uniqueid></movie>
            """.trimIndent(),
        )
        val dirs = linkedMapOf(
            "Movies" to listOf(
                dirEntry("Movies/Matrix (1999)"),
                dirEntry("Movies/Padrino (1972)"),
            ),
            "Movies/Matrix (1999)" to listOf(
                fileEntry("Movies/Matrix (1999)/Matrix.1999.mkv", size = 1000L, mtime = 10L),
                fileEntry("Movies/Matrix (1999)/movie.nfo", size = 300L, mtime = 20L),
            ),
            "Movies/Padrino (1972)" to listOf(
                fileEntry("Movies/Padrino (1972)/Padrino.1972.mkv", size = 1000L, mtime = 10L),
                fileEntry("Movies/Padrino (1972)/movie.nfo", size = 350L, mtime = 20L),
            ),
        )
        val transport = FakeSmbTransport(
            dirs = dirs,
            texts = texts,
            failNfoPredicate = { path -> failMatrixNfo.get() && path.endsWith("Matrix (1999)/movie.nfo") },
        )
        val enricher = fakeEnricher(
            responses = mapOf(
                "movie/238?" to """
                    {"id":238,"title":"The Godfather","overview":"TMDB Godfather","release_date":"1972-03-14","poster_path":"/real-godfather.jpg","imdb_id":"tt0068646"}
                """.trimIndent(),
            ),
        )
        val indexer = SmbIndexer(
            transport = transport,
            enricher = enricher,
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val loc = SmbLocation.parse("smb://192.168.1.50/Media").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)

        // Seed previous scan: Matrix succeeded with local NFO; Padrino had a WRONG TMDB match (99999 / wrong poster & imdb)
        val scan1 = indexer.indexLibrary("c1", loc, creds, lib, previous = null)
        val wrongPadrino = scan1.movies.first { it.displayTitle == "Il Padrino" }.copy(
            externalIds = SmbExternalIds(tmdb = 99999L, imdb = "tt9999999"),
            metadata = SmbRichMetadata(
                title = "Wrong Movie",
                posterUrl = "https://image.tmdb.org/t/p/w500/WRONG.jpg",
                tmdbEnriched = true,
                metadataSource = SmbMetadataSource.TMDB,
            ),
        )
        val previousWithWrongPadrino = scan1.copy(
            movies = scan1.movies.map { if (it.displayTitle == "Il Padrino") wrongPadrino else it },
            // Simulate nfoCache eviction for Matrix so scan2 actually tries to read Matrix/movie.nfo over SMB
            nfoCache = emptyMap(),
        )

        // Scan 2: Matrix/movie.nfo hits a transient SMB timeout; Padrino/movie.nfo provides real tmdb=238
        failMatrixNfo.set(true)
        val scan2 = indexer.indexLibrary("c1", loc, creds, lib, previous = previousWithWrongPadrino)

        val matrix = scan2.movies.first { it.displayTitle == "Matrix Locale" }
        assertEquals("Transient NFO timeout must NOT wipe previously parsed local overview", "Trama locale da preservare.", matrix.metadata.overview)
        assertTrue(matrix.metadata.hasLocalNfo)
        assertNull("Failed NFO must remain omitted from fingerprints so next scan retries", scan2.fileFingerprints["Movies/Matrix (1999)/movie.nfo"])

        val padrino = scan2.movies.first { it.displayTitle == "Il Padrino" }
        assertEquals(238L, padrino.externalIds.tmdb)
        assertEquals("Conflicting wrong IMDb ID from old match must be discarded", "tt0068646", padrino.externalIds.imdb)
        assertTrue("Conflicting wrong poster must be replaced by real tmdb=238 poster", padrino.metadata.posterUrl!!.contains("real-godfather.jpg"))
    }

    @Test
    fun `enricher falls back on 404 stale tmdbId and picks year-matching original behind rank-1 sequel`() = runBlocking {
        val enricher = SmbMetadataEnricher(
            httpRawGet = { url ->
                when {
                    url.contains("movie/99999999?") -> SmbHttpResponse(404, """{"status_code":34}""")
                    url.contains("find/tt0068646") -> SmbHttpResponse(200, """{"movie_results":[{"id":238}]}""")
                    url.contains("movie/238?") -> SmbHttpResponse(
                        200,
                        """{"id":238,"title":"The Godfather","overview":"Corleone","release_date":"1972-03-14","poster_path":"/godfather.jpg","imdb_id":"tt0068646"}"""
                    )
                    // Italian release year 2001 vs US release year 2000; year-filtered returns empty, yearless puts sequel at rank 1!
                    url.contains("query=Il%20Gladiatore") && url.contains("year=2001") -> SmbHttpResponse(200, """{"results":[]}""")
                    url.contains("query=Il%20Gladiatore") -> SmbHttpResponse(
                        200,
                        """{"results":[
                            {"id":558449,"title":"Gladiator II","original_title":"Gladiator II","release_date":"2024-11-05","popularity":300.0},
                            {"id":98,"title":"Gladiator","original_title":"Gladiator","release_date":"2000-05-01","popularity":95.0}
                        ]}"""
                    )
                    url.contains("movie/98?") -> SmbHttpResponse(
                        200,
                        """{"id":98,"title":"Gladiator","overview":"Maximus","release_date":"2000-05-01","poster_path":"/gladiator.jpg","imdb_id":"tt0172495"}"""
                    )
                    else -> SmbHttpResponse(200, """{"results":[]}""")
                }
            },
            apiKeyProvider = { "test-key" },
            languageProvider = { "en-US" },
            fallbackLanguageProvider = { null },
            minRequestIntervalMs = 0L,
        )

        val recoveredFrom404 = enricher.enrichMovieAttempt(
            title = "Il Padrino",
            year = 1972,
            existingIds = SmbExternalIds(tmdb = 99999999L, imdb = "tt0068646"),
            existingMetadata = SmbRichMetadata(),
        )
        assertTrue("404 stale tmdbId must fall back to imdbId instead of returning NotFound", recoveredFrom404 is SmbEnrichAttempt.Enriched)
        val recoveredResult = (recoveredFrom404 as SmbEnrichAttempt.Enriched).result
        assertEquals(238L, recoveredResult.externalIds.tmdb)
        assertTrue(recoveredResult.metadata.posterUrl!!.contains("godfather.jpg"))

        val gladiator = enricher.enrichMovieAttempt(
            title = "Il Gladiatore",
            year = 2001,
            existingIds = SmbExternalIds(),
            existingMetadata = SmbRichMetadata(),
        )
        assertTrue("Year-matching original behind rank-1 sequel must still match", gladiator is SmbEnrichAttempt.Enriched)
        assertEquals(98L, (gladiator as SmbEnrichAttempt.Enriched).result.externalIds.tmdb)
    }

    @Test
    fun `kodi combination nfo trailing URL works, truncated actor tmdbid never poisons movie IDs, and unique renamed-file poster is discovered without leaking in multi-movie folders`() = runBlocking {
        val comboXml = """
            <movie>
                <title>Il Padrino</title>
                <plot>La storia della famiglia Corleone.</plot>
                <actor>
                    <name>Marlon Brando</name>
                    <tmdbid>3084</tmdbid>
        """.trimIndent()
        val parsedTruncatedActor = SmbNfoParser.parse(comboXml)
        assertEquals("Il Padrino", parsedTruncatedActor.title)
        assertNull("Unclosed truncated <actor><tmdbid> must NEVER poison movie tmdbId", parsedTruncatedActor.externalIds.tmdb)

        val combinationNfo = """
            <movie>
                <title>Il Padrino</title>
                <year>1972</year>
                <plot>La famiglia Corleone.</plot>
                <thumb aspect="poster">https://image.tmdb.org/t/p/original/combo-poster.jpg</thumb>
            </movie>
            https://www.themoviedb.org/movie/238-the-godfather
        """.trimIndent()
        val parsedCombo = SmbNfoParser.parse(combinationNfo)
        assertEquals(NfoKind.MOVIE, parsedCombo.kind)
        assertEquals(238L, parsedCombo.externalIds.tmdb)
        assertEquals("https://image.tmdb.org/t/p/w500/combo-poster.jpg", parsedCombo.posterUrl)

        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(
                    dirEntry("Movies/Il Padrino (1972) [ITA]"),
                    dirEntry("Movies/MultiPack"),
                    dirEntry("Movies/NfoRemoteOnly (2020)"),
                ),
                // Video/folder renamed after Kodi exported original release artwork
                "Movies/Il Padrino (1972) [ITA]" to listOf(
                    fileEntry("Movies/Il Padrino (1972) [ITA]/film.mkv"),
                    fileEntry("Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay.nfo", size = 400L),
                    fileEntry("Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay-poster.jpg", size = 12_000L),
                    fileEntry("Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay-fanart.jpg", size = 24_000L),
                    fileEntry("Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay-clearlogo.png", size = 8_000L),
                ),
                // Multi-movie folder with two distinct *-poster.jpg files -> must NOT leak onto a third unmatched movie
                "Movies/MultiPack" to listOf(
                    fileEntry("Movies/MultiPack/Alpha (2001).mkv"),
                    fileEntry("Movies/MultiPack/Alpha (2001)-poster.jpg", size = 10_000L),
                    fileEntry("Movies/MultiPack/Beta (2002).mkv"),
                    fileEntry("Movies/MultiPack/OtherOld-poster.jpg", size = 10_000L),
                ),
                // Movie with remote NFO poster URL only (no local image, no TMDB enrichment)
                "Movies/NfoRemoteOnly (2020)" to listOf(
                    fileEntry("Movies/NfoRemoteOnly (2020)/NfoRemoteOnly (2020).mkv"),
                    fileEntry("Movies/NfoRemoteOnly (2020)/movie.nfo", size = 400L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay.nfo" to """
                    <movie><title>Il Padrino</title><year>1972</year><plot>Corleone.</plot></movie>
                """.trimIndent(),
                "Movies/NfoRemoteOnly (2020)/movie.nfo" to combinationNfo,
            ),
        )

        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val session = testSession(listOf(lib))
        val provider = SmbProvider(
            transportProvider = { transport },
            discoveryProvider = { NoOpSmbDiscovery },
            enricher = fakeEnricher(),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY, preferLocalArtwork = true) },
        )

        val page = provider.libraryPage(session, lib, 0, 20)
        assertEquals(4, page.items.size)

        val indexed = provider.cachedIndexOrLoad("c1")!!.libraries["Movies"]!!
        val renamedPadrino = indexed.movies.first { it.files.any { f -> f.fileName == "film.mkv" } }
        assertEquals("Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay-poster.jpg", renamedPadrino.localPosterPath)
        assertEquals("Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay-fanart.jpg", renamedPadrino.localBackdropPath)
        assertEquals("Movies/Il Padrino (1972) [ITA]/The.Godfather.1972.BluRay-clearlogo.png", renamedPadrino.localLogoPath)

        val beta = indexed.movies.first { it.displayTitle == "Beta" }
        assertNull("Multi-movie folder must NOT leak another movie's *-poster.jpg", beta.localPosterPath)

        val remoteOnly = indexed.movies.first { it.files.any { f -> f.fileName == "NfoRemoteOnly (2020).mkv" } }
        val details = provider.fileDetails(session, remoteOnly.id)!!
        assertEquals("NFO URL", details.artworkSource)
    }

    @Test
    fun `VIDEO_TS inner nfo and artwork, truncated UTF-8 NFO decoding, European dates, art season num subblock, and hwcdn dead URL are handled`() = runBlocking {
        // 1. Truncated UTF-8 Italian NFO (cut mid-2-byte and mid-3-byte char at maxBytes) must NOT turn into Windows-1252 mojibake
        val utf8Full = "<movie><title>Città proibita — è così</title><plot>Più lì €".toByteArray(Charsets.UTF_8)
        // Cut right after the lead byte of '€' (0xE2 0x82 0xAC -> drop last 2 bytes leaving 0xE2)
        val cutMid3Byte = utf8Full.copyOf(utf8Full.size - 2)
        val decodedMid3 = decodeSmbTextBytes(cutMid3Byte, truncated = true)
        assertTrue("Expected intact Italian accents after mid-3-byte truncation, got: $decodedMid3", decodedMid3.contains("Città proibita — è così"))
        assertTrue("Expected intact 'Più lì', got: $decodedMid3", decodedMid3.contains("Più lì"))
        assertFalse("Must not produce mojibake", decodedMid3.contains("Ã"))

        val utf8AccentEnd = "<movie><title>La città</title><plot>Però".toByteArray(Charsets.UTF_8)
        val cutMid2Byte = utf8AccentEnd.copyOf(utf8AccentEnd.size - 1) // leaves 0xC3 from 'ò'
        val decodedMid2 = decodeSmbTextBytes(cutMid2Byte, truncated = true)
        assertTrue("Expected intact 'La città', got: $decodedMid2", decodedMid2.contains("La città"))
        assertFalse("Must not produce mojibake", decodedMid2.contains("Ã"))

        // 2. Kodi NFO: <art><season num="1">, European DD/MM/YYYY date, full ISO date in <year>, and dead hwcdn URL
        val euroXml = """
            <movie>
                <title>Matrix</title>
                <year>1999-03-31</year>
                <premiered>31/03/1999</premiered>
                <art>
                    <season num="1"><poster>https://art.example/s1-must-not-win.jpg</poster></season>
                </art>
                <thumb aspect="poster">http://hwcdn.themoviedb.org/posters/12345/dead.jpg</thumb>
            </movie>
        """.trimIndent()
        val parsedEuro = SmbNfoParser.parse(euroXml)
        assertEquals(1999, parsedEuro.year)
        assertNull("season num=1 subblock and dead hwcdn URL must not become movie poster", parsedEuro.posterUrl)

        val ddmmyyyyOnly = SmbNfoParser.parse("<movie><title>Vecchio Film</title><premiered>14/03/1972</premiered></movie>")
        assertEquals(1972, ddmmyyyyOnly.year)

        // 3. Kodi DVD folder where VIDEO_TS.nfo and VIDEO_TS.tbn live INSIDE VIDEO_TS/
        val transport = FakeSmbTransport(
            dirs = linkedMapOf(
                "Movies" to listOf(dirEntry("Movies/DvdInside (2004)")),
                "Movies/DvdInside (2004)" to listOf(
                    dirEntry("Movies/DvdInside (2004)/VIDEO_TS"),
                ),
                "Movies/DvdInside (2004)/VIDEO_TS" to listOf(
                    fileEntry("Movies/DvdInside (2004)/VIDEO_TS/VTS_01_1.VOB"),
                    fileEntry("Movies/DvdInside (2004)/VIDEO_TS/VIDEO_TS.nfo", size = 350L),
                    fileEntry("Movies/DvdInside (2004)/VIDEO_TS/VIDEO_TS.tbn", size = 10_000L),
                ),
            ),
            texts = linkedMapOf(
                "Movies/DvdInside (2004)/VIDEO_TS/VIDEO_TS.nfo" to """
                    <movie><title>DVD Interno</title><year>2004</year><plot>NFO dentro VIDEO_TS.</plot></movie>
                """.trimIndent(),
            ),
        )
        val indexer = SmbIndexer(
            transport = transport,
            enricher = fakeEnricher(),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_ONLY) },
        )
        val indexed = indexer.indexLibrary(
            connectionId = "c1",
            location = SmbLocation.parse("smb://192.168.1.50/Media").location,
            credentials = SmbCredentials.fromInputs("", "", "", guest = true),
            library = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
            previous = null,
        )
        val dvd = indexed.movies.single()
        assertEquals("DVD Interno", dvd.displayTitle)
        assertEquals("NFO dentro VIDEO_TS.", dvd.metadata.overview)
        assertEquals("Movies/DvdInside (2004)/VIDEO_TS/VIDEO_TS.nfo", dvd.nfoPath)
        assertEquals("Movies/DvdInside (2004)/VIDEO_TS/VIDEO_TS.tbn", dvd.localPosterPath)
    }

    @Test
    fun `adding local NFO with new title clears wrong cached TMDB match even without conflicting IDs, and banner never blocks TMDB portrait poster`() = runBlocking {
        val dirs = linkedMapOf(
            "Movies" to listOf(
                dirEntry("Movies/FilmFolder"),
                dirEntry("Movies/BannerMovie (2020)"),
            ),
            "Movies/FilmFolder" to listOf(
                fileEntry("Movies/FilmFolder/film.mkv", size = 1000L, mtime = 10L),
                fileEntry("Movies/FilmFolder/movie.nfo", size = 300L, mtime = 20L),
            ),
            "Movies/BannerMovie (2020)" to listOf(
                fileEntry("Movies/BannerMovie (2020)/BannerMovie (2020).mkv", size = 1000L, mtime = 10L),
                fileEntry("Movies/BannerMovie (2020)/movie.nfo", size = 350L, mtime = 20L),
                fileEntry("Movies/BannerMovie (2020)/banner.jpg", size = 9_000L, mtime = 30L),
            ),
        )
        val texts = linkedMapOf(
            // New NFO has NO external IDs (only real title + year) to replace a prior wrong filename TMDB match
            "Movies/FilmFolder/movie.nfo" to """
                <movie><title>La Strada</title><year>1954</year><plot>Gelsomina e Zampanò.</plot></movie>
            """.trimIndent(),
            // Rich NFO with NO posterUrl + wide banner.jpg on disk -> TMDB must supply portrait poster!
            "Movies/BannerMovie (2020)/movie.nfo" to """
                <movie><title>Banner Movie</title><year>2020</year><plot>Ha solo banner.jpg su disco.</plot><uniqueid type="tmdb">555</uniqueid></movie>
            """.trimIndent(),
        )
        val transport = FakeSmbTransport(dirs = dirs, texts = texts)
        val enricher = fakeEnricher(
            responses = mapOf(
                "query=La%20Strada" to """{"results":[{"id":405,"title":"La Strada","original_title":"La strada","release_date":"1954-09-06","popularity":40.0}]}""",
                "movie/405?" to """{"id":405,"title":"La Strada","overview":"TMDB La Strada","release_date":"1954-09-06","poster_path":"/lastrada.jpg","imdb_id":"tt0047528"}""",
                "movie/555?" to """{"id":555,"title":"Banner Movie","overview":"TMDB Banner","release_date":"2020-01-01","poster_path":"/real-portrait.jpg"}""",
            ),
        )

        val previousWrong = SmbIndexedLibrary(
            libraryId = "Movies",
            name = "Movies",
            kind = ServerMediaKind.MOVIE,
            metadataSchemaVersion = SMB_METADATA_SCHEMA_VERSION,
            metadataPolicyKey = LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST).policyKey(),
            movies = listOf(
                SmbIndexedMovie(
                    id = SmbIndexer.stableItemId("m", "Movies", "film|"),
                    libraryId = "Movies",
                    parsedTitle = "film",
                    externalIds = SmbExternalIds(tmdb = 99999L),
                    metadata = SmbRichMetadata(
                        title = "Wrong Random Film",
                        overview = "Wrong cached overview",
                        posterUrl = "https://image.tmdb.org/t/p/w500/WRONG.jpg",
                        tmdbEnriched = true,
                        hasLocalNfo = false,
                        metadataSource = SmbMetadataSource.TMDB,
                    ),
                    files = listOf(SmbMediaFile("Movies/FilmFolder/film.mkv", "film.mkv", 1000L, 10L, container = "mkv")),
                ),
            ),
        )

        val indexer = SmbIndexer(
            transport = transport,
            enricher = enricher,
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )
        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val loc = SmbLocation.parse("smb://192.168.1.50/Media").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)

        val scanned = indexer.indexLibrary("c1", loc, creds, lib, previous = previousWrong)

        val laStrada = scanned.movies.first { it.displayTitle == "La Strada" }
        assertEquals("Wrong cached TMDB ID must be discarded when new NFO title disagrees", 405L, laStrada.externalIds.tmdb)
        assertEquals("tt0047528", laStrada.externalIds.imdb)
        assertTrue("Wrong cached TMDB poster must be replaced", laStrada.metadata.posterUrl!!.contains("lastrada.jpg"))
        assertEquals("Gelsomina e Zampanò.", laStrada.metadata.overview)

        val bannerMovie = scanned.movies.first { it.displayTitle == "Banner Movie" }
        assertNull("Ultra-wide banner.jpg must NOT override real TMDB portrait poster", bannerMovie.localPosterPath)
        assertTrue("TMDB must supply portrait poster when only banner.jpg exists locally", bannerMovie.metadata.posterUrl!!.contains("real-portrait.jpg"))

        // Offline / unconfigured TMDB fallback: banner.jpg is used as last-resort cover, then upgraded on retry!
        val offlineIndexer = SmbIndexer(
            transport = transport,
            enricher = SmbMetadataEnricher(httpGet = { "{}" }, apiKeyProvider = { "" }, minRequestIntervalMs = 0L),
            metadataSettingsProvider = { LocalMetadataSettings(mode = LocalMetadataMode.LOCAL_FIRST, preferLocalArtwork = true) },
        )
        val offlineScanned = offlineIndexer.indexLibrary("c1", loc, creds, lib, previous = null)
        val offlineBanner = offlineScanned.movies.first { it.displayTitle == "Banner Movie" }
        assertEquals("Movies/BannerMovie (2020)/banner.jpg", offlineBanner.localPosterPath)

        // Later scan with TMDB configured and identical fingerprints must NOT fast-path keep banner.jpg!
        val onlineUpgraded = indexer.indexLibrary("c1", loc, creds, lib, previous = offlineScanned, retryNegativeCache = true)
        val upgradedBanner = onlineUpgraded.movies.first { it.displayTitle == "Banner Movie" }
        assertNull("Online retry must replace banner.jpg fallback with real portrait poster", upgradedBanner.localPosterPath)
        assertTrue(upgradedBanner.metadata.posterUrl!!.contains("real-portrait.jpg"))
    }
}
