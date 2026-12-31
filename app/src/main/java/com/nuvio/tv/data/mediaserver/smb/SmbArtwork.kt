package com.nuvio.tv.data.mediaserver.smb

import coil3.annotation.ExperimentalCoilApi
import coil3.fetch.Fetcher
import coil3.intercept.Interceptor
import coil3.network.CacheStrategy
import coil3.network.ConnectivityChecker
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.request.ImageResult
import coil3.request.Options
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object SmbArtworkLink {
    internal const val PATH_PREFIX = "/smb-art/"
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "tbn")

    fun isArtworkExtension(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    fun isLoopbackArtworkUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return parse(url) != null
    }

    fun cacheKey(connectionId: String, relativePath: String, version: String? = null): String {
        val norm = normalizeSmbRelativePath(relativePath)
        val cleanVersion = version?.trim()?.takeIf { it.isNotEmpty() }
        return if (cleanVersion != null) {
            "smb-art:$connectionId:$norm:$cleanVersion"
        } else {
            "smb-art:$connectionId:$norm"
        }
    }

    /**
     * Stable comparison key for artwork URLs: ignores ephemeral loopback port and session token
     * differences for local SMB artwork while still distinguishing path or version fingerprint changes.
     */
    fun semanticKey(url: String?): String? {
        val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = parse(trimmed) ?: return trimmed
        val version = extractQueryParam(trimmed, "v")?.takeIf { it.isNotBlank() }
        return cacheKey(parsed.first, parsed.second, version)
    }

    fun buildUrl(
        port: Int,
        connectionId: String,
        relativePath: String,
        sessionToken: String,
        version: String? = null
    ): String {
        val norm = normalizeSmbRelativePath(relativePath)
        val encodedConnId = URLEncoder.encode(connectionId, "UTF-8").replace("+", "%20")
        val encodedPath = encodeBase64UrlNoPad(norm.encodeToByteArray())
        val fileName = norm.substringAfterLast('/').ifBlank { "poster.jpg" }
        val encodedFileName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        val base = "http://127.0.0.1:$port$PATH_PREFIX$encodedConnId/$encodedPath/$encodedFileName?t=$sessionToken"
        return withVersion(base, version)
    }

    fun withVersion(url: String, version: String?): String {
        val cleanVersion = version?.trim()?.takeIf { it.isNotEmpty() } ?: return url
        if (extractQueryParam(url, "v") != null) return url
        val sep = if ('?' in url) '&' else '?'
        return "$url${sep}v=${URLEncoder.encode(cleanVersion, "UTF-8")}"
    }

    fun parse(url: String): Pair<String, String>? {
        if (!url.startsWith("http://127.0.0.1:", ignoreCase = true)) return null
        val afterAuthority = url.indexOf('/', startIndex = "http://127.0.0.1:".length)
        if (afterAuthority < 0) return null
        val pathOnly = url.substring(afterAuthority).substringBefore('?').substringBefore('#')
        return parsePath(pathOnly)
    }

    fun parsePath(rawPath: String): Pair<String, String>? {
        if (!rawPath.startsWith(PATH_PREFIX)) return null
        val remainder = rawPath.removePrefix(PATH_PREFIX)
        val segments = remainder.split('/')
        if (segments.size < 2) return null
        val connId = runCatching { URLDecoder.decode(segments[0], "UTF-8") }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val decodedBytes = decodeBase64Url(segments[1]) ?: return null
        val relPath = runCatching {
            normalizeSmbRelativePath(decodedBytes.decodeToString())
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return connId to relPath
    }

    fun extractQueryParam(rawTarget: String, name: String): String? {
        val query = rawTarget.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            if (key == name) return if (eq >= 0) pair.substring(eq + 1) else ""
        }
        return null
    }

    private const val BASE64_URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    internal fun encodeBase64UrlNoPad(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0

            out.append(BASE64_URL_ALPHABET[b0 ushr 2])
            out.append(BASE64_URL_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) out.append(BASE64_URL_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            if (hasB2) out.append(BASE64_URL_ALPHABET[b2 and 0x3F])
            i += 3
        }
        return out.toString()
    }

    internal fun decodeBase64Url(encoded: String): ByteArray? {
        if (encoded.isEmpty()) return ByteArray(0)
        val trimmed = encoded.trimEnd('=')
        if (trimmed.length % 4 == 1) return null
        val outLen = (trimmed.length * 3) / 4
        val out = ByteArray(outLen)
        var outIdx = 0
        var i = 0
        while (i < trimmed.length) {
            val c0 = decodeChar(trimmed[i])
            val c1 = if (i + 1 < trimmed.length) decodeChar(trimmed[i + 1]) else -1
            if (c0 < 0 || c1 < 0) return null
            val c2 = if (i + 2 < trimmed.length) decodeChar(trimmed[i + 2]) else -2
            val c3 = if (i + 3 < trimmed.length) decodeChar(trimmed[i + 3]) else -2
            if (c2 == -1 || c3 == -1) return null

            val v2 = if (c2 >= 0) c2 else 0
            val v3 = if (c3 >= 0) c3 else 0
            val triple = (c0 shl 18) or (c1 shl 12) or (v2 shl 6) or v3

            if (outIdx < outLen) out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            if (c2 >= 0 && outIdx < outLen) out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
            if (c3 >= 0 && outIdx < outLen) out[outIdx++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun decodeChar(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch.code - 'A'.code
        in 'a'..'z' -> ch.code - 'a'.code + 26
        in '0'..'9' -> ch.code - '0'.code + 52
        '-', '+' -> 62
        '_', '/' -> 63
        else -> -1
    }
}

class SmbArtworkInterceptor(
    private val resolveDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val resolveLiveUrl: (connectionId: String, relativePath: String) -> String? = { connId, relPath ->
        SmbProvider.sharedOrNull?.resolveArtworkUrl(connId, relPath)
    }
) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String ?: return chain.proceed()
        val (connectionId, relativePath) = SmbArtworkLink.parse(url) ?: return chain.proceed()
        val version = SmbArtworkLink.extractQueryParam(url, "v")?.takeIf { it.isNotBlank() }
        val cacheKey = SmbArtworkLink.cacheKey(connectionId, relativePath, version)
        val resolvedLiveUrl = withContext(resolveDispatcher) {
            resolveLiveUrl(connectionId, relativePath)
        }
        val liveUrl = if (resolvedLiveUrl != null) {
            SmbArtworkLink.withVersion(resolvedLiveUrl, version)
        } else {
            url
        }
        val rewritten = request.newBuilder()
            .data(liveUrl)
            .diskCacheKey(request.diskCacheKey ?: cacheKey)
            .memoryCacheKey(request.memoryCacheKey ?: cacheKey)
            .build()
        return chain.withRequest(rewritten).proceed()
    }
}

/**
 * Dedicated Coil fetcher for `http://127.0.0.1:<port>/smb-art/...` URLs so local NAS artwork
 * bypasses [com.nuvio.tv.core.network.imageConnectivityChecker] offline checks and SWR background
 * revalidation (LAN-only / VPN / waking sleeping disks).
 */
@OptIn(ExperimentalCoilApi::class)
class SmbLoopbackArtworkFetcherFactory(
    private val networkClient: () -> NetworkClient
) : Fetcher.Factory<coil3.Uri> {
    private val delegate = NetworkFetcher.Factory(
        networkClient = networkClient,
        cacheStrategy = { CacheStrategy.DEFAULT },
        connectivityChecker = { ConnectivityChecker.ONLINE }
    )

    override fun create(data: coil3.Uri, options: Options, imageLoader: coil3.ImageLoader): Fetcher? {
        if (!SmbArtworkLink.isLoopbackArtworkUrl(data.toString())) return null
        return delegate.create(data, options, imageLoader)
    }
}
