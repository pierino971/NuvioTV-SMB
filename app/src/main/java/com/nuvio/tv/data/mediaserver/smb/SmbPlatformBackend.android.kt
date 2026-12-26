package com.nuvio.tv.data.mediaserver.smb

import android.content.Context
import android.net.wifi.WifiManager

internal object SmbPlatformBackend {
    @Volatile
    private var appContext: Context? = null

    private val transportLazy = lazy { JvmSmbTransport() }
    private val discoveryLazy = lazy {
        JvmSmbNetworkDiscovery(acquireMulticastLock = ::acquireAndroidMulticastLock)
    }

    val isSupported: Boolean = true

    val transport: SmbTransport
        get() = transportLazy.value

    val discovery: SmbNetworkDiscovery
        get() = discoveryLazy.value

    fun initialize(context: Context) {
        appContext = context.applicationContext
        SmbIndexStorage.initialize(context)
    }

    fun shutdown() {
        if (transportLazy.isInitialized()) {
            transportLazy.value.shutdown()
        }
    }

    private fun acquireAndroidMulticastLock(): () -> Unit {
        val ctx = appContext ?: return {}
        val wifiManager = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return {}
        val lock = runCatching {
            wifiManager.createMulticastLock("nuvio_smb_discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull() ?: return {}
        return {
            runCatching {
                if (lock.isHeld) lock.release()
            }
        }
    }
}
