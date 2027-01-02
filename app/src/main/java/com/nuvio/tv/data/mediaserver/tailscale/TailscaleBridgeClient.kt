package com.nuvio.tv.data.mediaserver.tailscale

import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.smb.SmbCredentials
import com.nuvio.tv.data.mediaserver.smb.SmbDiscoveredShare
import com.nuvio.tv.data.mediaserver.smb.SmbFileEntry
import com.nuvio.tv.data.mediaserver.smb.SmbLocation
import com.nuvio.tv.data.mediaserver.smb.SmbStreamHandle
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
internal data class BridgeStatusDto(
    @SerialName("state") val state: String = "stopped",
    @SerialName("authUrl") val authUrl: String? = null,
    @SerialName("selfIp") val selfIp: String? = null,
    @SerialName("hostname") val hostname: String? = null,
    @SerialName("tailnetName") val tailnetName: String? = null,
    @SerialName("socksPort") val socksPort: Int = 0,
    @SerialName("peers") val peers: List<TailscalePeer> = emptyList(),
    @SerialName("error") val error: String? = null,
    @SerialName("lastDialError") val lastDialError: String? = null,
    @SerialName("recentLogs") val recentLogs: List<String> = emptyList()
)

@Serializable
private data class BridgeProbeRequestDto(
    @SerialName("host") val host: String,
    @SerialName("port") val port: Int = 445
)

@Serializable
private data class BridgeStartRequestDto(
    @SerialName("stateDir") val stateDir: String,
    @SerialName("hostname") val hostname: String,
    @SerialName("authKey") val authKey: String = ""
)

@Serializable
internal data class BridgeSmbTargetRequestDto(
    @SerialName("host") val host: String,
    @SerialName("port") val port: Int,
    @SerialName("share") val share: String = "",
    @SerialName("basePath") val basePath: String = "",
    @SerialName("username") val username: String = "",
    @SerialName("password") val password: String = "",
    @SerialName("domain") val domain: String = "",
    @SerialName("guest") val guest: Boolean = false,
    @SerialName("relativePath") val relativePath: String = "",
    @SerialName("maxBytes") val maxBytes: Int = 0,
    @SerialName("connectionId") val connectionId: String = "",
    @SerialName("fileName") val fileName: String = ""
)

@Serializable
internal data class BridgeSmbEntryDto(
    @SerialName("relativePath") val relativePath: String,
    @SerialName("name") val name: String,
    @SerialName("isDirectory") val isDirectory: Boolean,
    @SerialName("sizeBytes") val sizeBytes: Long,
    @SerialName("lastModifiedEpochMs") val lastModifiedEpochMs: Long
)

@Serializable
internal data class BridgeSmbReadTextDto(
    @SerialName("found") val found: Boolean = false,
    @SerialName("content") val content: String? = null
)

@Serializable
internal data class BridgeSmbShareDto(
    @SerialName("name") val name: String,
    @SerialName("comment") val comment: String = ""
)

@Serializable
internal data class BridgeSmbStreamDto(
    @SerialName("token") val token: String,
    @SerialName("url") val url: String
)

@Serializable
internal data class BridgeSmbTestDto(
    @SerialName("serverName") val serverName: String = ""
)

@Serializable
private data class BridgeReleaseStreamDto(
    @SerialName("token") val token: String
)

@Serializable
private data class BridgeReleaseConnectionDto(
    @SerialName("connectionId") val connectionId: String
)

@Serializable
private data class BridgeErrorDto(
    @SerialName("failure") val failure: String? = null,
    @SerialName("message") val message: String? = null,
    @SerialName("error") val error: String? = null
)

