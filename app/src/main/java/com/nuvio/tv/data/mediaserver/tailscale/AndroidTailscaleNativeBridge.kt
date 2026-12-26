package com.nuvio.tv.data.mediaserver.tailscale

import java.io.File

internal object AndroidTailscaleNativeBridge {
    private val loadLock = Any()

    @Volatile
    var loadError: String? = null
        private set

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    private var attemptedLoad: Boolean = false

    fun isBundled(nativeLibraryDir: String?): Boolean {
        if (isLoaded) return true
        if (!nativeLibraryDir.isNullOrBlank()) {
            if (runCatching { File(nativeLibraryDir, "libnuvio_tsbridge.so").isFile }.getOrDefault(false)) {
                return true
            }
        }
        return runCatching {
            val loader = AndroidTailscaleNativeBridge::class.java.classLoader as? dalvik.system.BaseDexClassLoader
            val libPath = loader?.findLibrary("nuvio_tsbridge")
            !libPath.isNullOrBlank()
        }.getOrDefault(false)
    }

    fun ensureLoaded(): Boolean {
        if (isLoaded) return true
        if (attemptedLoad) return false
        return synchronized(loadLock) {
            if (isLoaded) return@synchronized true
            if (attemptedLoad) return@synchronized false
            attemptedLoad = true
            try {
                System.loadLibrary("nuvio_tsbridge")
                isLoaded = true
                loadError = null
                true
            } catch (t: Throwable) {
                loadError = t.message ?: t::class.simpleName ?: "Unknown JNI load failure"
                isLoaded = false
                false
            }
        }
    }

    external fun nativeStart(stateDir: String): String

    external fun nativeStop()
}
