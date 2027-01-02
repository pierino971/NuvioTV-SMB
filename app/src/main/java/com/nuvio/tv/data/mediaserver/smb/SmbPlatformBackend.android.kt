package com.nuvio.tv.data.mediaserver.smb

import android.content.Context
import android.net.wifi.WifiManager
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.tailscale.BridgeSmbTransport
import com.nuvio.tv.data.mediaserver.tailscale.TailscaleRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

internal class TailscaleFallbackSmbTransport(
    private val primary: SmbTransport,
    private val bridgeProvider: () -> SmbTransport,
    private val shouldUseFallbackForHost: (String) -> Boolean = { host ->
        TailscaleRepository.activeBridgeEndpoint() != null && TailscaleRepository.isTailscaleHost(host)
    },
) : SmbTransport {
    private val bridgePreferredHosts = ConcurrentHashMap.newKeySet<String>()
    private val bridgeStreamTokens = ConcurrentHashMap.newKeySet<String>()

    fun clearBridgePreferredHosts() {
        bridgePreferredHosts.clear()
    }

    override val isSupported: Boolean
        get() = primary.isSupported

    private fun isFallbackableError(err: Throwable): Boolean =
        err is ServerException && (err.failure == ServerFailure.UNREACHABLE || err.failure == ServerFailure.FAILED)

    private suspend fun <T> withBridgeEviction(key: String, op: suspend () -> T): T = try {
        op()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        if (err is ServerException && err.failure == ServerFailure.UNREACHABLE) {
            bridgePreferredHosts.remove(key)
            TailscaleRepository.refreshStatus()
        }
        throw err
    }

    private suspend fun <T> withHostFallback(host: String, op: suspend (SmbTransport) -> T): T {
        if (!shouldUseFallbackForHost(host)) {
            return op(primary)
        }
        val key = host.trim().lowercase()
        if (key in bridgePreferredHosts) {
            return withBridgeEviction(key) { op(bridgeProvider()) }
        }
        return try {
            op(primary)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            if (!isFallbackableError(err)) throw err
            val result = try {
                op(bridgeProvider())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (bridgeErr: Throwable) {
                err.addSuppressed(bridgeErr)
                throw err
            }
            bridgePreferredHosts.add(key)
            result
        }
    }

    override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
        withHostFallback(location.host) { it.testConnection(location, credentials) }

    override suspend fun listDirectory(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String
    ): List<SmbFileEntry> = withHostFallback(location.host) { it.listDirectory(location, credentials, relativePath) }

    override suspend fun readTextFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int
    ): String? = withHostFallback(location.host) { it.readTextFile(location, credentials, relativePath, maxBytes) }

    override suspend fun readBinaryFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int
    ): ByteArray? = withHostFallback(location.host) { it.readBinaryFile(location, credentials, relativePath, maxBytes) }

    override suspend fun listShares(
        host: String,
        port: Int,
        credentials: SmbCredentials
    ): List<SmbDiscoveredShare> {
        if (!shouldUseFallbackForHost(host)) {
            return primary.listShares(host, port, credentials)
        }
        val key = host.trim().lowercase()
        if (key in bridgePreferredHosts) {
            return withBridgeEviction(key) { bridgeProvider().listShares(host, port, credentials) }
        }
        val primaryShares = try {
            primary.listShares(host, port, credentials)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            if (!isFallbackableError(err)) throw err
            val fallbackShares = try {
                bridgeProvider().listShares(host, port, credentials)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (bridgeErr: Throwable) {
                err.addSuppressed(bridgeErr)
                throw err
            }
            bridgePreferredHosts.add(key)
            return fallbackShares
        }
        if (primaryShares.isNotEmpty()) return primaryShares
        return try {
            bridgeProvider().listShares(host, port, credentials)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptyList()
        }.also { fallbackShares ->
            if (fallbackShares.isNotEmpty()) {
                bridgePreferredHosts.add(key)
            }
        }
    }

    override suspend fun openStreamUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String,
        sizeBytes: Long?
    ): SmbStreamHandle {
        if (!shouldUseFallbackForHost(location.host)) {
            return primary.openStreamUrl(connectionId, location, credentials, relativePath, fileName, sizeBytes)
        }
        val key = location.host.trim().lowercase()
        if (key in bridgePreferredHosts) {
            return withBridgeEviction(key) {
                bridgeProvider().openStreamUrl(connectionId, location, credentials, relativePath, fileName, sizeBytes)
            }.also {
                bridgeStreamTokens.add(it.token)
            }
        }
        return try {
            primary.openStreamUrl(connectionId, location, credentials, relativePath, fileName, sizeBytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            if (!isFallbackableError(err)) throw err
            val handle = try {
                bridgeProvider().openStreamUrl(connectionId, location, credentials, relativePath, fileName, sizeBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (bridgeErr: Throwable) {
                err.addSuppressed(bridgeErr)
                throw err
            }
            bridgePreferredHosts.add(key)
            bridgeStreamTokens.add(handle.token)
            handle
        }
    }

    override fun buildArtworkUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String
    ): String? = primary.buildArtworkUrl(connectionId, location, credentials, relativePath)

    override fun releaseStream(token: String) {
        if (bridgeStreamTokens.remove(token)) {
            runCatching { bridgeProvider().releaseStream(token) }
        } else {
            primary.releaseStream(token)
        }
    }

    override fun releaseConnectionStreams(connectionId: String) {
        primary.releaseConnectionStreams(connectionId)
        if (TailscaleRepository.activeBridgeEndpoint() != null) {
            runCatching { bridgeProvider().releaseConnectionStreams(connectionId) }
        }
    }
}

internal object SmbPlatformBackend {
    @Volatile
    private var appContext: Context? = null

    private val bridgeTransportLazy = lazy {
        BridgeSmbTransport(
            endpointProvider = {
                TailscaleRepository.activeBridgeEndpoint()
                    ?: throw ServerException(ServerFailure.UNREACHABLE, "Tailscale disconnected")
            }
        )
    }

    private val jvmTransportLazy = lazy {
        JvmSmbTransport(
            artFallbackResolver = { location, credentials, relativePath, maxBytes ->
                if (TailscaleRepository.activeBridgeEndpoint() != null &&
                    TailscaleRepository.isTailscaleHost(location.host)
                ) {
                    runBlocking {
                        bridgeTransportLazy.value.readBinaryFile(location, credentials, relativePath, maxBytes)
                    }
                } else {
                    null
                }
            }
        )
    }

    private val fallbackTransportLazy = lazy {
        TailscaleFallbackSmbTransport(
            primary = jvmTransportLazy.value,
            bridgeProvider = { bridgeTransportLazy.value }
        )
    }

    private val transportLazy = lazy<SmbTransport> { fallbackTransportLazy.value }

    fun clearBridgePreferredHosts() {
        if (fallbackTransportLazy.isInitialized()) {
            fallbackTransportLazy.value.clearBridgePreferredHosts()
        }
    }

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
        clearBridgePreferredHosts()
        if (jvmTransportLazy.isInitialized()) {
            jvmTransportLazy.value.shutdown()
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
