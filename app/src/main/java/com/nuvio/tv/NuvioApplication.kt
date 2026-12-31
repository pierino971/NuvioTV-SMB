package com.nuvio.tv

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.NetworkFetcher
import coil3.network.okhttp.asNetworkClient
import com.nuvio.tv.core.image.CollectionCoverNetworkClient
import com.nuvio.tv.core.image.CustomPosterFallbackInterceptor
import com.nuvio.tv.core.image.HardwareBitmapSettingInterceptor
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.gif.GifDecoder
import coil3.gif.AnimatedImageDecoder
import coil3.svg.SvgDecoder
import coil3.request.crossfade
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.bitmapFactoryMaxParallelism

import okio.Path.Companion.toOkioPath
import com.nuvio.tv.core.branding.AppBrandingStorage
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.diagnostics.AppDiagnosticsPlatform
import com.nuvio.tv.core.diagnostics.SentryInitializer
import com.nuvio.tv.core.image.StaleWhileRevalidateCacheStrategy
import com.nuvio.tv.core.runtime.PluginRuntimeHooks
import com.nuvio.tv.core.sync.androidtv.AndroidTvChannelSyncService
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.core.network.NoDelaySocketFactory
import com.nuvio.tv.core.network.imageConnectivityChecker
import com.nuvio.tv.data.backup.BackupFilePlatform
import com.nuvio.tv.data.favorites.FavoritesStorage
import com.nuvio.tv.data.local.ImagePerformancePreferences
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.LocalMetadataSettingsDataStore
import com.nuvio.tv.data.local.SentrySettingsDataStore
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerUserStateProjection
import com.nuvio.tv.data.repository.CatalogRepositoryImpl
import com.nuvio.tv.data.mediaserver.plex.PlexArtworkInterceptor
import com.nuvio.tv.data.mediaserver.plex.PlexArtworkSigner
import com.nuvio.tv.data.mediaserver.silo.SiloArtworkInterceptor
import com.nuvio.tv.data.mediaserver.silo.SiloArtworkRefresher
import com.nuvio.tv.data.mediaserver.smb.SmbArtworkInterceptor
import com.nuvio.tv.data.mediaserver.smb.SmbArtworkLink
import com.nuvio.tv.data.mediaserver.smb.SmbLoopbackArtworkFetcherFactory
import com.nuvio.tv.data.mediaserver.smb.SmbPlatformBackend
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.tailscale.TailscalePlatformBridge
import com.nuvio.tv.data.mediaserver.tailscale.TailscaleRepository
import com.nuvio.tv.data.mediaserver.tailscale.TailscaleStorage
import com.nuvio.tv.data.repository.LibraryStatusAutomation
import com.nuvio.tv.data.simkl.SimklAnimeIdPreferenceHolder
import com.nuvio.tv.core.player.TrailerPlayerPool
import com.nuvio.tv.ui.components.trimBadgeImageCache
import com.nuvio.tv.ui.screens.home.HomeCatalogPrefetcher
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class NuvioApplication : Application(), SingletonImageLoader.Factory {

    @Inject lateinit var androidTvChannelSyncService: Lazy<AndroidTvChannelSyncService>
    @Inject lateinit var sentrySettingsDataStore: SentrySettingsDataStore
    @Inject lateinit var tmdbSettingsDataStore: TmdbSettingsDataStore
    @Inject lateinit var localMetadataSettingsDataStore: LocalMetadataSettingsDataStore
    @Inject lateinit var imagePerformancePreferences: ImagePerformancePreferences
    @Inject lateinit var simklAnimeIdPreferenceHolder: SimklAnimeIdPreferenceHolder
    @Inject lateinit var serverRepository: Lazy<ServerRepository>
    @Inject lateinit var serverUserStateProjection: Lazy<ServerUserStateProjection>
    @Inject lateinit var libraryStatusAutomation: Lazy<LibraryStatusAutomation>
    @Inject lateinit var plexArtworkSigner: Lazy<PlexArtworkSigner>
    @Inject lateinit var siloArtworkRefresher: Lazy<SiloArtworkRefresher>
    @Inject lateinit var homeCatalogPrefetcher: Lazy<HomeCatalogPrefetcher>

    private val appStartupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deferredServicesStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var imageLoaderInitialized = false
    private var createdActivityCount = 0
    private var startedActivityCount = 0

    fun startDeferredServices() {
        if (!deferredServicesStarted.compareAndSet(false, true)) return
        appStartupScope.launch {
            androidTvChannelSyncService.get().start()
        }
        appStartupScope.launch {
            libraryStatusAutomation.get().start()
        }
    }

    companion object {
        /**
         * Shared cookie jar for CloudStream extension HTTP requests.
         * Accessible so the player's OkHttpClient can share cookies
         * obtained during scraping (e.g., session tokens needed for playback).
         */
        val extensionCookieJar: CookieJar = object : CookieJar {
            private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                val hostCookies = store[url.host] ?: return emptyList()
                synchronized(hostCookies) {
                    return hostCookies.filter { cookie ->
                        cookie.expiresAt > System.currentTimeMillis()
                    }
                }
            }

            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                val hostCookies = store.getOrPut(url.host) { mutableListOf() }
                synchronized(hostCookies) {
                    cookies.forEach { newCookie ->
                        hostCookies.removeAll { it.name == newCookie.name }
                        hostCookies.add(newCookie)
                    }
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        // Before super.onCreate(): Hilt creates injected services there, and the budget is read once.
        MemoryBudget.init(this)
        AppDiagnosticsPlatform.initialize(this)
        AppDiagnostics.install()
        AppBrandingStorage.initialize(this)
        FavoritesStorage.initialize(this)
        BackupFilePlatform.initialize(this)
        TailscaleStorage.initialize(this)
        TailscalePlatformBridge.initialize(this)
        SmbPlatformBackend.initialize(this)
        super.onCreate()
        AppMemoryPressure.registerTrimHook("coil_main") { aggressive, _ ->
            if (!imageLoaderInitialized) return@registerTrimHook
            runCatching {
                val memCache = SingletonImageLoader.get(this).memoryCache ?: return@runCatching
                if (aggressive) memCache.clear() else memCache.trimToSize(memCache.maxSize / 3)
            }
        }
        AppMemoryPressure.registerTrimHook("coil_badges") { aggressive, _ ->
            trimBadgeImageCache(clear = aggressive)
        }
        AppMemoryPressure.registerTrimHook("smb_indexes") { _, excludeConnectionId ->
            SmbProvider.sharedOrNull?.evictMemoryIndexes(excludeConnectionId = excludeConnectionId)
        }
        AppMemoryPressure.registerTrimHook("trailer_pool") { _, _ ->
            runCatching { TrailerPlayerPool.yieldIfIdleIfInitialized() }
        }
        AppMemoryPressure.registerTrimHook("library_decode_cache") { aggressive, _ ->
            if (aggressive) {
                runCatching { LibraryPreferences.clearDecodeCacheIfInitialized() }
            }
        }
        AppMemoryPressure.registerTrimHook("server_matcher") { _, _ ->
            runCatching { ServerMatcher.clearIfInitialized() }
        }
        AppMemoryPressure.registerTrimHook("catalog_prefetch") { _, _ ->
            runCatching { CatalogRepositoryImpl.clearPrefetchedCatalogsIfInitialized() }
        }
        registerActivityLifecycleCallbacks(com.nuvio.tv.core.usenet.UsenetAppLifecycle())
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                createdActivityCount++
                if (startedActivityCount == 0) {
                    AppDiagnostics.markSessionForeground("activity:${activity.javaClass.simpleName}:created")
                }
                if (activity is MainActivity) {
                    appStartupScope.launch { homeCatalogPrefetcher.get().startIfNeeded() }
                    appStartupScope.launch { serverUserStateProjection.get().start() }
                    appStartupScope.launch { TailscaleRepository.restoreIfEnabled() }
                }
            }
            override fun onActivityStarted(activity: Activity) {
                startedActivityCount++
                if (startedActivityCount == 1) {
                    AppDiagnostics.markSessionForeground("activity:${activity.javaClass.simpleName}:started")
                }
            }
            override fun onActivityResumed(activity: Activity) {
                AppDiagnostics.recordBreadcrumb("activity:${activity.javaClass.simpleName}:resumed")
            }
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0 && !activity.isChangingConfigurations) {
                    AppDiagnostics.markSessionBackground()
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                createdActivityCount = (createdActivityCount - 1).coerceAtLeast(0)
                if (createdActivityCount == 0 && startedActivityCount == 0 && !activity.isChangingConfigurations) {
                    AppDiagnostics.markSessionBackground()
                }
            }
        })
        SentryInitializer.start(this, sentrySettingsDataStore)
        // Re-wrap after Sentry so AppDiagnostics writes last_crash.txt first before Sentry allocates under OOM.
        AppDiagnostics.ensureUncaughtHandlerFirst()
        // Ensure eager DataStore collection has started so TmdbApiKeyHolder & LocalMetadataConfigHolder are warmed before SMB scans.
        tmdbSettingsDataStore.settings.value
        localMetadataSettingsDataStore.settings.value
        PluginRuntimeHooks.onApplicationCreate(this)
        // Load locale synchronously so it's available before Activity.attachBaseContext.
        // SharedPreferences reads are fast (cached in memory after first access).
        val tag = getSharedPreferences("app_locale", Context.MODE_PRIVATE)
            .getString("locale_tag", null)
        LocaleCache.localeTag = tag ?: ""
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN || level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            val aggressive = level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL
            SmbProvider.sharedOrNull?.evictMemoryIndexes()
            trimBadgeImageCache(clear = aggressive)
            runCatching { ServerMatcher.clearIfInitialized() }
            runCatching { CatalogRepositoryImpl.clearPrefetchedCatalogsIfInitialized() }
            if (aggressive || level >= TRIM_MEMORY_UI_HIDDEN) {
                runCatching { LibraryPreferences.clearDecodeCacheIfInitialized() }
            }
            if (aggressive) {
                runCatching { TrailerPlayerPool.yieldIfIdleIfInitialized() }
            }
            if (imageLoaderInitialized) {
                runCatching {
                    val memCache = SingletonImageLoader.get(this).memoryCache ?: return@runCatching
                    if (aggressive) {
                        memCache.clear()
                    } else {
                        memCache.trimToSize(memCache.maxSize / 2)
                    }
                }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        SmbProvider.sharedOrNull?.evictMemoryIndexes()
        trimBadgeImageCache(clear = true)
        runCatching { LibraryPreferences.clearDecodeCacheIfInitialized() }
        runCatching { ServerMatcher.clearIfInitialized() }
        runCatching { CatalogRepositoryImpl.clearPrefetchedCatalogsIfInitialized() }
        runCatching { TrailerPlayerPool.yieldIfIdleIfInitialized() }
        if (imageLoaderInitialized) {
            runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
        }
    }

    @OptIn(coil3.annotation.ExperimentalCoilApi::class)
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun newImageLoader(context: android.content.Context): ImageLoader {
        imageLoaderInitialized = true
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        val totalRamMb = memoryInfo.totalMem / (1024 * 1024)
        val isLowRamDevice = totalRamMb <= 2048

        val imageOkHttpClient by lazy {
            val imageDispatcher = okhttp3.Dispatcher().apply {
                maxRequests = if (isLowRamDevice) 12 else 32
                maxRequestsPerHost = if (isLowRamDevice) 6 else 16
            }
            OkHttpClient.Builder()
                .dispatcher(imageDispatcher)
                .dns(IPv4FirstDns())
                .socketFactory(NoDelaySocketFactory)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .addInterceptor(PlexArtworkInterceptor { if (::plexArtworkSigner.isInitialized) plexArtworkSigner.get() else null })
                .addNetworkInterceptor(PlexArtworkInterceptor.Token { if (::plexArtworkSigner.isInitialized) plexArtworkSigner.get() else null })
                .addInterceptor(SiloArtworkInterceptor({ if (::siloArtworkRefresher.isInitialized) siloArtworkRefresher.get() else null }))
                .addInterceptor { chain ->
                    val request = chain.request()
                    if (SmbArtworkLink.isLoopbackArtworkUrl(request.url.toString())) {
                        // Allow sleeping NAS disks 30-45s to wake up and serve local SMB cover artwork.
                        chain.withConnectTimeout(30, TimeUnit.SECONDS)
                            .withReadTimeout(45, TimeUnit.SECONDS)
                            .proceed(request)
                    } else {
                        try {
                            chain.proceed(request)
                        } catch (e: java.net.SocketTimeoutException) {
                            chain.withConnectTimeout(3, TimeUnit.SECONDS)
                                .withReadTimeout(4, TimeUnit.SECONDS)
                                .proceed(request)
                        }
                    }
                }
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        // Dedicated loopback client without the 8s callTimeout so waking NAS disks have up to 45s+ to answer.
        val smbArtworkOkHttpClient by lazy {
            imageOkHttpClient.newBuilder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .callTimeout(75, TimeUnit.SECONDS)
                .build()
        }

        val imageLoaderRef: () -> ImageLoader = { SingletonImageLoader.get(this) }

        return ImageLoader.Builder(this)
            .components {
                add(HardwareBitmapSettingInterceptor { imagePerformancePreferences.hardwareBitmapsEnabled })
                add(CustomPosterFallbackInterceptor())
                add(
                    SmbArtworkInterceptor(
                        resolveLiveUrl = { connId, relPath ->
                            val provider = SmbProvider.sharedOrNull
                                ?: if (::serverRepository.isInitialized) {
                                    serverRepository.get().providers.firstOrNull { it.id == SmbProvider.ID } as? SmbProvider
                                } else {
                                    null
                                }
                            provider?.resolveArtworkUrl(connId, relPath)
                        }
                    )
                )
                add(SmbLoopbackArtworkFetcherFactory { smbArtworkOkHttpClient.asNetworkClient() })
                if (Build.VERSION.SDK_INT >= 28) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
                add(SvgDecoder.Factory())
                add(
                    NetworkFetcher.Factory(
                        networkClient = { CollectionCoverNetworkClient(imageOkHttpClient.asNetworkClient()) },
                        cacheStrategy = {
                            StaleWhileRevalidateCacheStrategy(
                                revalidationClient = { imageOkHttpClient },
                                imageLoaderProvider = imageLoaderRef,
                            )
                        },
                        connectivityChecker = ::imageConnectivityChecker,
                    )
                )
            }
            .memoryCache {
                val budgetHeapBytes = MemoryBudget.heapMb * 1024L * 1024L
                val maxCacheBytes = when {
                    // On API <= 25, Bitmap pixel buffers live directly on Java heap (FreeListSpace).
                    // Cap strictly to prevent fragmentation OOMs under largeHeap (e.g. 512MB BB2 PRO).
                    Build.VERSION.SDK_INT in 1..25 ->
                        minOf((budgetHeapBytes * 0.08).toLong(), 36L * 1024L * 1024L).coerceAtLeast(8L * 1024L * 1024L)
                    totalRamMb <= 2048 ->
                        minOf((budgetHeapBytes * 0.12).toLong(), 28L * 1024L * 1024L).coerceAtLeast(8L * 1024L * 1024L)
                    totalRamMb <= 3072 -> (budgetHeapBytes * 0.18).toLong()
                    else -> (budgetHeapBytes * 0.25).toLong()
                }
                MemoryCache.Builder()
                    .maxSizeBytes(maxCacheBytes)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(if (isLowRamDevice) 80L * 1024 * 1024 else 200L * 1024 * 1024)
                    .build()
            }
            .crossfade(false)
            .precision(coil3.size.Precision.INEXACT)
            .allowHardware(false)
            .allowRgb565(imagePerformancePreferences.rgb565Enabled || Build.VERSION.SDK_INT in 1..25)
            .bitmapFactoryMaxParallelism(if (isLowRamDevice) 2 else 4)
            .build()
    }
}
