package com.nuvio.tv.data.mediaserver.tailscale

import com.nuvio.tv.data.mediaserver.smb.SMB_DEFAULT_PORT
import com.nuvio.tv.data.mediaserver.smb.SmbConnectionCheck
import com.nuvio.tv.data.mediaserver.smb.SmbCredentials
import com.nuvio.tv.data.mediaserver.smb.SmbDiscoveredShare
import com.nuvio.tv.data.mediaserver.smb.SmbFileEntry
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbStreamHandle
import com.nuvio.tv.data.mediaserver.smb.SmbTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

internal class BridgeSmbTransport(
    private val endpointProvider: suspend () -> TailscaleBridgeEndpoint,
    private val httpClient: OkHttpClient? = null
) : SmbTransport {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientLock = Any()
    private val sharedHttpLazy = lazy { httpClient ?: TailscaleBridgeClient.defaultHttpClient() }
    private var cachedEndpoint: TailscaleBridgeEndpoint? = null
    private var cachedClient: TailscaleBridgeClient? = null

    override val isSupported: Boolean
        get() = TailscalePlatformBridge.isSupported || httpClient != null

    private suspend fun client(): TailscaleBridgeClient {
        val endpoint = endpointProvider()
        return synchronized(clientLock) {
            val existing = cachedClient
            if (existing != null && cachedEndpoint == endpoint) {
                existing
            } else {
                TailscaleBridgeClient(endpoint = endpoint, http = sharedHttpLazy.value).also {
                    cachedEndpoint = endpoint
                    cachedClient = it
                }
            }
        }
    }

    override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck {
        val serverName = client().smbTest(location, credentials)
        return SmbConnectionCheck(serverName = serverName.ifBlank { location.defaultDisplayName })
    }

    override suspend fun listDirectory(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String
    ): List<SmbFileEntry> = client().smbList(location, credentials, relativePath)

    override suspend fun readTextFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int
    ): String? = client().smbReadText(location, credentials, relativePath, maxBytes)

    override suspend fun readBinaryFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int
    ): ByteArray? = client().smbReadBinary(location, credentials, relativePath, maxBytes)

    override suspend fun listShares(
        host: String,
        port: Int,
        credentials: SmbCredentials
    ): List<SmbDiscoveredShare> = client().smbListShares(
        host = host,
        port = port.takeIf { it > 0 } ?: SMB_DEFAULT_PORT,
        credentials = credentials
    )

    override suspend fun openStreamUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String,
        sizeBytes: Long?
    ): SmbStreamHandle = client().smbOpenStream(
        connectionId = connectionId,
        location = location,
        credentials = credentials,
        relativePath = relativePath,
        fileName = fileName
    )

    override fun releaseStream(token: String) {
        cleanupScope.launch { runCatching { client().smbReleaseStream(token) } }
    }

    override fun releaseConnectionStreams(connectionId: String) {
        cleanupScope.launch { runCatching { client().smbReleaseConnection(connectionId) } }
    }
}
