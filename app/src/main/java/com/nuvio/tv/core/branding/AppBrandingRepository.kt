package com.nuvio.tv.core.branding

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

object AppBrandingRepository {
    internal const val MAX_LOGO_DOWNLOAD_BYTES = 8 * 1024 * 1024

    private val lock = Any()
    private val _state = MutableStateFlow(AppBrandingState())
    val state: StateFlow<AppBrandingState> = _state.asStateFlow()

    @Volatile
    private var cachedBitmap: Bitmap? = null

    @Volatile
    private var cachedBitmapVersion: Long = -1L

    @Volatile
    private var cachedBitmapPath: String? = null

    private var loaded = false

    internal var storageLoader: () -> AppBrandingState = AppBrandingStorage::load
    internal var storageSaver: (AppBrandingState) -> Unit = AppBrandingStorage::save
    internal var logoExistsCheck: (String) -> Boolean = AppBrandingStorage::customLogoExists
    internal var logoDeleter: (String?) -> Unit = AppBrandingStorage::deleteCustomLogo
    internal var logoBytesSaver: suspend (ByteArray) -> AppBrandingLogoImportResult =
        AppBrandingStorage::saveCustomLogoBytes
    internal var nowMsProvider: () -> Long = System::currentTimeMillis

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun ensureLoaded() {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val raw = runCatching { storageLoader() }.getOrDefault(AppBrandingState())
            val sanitizedLogoPath = raw.customLogoPath
                ?.takeIf { it.isNotBlank() && runCatching { logoExistsCheck(it) }.getOrDefault(false) }
            val sanitizedName = normalizeCustomAppName(raw.customAppName)
            _state.value = raw.copy(
                customAppName = sanitizedName,
                customLogoPath = sanitizedLogoPath
            )
        }
    }

    fun effectiveAppName(): String {
        ensureLoaded()
        return _state.value.effectiveAppName
    }

    fun currentCustomLogoBitmap(): Bitmap? {
        ensureLoaded()
        val current = _state.value
        val path = current.customLogoPath ?: return null
        if (cachedBitmapPath == path && cachedBitmapVersion == current.logoVersion && cachedBitmap != null) {
            return cachedBitmap
        }
        val decoded = AppBrandingStorage.loadCustomLogoBitmap(path)
        synchronized(lock) {
            cachedBitmap = decoded
            cachedBitmapPath = path
            cachedBitmapVersion = current.logoVersion
        }
        return decoded
    }

    fun clearBitmapCache() {
        synchronized(lock) {
            cachedBitmap = null
            cachedBitmapPath = null
            cachedBitmapVersion = -1L
        }
    }

    fun setCustomAppName(rawName: String?) {
        ensureLoaded()
        val normalized = normalizeCustomAppName(rawName)
        updateAndPersist { current -> current.copy(customAppName = normalized) }
    }

    fun setLogoMode(mode: AppBrandingLogoMode) {
        ensureLoaded()
        updateAndPersist { current -> current.copy(logoMode = mode) }
    }

    suspend fun importCustomLogoFromPicker(): AppBrandingLogoImportResult {
        ensureLoaded()
        val result = AppBrandingStorage.pickAndSaveCustomLogo()
        if (result is AppBrandingLogoImportResult.Success) {
            applyImportedLogoPath(result.savedPath)
        }
        return result
    }

    suspend fun importCustomLogoBytes(bytes: ByteArray): AppBrandingLogoImportResult {
        ensureLoaded()
        val result = logoBytesSaver(bytes)
        if (result is AppBrandingLogoImportResult.Success) {
            applyImportedLogoPath(result.savedPath)
        }
        return result
    }

    suspend fun importCustomLogoFromUrl(
        rawUrl: String,
        fetcher: suspend (url: String, maxBytes: Int) -> Result<ByteArray> = ::defaultFetchBytes
    ): AppBrandingLogoImportResult {
        ensureLoaded()
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return AppBrandingLogoImportResult.Error("Please enter a valid http:// or https:// image URL.")
        }
        val bytes = try {
            fetcher(trimmed, MAX_LOGO_DOWNLOAD_BYTES).getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            return AppBrandingLogoImportResult.Error(err.message ?: "Failed to download logo image.")
        }
        if (bytes.isEmpty()) {
            return AppBrandingLogoImportResult.Error("Downloaded image file was empty.")
        }
        if (bytes.size > MAX_LOGO_DOWNLOAD_BYTES) {
            return AppBrandingLogoImportResult.Error("Image file is too large (maximum 8 MB).")
        }
        return importCustomLogoBytes(bytes)
    }

    fun removeCustomLogo() {
        ensureLoaded()
        val oldPath = _state.value.customLogoPath
        runCatching { logoDeleter(oldPath) }
        clearBitmapCache()
        updateAndPersist { current ->
            current.copy(
                customLogoPath = null,
                logoMode = if (current.logoMode == AppBrandingLogoMode.CUSTOM_IMAGE) {
                    AppBrandingLogoMode.AUTO
                } else {
                    current.logoMode
                },
                logoVersion = nextLogoVersion(current.logoVersion)
            )
        }
    }

    fun resetToDefault() {
        ensureLoaded()
        val oldPath = _state.value.customLogoPath
        runCatching { logoDeleter(oldPath) }
        clearBitmapCache()
        synchronized(lock) {
            val next = AppBrandingState(logoVersion = nextLogoVersion(_state.value.logoVersion))
            _state.value = next
            runCatching { storageSaver(next) }
        }
    }

    internal fun normalizeCustomAppName(raw: String?): String? {
        val cleaned = raw?.trim()?.replace(Regex("\\s+"), " ")?.take(MAX_CUSTOM_APP_NAME_LENGTH)
        return cleaned?.takeIf { it.isNotEmpty() && it != DEFAULT_APP_BRAND_NAME }
    }

    internal fun resetForTest(state: AppBrandingState = AppBrandingState()) {
        clearBitmapCache()
        synchronized(lock) {
            loaded = true
            _state.value = state
        }
    }

    private fun applyImportedLogoPath(path: String) {
        clearBitmapCache()
        updateAndPersist { current ->
            current.copy(
                customLogoPath = path,
                logoMode = if (current.logoMode == AppBrandingLogoMode.DEFAULT_LOGO) {
                    AppBrandingLogoMode.AUTO
                } else {
                    current.logoMode
                },
                logoVersion = nextLogoVersion(current.logoVersion)
            )
        }
    }

    private fun updateAndPersist(transform: (AppBrandingState) -> AppBrandingState) {
        synchronized(lock) {
            val next = transform(_state.value)
            _state.value = next
            runCatching { storageSaver(next) }
        }
    }

    private fun nextLogoVersion(current: Long): Long {
        val now = nowMsProvider()
        return if (now > current) now else current + 1L
    }

    private suspend fun defaultFetchBytes(url: String, maxBytes: Int): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "image/*")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("Image server returned HTTP ${response.code}.")
                    }
                    val body = response.body
                    val contentLength = body.contentLength()
                    if (contentLength > maxBytes) {
                        error("Image file is too large (maximum 8 MB).")
                    }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > maxBytes) {
                                error("Image file is too large (maximum 8 MB).")
                            }
                            out.write(buf, 0, read)
                        }
                    }
                    out.toByteArray()
                }
            }
        }
}
