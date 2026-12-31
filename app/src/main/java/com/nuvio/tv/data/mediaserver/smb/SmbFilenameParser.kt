package com.nuvio.tv.data.mediaserver.smb

import com.nuvio.tv.data.mediaserver.ServerMediaKind
import java.text.Normalizer

internal data class SmbMediaQuality(
    val container: String,
    val resolution: String? = null,
    val hdr: String? = null,
    val source: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val edition: String? = null,
)

internal data class ParsedSmbMedia(
    val isEpisode: Boolean,
    val title: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val endEpisode: Int? = null,
    val episodeTitle: String? = null,
    val airDate: String? = null,
    val externalIds: SmbExternalIds = SmbExternalIds(),
    val quality: SmbMediaQuality,
    val parentSeason: Int? = null,
)

internal object SmbFilenameParser {
    val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "wmv", "ts", "m2ts",
        "mpg", "mpeg", "webm", "flv", "ogm", "vob", "3gp", "divx",
    )

    val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub", "smi")

    val IGNORED_DIR_NAMES = setOf(
        ".recycle", "#recycle", "#snapshot", "@eadir", "@recycle", "@recently-snapshot",
        "\$recycle.bin", "recycler", "recycled", "lost+found", "system volume information",
        ".trash", ".trashes", ".appledouble", ".ds_store", ".snapshots", "@snapshot",
        "extras", "extra", "featurettes", "featurette", "trailers", "trailer", "behind the scenes",
        "behindthescenes", "deleted scenes", "deletedscenes", "interviews", "scenes", "shorts",
        "bonus", "bonus features", "special features", "making of", "outtakes", "bloopers", "gag reel",
        "sample", "samples",
        "bdmv", "certificate", "subs", "subtitles", "subtitle", "extrafanart", "extrathumbs",
        "thumb", "thumbs", "thumbnails",
    )

    val SUBTITLE_DIR_NAMES = setOf("subs", "subtitles", "subtitle")

    private val TMDB_TAG = Regex("""[\[{]\s*tmdb(?:id)?[-=:\s]+(\d+)\s*[\]}]""", RegexOption.IGNORE_CASE)
    private val IMDB_TAG = Regex("""(?:^|[\[{(\s._-])(?:imdb[-=:\s]+)?(tt\d{5,10})(?=$|[\]})\s._-])""", RegexOption.IGNORE_CASE)
    private val TVDB_TAG = Regex("""[\[{]\s*tvdb(?:id)?[-=:\s]+(\d+)\s*[\]}]""", RegexOption.IGNORE_CASE)

    private const val DIR_SEASON_KEYWORDS =
        """season|series|serie|stagione|stag\.?|st\.?|staffel|saison|temporada|vol\.?|volume|cour"""
    private const val TITLE_SEASON_KEYWORDS =
        """season|series|serie|stagione|stag\.?|st\.?|staffel|saison|temporada|cour"""
    private const val ORDINAL_SEASON_KEYWORDS =
        """season|series|serie|stagione|stag\.?|st\.?|saison|staffel|temporada"""
    private const val ORDINAL_SUFFIX =
        """(?:st|nd|rd|th|\^+[aª°ºo]?|[°ºªˆˇ˚˝＾ˈˊ˜´`]+a?|[aª°ºo'’′`.])"""
    private const val ROMAN_NUMERAL_TOKEN =
        """(?:X{1,3}(?:IX|IV|V?I{0,3})|IX|IV|V?I{1,3}|V)"""
    private const val ROMAN_NUMERAL_GT1_TOKEN =
        """(?:X{1,3}(?:IX|IV|V?I{0,3})|IX|IV|VI{1,3}|V|I{2,3})"""
    private const val ITALIAN_ORDINAL_WORDS =
        """prima|seconda|terza|quarta|quinta|sesta|settima|ottava|nona|decima"""
    private const val SEASON_BOUNDARY = """(?=$|[\s\u00A0._\-(\[),:!;\]{}])"""
    private const val TRAILING_ORDINAL_MARKER =
        """(?:[\s\u00A0]*(?:\^+[aª°ºo]?|[°ºªˆˇ˚˝＾ˈˊ˜´`'’′]+a?|[ª°º])|(?:a|o|st|nd|rd|th))?"""

    private val SEASON_DIR_REGEX = Regex(
        """^(?:(?:$DIR_SEASON_KEYWORDS|s)[\s\u00A0._-]*0*(\d{1,3})|(?:$DIR_SEASON_KEYWORDS)[\s\u00A0._-]+($ROMAN_NUMERAL_TOKEN)|(?:$ORDINAL_SEASON_KEYWORDS)[\s\u00A0._-]+($ITALIAN_ORDINAL_WORDS))$TRAILING_ORDINAL_MARKER$SEASON_BOUNDARY(?![\s\u00A0._-]*e\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val VOL_DIR_REGEX = Regex(
        """^(?:vol\.?|volume)[\s\u00A0._-]*(?:0*\d{1,3}|$ROMAN_NUMERAL_TOKEN)$SEASON_BOUNDARY""",
        RegexOption.IGNORE_CASE,
    )
    private val SINGLE_SEASON_DIR_REGEX = Regex(
        """^(?:stagione[\s\u00A0._-]+unica|mini[\s\u00A0._-]*serie)$SEASON_BOUNDARY""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_FOLDER_INDEX_PREFIX = Regex("""^0*\d{1,2}\s*[-._:]\s*(.+)$""")
    private val ORDINAL_SEASON_DIR_REGEX = Regex(
        """^(?:(?:0*(\d{1,2})|($ROMAN_NUMERAL_TOKEN))[\s\u00A0]*$ORDINAL_SUFFIX|($ITALIAN_ORDINAL_WORDS))[\s\u00A0._-]*(?:$ORDINAL_SEASON_KEYWORDS)$SEASON_BOUNDARY""",
        RegexOption.IGNORE_CASE,
    )
    private val CARDINAL_SEASON_DIR_REGEX = Regex(
        """^(?:0*(\d{1,2})|($ROMAN_NUMERAL_GT1_TOKEN))[\s\u00A0._-]+(?:$ORDINAL_SEASON_KEYWORDS)$SEASON_BOUNDARY""",
        RegexOption.IGNORE_CASE,
    )
    private val BARE_SEASON_KEYWORD_REGEX = Regex(
        """^(?:stagione|stagioni|serie|season|seasons|series)$""",
        RegexOption.IGNORE_CASE,
    )
    private val EPISODES_COLLECTION_DIR_REGEX = Regex(
        """^(?:episodi|episodes|puntate)(?:[\s\u00A0._-]+(?:ita|eng|fra|spa|deu|sub[\s._-]*ita|sub|subs|multi|dual|audio|video|hd|fhd|4k|\d{3,4}[pi]))*$""",
        RegexOption.IGNORE_CASE,
    )
    private val DISC_WRAPPER_DIR_REGEX = Regex(
        """^(?:disc|disk|disco|dvd|cd|bd)[\s._-]*\d+$""",
        RegexOption.IGNORE_CASE,
    )
    private val YEAR_DIR_REGEX = Regex("""^(?:19|20)\d{2}$""")
    private val SEASON_WRAPPER_DIR_REGEX = Regex(
        """^(?:stagione|stagioni|serie|season|seasons|series|(?:episodi|episodes|puntate)(?:[\s\u00A0._-]+(?:ita|eng|fra|spa|deu|sub[\s._-]*ita|sub|subs|multi|dual|audio|video|hd|fhd|4k|\d{3,4}[pi]))*|ita|eng|fra|spa|deu|sub|subs|multi|dual|audio|video|disc[\s._-]*\d+|disk[\s._-]*\d+|disco[\s._-]*\d+|dvd[\s._-]*\d+|cd[\s._-]*\d+|bd[\s._-]*\d+|part[\s._-]*\d+|parte[\s._-]*\d+|vol\.?[\s._-]*\d+|\d{3,4}[pi]|4k|uhd|fhd|hd|sd)$""",
        RegexOption.IGNORE_CASE,
    )
    private val SEASON_NON_SHOW_TAG_TOKEN = Regex(
        """^(?:ita|eng|fra|fre|spa|esp|deu|ger|sub|subs|subbed|dub|dubbed|multi|dual|audio|video|complete|completa|completo|disc|disk|disco|dvd|cd|bd|part|parte|vol\.?|volume|ep\.?|episodi|episodes|puntate|specials?|speciali|extras?|remux|bdrip|brrip|bluray|blu-ray|web-dl|webdl|webrip|hdtv|dvdrip|x264|x265|h\.?264|h\.?265|hevc|avc|av1|10bit|8bit|hdr10\+?|hdr|dv|dovi|4k|uhd|fhd|hd|sd|\d{3,4}[pi]|(?:19|20)\d{2}|\d+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val SPECIALS_DIR_REGEX = Regex(
        """^(?:specials?|speciali|episodi[\s\u00A0._-]+speciali|extras?|s00|season[\s\u00A0._-]*0+|stagione[\s\u00A0._-]*0+)(?:[\s\u00A0._\-]*(?:\([^)]*\)|\[[^\]]*\]|-\s*.+))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SEASON_RANGE_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:seasons?|stagioni|staffeln|saisons|temporadas?)[\s._-]*\d{1,3}[\s._-]*[-~to&]+[\s._-]*\d{1,3}(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SHORT_SEASON_RANGE_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)s\d{1,3}[\s._-]*[-~][\s._-]*s?\d{1,3}(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_COMPLETE_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:complete[\s._-]+(?:series|seasons?|collection)|all[\s._-]+seasons?|serie[\s._-]+completa)(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_NAMED_SEASON_SUFFIX = Regex(
        """(?:^|[\s\u00A0._\-(\[:]+)(?:(?:$TITLE_SEASON_KEYWORDS)[\s\u00A0._-]*0*(\d{1,3})|(?:$TITLE_SEASON_KEYWORDS)[\s\u00A0._-]+($ROMAN_NUMERAL_TOKEN)|(?:$ORDINAL_SEASON_KEYWORDS)[\s\u00A0._-]+($ITALIAN_ORDINAL_WORDS))$TRAILING_ORDINAL_MARKER(?=$|[\s\u00A0._\-\])(\[{,:!;]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_ORDINAL_SEASON_SUFFIX = Regex(
        """(?:^|[\s\u00A0._\-(\[:]+)(?:(?:0*(\d{1,2})|($ROMAN_NUMERAL_TOKEN))[\s\u00A0]*$ORDINAL_SUFFIX|($ITALIAN_ORDINAL_WORDS))[\s\u00A0._-]*(?:$ORDINAL_SEASON_KEYWORDS)(?=$|[\s\u00A0._\-\])(\[{,:!;]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_CARDINAL_SEASON_SUFFIX = Regex(
        """(?:^|[\s\u00A0._\-(\[:]+)(?:0*(\d{1,2})|($ROMAN_NUMERAL_GT1_TOKEN))[\s\u00A0._-]+(?:$ORDINAL_SEASON_KEYWORDS)(?=$|[\s\u00A0._\-\])(\[{,:!;]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_BARE_TRAILING_SERIES_SUFFIX = Regex(
        """(?:[\s\u00A0._\-(\[:]+)(?:(?:\b(?:la|una)[\s\u00A0._-]+)?(?:serie[\s._-]*tv|serie)|stagione)(?:[\s\u00A0._\-\])}]*(?:\((?:19|20)\d{2}\)|\[[^\]]*\]|\{[^}]*\}|ita|eng|sub|multi|hd|fhd|4k|\d{3,4}p))*[\s\u00A0._\-\])}]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SHORT_SEASON_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)s0*(\d{1,2})(?=$|[\s._\-\])(\[{])(?![\s._-]*e\d).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_PART_SEASON_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:part|parte)[\s._-]*(0*\d{1,2}|$ROMAN_NUMERAL_TOKEN)(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SPECIALS_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:specials?|speciali|s00)(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )

    // Standard S01E02, S01E02E03, S01E02-E04, S01E02-04, S01.E02
    private val SXXEXX_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])S(\d{1,3})[\s._-]*E(\d{1,4})(?:\s*(?:[-+]|E)\s*E?(\d{1,4}))?(?=$|[\s._\-\])a-z])""",
    )
    // S01.01, S01_01, S01-01 (Kodi-supported dotted/separated season-episode without 'E')
    private val SXX_DOT_XX_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])S(\d{1,3})[._-](\d{2,3})(?:\s*[-+]\s*(?:S\d{1,3}[._-])?(\d{2,3}))?(?=$|[\s._\-\])(\[{])""",
    )
    // 1x02, 01x02-03
    private val NXNN_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])(\d{1,2})x(\d{1,4})(?:\s*[-+]\s*(?:\d{1,2}x)?(\d{1,4}))?(?=$|[\s._\-\])])""",
    )
    // Episode 02 / Ep 02 / Episodio 02 / Puntata 02 / Folge 02 / Cap. 02 / Capitulo 02 / Kapitel 02 / E02
    private val EP_ONLY_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?|e)[\s._-]*(\d{1,4})(?:\s*[-+]\s*(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?|e)?(\d{1,4}))?(?=$|[\s._\-\])(\[{])""",
    )
    private val EXPLICIT_WORD_EP_ONLY_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?)[\s._-]*(\d{1,4})(?:\s*[-+]\s*(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?)?(\d{1,4}))?(?=$|[\s._\-\])(\[{])""",
    )
    // Show Parte 01 / Show Part 01 (only inside SERIES / tvshow.nfo / season folder)
    private val PART_EP_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])(?:parte|part|pt\.?)[\s._-]*0*(\d{1,3})(?:\s*[-+]\s*(?:parte|part|pt\.?)?0*(\d{1,3}))?(?=$|[\s._\-\])(\[{])""",
    )
    // Leading Season.Episode inside Season folder: "1.01 - Pilot", "1.02", "2_05 - Title"
    private val LEADING_SEASON_EP_REGEX = Regex(
        """^0*(\d{1,2})[._](\d{2,3})(?:\s*[-+]\s*(?:\d{1,2}[._])?0*(\d{1,3}))?(?:$|[\s._\-\[(]+(.*))$"""
    )
    // Leading episode number inside Season folder: "01 - Pilot", "01-02 - Double", "12. Title", or bare "01"
    private val LEADING_EP_REGEX = Regex("""^0*(\d{1,3})(?:\s*[-+]\s*0*(\d{1,3}))?(?:\s*[-._\s]+(.*))?$""")
    // Anime / dashed episode number: "[SubGroup] Show Name - 05 [1080p]"
    private val ANIME_EP_REGEX = Regex("""^(.+?)\s+-\s+0*(\d{1,4})(?:v\d+)?(?:\s*[-~]\s*0*(\d{1,4}))?(?=$|\s|[\[(])""")
    // Trailing episode number inside SERIES / tvshow.nfo folder: "Show 01", "Show_01", "Show.01", "Show 101"
    private val TRAILING_EP_REGEX = Regex("""^(.+)[\s._]+0*(\d{1,3})(?:v\d+)?(?:\s*[-+]\s*0*(\d{1,3}))?$""")
    // Date-based episode: 2024-03-15 or 2024.03.15
    private val DATE_EP_REGEX = Regex("""(?:^|[\s._\-\[(])((?:19|20)\d{2})[.\-_](\d{2})[.\-_](\d{2})(?=$|[\s._\-\])])""")
    private val YEAR_PREFIX_SUFFIX_REGEX = Regex(
        """^[\s._\-]*(?:[\[(]\s*(?:19|20)\d{2}\s*[\])]|(?:19|20)\d{2}(?=$|[\s._\-\])\[])|(?:\d{3,4}p|4k|uhd|bluray|blu-ray|web-dl|webrip|dvdrip|remux)(?=$|[\s._\-\])\[]))""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_EXPLICIT_WORD_EP_DIR_REGEX = Regex(
        """(?i)^(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?)[\s._-]*\d{1,4}(?=$|[\s._\-\])(\[{])"""
    )
    private val DVD_VOB_STEM_REGEX = Regex("""(?i)^(?:video_ts|vts_\d+_\d+)$""")
    private val UNAMBIGUOUS_STACKED_SUFFIX = Regex(
        """(?i)(?:[\s._\-]+(?:cd|disc|disk|disco|dvd)[\s._-]*0*(\d{1,2}))$"""
    )
    private val PART_STACKED_SUFFIX = Regex(
        """(?i)(?:[\s._\-]+(?:part|parte|pt\.?)[\s._-]*0*(\d{1,2}))$"""
    )
    private val EDITION_TITLE_SUFFIX = Regex(
        """(?i)(?:[\s._\-]+(?:directors?[\s._-]*cut|final[\s._-]*cut|ultimate[\s._-]*(?:cut|edition)|special[\s._-]*edition|collectors?[\s._-]*edition|anniversary[\s._-]*edition|extended(?:[\s._-]*(?:cut|edition))?|theatrical(?:[\s._-]*(?:cut|edition))?|unrated|uncut|redux|remastered|restored|edizione[\s._-]*(?:speciale|estesa|integrale)))+$"""
    )
    private val EXTRA_OR_BONUS_FILENAME = Regex(
        """(?i)(?:^|[\s._\-\[(])(?:extras?|speciale|speciali|intervist[ae]|interviews?|making[\s._-]*of|backstage|trailers?|teasers?|featurettes?|behind[\s._-]*the[\s._-]*scenes|deleted[\s._-]*scenes?|scene[\s._-]*tagliate|bloopers|outtakes|bonus)(?=$|[\s._\-\])])"""
    )

    private val PAREN_YEAR_REGEX = Regex("""[\[(]\s*((?:19|20)\d{2})\s*[\])]""")
    private val BARE_YEAR_REGEX = Regex("""(?:^|[\s._\-])((?:19|20)\d{2})(?=$|[\s._\-\])\[])""")

    private val LEADING_BRACKET_GROUP = Regex("""^(?:\[[^\]]{1,40}\]\s*)+""")
    private val ID_TAG_STRIP = Regex(
        """(?:[\[{]\s*(?:tmdb|imdb|tvdb)(?:id)?[-=:\s]+[^\s\]}]+?\s*[\]}]|[\[{(\s._-]tt\d{5,10}[\]})]?|^tt\d{5,10}(?=$|[\s._-]))""",
        RegexOption.IGNORE_CASE,
    )
    private val BRACKET_TECH_STRIP = Regex("""\[[^\]]*]""")

    // Unambiguous technical release markers safe to cut before bare-year scanning (excludes common title words like "Web", "Cam", "Internal").
    private val STRONG_RELEASE_STOP_TOKEN = Regex(
        """(?i)(?:^|[\s._\-(])(2160p|1080p|1080i|720p|576p|480p|4k|uhd|fhd|bluray|blu-ray|bdrip|brrip|bdremux|remux|web-dl|webdl|webrip|hdtv|pdtv|dvdrip|hdcam|telesync|hdr10\+|hdr10|hdr|hlg|dovi|dolby[\s._-]*vision|x264|x265|h\.?264|h\.?265|hevc|avc|av1|vp9|xvid|divx|mpeg2|10bit|8bit|aac|ac3|eac3|ddp|dd\+|dd5\.?1|dts-hd|dts-x|dtsx|dts|truehd|atmos|flac|opus|mp3|pcm|lpcm|5\.1|7\.1|2\.0|proper|repack|rerip|directors?[\s._-]*cut|theatrical|imax|open[\s._-]*matte|remastered|dual[\s._-]*audio|dubbed|subbed|amzn|dsnp|atvp|hmax|hulu|pcok|pmtp|criterion)(?=$|[\s._\-\])\[])""",
    )

    private val RELEASE_STOP_TOKEN = Regex(
        """(?i)(?:^|[\s._\-(])(2160p|1080p|1080i|720p|576p|480p|4k|uhd|fhd|hd|sd|bluray|blu-ray|bdrip|brrip|bdremux|remux|web-dl|webdl|webrip|web|hdtv|pdtv|dvdrip|dvd|hdcam|cam|telesync|ts|hdr10\+|hdr10|hdr|hlg|dovi|dv|dolby[\s._-]*vision|x264|x265|h\.?264|h\.?265|hevc|avc|av1|vp9|xvid|divx|mpeg2|10bit|8bit|aac|ac3|eac3|ddp|dd\+|dd5\.?1|dts-hd|dts-x|dtsx|dts|truehd|atmos|flac|opus|mp3|pcm|lpcm|5\.1|7\.1|2\.0|proper|repack|rerip|internal|extended|unrated|directors?[\s._-]*cut|theatrical|imax|open[\s._-]*matte|remastered|hybrid|multi|dual[\s._-]*audio|dubbed|subbed|nf|amzn|dsnp|atvp|hmax|hulu|pcok|pmtp|criterion)(?=$|[\s._\-\])\[])""",
    )

    private val SAMPLE_OR_TRAILER = Regex("""(?i)(?:^|[\s._\-])(?:sample|trailer|teaser|featurette|behind[\s._-]*the[\s._-]*scenes)(?:$|[\s._\-])""")

    // Pre-compiled quality extraction regexes (avoid per-file Regex compilation during large scans)
    private val RES_4K = Regex("""(?i)(?:^|[\s._\-\[(])(2160p|4k|uhd)(?=$|[\s._\-\])])""")
    private val RES_1080 = Regex("""(?i)(?:^|[\s._\-\[(])(1080[pi])(?=$|[\s._\-\])])""")
    private val RES_720 = Regex("""(?i)(?:^|[\s._\-\[(])(720p)(?=$|[\s._\-\])])""")
    private val RES_480 = Regex("""(?i)(?:^|[\s._\-\[(])(576p|480p)(?=$|[\s._\-\])])""")

    private val HDR_DV = Regex("""(?i)(?:^|[\s._\-\[(])(dolby[\s._-]*vision|dovi|dv)(?=$|[\s._\-\])])""")
    private val HDR_10_ANY = Regex("""(?i)(?:^|[\s._\-\[(])hdr10\+?(?=$|[\s._\-\])])""")
    private val HDR_10_PLUS = Regex("""(?i)(?:^|[\s._\-\[(])hdr10\+(?=$|[\s._\-\])])""")
    private val HDR_10 = Regex("""(?i)(?:^|[\s._\-\[(])hdr10(?=$|[\s._\-\])])""")
    private val HDR_GENERIC = Regex("""(?i)(?:^|[\s._\-\[(])hdr(?=$|[\s._\-\])])""")
    private val HDR_HLG = Regex("""(?i)(?:^|[\s._\-\[(])hlg(?=$|[\s._\-\])])""")

    private val SRC_REMUX = Regex("""(?i)(?:^|[\s._\-\[(])(bdremux|remux)(?=$|[\s._\-\])])""")
    private val SRC_BLURAY = Regex("""(?i)(?:^|[\s._\-\[(])(bluray|blu-ray|bdrip|brrip)(?=$|[\s._\-\])])""")
    private val SRC_WEBDL = Regex("""(?i)(?:^|[\s._\-\[(])(web-dl|webdl)(?=$|[\s._\-\])])""")
    private val SRC_WEBRIP = Regex("""(?i)(?:^|[\s._\-\[(])(webrip)(?=$|[\s._\-\])])""")
    private val SRC_HDTV = Regex("""(?i)(?:^|[\s._\-\[(])(hdtv)(?=$|[\s._\-\])])""")
    private val SRC_DVD = Regex("""(?i)(?:^|[\s._\-\[(])(dvdrip|dvd)(?=$|[\s._\-\])])""")

    private val VCODEC_HEVC = Regex("""(?i)(?:^|[\s._\-\[(])(hevc|x265|h\.?265)(?=$|[\s._\-\])])""")
    private val VCODEC_AV1 = Regex("""(?i)(?:^|[\s._\-\[(])(av1)(?=$|[\s._\-\])])""")
    private val VCODEC_H264 = Regex("""(?i)(?:^|[\s._\-\[(])(avc|x264|h\.?264)(?=$|[\s._\-\])])""")
    private val VCODEC_VP9 = Regex("""(?i)(?:^|[\s._\-\[(])(vp9)(?=$|[\s._\-\])])""")
    private val VCODEC_MPEG2 = Regex("""(?i)(?:^|[\s._\-\[(])(mpeg2)(?=$|[\s._\-\])])""")
    private val VCODEC_XVID = Regex("""(?i)(?:^|[\s._\-\[(])(xvid)(?=$|[\s._\-\])])""")
    private val VCODEC_DIVX = Regex("""(?i)(?:^|[\s._\-\[(])(divx)(?=$|[\s._\-\])])""")

    private val ACODEC_ATMOS = Regex("""(?i)(?:^|[\s._\-\[(])atmos(?=$|[\s._\-\])])""")
    private val ACODEC_TRUEHD = Regex("""(?i)(?:^|[\s._\-\[(])truehd(?=$|[\s._\-\])])""")
    private val ACODEC_DTSX = Regex("""(?i)(?:^|[\s._\-\[(])dts[\s._-]*x(?=$|[\s._\-\])])""")
    private val ACODEC_DTSHD = Regex("""(?i)(?:^|[\s._\-\[(])dts[\s._-]*hd(?:[\s._-]*ma)?(?=$|[\s._\-\])])""")
    private val ACODEC_DTS = Regex("""(?i)(?:^|[\s._\-\[(])dts(?=$|[\s._\-\])])""")
    private val ACODEC_EAC3 = Regex("""(?i)(?:^|[\s._\-\[(])(eac3|ddp|dd\+)(?=$|[\s._\-\]0-9])""")
    private val ACODEC_AC3 = Regex("""(?i)(?:^|[\s._\-\[(])(ac3|dd5\.?1)(?=$|[\s._\-\])])""")
    private val ACODEC_FLAC = Regex("""(?i)(?:^|[\s._\-\[(])flac(?=$|[\s._\-\])])""")
    private val ACODEC_OPUS = Regex("""(?i)(?:^|[\s._\-\[(])opus(?=$|[\s._\-\])])""")
    private val ACODEC_AAC = Regex("""(?i)(?:^|[\s._\-\[(])aac(?=$|[\s._\-\]0-9])""")

    private val ED_DIRECTORS_CUT = Regex("""(?i)(?:^|[\s._\-\[(])directors?[\s._-]*cut(?=$|[\s._\-\])])""")
    private val ED_FINAL_CUT = Regex("""(?i)(?:^|[\s._\-\[(])final[\s._-]*cut(?=$|[\s._\-\])])""")
    private val ED_SPECIAL_EDITION = Regex("""(?i)(?:^|[\s._\-\[(])(?:special[\s._-]*edition|edizione[\s._-]*speciale)(?=$|[\s._\-\])])""")
    private val ED_REDUX = Regex("""(?i)(?:^|[\s._\-\[(])redux(?=$|[\s._\-\])])""")
    private val ED_EXTENDED = Regex("""(?i)(?:^|[\s._\-\[(])(?:extended(?:\s+cut|\s+edition)?|edizione[\s._-]*estesa)(?=$|[\s._\-\])])""")
    private val ED_IMAX = Regex("""(?i)(?:^|[\s._\-\[(])imax(?=$|[\s._\-\])])""")
    private val ED_UNRATED = Regex("""(?i)(?:^|[\s._\-\[(])(?:unrated|uncut)(?=$|[\s._\-\])])""")
    private val ED_THEATRICAL = Regex("""(?i)(?:^|[\s._\-\[(])theatrical(?=$|[\s._\-\])])""")
    private val ED_REMASTERED = Regex("""(?i)(?:^|[\s._\-\[(])(?:remastered|restored)(?=$|[\s._\-\])])""")

    private val MULTISPACE_REGEX = Regex("""\s+""")
    private val NORMALIZE_KEY_REGEX = Regex("""[^a-z0-9\p{L}\p{N}]+""")

    private val LANGUAGE_MAP = mapOf(
        "en" to "English", "eng" to "English", "english" to "English",
        "it" to "Italian", "ita" to "Italian", "italian" to "Italian",
        "es" to "Spanish", "spa" to "Spanish", "esp" to "Spanish", "spanish" to "Spanish", "es-419" to "Spanish (Latin America)",
        "fr" to "French", "fra" to "French", "fre" to "French", "french" to "French",
        "de" to "German", "deu" to "German", "ger" to "German", "german" to "German",
        "pt" to "Portuguese", "por" to "Portuguese", "pt-br" to "Portuguese (Brazil)", "pob" to "Portuguese (Brazil)",
        "nl" to "Dutch", "nld" to "Dutch", "dut" to "Dutch",
        "pl" to "Polish", "pol" to "Polish",
        "ru" to "Russian", "rus" to "Russian",
        "ja" to "Japanese", "jpn" to "Japanese",
        "ko" to "Korean", "kor" to "Korean",
        "zh" to "Chinese", "zho" to "Chinese", "chi" to "Chinese", "chs" to "Chinese (Simplified)", "cht" to "Chinese (Traditional)",
        "zh-cn" to "Chinese (Simplified)", "zh-tw" to "Chinese (Traditional)",
        "ar" to "Arabic", "ara" to "Arabic",
        "tr" to "Turkish", "tur" to "Turkish",
        "sv" to "Swedish", "swe" to "Swedish",
        "no" to "Norwegian", "nor" to "Norwegian",
        "da" to "Danish", "dan" to "Danish",
        "fi" to "Finnish", "fin" to "Finnish",
        "cs" to "Czech", "ces" to "Czech", "cze" to "Czech",
        "sk" to "Slovak", "slk" to "Slovak",
        "hu" to "Hungarian", "hun" to "Hungarian",
        "ro" to "Romanian", "ron" to "Romanian",
        "el" to "Greek", "ell" to "Greek", "gre" to "Greek",
        "he" to "Hebrew", "heb" to "Hebrew",
        "vi" to "Vietnamese", "vie" to "Vietnamese",
        "th" to "Thai", "tha" to "Thai",
        "uk" to "Ukrainian", "ukr" to "Ukrainian",
        "hr" to "Croatian", "hrv" to "Croatian",
        "sr" to "Serbian", "srp" to "Serbian",
        "bg" to "Bulgarian", "bul" to "Bulgarian",
        "id" to "Indonesian", "ind" to "Indonesian",
        "hi" to "Hindi", "hin" to "Hindi",
    )

    fun isVideoFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    fun isSubtitleFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in SUBTITLE_EXTENSIONS
    }

    fun isIgnoredDirectory(dirName: String): Boolean {
        val lower = dirName.trim().lowercase()
        return lower.isEmpty() || lower.startsWith(".") || lower in IGNORED_DIR_NAMES
    }

    fun isJunkVideoFile(fileName: String, sizeBytes: Long): Boolean {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(".") || trimmed.startsWith("._") || trimmed.startsWith("~$")) return true
        val stem = trimmed.substringBeforeLast('.')
        if (SAMPLE_OR_TRAILER.containsMatchIn(stem) && (sizeBytes == 0L || sizeBytes < 150L * 1024 * 1024)) {
            return true
        }
        return false
    }

    private val SERIE_WORD_REGEX = Regex("""(?i)\bserie\b""")

    fun inferLibraryKindFromFolderName(name: String): ServerMediaKind {
        val lower = name.trim().lowercase()
        return when {
            lower in setOf(
                "tv", "tv shows", "tvshows", "shows", "series", "serie", "serie tv", "serietv",
                "telefilm", "anime", "cartoons", "cartoni", "cartoni animati", "documentaries",
                "documentari", "seriale", "series tv",
            ) ||
                lower.contains("telefilm") ||
                lower.contains("tv show") ||
                lower.contains("serie tv") ||
                lower.contains("serietv") ||
                lower.contains("series") ||
                lower.contains("anime") ||
                (SERIE_WORD_REGEX.containsMatchIn(lower) && !lower.contains("movie") && !lower.contains("film")) ->
                ServerMediaKind.SERIES
            lower in setOf("movies", "movie", "films", "film", "cinema", "4k movies", "uhd movies", "peliculas", "películas", "filmek") ||
                lower.contains("movie") || lower.contains("film") -> ServerMediaKind.MOVIE
            else -> ServerMediaKind.MIXED
        }
    }

    fun extractExternalIds(vararg texts: String): SmbExternalIds {
        var imdb: String? = null
        var tmdb: Long? = null
        var tvdb: Long? = null
        for (text in texts) {
            if (text.isBlank()) continue
            if (tmdb == null) {
                tmdb = TMDB_TAG.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
            }
            if (tvdb == null) {
                tvdb = TVDB_TAG.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
            }
            if (imdb == null) {
                imdb = IMDB_TAG.find(text)?.groupValues?.get(1)?.lowercase()
            }
        }
        return SmbExternalIds(imdb = imdb, tmdb = tmdb, tvdb = tvdb)
    }

    private fun parseSeasonNumberToken(token: String): Int? {
        token.trim().toIntOrNull()?.let { return it }
        val upper = token.trim().uppercase()
        if (upper.isEmpty()) return null
        when (upper) {
            "PRIMA" -> return 1
            "SECONDA" -> return 2
            "TERZA" -> return 3
            "QUARTA" -> return 4
            "QUINTA" -> return 5
            "SESTA" -> return 6
            "SETTIMA" -> return 7
            "OTTAVA" -> return 8
            "NONA" -> return 9
            "DECIMA" -> return 10
        }
        val values = mapOf('I' to 1, 'V' to 5, 'X' to 10)
        var total = 0
        var prev = 0
        for (i in upper.length - 1 downTo 0) {
            val v = values[upper[i]] ?: return null
            if (v < prev) total -= v else total += v
            prev = v
        }
        return total.takeIf { it in 1..39 }
    }

    private fun normalizeSeasonText(raw: String): String =
        raw.replace('\u00A0', ' ')
            .replace("\u200B", "")
            .replace("\uFEFF", "")
            .trim()

    internal fun normalizeLookupKey(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).lowercase()

    fun parseSeasonFolderNumber(folderName: String): Int? {
        val trimmed = normalizeSeasonText(folderName)
        if (trimmed.isEmpty()) return null
        parseSeasonFolderNumberDirect(trimmed)?.let { return it }
        // Support numbered season folders like "01 - Prima Stagione", "02 - Seconda Stagione", "00 - Speciali".
        val strippedIndex = LEADING_FOLDER_INDEX_PREFIX.matchEntire(trimmed)?.groupValues?.get(1)?.trim()
        if (!strippedIndex.isNullOrEmpty()) {
            parseSeasonFolderNumberDirect(strippedIndex)?.let { return it }
        }
        return null
    }

    private fun parseSeasonFolderNumberDirect(trimmed: String): Int? {
        if (SPECIALS_DIR_REGEX.matches(trimmed)) return 0
        if (SINGLE_SEASON_DIR_REGEX.matches(trimmed)) return 1
        SEASON_DIR_REGEX.find(trimmed)?.let { match ->
            val token = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            parseSeasonNumberToken(token)
        }?.let { return it }
        ORDINAL_SEASON_DIR_REGEX.find(trimmed)?.let { match ->
            val token = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            parseSeasonNumberToken(token)
        }?.let { return it }
        CARDINAL_SEASON_DIR_REGEX.find(trimmed)?.let { match ->
            val token = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            parseSeasonNumberToken(token)
        }?.let { return it }
        return null
    }

    private fun isFalsePositiveNxnnMatch(
        text: String,
        match: MatchResult,
        isSeriesContext: Boolean,
        parentSeason: Int?,
        libraryKind: ServerMediaKind,
    ): Boolean {
        if (isSeriesContext || parentSeason != null) return false
        val season = match.groupValues[1].toInt()
        val epRaw = match.groupValues[2]
        val ep = epRaw.toInt()
        val prefix = text.substring(0, match.range.first)
        val suffix = text.substring(match.range.last + 1)
        if (epRaw.length == 1 && ((season == 16 && ep == 9) || (season == 4 && ep == 3))) return true
        if (prefix.isBlank() && season == ep && !epRaw.startsWith("0")) {
            return epRaw.length == 1 ||
                season >= 4 ||
                YEAR_PREFIX_SUFFIX_REGEX.containsMatchIn(suffix) ||
                libraryKind == ServerMediaKind.MOVIE
        }
        return false
    }

    internal fun isEpisodeReleaseDir(dirName: String): Boolean {
        val trimmed = normalizeSeasonText(dirName)
        if (trimmed.isEmpty()) return false
        if (SXXEXX_REGEX.containsMatchIn(trimmed) || SXX_DOT_XX_REGEX.containsMatchIn(trimmed)) return true
        if (LEADING_EXPLICIT_WORD_EP_DIR_REGEX.containsMatchIn(trimmed)) return true
        val nxnn = NXNN_REGEX.find(trimmed)
        if (nxnn != null && !isFalsePositiveNxnnMatch(trimmed, nxnn, isSeriesContext = false, parentSeason = null, libraryKind = ServerMediaKind.MIXED)) {
            return true
        }
        return false
    }

    internal fun isYearOnlyDir(dirName: String): Boolean =
        YEAR_DIR_REGEX.matches(normalizeSeasonText(dirName))

    internal fun extractSeasonPrefixAndShowTitle(raw: String): Pair<String, Int>? {
        val trimmed = normalizeSeasonText(raw)
        if (trimmed.isEmpty()) return null
        val matchAndSeason = SEASON_DIR_REGEX.find(trimmed)?.let { m ->
            val token = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            parseSeasonNumberToken(token)?.let { m to it }
        } ?: ORDINAL_SEASON_DIR_REGEX.find(trimmed)?.let { m ->
            val token = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            parseSeasonNumberToken(token)?.let { m to it }
        } ?: CARDINAL_SEASON_DIR_REGEX.find(trimmed)?.let { m ->
            val token = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            parseSeasonNumberToken(token)?.let { m to it }
        } ?: return null

        val (match, season) = matchAndSeason
        val tail = trimmed.substring(match.range.last + 1)
            .trimStart(' ', '-', '–', '—', ':', ',', '.', '_')
            .trim()
        if (tail.isEmpty()) return null
        val withoutTags = BRACKET_TECH_STRIP.replace(tail, " ")
            .replace(Regex("""\([^)]*\)"""), " ")
            .trim(' ', '-', '–', '—', ':', ',', '.', '_', '!', ';')
        if (withoutTags.isEmpty()) return null
        val tokens = withoutTags.split(Regex("""[\s._\-]+""")).filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens.all { SEASON_NON_SHOW_TAG_TOKEN.matches(it) }) return null
        val cleaned = cleanTitleText(withoutTags)
        if (cleaned.isEmpty() || isSeasonOnlyLabel(cleaned) || isGenericLibraryDir(cleaned)) return null
        return cleaned to season
    }

    internal fun resolveShowDirRelativePath(parentDir: String): String {
        val segments = parentDir.replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it.trim().isNotEmpty() }
        if (segments.isEmpty()) return ""
        val firstPass = findShowAncestorIndex(segments, segments.lastIndex, skipYears = true)
        val chosenIdx = if (firstPass >= 0) {
            firstPass
        } else {
            findShowAncestorIndex(segments, segments.lastIndex, skipYears = false)
        }
        return if (chosenIdx >= 0) segments.subList(0, chosenIdx + 1).joinToString("/") else ""
    }

    private fun findShowAncestorIndex(segments: List<String>, startIndex: Int, skipYears: Boolean): Int {
        for (idx in startIndex downTo 0) {
            val candidate = segments[idx]
            if (isGenericLibraryDir(candidate) || isSeasonWrapperDir(candidate) || isEpisodeReleaseDir(candidate)) continue
            if (skipYears && isYearOnlyDir(candidate)) continue
            if (isSeasonOnlyLabel(candidate)) {
                val hasAncestorAbove = findShowAncestorIndex(segments, idx - 1, skipYears = false) >= 0
                if (!hasAncestorAbove && extractSeasonPrefixAndShowTitle(candidate) != null) {
                    return idx
                }
                continue
            }
            // Climb past nested redundant show-season/show-serie folders like
            // "ShowName/ShowName stagione 1/01.mkv" or "ShowName/ShowName serie/1' stagione/01.mkv"
            // so tvshow.nfo and local artwork at "ShowName/" are discovered properly.
            if (idx > 0) {
                val (stripped, seasonHint) = extractShowTitleAndSeasonHint(candidate, allowPartAsSeason = true)
                val hadBareSeriesMarker = stripBareTrailingSeriesMarker(candidate).second
                if ((seasonHint != null || hadBareSeriesMarker) && stripped.isNotBlank()) {
                    val parentIdx = findShowAncestorIndex(segments, idx - 1, skipYears = true)
                    if (parentIdx >= 0) {
                        val parentKey = normalizeSeriesTitleKey(segments[parentIdx])
                        val strippedKey = normalizeSeriesTitleKey(stripped)
                        if (parentKey.isNotEmpty() && parentKey == strippedKey) {
                            return parentIdx
                        }
                    }
                }
            }
            return idx
        }
        return -1
    }

    internal fun isSeasonOnlyLabel(raw: String): Boolean {
        val trimmed = normalizeSeasonText(raw)
        if (trimmed.isEmpty()) return false
        return parseSeasonFolderNumber(trimmed) != null ||
            SPECIALS_DIR_REGEX.matches(trimmed) ||
            BARE_SEASON_KEYWORD_REGEX.matches(trimmed) ||
            EPISODES_COLLECTION_DIR_REGEX.matches(trimmed)
    }

    internal fun isSeasonWrapperDir(dirName: String): Boolean {
        val trimmed = normalizeSeasonText(dirName)
        return trimmed.isEmpty() || SEASON_WRAPPER_DIR_REGEX.matches(trimmed)
    }

    internal fun stripBareTrailingSeriesMarker(raw: String): Pair<String, Boolean> {
        val trimmed = normalizeSeasonText(raw)
        if (trimmed.isEmpty() || isGenericLibraryDir(trimmed) || isSeasonOnlyLabel(trimmed)) {
            return trimmed to false
        }
        val match = SHOW_BARE_TRAILING_SERIES_SUFFIX.find(trimmed) ?: return trimmed to false
        val prefix = trimmed.substring(0, match.range.first)
            .trimEnd(' ', '-', '–', '—', ':', ',', '(', '[', '{', '.', '_')
            .trim()
        if (prefix.isEmpty() || isGenericLibraryDir(prefix) || isSeasonOnlyLabel(prefix)) {
            return trimmed to false
        }
        // Preserve trailing parenthesized/bracketed year and external ID tags after the marker (e.g. "Gomorra - La serie (2014) [tmdb-61068]").
        val tail = trimmed.substring(match.range.first)
        val preservedYear = PAREN_YEAR_REGEX.find(tail)?.value
        val preservedIdTags = ID_TAG_STRIP.findAll(tail)
            .map { it.value.trim() }
            .filter { it.startsWith("[") || it.startsWith("{") }
            .toList()
        val preserved = listOfNotNull(preservedYear) + preservedIdTags
        val suffix = if (preserved.isNotEmpty()) " ${preserved.joinToString(" ")}" else ""
        return "$prefix$suffix".trim() to true
    }

    internal fun extractShowTitleAndSeasonHint(
        raw: String,
        allowPartAsSeason: Boolean = false,
    ): Pair<String, Int?> {
        val trimmed = normalizeSeasonText(raw)
        if (trimmed.isEmpty()) return "" to null

        fun cleanPrefix(match: MatchResult): String =
            trimmed.substring(0, match.range.first)
                .trimEnd(' ', '-', '–', '—', ':', ',', '(', '[', '{', '.', '_')
                .trim()

        for (pattern in listOf(SHOW_SEASON_RANGE_SUFFIX, SHOW_SHORT_SEASON_RANGE_SUFFIX, SHOW_COMPLETE_SUFFIX)) {
            pattern.find(trimmed)?.let { match ->
                val prefix = cleanPrefix(match)
                if (prefix.isNotEmpty()) return prefix to null
            }
        }
        val seasonPatterns = buildList {
            add(SHOW_NAMED_SEASON_SUFFIX)
            add(SHOW_ORDINAL_SEASON_SUFFIX)
            add(SHOW_CARDINAL_SEASON_SUFFIX)
            add(SHOW_SHORT_SEASON_SUFFIX)
            if (allowPartAsSeason) add(SHOW_PART_SEASON_SUFFIX)
        }
        for (pattern in seasonPatterns) {
            pattern.find(trimmed)?.let { match ->
                val prefix = cleanPrefix(match)
                val token = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
                val season = parseSeasonNumberToken(token)
                if (prefix.isNotEmpty() && season != null) return prefix to season
            }
        }
        SHOW_SPECIALS_SUFFIX.find(trimmed)?.let { match ->
            val prefix = cleanPrefix(match)
            if (prefix.isNotEmpty()) return prefix to 0
        }
        val (bareStripped, hadBareMarker) = stripBareTrailingSeriesMarker(trimmed)
        if (hadBareMarker) return bareStripped to null
        return trimmed to null
    }

    internal fun stripSeasonMarkersFromShowTitle(title: String): String {
        val trimmed = normalizeSeasonText(title)
        if (trimmed.isEmpty() || isSeasonOnlyLabel(trimmed)) return ""
        val stripped = extractShowTitleAndSeasonHint(trimmed, allowPartAsSeason = false).first
        return if (isSeasonOnlyLabel(stripped)) "" else stripped
    }

    private fun stripExplicitSeasonMarkersForMovieFallback(title: String): String {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return ""
        for (pattern in listOf(
            SHOW_SEASON_RANGE_SUFFIX,
            SHOW_SHORT_SEASON_RANGE_SUFFIX,
            SHOW_COMPLETE_SUFFIX,
            SHOW_NAMED_SEASON_SUFFIX,
            SHOW_ORDINAL_SEASON_SUFFIX,
            SHOW_CARDINAL_SEASON_SUFFIX,
            SHOW_SHORT_SEASON_SUFFIX,
        )) {
            pattern.find(trimmed)?.let { match ->
                val prefix = trimmed.substring(0, match.range.first)
                    .trimEnd(' ', '-', '–', '—', ':', ',', '(', '[', '{', '.', '_')
                    .trim()
                if (prefix.isNotEmpty()) return prefix
            }
        }
        return trimmed
    }

    internal fun normalizeSeriesTitleKey(raw: String): String {
        val stripped = stripSeasonMarkersFromShowTitle(raw)
        val withoutYear = parseTitleAndYear(stripped).first
        return normalizeTitleKey(withoutYear.ifBlank { stripped })
    }

    internal fun stripStackedStemSuffix(
        stem: String,
        includePartSuffix: Boolean = false,
    ): String {
        val trimmed = stem.trim()
        UNAMBIGUOUS_STACKED_SUFFIX.find(trimmed)?.let { m ->
            val base = trimmed.substring(0, m.range.first).trimEnd(' ', '-', '_', '.', '–', '—')
            if (base.isNotEmpty()) return base
        }
        if (includePartSuffix) {
            PART_STACKED_SUFFIX.find(trimmed)?.let { m ->
                val base = trimmed.substring(0, m.range.first).trimEnd(' ', '-', '_', '.', '–', '—')
                if (base.isNotEmpty()) return base
            }
        }
        return trimmed
    }

    internal fun hasPartStackSuffix(stem: String): Boolean =
        PART_STACKED_SUFFIX.containsMatchIn(stem.trim())

    internal fun stripEditionSuffixFromTitle(title: String): String {
        val trimmed = title.trim()
        val match = EDITION_TITLE_SUFFIX.find(trimmed) ?: return trimmed
        val base = trimmed.substring(0, match.range.first).trimEnd(' ', '-', '_', '.', '–', '—', ':', ',')
        return base.ifEmpty { trimmed }
    }

    internal fun isLikelyExtraOrBonusFile(fileName: String): Boolean {
        val stem = fileName.substringBeforeLast('.').trim()
        if (stem.isEmpty()) return false
        return EXTRA_OR_BONUS_FILENAME.containsMatchIn(stem)
    }

    internal fun hasStrictSxxExxPattern(fileName: String): Boolean {
        val stem = fileName.substringBeforeLast('.')
        return SXXEXX_REGEX.containsMatchIn(stem) || SXX_DOT_XX_REGEX.containsMatchIn(stem)
    }

    fun parseMediaFile(
        relativePath: String,
        libraryKind: ServerMediaKind,
        libraryName: String? = null,
        hasAncestorTvShowNfo: Boolean = false,
    ): ParsedSmbMedia {
        val normalized = relativePath.replace('\\', '/').trim('/')
        val segments = normalized.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val fileName = segments.lastOrNull().orEmpty()
        val parentDir = segments.getOrNull(segments.size - 2)
        val grandParentDir = segments.getOrNull(segments.size - 3)
        val isSeriesContext = libraryKind == ServerMediaKind.SERIES || hasAncestorTvShowNfo
        val libraryNameFallback = libraryName
            ?.let(::normalizeSeasonText)
            ?.takeIf { it.isNotEmpty() && !isGenericLibraryDir(it) && !isSeasonOnlyLabel(it) }

        val ext = fileName.substringAfterLast('.', "").uppercase()
        val rawStem = fileName.substringBeforeLast('.')
        val quality = parseQuality(rawStem, ext)

        val externalIds = extractExternalIds(
            fileName,
            parentDir.orEmpty(),
            grandParentDir.orEmpty(),
        )

        fun findAncestorShowDir(startIndex: Int): String? {
            val idx = findShowAncestorIndex(segments, startIndex, skipYears = true)
                .takeIf { it >= 0 }
                ?: findShowAncestorIndex(segments, startIndex, skipYears = false)
            if (idx < 0) return null
            val candidate = segments[idx]
            return if (isSeasonOnlyLabel(candidate)) {
                extractSeasonPrefixAndShowTitle(candidate)?.first
            } else {
                candidate
            }
        }

        var directSeasonIdx = -1
        var effectiveDirectSeason: Int? = null
        var combinedAncestorHint: Pair<String, Int>? = null
        var bareSeasonKeywordIdx = -1
        var bareSeriesMarkerDir: String? = null
        var discWrapperIdx = -1
        for (idx in segments.size - 2 downTo 0) {
            val candidate = segments[idx]
            val candidateTrimmed = normalizeSeasonText(candidate)
            if (isEpisodeReleaseDir(candidateTrimmed)) {
                continue
            }
            val allowSeasonDir = libraryKind != ServerMediaKind.MOVIE ||
                hasAncestorTvShowNfo ||
                (!VOL_DIR_REGEX.containsMatchIn(candidateTrimmed) && !SINGLE_SEASON_DIR_REGEX.matches(candidateTrimmed))
            val seasonNum = if (allowSeasonDir) parseSeasonFolderNumber(candidateTrimmed) else null
            if (seasonNum != null) {
                effectiveDirectSeason = seasonNum
                directSeasonIdx = idx
                break
            }
            if (libraryKind != ServerMediaKind.MOVIE &&
                (BARE_SEASON_KEYWORD_REGEX.matches(candidateTrimmed) || EPISODES_COLLECTION_DIR_REGEX.matches(candidateTrimmed))
            ) {
                if (bareSeasonKeywordIdx < 0) bareSeasonKeywordIdx = idx
                continue
            }
            if (isSeriesContext && DISC_WRAPPER_DIR_REGEX.matches(candidateTrimmed)) {
                if (discWrapperIdx < 0) discWrapperIdx = idx
                continue
            }
            if (isSeasonWrapperDir(candidateTrimmed) || isYearOnlyDir(candidateTrimmed)) {
                continue
            }
            if (!isGenericLibraryDir(candidateTrimmed)) {
                val hint = extractShowTitleAndSeasonHint(candidateTrimmed, allowPartAsSeason = isSeriesContext)
                    .takeIf { (stripped, seasonHint) ->
                        seasonHint != null && stripped.isNotBlank() && !isSeasonOnlyLabel(stripped)
                    }
                if (hint != null) {
                    combinedAncestorHint = hint.first to hint.second!!
                } else if (libraryKind != ServerMediaKind.MOVIE && stripBareTrailingSeriesMarker(candidateTrimmed).second) {
                    bareSeriesMarkerDir = stripBareTrailingSeriesMarker(candidateTrimmed).first
                }
            }
            break
        }
        val parentSeason = effectiveDirectSeason
            ?: combinedAncestorHint?.second
            ?: if (bareSeasonKeywordIdx >= 0 || bareSeriesMarkerDir != null || discWrapperIdx >= 0) 1 else null
        val showDirFromSeason = when {
            effectiveDirectSeason != null ->
                findAncestorShowDir(directSeasonIdx - 1)
                    ?: extractSeasonPrefixAndShowTitle(segments[directSeasonIdx])?.first
                    ?: libraryNameFallback
            combinedAncestorHint != null -> combinedAncestorHint.first
            bareSeasonKeywordIdx >= 0 -> findAncestorShowDir(bareSeasonKeywordIdx - 1) ?: libraryNameFallback
            discWrapperIdx >= 0 -> findAncestorShowDir(discWrapperIdx - 1) ?: libraryNameFallback
            bareSeriesMarkerDir != null -> bareSeriesMarkerDir
            hasAncestorTvShowNfo || (parentDir != null && isEpisodeReleaseDir(parentDir)) ->
                findAncestorShowDir(segments.size - 2) ?: libraryNameFallback
            else -> null
        }

        // 1. Check explicit S01E02 or S01.02 pattern (always an episode even in MOVIE-inferred folders)
        val sxxMatch = SXXEXX_REGEX.find(rawStem) ?: SXX_DOT_XX_REGEX.find(rawStem)
        if (sxxMatch != null) {
            val season = sxxMatch.groupValues[1].toInt()
            val ep = sxxMatch.groupValues[2].toInt()
            val endEp = sxxMatch.groupValues[3].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
            val prefix = rawStem.substring(0, sxxMatch.range.first)
            val suffix = rawStem.substring(sxxMatch.range.last + 1)
            val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason, libraryNameFallback)
            return ParsedSmbMedia(
                isEpisode = true,
                title = showTitle,
                year = showYear,
                season = season,
                episode = ep,
                endEpisode = endEp,
                episodeTitle = cleanEpisodeTitle(suffix),
                externalIds = externalIds,
                quality = quality,
                parentSeason = parentSeason,
            )
        }

        // 2. Check 1x02 pattern (with false-positive guard for movie titles/aspect ratios like 4x4, 10x10, 16x9, 4x3)
        val nxnnMatch = NXNN_REGEX.find(rawStem)
        if (nxnnMatch != null) {
            val season = nxnnMatch.groupValues[1].toInt()
            val epRaw = nxnnMatch.groupValues[2]
            val ep = epRaw.toInt()
            val prefix = rawStem.substring(0, nxnnMatch.range.first)
            val suffix = rawStem.substring(nxnnMatch.range.last + 1)
            val isFalsePositiveNxnn = isFalsePositiveNxnnMatch(
                text = rawStem,
                match = nxnnMatch,
                isSeriesContext = isSeriesContext,
                parentSeason = parentSeason,
                libraryKind = libraryKind,
            )
            if (!isFalsePositiveNxnn) {
                val endEp = nxnnMatch.groupValues[3].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
                val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason, libraryNameFallback)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = season,
                    episode = ep,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(suffix),
                    externalIds = externalIds,
                    quality = quality,
                    parentSeason = parentSeason,
                )
            }
        }

        // 3. Inline "Show Season N Episode M" or inside a Season XX folder / tvshow.nfo directory
        val epOnly = EP_ONLY_REGEX.find(rawStem)
        if (epOnly != null) {
            val prefix = rawStem.substring(0, epOnly.range.first)
            val (strippedPrefix, inlineSeason) = extractShowTitleAndSeasonHint(prefix, allowPartAsSeason = isSeriesContext)
            val resolvedSeason = inlineSeason ?: parentSeason ?: if (hasAncestorTvShowNfo) 1 else null
            if (resolvedSeason != null) {
                val ep = epOnly.groupValues[1].toInt()
                val endEp = epOnly.groupValues[2].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
                val suffix = rawStem.substring(epOnly.range.last + 1)
                val (showTitle, showYear) = resolveShowTitleAndYear(strippedPrefix, showDirFromSeason, parentDir, resolvedSeason, libraryNameFallback)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = resolvedSeason,
                    episode = ep,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(suffix),
                    externalIds = externalIds,
                    quality = quality,
                    parentSeason = parentSeason,
                )
            }
        }
        if (isSeriesContext || parentSeason != null) {
            val explicitWordEp = EXPLICIT_WORD_EP_ONLY_REGEX.find(rawStem)
            if (explicitWordEp != null) {
                val ep = explicitWordEp.groupValues[1].toInt()
                val endEp = explicitWordEp.groupValues[2].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
                val prefix = rawStem.substring(0, explicitWordEp.range.first)
                val suffix = rawStem.substring(explicitWordEp.range.last + 1)
                val resolvedSeason = parentSeason ?: 1
                val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, resolvedSeason, libraryNameFallback)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = resolvedSeason,
                    episode = ep,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(suffix),
                    externalIds = externalIds,
                    quality = quality,
                    parentSeason = parentSeason,
                )
            }
        }
        val effectiveLeadingSeason = parentSeason ?: if (hasAncestorTvShowNfo) 1 else null
        if (effectiveLeadingSeason != null && (libraryKind != ServerMediaKind.MOVIE || effectiveDirectSeason != null || hasAncestorTvShowNfo)) {
            val strippedLeading = stripLeadingBrackets(rawStem)
            // First check "1.01 - Pilot", "1.02", "1_03" so Season.Episode files stay distinct instead of collapsing to Episode 1!
            val leadingSeasonEp = LEADING_SEASON_EP_REGEX.matchEntire(strippedLeading)
            if (leadingSeasonEp != null) {
                val sNum = leadingSeasonEp.groupValues[1].toInt()
                val epNum = leadingSeasonEp.groupValues[2].toInt()
                if (epNum > 0 && epNum !in setOf(264, 265, 480, 576, 720)) {
                    val endEp = leadingSeasonEp.groupValues[3].toIntOrNull()?.takeIf { it > epNum && it - epNum <= 20 }
                    val (showTitle, showYear) = resolveShowTitleAndYear("", showDirFromSeason, parentDir, sNum, libraryNameFallback)
                    return ParsedSmbMedia(
                        isEpisode = true,
                        title = showTitle,
                        year = showYear,
                        season = sNum,
                        episode = epNum,
                        endEpisode = endEp,
                        episodeTitle = cleanEpisodeTitle(leadingSeasonEp.groupValues[4]),
                        externalIds = externalIds,
                        quality = quality,
                        parentSeason = parentSeason,
                    )
                }
            }
            val leadingEp = LEADING_EP_REGEX.matchEntire(strippedLeading)
            if (leadingEp != null) {
                val ep = leadingEp.groupValues[1].toInt()
                val endEp = leadingEp.groupValues[2].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
                val (showTitle, showYear) = resolveShowTitleAndYear("", showDirFromSeason, parentDir, effectiveLeadingSeason, libraryNameFallback)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = effectiveLeadingSeason,
                    episode = ep,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(leadingEp.groupValues[3]),
                    externalIds = externalIds,
                    quality = quality,
                    parentSeason = parentSeason,
                )
            }
        }

        // 4. Inside a SERIES library, under tvshow.nfo, or with Season folder:
        // check anime "Show - 05", date-based "Show 2024.03.15", "Show Parte 01", or trailing "Show 01"/"Show_01"/"Show.01"/"Show 101"
        if (isSeriesContext || (parentSeason != null && libraryKind != ServerMediaKind.MOVIE)) {
            val cleanedStem = stripLeadingBrackets(rawStem)
            val animeMatch = ANIME_EP_REGEX.find(cleanedStem)
            if (animeMatch != null) {
                val epNum = animeMatch.groupValues[2].toIntOrNull()
                if (epNum != null && epNum !in 1900..2100 && epNum !in setOf(480, 576, 720, 1080, 2160)) {
                    val endEp = animeMatch.groupValues[3].toIntOrNull()?.takeIf { it > epNum && it - epNum <= 20 }
                    val season = parentSeason ?: 1
                    val (showTitle, showYear) = resolveShowTitleAndYear(
                        animeMatch.groupValues[1],
                        showDirFromSeason,
                        parentDir,
                        parentSeason,
                        libraryNameFallback,
                    )
                    return ParsedSmbMedia(
                        isEpisode = true,
                        title = showTitle,
                        year = showYear,
                        season = season,
                        episode = epNum,
                        endEpisode = endEp,
                        externalIds = externalIds,
                        quality = quality,
                        parentSeason = parentSeason,
                    )
                }
            }

            val dateMatch = DATE_EP_REGEX.find(rawStem)
            if (dateMatch != null) {
                val airDate = "${dateMatch.groupValues[1]}-${dateMatch.groupValues[2]}-${dateMatch.groupValues[3]}"
                val prefix = rawStem.substring(0, dateMatch.range.first)
                val suffix = rawStem.substring(dateMatch.range.last + 1)
                val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason, libraryNameFallback)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = dateMatch.groupValues[1].toInt(),
                    episode = (dateMatch.groupValues[2] + dateMatch.groupValues[3]).toInt(),
                    episodeTitle = cleanEpisodeTitle(suffix),
                    airDate = airDate,
                    externalIds = externalIds,
                    quality = quality,
                    parentSeason = parentSeason,
                )
            }

            val partEpMatch = PART_EP_REGEX.find(rawStem)
            if (partEpMatch != null) {
                val epNum = partEpMatch.groupValues[1].toIntOrNull()
                if (epNum != null && epNum > 0) {
                    val endEp = partEpMatch.groupValues[2].toIntOrNull()?.takeIf { it > epNum && it - epNum <= 20 }
                    val prefix = rawStem.substring(0, partEpMatch.range.first)
                    val suffix = rawStem.substring(partEpMatch.range.last + 1)
                    val season = parentSeason ?: 1
                    val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason, libraryNameFallback)
                    return ParsedSmbMedia(
                        isEpisode = true,
                        title = showTitle,
                        year = showYear,
                        season = season,
                        episode = epNum,
                        endEpisode = endEp,
                        episodeTitle = cleanEpisodeTitle(suffix),
                        externalIds = externalIds,
                        quality = quality,
                        parentSeason = parentSeason,
                    )
                }
            }

            // Trailing episode number: "Show 01", "Show_01", "Show.01", "Show 101", "Show 01 - Ep Title"
            val trailingParsed = parseTrailingEpisodeNumber(
                cleanedStem = cleanedStem,
                showDirCandidate = showDirFromSeason ?: parentDir,
                parentSeason = parentSeason,
            )
            if (trailingParsed != null) {
                val (prefix, resolvedSeason, epNum, endEp, epSuffix) = trailingParsed
                val (showTitle, showYear) = resolveShowTitleAndYear(
                    prefix,
                    showDirFromSeason,
                    parentDir,
                    resolvedSeason,
                    libraryNameFallback,
                )
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = resolvedSeason,
                    episode = epNum,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(epSuffix),
                    externalIds = externalIds,
                    quality = quality,
                    parentSeason = parentSeason,
                )
            }
        }

        // 5. Movie parsing! (Handle DVD VIDEO_TS subfolder by resolving title/year from grandparent movie folder)
        val isVideoTsDir = parentDir.equals("VIDEO_TS", ignoreCase = true)
        val effectiveMovieFolder = if (isVideoTsDir) grandParentDir else parentDir
        val fileParsed = if (isVideoTsDir && DVD_VOB_STEM_REGEX.matches(rawStem.trim())) {
            "" to null
        } else {
            parseTitleAndYear(rawStem)
        }
        val dirParsed = effectiveMovieFolder?.takeIf {
            !isGenericLibraryDir(it) &&
                !isSeasonOnlyLabel(it) &&
                extractShowTitleAndSeasonHint(it, allowPartAsSeason = false).second == null
        }?.let(::parseTitleAndYear)

        val (rawMovieTitle, movieYear) = chooseBestTitleAndYear(fileParsed, dirParsed)
        val strippedMovieTitle = stripExplicitSeasonMarkersForMovieFallback(rawMovieTitle).ifBlank { rawMovieTitle }
        val movieTitle = if (isSeasonOnlyLabel(strippedMovieTitle)) {
            showDirFromSeason?.takeUnless(::isSeasonOnlyLabel)
                ?: libraryNameFallback?.takeUnless(::isSeasonOnlyLabel)
                ?: ""
        } else {
            strippedMovieTitle
        }

        return ParsedSmbMedia(
            isEpisode = false,
            title = movieTitle.ifBlank { if (isSeasonOnlyLabel(rawStem)) "" else rawStem },
            year = movieYear,
            externalIds = externalIds,
            quality = quality,
            parentSeason = parentSeason,
        )
    }

    private data class TrailingEpisodeMatch(
        val prefix: String,
        val season: Int,
        val episode: Int,
        val endEpisode: Int?,
        val suffix: String,
    )

    private fun parseTrailingEpisodeNumber(
        cleanedStem: String,
        showDirCandidate: String?,
        parentSeason: Int?,
    ): TrailingEpisodeMatch? {
        var work = ID_TAG_STRIP.replace(cleanedStem, " ")
        work = BRACKET_TECH_STRIP.replace(work, " ").trim()
        val strongStop = STRONG_RELEASE_STOP_TOKEN.find(work)
        if (strongStop != null && strongStop.range.first > 0) {
            work = work.substring(0, strongStop.range.first).trim()
        }
        work = PAREN_YEAR_REGEX.replace(work, " ").trim()
        if (work.isEmpty()) return null

        // Split off optional " - Episode Title" suffix so "Gomorra 01 - Il clan" parses cleanly.
        val dashIdx = work.indexOf(" - ")
        val leftPart = if (dashIdx > 0) work.substring(0, dashIdx).trim() else work
        val rightPart = if (dashIdx > 0) work.substring(dashIdx + 3).trim() else ""

        val dirKey = showDirCandidate?.let(::normalizeSeriesTitleKey)?.takeIf { it.isNotEmpty() }
        if (dirKey != null && normalizeTitleKey(leftPart) == dirKey) {
            // Do not split a show title that literally ends with a number (e.g. "Mob Psycho 100" / "1992").
            return null
        }

        val match = TRAILING_EP_REGEX.matchEntire(leftPart) ?: return null
        val prefix = match.groupValues[1].trim()
        if (prefix.isEmpty()) return null
        val rawNumStr = match.groupValues[2]
        val rawNum = rawNumStr.toIntOrNull() ?: return null
        if (rawNum <= 0 || rawNum in 1900..2100 || rawNum in setOf(264, 265, 480, 576, 720)) return null
        val endNum = match.groupValues[3].toIntOrNull()

        // 3-digit SEE notation (e.g., "Show 101" -> S01E01, "Show 205" -> S02E05) when no conflicting season folder.
        if (rawNumStr.length == 3 && endNum == null && rawNum in 101..959) {
            val sPart = rawNum / 100
            val ePart = rawNum % 100
            if (ePart in 1..59 && (parentSeason == null || parentSeason == sPart)) {
                return TrailingEpisodeMatch(
                    prefix = prefix,
                    season = sPart,
                    episode = ePart,
                    endEpisode = null,
                    suffix = rightPart,
                )
            }
        }
        val endEp = endNum?.takeIf { it > rawNum && it - rawNum <= 20 }
        return TrailingEpisodeMatch(
            prefix = prefix,
            season = parentSeason ?: 1,
            episode = rawNum,
            endEpisode = endEp,
            suffix = rightPart,
        )
    }

    fun parseTitleAndYear(raw: String): Pair<String, Int?> {
        var text = stripLeadingBrackets(raw)
        text = ID_TAG_STRIP.replace(text, " ")

        // Prefer explicit parenthesized/bracketed year e.g. "2001 A Space Odyssey (1968)" or "Blade Runner 2049 (2017)"
        val parenMatches = PAREN_YEAR_REGEX.findAll(text).toList()
        val chosenParenYear = parenMatches.lastOrNull { m ->
            m.range.first > 0 && m.groupValues[1].toInt() in 1900..2099
        }
        if (chosenParenYear != null) {
            val year = chosenParenYear.groupValues[1].toInt()
            val titlePart = text.substring(0, chosenParenYear.range.first)
            val cleaned = cleanTitleText(titlePart)
            if (cleaned.isNotEmpty()) return cleaned to year
        }

        // Cut at first unambiguous technical release token before scanning for a bare year,
        // so words like "Web" in "Charlotte's Web 2006 1080p" aren't truncated before the year.
        val strongStop = STRONG_RELEASE_STOP_TOKEN.find(text)
        val beforeStrongStop = if (strongStop != null && strongStop.range.first > 0) {
            text.substring(0, strongStop.range.first)
        } else {
            text
        }

        // Find bare year (use last valid year that isn't the entire title, so "1917 2019" -> title="1917", year=2019)
        val bareYears = BARE_YEAR_REGEX.findAll(beforeStrongStop).toList()
        val chosenBare = bareYears.lastOrNull { m ->
            val y = m.groupValues[1].toInt()
            y in 1900..2099 && m.range.first > 0
        }
        if (chosenBare != null) {
            val year = chosenBare.groupValues[1].toInt()
            val beforeYear = cleanTitleText(beforeStrongStop.substring(0, chosenBare.range.first))
            if (beforeYear.isNotEmpty()) return beforeYear to year
        }

        // Fallback when no year was present: cut at any release token
        val stopMatch = RELEASE_STOP_TOKEN.find(beforeStrongStop)
        val beforeStop = if (stopMatch != null && stopMatch.range.first > 0) {
            beforeStrongStop.substring(0, stopMatch.range.first)
        } else {
            beforeStrongStop
        }
        return cleanTitleText(beforeStop) to null
    }

    fun parseQuality(stem: String, container: String): SmbMediaQuality {
        val resolution = when {
            RES_4K.containsMatchIn(stem) -> "4K"
            RES_1080.containsMatchIn(stem) -> "1080p"
            RES_720.containsMatchIn(stem) -> "720p"
            RES_480.containsMatchIn(stem) -> "480p"
            else -> null
        }

        val hdr = when {
            HDR_DV.containsMatchIn(stem) -> {
                if (HDR_10_ANY.containsMatchIn(stem)) "DV · HDR" else "Dolby Vision"
            }
            HDR_10_PLUS.containsMatchIn(stem) -> "HDR10+"
            HDR_10.containsMatchIn(stem) -> "HDR10"
            HDR_GENERIC.containsMatchIn(stem) -> "HDR"
            HDR_HLG.containsMatchIn(stem) -> "HLG"
            else -> null
        }

        val source = when {
            SRC_REMUX.containsMatchIn(stem) -> "REMUX"
            SRC_BLURAY.containsMatchIn(stem) -> "BluRay"
            SRC_WEBDL.containsMatchIn(stem) -> "WEB-DL"
            SRC_WEBRIP.containsMatchIn(stem) -> "WEBRip"
            SRC_HDTV.containsMatchIn(stem) -> "HDTV"
            SRC_DVD.containsMatchIn(stem) -> "DVD"
            else -> null
        }

        val videoCodec = when {
            VCODEC_HEVC.containsMatchIn(stem) -> "HEVC"
            VCODEC_AV1.containsMatchIn(stem) -> "AV1"
            VCODEC_H264.containsMatchIn(stem) -> "H.264"
            VCODEC_VP9.containsMatchIn(stem) -> "VP9"
            VCODEC_MPEG2.containsMatchIn(stem) -> "MPEG-2"
            VCODEC_XVID.containsMatchIn(stem) -> "Xvid"
            VCODEC_DIVX.containsMatchIn(stem) -> "DivX"
            else -> null
        }

        val hasAtmos = ACODEC_ATMOS.containsMatchIn(stem)
        val audioCodec = when {
            ACODEC_TRUEHD.containsMatchIn(stem) -> if (hasAtmos) "TrueHD Atmos" else "TrueHD"
            ACODEC_DTSX.containsMatchIn(stem) -> "DTS:X"
            ACODEC_DTSHD.containsMatchIn(stem) -> "DTS-HD MA"
            ACODEC_DTS.containsMatchIn(stem) -> "DTS"
            ACODEC_EAC3.containsMatchIn(stem) -> if (hasAtmos) "EAC3 Atmos" else "EAC3"
            ACODEC_AC3.containsMatchIn(stem) -> "AC3"
            ACODEC_FLAC.containsMatchIn(stem) -> "FLAC"
            ACODEC_OPUS.containsMatchIn(stem) -> "Opus"
            ACODEC_AAC.containsMatchIn(stem) -> "AAC"
            hasAtmos -> "Atmos"
            else -> null
        }

        val edition = when {
            ED_DIRECTORS_CUT.containsMatchIn(stem) -> "Director's Cut"
            ED_FINAL_CUT.containsMatchIn(stem) -> "Final Cut"
            ED_SPECIAL_EDITION.containsMatchIn(stem) -> "Special Edition"
            ED_REDUX.containsMatchIn(stem) -> "Redux"
            ED_EXTENDED.containsMatchIn(stem) -> "Extended"
            ED_IMAX.containsMatchIn(stem) -> "IMAX"
            ED_UNRATED.containsMatchIn(stem) -> "Unrated"
            ED_THEATRICAL.containsMatchIn(stem) -> "Theatrical"
            ED_REMASTERED.containsMatchIn(stem) -> "Remastered"
            else -> null
        }

        return SmbMediaQuality(
            container = container,
            resolution = resolution,
            hdr = hdr,
            source = source,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            edition = edition,
        )
    }

    fun matchSidecarSubtitles(
        videoFileName: String,
        siblingSubtitles: List<SmbFileEntry>,
        subDirSubtitles: List<SmbFileEntry>,
        singleVideoInDir: Boolean,
    ): List<SmbSubtitleFile> {
        val videoStem = videoFileName.substringBeforeLast('.')
        val videoStemLower = normalizeLookupKey(videoStem)
        val matched = mutableListOf<SmbSubtitleFile>()
        val seenPaths = mutableSetOf<String>()

        fun addIfMatch(entry: SmbFileEntry, allowUnmatchedIfSingle: Boolean) {
            if (!seenPaths.add(entry.relativePath)) return
            val subStem = entry.name.substringBeforeLast('.')
            val subStemLower = normalizeLookupKey(subStem)
            val directMatch = subStemLower == videoStemLower ||
                subStemLower.startsWith("$videoStemLower.") ||
                subStemLower.startsWith("${videoStemLower}_") ||
                subStemLower.startsWith("$videoStemLower-") ||
                subStemLower.startsWith("$videoStemLower ")
            if (!directMatch && !allowUnmatchedIfSingle) return
            val (langCode, label) = parseSubtitleLanguage(entry.name, if (directMatch) videoStem else "")
            matched += SmbSubtitleFile(
                relativePath = entry.relativePath,
                fileName = entry.name,
                language = langCode,
                label = label,
            )
        }

        siblingSubtitles.forEach { addIfMatch(it, allowUnmatchedIfSingle = singleVideoInDir) }
        subDirSubtitles.forEach { addIfMatch(it, allowUnmatchedIfSingle = singleVideoInDir) }
        return matched.sortedBy { it.label }
    }

    fun parseSubtitleLanguage(fileName: String, videoStem: String): Pair<String, String> {
        val stem = fileName.substringBeforeLast('.')
        val suffix = if (videoStem.isNotEmpty() && stem.startsWith(videoStem, ignoreCase = true)) {
            stem.substring(videoStem.length).trimStart('.', '_', '-', ' ')
        } else {
            stem
        }

        val tokens = suffix.split('.', '_', '-', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        var langCode = "und"
        var langName: String? = null
        val flags = mutableListOf<String>()

        var idx = 0
        while (idx < tokens.size) {
            val token = tokens[idx]
            val compound = if (idx + 1 < tokens.size) "$token-${tokens[idx + 1]}" else null
            if (langName == null && compound != null && compound in LANGUAGE_MAP) {
                langCode = normalizeIsoCode(compound)
                langName = LANGUAGE_MAP[compound]
                idx += 2
                continue
            }
            when (token) {
                "forced", "force" -> flags += "Forced"
                "sdh", "cc", "hi" -> flags += "SDH"
                "default" -> Unit
                else -> {
                    if (langName == null && token in LANGUAGE_MAP) {
                        langCode = normalizeIsoCode(token)
                        langName = LANGUAGE_MAP[token]
                    }
                }
            }
            idx++
        }

        val baseLabel = langName ?: suffix.takeIf { it.isNotBlank() } ?: "External"
        val fullLabel = if (flags.isNotEmpty()) {
            "$baseLabel (${flags.distinct().joinToString(", ")})"
        } else {
            baseLabel
        }
        return langCode to fullLabel
    }

    fun normalizeTitleKey(title: String): String =
        Normalizer.normalize(title, Normalizer.Form.NFC)
            .lowercase()
            .replace('&', ' ')
            .replace(NORMALIZE_KEY_REGEX, " ")
            .trim()

    private fun resolveShowTitleAndYear(
        filePrefix: String,
        showDirFromSeason: String?,
        parentDir: String?,
        parentSeason: Int?,
        libraryNameFallback: String? = null,
    ): Pair<String, Int?> {
        // When inside ShowName/Season 01/..., ShowName folder is the most authoritative show title.
        val rawFolderCandidate = when {
            showDirFromSeason != null && !isGenericLibraryDir(showDirFromSeason) && !isSeasonOnlyLabel(showDirFromSeason) ->
                showDirFromSeason
            parentSeason == null && parentDir != null &&
                !isGenericLibraryDir(parentDir) &&
                !isSeasonOnlyLabel(parentDir) &&
                !isEpisodeReleaseDir(parentDir) ->
                parentDir
            else -> null
        }
        fun parseShowCandidate(raw: String): Pair<String, Int?> {
            val (strippedRaw, _) = extractShowTitleAndSeasonHint(raw)
            val parsed = parseTitleAndYear(strippedRaw)
            val cleanStripped = stripSeasonMarkersFromShowTitle(parsed.first)
            return when {
                cleanStripped.isNotBlank() && !isSeasonOnlyLabel(cleanStripped) -> cleanStripped to parsed.second
                isSeasonOnlyLabel(parsed.first) -> "" to parsed.second
                else -> parsed
            }
        }
        val fromFile = parseShowCandidate(filePrefix)
        val fromFolder = rawFolderCandidate?.let(::parseShowCandidate)
        val fromLibrary = libraryNameFallback?.let(::parseShowCandidate)
        return when {
            fromFolder != null && fromFolder.first.isNotBlank() -> {
                fromFolder.first to (fromFolder.second ?: fromFile.second)
            }
            fromFile.first.isNotBlank() -> fromFile
            fromLibrary != null && fromLibrary.first.isNotBlank() -> {
                fromLibrary.first to (fromLibrary.second ?: fromFile.second)
            }
            else -> listOfNotNull(rawFolderCandidate, libraryNameFallback, filePrefix)
                .map(::normalizeSeasonText)
                .firstOrNull { it.isNotEmpty() && !isSeasonOnlyLabel(it) }
                .orEmpty() to null
        }
    }

    private fun chooseBestTitleAndYear(
        fromFile: Pair<String, Int?>,
        fromDir: Pair<String, Int?>?,
    ): Pair<String, Int?> {
        if (fromDir == null || fromDir.first.isBlank()) return fromFile
        if (fromFile.first.isBlank()) return fromDir
        val fileLower = fromFile.first.lowercase()
        val isGenericFilename = fileLower in setOf("movie", "video", "main", "index", "film", "disc1", "cd1", "video ts") ||
            DVD_VOB_STEM_REGEX.matches(fileLower.replace(' ', '_')) ||
            fromFile.first.length <= 2
        if (isGenericFilename) return fromDir.first to (fromDir.second ?: fromFile.second)
        // Prefer directory title when directory explicitly includes a year and filename doesn't,
        // or when both refer to the same movie and directory has cleaner punctuation/casing.
        val year = fromFile.second ?: fromDir.second
        val dirClean = fromDir.first
        val fileClean = fromFile.first
        return if (normalizeTitleKey(dirClean) == normalizeTitleKey(fileClean)) {
            val chosen = if (dirClean.any { it.isUpperCase() } && !fileClean.any { it.isUpperCase() }) dirClean else fileClean
            chosen to year
        } else if (fromDir.second != null && fromFile.second == null) {
            dirClean to year
        } else {
            fileClean to year
        }
    }

    internal fun isGenericLibraryDir(dirName: String): Boolean {
        val lower = dirName.trim().lowercase()
        return lower in setOf(
            "movies", "movie", "films", "film", "cinema", "4k", "uhd", "4k movies", "uhd movies",
            "peliculas", "películas",
            "tv", "tv shows", "tvshows", "shows", "series", "series tv", "serie", "serie tv", "serietv",
            "telefilm", "anime", "cartoons", "cartoni", "cartoni animati", "media", "videos", "video",
            "downloads", "library", "kids", "documentaries", "documentari", "misc", "other",
        )
    }

    private fun stripLeadingBrackets(text: String): String =
        LEADING_BRACKET_GROUP.replace(text.trim(), "").trim()

    private fun cleanTitleText(raw: String): String {
        var s = ID_TAG_STRIP.replace(raw, " ")
        s = BRACKET_TECH_STRIP.replace(s, " ")
        // Replace dots/underscores with spaces (preserving acronyms like "S.H.I.E.L.D." when dots are single letters? keep simple and clean)
        s = s.replace('_', ' ').replace('.', ' ')
        s = MULTISPACE_REGEX.replace(s, " ").trim()
        s = s.trimEnd('-', '–', '—', ':', ',', '(', '[')
        return s.trim()
    }

    private fun cleanEpisodeTitle(rawSuffix: String): String? {
        var s = rawSuffix.trimStart('.', '_', '-', '–', '—', ' ', ':')
        if (s.isEmpty()) return null
        s = ID_TAG_STRIP.replace(s, " ")
        val stop = RELEASE_STOP_TOKEN.find(s)
        if (stop != null) {
            s = s.substring(0, stop.range.first)
        }
        s = BRACKET_TECH_STRIP.replace(s, " ")
        s = s.replace('_', ' ').replace('.', ' ')
        s = MULTISPACE_REGEX.replace(s, " ").trim().trimEnd('-', '–', '—', ':').trim()
        return s.takeIf { it.isNotEmpty() && !it.all(Char::isDigit) }
    }

    private fun normalizeIsoCode(token: String): String = when (token) {
        "eng", "english" -> "en"
        "ita", "italian" -> "it"
        "spa", "esp", "spanish" -> "es"
        "fra", "fre", "french" -> "fr"
        "deu", "ger", "german" -> "de"
        "por" -> "pt"
        "pob" -> "pt-br"
        "nld", "dut" -> "nl"
        "pol" -> "pl"
        "rus" -> "ru"
        "jpn" -> "ja"
        "kor" -> "ko"
        "zho", "chi", "chs", "cht" -> "zh"
        "ara" -> "ar"
        "tur" -> "tr"
        "swe" -> "sv"
        "nor" -> "no"
        "dan" -> "da"
        "fin" -> "fi"
        "ces", "cze" -> "cs"
        "slk" -> "sk"
        "hun" -> "hu"
        "ron" -> "ro"
        "ell", "gre" -> "el"
        "heb" -> "he"
        "vie" -> "vi"
        "tha" -> "th"
        "ukr" -> "uk"
        "hrv" -> "hr"
        "srp" -> "sr"
        "bul" -> "bg"
        "ind" -> "id"
        "hin" -> "hi"
        else -> token
    }
}
