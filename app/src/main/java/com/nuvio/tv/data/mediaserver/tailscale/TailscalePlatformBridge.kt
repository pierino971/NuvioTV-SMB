package com.nuvio.tv.data.mediaserver.tailscale

import android.content.Context
import android.os.Build
import android.system.Os
import com.nuvio.tv.core.memory.AppMemoryPressure
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object TailscalePlatformBridge {
    internal const val CONSTRAINED_GO_MEM_LIMIT = "48MiB"
    internal const val DEFAULT_GO_MEM_LIMIT = "64MiB"
    internal const val ANDROID_GO_DEBUG = "asyncpreemptoff=1"

    private val mutex = Mutex()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var endpoint: TailscaleBridgeEndpoint? = null

    internal var envSetter: (key: String, value: String, overwrite: Boolean) -> Unit = { key, value, overwrite ->
        Os.setenv(key, value, overwrite)
    }
    internal var nativeLoader: () -> Boolean = AndroidTailscaleNativeBridge::ensureLoaded
    internal var nativeLoadErrorProvider: () -> String? = { AndroidTailscaleNativeBridge.loadError }
    internal var nativeStarter: (stateDir: String) -> String = AndroidTailscaleNativeBridge::nativeStart
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    val isSupported: Boolean
        get() {
            val ctx = appContext ?: return false
            if (AndroidTailscaleNativeBridge.isLoaded) return true
            if (AndroidTailscaleNativeBridge.loadError != null) return false
            return AndroidTailscaleNativeBridge.isBundled(ctx.applicationInfo?.nativeLibraryDir)
        }

    suspend fun ensureStarted(): TailscaleBridgeEndpoint = mutex.withLock {
        endpoint?.let { return@withLock it }
        withContext(ioDispatcher) {
            val ctx = checkNotNull(appContext) { "TailscalePlatformBridge not initialized." }
            val stateBase = File(ctx.filesDir, "tailscale").apply { mkdirs() }
            // Must run BEFORE System.loadLibrary("nuvio_tsbridge") so the Go runtime reads
            // GODEBUG, GOMEMLIMIT, TMPDIR, and HOME during shared-library initialization.
            ensureAndroidTailscaleEnv(stateBase)
            check(nativeLoader()) {
                val detail = nativeLoadErrorProvider()?.takeIf { it.isNotBlank() }
                if (detail != null) {
                    "Built-in Tailscale native library could not be loaded: $detail"
                } else {
                    "Built-in Tailscale native library is not bundled in this build."
                }
            }
            val stateDir = stateBase.absolutePath
            val raw = nativeStarter(stateDir)
            if (raw.startsWith("ERR|")) {
                error("Tailscale bridge start failed: ${raw.removePrefix("ERR|")}")
            }
            val parts = raw.split('|', limit = 3)
            check(parts.size == 3) { "Unexpected Tailscale bridge launch output: '$raw'" }
            val controlPort = parts[0].toInt()
            val socksPort = parts[1].toInt()
            val token = parts[2]
            TailscaleBridgeEndpoint(
                controlBaseUrl = "http://127.0.0.1:$controlPort",
                socksPort = socksPort,
                authToken = token,
                stateDir = stateDir
            ).also { endpoint = it }
        }
    }

    fun shutdown() {
        endpoint = null
        if (AndroidTailscaleNativeBridge.isLoaded) {
            runCatching { AndroidTailscaleNativeBridge.nativeStop() }
        }
    }

    fun defaultHostname(): String {
        val model = Build.MODEL.orEmpty().ifBlank { "androidtv" }
        return "nuviotv-$model"
    }

    internal fun ensureAndroidTailscaleEnv(baseDir: File) {
        val envDirs = mapOf(
            "TS_LOGS_DIR" to File(baseDir, "logs"),
            "HOME" to File(baseDir, "home"),
            "XDG_CACHE_HOME" to File(baseDir, "cache"),
            "XDG_CONFIG_HOME" to File(baseDir, "config"),
            "TMPDIR" to File(baseDir, "tmp")
        )
        envDirs.forEach { (key, dir) ->
            runCatching {
                dir.mkdirs()
                envSetter(key, dir.absolutePath, true)
            }
        }
        val goMemLimit = if (AppMemoryPressure.isConstrainedHeap()) {
            CONSTRAINED_GO_MEM_LIMIT
        } else {
            DEFAULT_GO_MEM_LIMIT
        }
        runCatching { envSetter("GODEBUG", ANDROID_GO_DEBUG, false) }
        runCatching { envSetter("GOMEMLIMIT", goMemLimit, false) }
    }

    internal fun resetForTest() {
        appContext = null
        endpoint = null
        envSetter = { key, value, overwrite -> Os.setenv(key, value, overwrite) }
        nativeLoader = AndroidTailscaleNativeBridge::ensureLoaded
        nativeLoadErrorProvider = { AndroidTailscaleNativeBridge.loadError }
        nativeStarter = AndroidTailscaleNativeBridge::nativeStart
        ioDispatcher = Dispatchers.IO
    }
}
