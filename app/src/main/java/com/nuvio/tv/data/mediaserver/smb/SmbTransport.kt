package com.nuvio.tv.data.mediaserver.smb

internal interface SmbTransport {
    val isSupported: Boolean

    suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck

    suspend fun listDirectory(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String
    ): List<SmbFileEntry>

    suspend fun readTextFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int = 2 * 1024 * 1024
    ): String?

    suspend fun readBinaryFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int = 8 * 1024 * 1024
    ): ByteArray? = null

    suspend fun openStreamUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String,
        sizeBytes: Long?
    ): SmbStreamHandle

    fun buildArtworkUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String
    ): String? = null

    suspend fun listShares(
        host: String,
        port: Int = SMB_DEFAULT_PORT,
        credentials: SmbCredentials
    ): List<SmbDiscoveredShare> = emptyList()

    fun releaseStream(token: String)

    fun releaseConnectionStreams(connectionId: String)
}