internal class TailscaleBridgeClient(
    private val endpoint: TailscaleBridgeEndpoint,
    private val http: OkHttpClient = defaultHttpClient()
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun status(): BridgeStatusDto = getJson("/v1/status")

    suspend fun start(hostname: String, authKey: String = ""): BridgeStatusDto =
        postJson(
            "/v1/start",
            BridgeStartRequestDto(
                stateDir = endpoint.stateDir,
                hostname = hostname,
                authKey = authKey.trim()
            )
        )

    suspend fun stop(): BridgeStatusDto = postEmpty("/v1/stop")

    suspend fun logout(): BridgeStatusDto = postEmpty("/v1/logout")

    suspend fun probe(host: String, port: Int = 445): TailscaleProbeResult =
        postJson("/v1/probe", BridgeProbeRequestDto(host = host, port = port))

    suspend fun smbTest(location: SmbLocation, credentials: SmbCredentials): String {
        val res: BridgeSmbTestDto = postJson("/v1/smb/test", targetRequest(location, credentials))
        return res.serverName
    }

    suspend fun smbList(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String
    ): List<SmbFileEntry> {
        val res: List<BridgeSmbEntryDto> = postJson(
            "/v1/smb/list",
            targetRequest(location, credentials, relativePath = relativePath)
        )
        return res.map { entry ->
            SmbFileEntry(
                relativePath = entry.relativePath,
                name = entry.name,
                isDirectory = entry.isDirectory,
                sizeBytes = entry.sizeBytes,
                lastModifiedEpochMs = entry.lastModifiedEpochMs
            )
        }
    }

    suspend fun smbReadText(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int
    ): String? {
        val res: BridgeSmbReadTextDto = postJson(
            "/v1/smb/read-text",
            targetRequest(location, credentials, relativePath = relativePath, maxBytes = maxBytes)
        )
        return if (res.found) res.content else null
    }

    private val binaryHttp: OkHttpClient by lazy {
        http.newBuilder()
            .callTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    suspend fun smbReadBinary(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int
    ): ByteArray? = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(
            targetRequest(location, credentials, relativePath = relativePath, maxBytes = maxBytes)
        ).toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url("${endpoint.controlBaseUrl}/v1/smb/read-binary")
            .header("X-Nuvio-Bridge-Token", endpoint.authToken)
            .post(payload)
            .build()
        binaryHttp.newCall(request).execute().use { response ->
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) {
                throw mapBridgeHttpError(response.body?.string().orEmpty())
            }
            response.body?.bytes()
        }
    }

    suspend fun smbListShares(
        host: String,
        port: Int,
        credentials: SmbCredentials
    ): List<SmbDiscoveredShare> {
        val res: List<BridgeSmbShareDto> = postJson(
            "/v1/smb/list-shares",
            BridgeSmbTargetRequestDto(
                host = host,
                port = port,
                username = credentials.username,
                password = credentials.password,
                domain = credentials.domain,
                guest = credentials.isGuest
            )
        )
        return res.map { SmbDiscoveredShare(name = it.name, comment = it.comment) }
    }

    suspend fun smbOpenStream(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String
    ): SmbStreamHandle {
        val res: BridgeSmbStreamDto = postJson(
            "/v1/smb/open-stream",
            targetRequest(
                location = location,
                credentials = credentials,
                relativePath = relativePath,
                connectionId = connectionId,
                fileName = fileName
            )
        )
        return SmbStreamHandle(token = res.token, url = res.url)
    }

    suspend fun smbReleaseStream(token: String) {
        postJson<BridgeReleaseStreamDto, Map<String, Boolean>>(
            "/v1/smb/release-stream",
            BridgeReleaseStreamDto(token)
        )
    }

    suspend fun smbReleaseConnection(connectionId: String) {
        postJson<BridgeReleaseConnectionDto, Map<String, Boolean>>(
            "/v1/smb/release-connection",
            BridgeReleaseConnectionDto(connectionId)
        )
    }

    private fun targetRequest(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String = "",
        maxBytes: Int = 0,
        connectionId: String = "",
        fileName: String = ""
    ): BridgeSmbTargetRequestDto = BridgeSmbTargetRequestDto(
        host = location.host,
        port = location.port,
        share = location.share,
        basePath = location.basePath,
        username = credentials.username,
        password = credentials.password,
        domain = credentials.domain,
        guest = credentials.isGuest,
        relativePath = relativePath,
        maxBytes = maxBytes,
        connectionId = connectionId,
        fileName = fileName
    )

    private suspend inline fun <reified Res> getJson(path: String): Res = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${endpoint.controlBaseUrl}$path")
            .header("X-Nuvio-Bridge-Token", endpoint.authToken)
            .get()
            .build()
        executeJson(request)
    }

    private suspend inline fun <reified Req, reified Res> postJson(path: String, req: Req): Res =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(req).toRequestBody(JSON_MEDIA_TYPE)
            val request = Request.Builder()
                .url("${endpoint.controlBaseUrl}$path")
                .header("X-Nuvio-Bridge-Token", endpoint.authToken)
                .post(payload)
                .build()
            executeJson(request)
        }

    private suspend inline fun <reified Res> postEmpty(path: String): Res = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${endpoint.controlBaseUrl}$path")
            .header("X-Nuvio-Bridge-Token", endpoint.authToken)
            .post(ByteArray(0).toRequestBody(null))
            .build()
        executeJson(request)
    }

    private inline fun <reified Res> executeJson(request: Request): Res {
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw mapBridgeHttpError(body)
            }
            return json.decodeFromString(body)
        }
    }

    private fun mapBridgeHttpError(body: String): ServerException {
        val dto = runCatching { json.decodeFromString<BridgeErrorDto>(body) }.getOrNull()
        val failure = when (dto?.failure) {
            "AUTH_REQUIRED" -> ServerFailure.AUTH_REQUIRED
            "FORBIDDEN" -> ServerFailure.FORBIDDEN
            "NOT_FOUND" -> ServerFailure.NOT_FOUND
            "UNREACHABLE" -> ServerFailure.UNREACHABLE
            else -> ServerFailure.FAILED
        }
        return ServerException(failure, dto?.message ?: dto?.error ?: body.ifBlank { "Bridge error" })
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(65, TimeUnit.SECONDS)
            .build()
    }
}
