package com.nuvio.tv.data.mediaserver.tailscale

import android.util.Log
import com.nuvio.tv.data.mediaserver.smb.SmbPlatformBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

object TailscaleRepository {
    private const val TAG = "TailscaleRepository"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _uiState = MutableStateFlow(
        TailscaleUiState(
            isSupported = TailscalePlatformBridge.isSupported,
            state = if (TailscalePlatformBridge.isSupported) {
                TailscaleConnectionState.STOPPED
            } else {
                TailscaleConnectionState.UNAVAILABLE
            }
        )
    )
    val uiState: StateFlow<TailscaleUiState> = _uiState.asStateFlow()

    private val _recentLogs = MutableStateFlow<List<String>>(emptyList())
    val recentLogs: StateFlow<List<String>> = _recentLogs.asStateFlow()

    private val lifecycleMutex = Mutex()
    private var client: TailscaleBridgeClient? = null
    private var activeEndpoint: TailscaleBridgeEndpoint? = null
    private var pollJob: Job? = null

    @Volatile
    private var onIndexNotify: (() -> Unit)? = null

    fun attachIndexNotifier(notifier: () -> Unit) {
        onIndexNotify = notifier
    }

    fun restoreIfEnabled() {
        val supported = TailscalePlatformBridge.isSupported
        if (_uiState.value.isSupported != supported) {
            _uiState.value = stoppedState()
        }
        if (!supported) return
        if (!TailscaleStorage.readAutoConnect()) return
        scope.launch { connect(TailscaleStorage.readSavedAuthKey()) }
    }

    suspend fun connect(authKey: String = ""): TailscaleUiState = lifecycleMutex.withLock {
        if (!TailscalePlatformBridge.isSupported) {
            return@withLock _uiState.value
        }
        val effectiveAuthKey = authKey.trim()
        if (effectiveAuthKey.isNotEmpty()) {
            TailscaleStorage.writeSavedAuthKey(effectiveAuthKey)
        }
        _uiState.update {
            it.copy(
                isSupported = true,
                state = TailscaleConnectionState.STARTING,
                errorMessage = null
            )
        }
        try {
            val bridgeClient = ensureClient()
            TailscaleStorage.writeAutoConnect(true)
            val dto = bridgeClient.start(
                hostname = TailscalePlatformBridge.defaultHostname(),
                authKey = effectiveAuthKey
            )
            applySnapshot(dto)
            ensurePolling()
            _uiState.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            runCatching { Log.w(TAG, "Failed to start built-in Tailscale", error) }
            client = null
            activeEndpoint = null
            val next = TailscaleUiState(
                isSupported = true,
                state = TailscaleConnectionState.ERROR,
                errorMessage = error.message
            )
            _uiState.value = next
            next
        }
    }

    suspend fun disconnect(): TailscaleUiState = lifecycleMutex.withLock {
        TailscaleStorage.writeAutoConnect(false)
        stopPolling()
        SmbPlatformBackend.clearBridgePreferredHosts()
        val bridgeClient = client ?: return@withLock stoppedState().also { _uiState.value = it }
        try {
            val dto = bridgeClient.stop()
            applySnapshot(dto)
            _uiState.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            stoppedState().also { _uiState.value = it }
        }
    }

    suspend fun logout(): TailscaleUiState = lifecycleMutex.withLock {
        TailscaleStorage.writeAutoConnect(false)
        TailscaleStorage.writeSavedAuthKey("")
        stopPolling()
        SmbPlatformBackend.clearBridgePreferredHosts()
        val bridgeClient = ensureClientOrNull() ?: return@withLock stoppedState().also { _uiState.value = it }
        try {
            val dto = bridgeClient.logout()
            applySnapshot(dto)
            _uiState.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            runCatching { Log.w(TAG, "Failed to logout of built-in Tailscale", error) }
            stoppedState().also { _uiState.value = it }
        }
    }

    fun shutdown() {
        stopPolling()
        client = null
        activeEndpoint = null
        SmbPlatformBackend.clearBridgePreferredHosts()
        TailscalePlatformBridge.shutdown()
    }

    fun activeSocksEndpoint(): Pair<Int, String>? {
        val current = _uiState.value
        val endpoint = activeEndpoint ?: return null
        if (current.state != TailscaleConnectionState.CONNECTED) return null
        val port = current.socksPort?.takeIf { it > 0 } ?: endpoint.socksPort
        if (port <= 0 || endpoint.authToken.isBlank()) return null
        return port to endpoint.authToken
    }

    internal fun activeBridgeEndpoint(): TailscaleBridgeEndpoint? {
        val current = _uiState.value
        if (current.state != TailscaleConnectionState.CONNECTED) return null
        return activeEndpoint
    }

    fun lastDialError(): String? = _uiState.value.lastDialError

    suspend fun probePeer(host: String, port: Int = 445): TailscaleProbeResult {
        val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
        val formattedHost = if (':' in cleanHost) "[$cleanHost]" else cleanHost
        val fallbackAddr = "$formattedHost:$port"
        val bridgeClient = client
            ?: return TailscaleProbeResult(ok = false, resolvedAddr = fallbackAddr, error = "Tailscale is not connected")
        return try {
            val result = bridgeClient.probe(cleanHost, port)
            refreshStatus()
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            TailscaleProbeResult(
                ok = false,
                resolvedAddr = fallbackAddr,
                error = err.message ?: "Probe failed"
            )
        }
    }

    suspend fun awaitSocksEndpoint(host: String, timeoutMs: Long = 8_000L): Pair<Int, String>? {
        activeSocksEndpoint()?.let { return it }
        if (!TailscalePlatformBridge.isSupported) return null
        val snapshot = _uiState.value
        val autoConnectEnabled = runCatching { TailscaleStorage.readAutoConnect() }.getOrDefault(false)
        if (snapshot.state == TailscaleConnectionState.STOPPED && autoConnectEnabled) {
            restoreIfEnabled()
        } else if (snapshot.state != TailscaleConnectionState.STARTING) {
            return null
        }
        val shouldWait = isTailscaleHost(host) || autoConnectEnabled || snapshot.state == TailscaleConnectionState.STARTING
        if (!shouldWait) return null
        withTimeoutOrNull(timeoutMs) {
            _uiState.first { state ->
                state.state == TailscaleConnectionState.CONNECTED ||
                    state.state == TailscaleConnectionState.NEEDS_LOGIN ||
                    state.state == TailscaleConnectionState.ERROR ||
                    state.state == TailscaleConnectionState.UNAVAILABLE ||
                    (state.state == TailscaleConnectionState.STOPPED && !autoConnectEnabled)
            }
        }
        return activeSocksEndpoint()
    }

    fun isTailscaleHost(host: String): Boolean =
        isTailscaleHost(host, _uiState.value.peers)

    fun isTailscaleOverlayHost(host: String): Boolean =
        isTailscaleOverlayHost(host, _uiState.value.peers)

    fun resolvePeerIp(host: String): String? =
        resolveTailscalePeerIp(host, _uiState.value.peers)

    fun refreshStatus() {
        val bridgeClient = client ?: return
        scope.launch(Dispatchers.IO) {
            try {
                applySnapshot(bridgeClient.status())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun ensureClient(): TailscaleBridgeClient {
        val endpoint = TailscalePlatformBridge.ensureStarted()
        val existing = client
        if (existing != null && activeEndpoint == endpoint) return existing
        activeEndpoint = endpoint
        return TailscaleBridgeClient(endpoint).also { client = it }
    }

    private suspend fun ensureClientOrNull(): TailscaleBridgeClient? = try {
        ensureClient()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    private fun ensurePolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val bridgeClient = client ?: break
                try {
                    applySnapshot(bridgeClient.status())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                }
                val current = _uiState.value
                delay(
                    if (current.state == TailscaleConnectionState.CONNECTED && current.peers.isNotEmpty()) {
                        15_000L
                    } else {
                        2_000L
                    }
                )
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun applySnapshot(dto: BridgeStatusDto) {
        val previous = _uiState.value
        val mappedState = when (dto.state) {
            "connected" -> TailscaleConnectionState.CONNECTED
            "needs_login" -> TailscaleConnectionState.NEEDS_LOGIN
            "starting" -> TailscaleConnectionState.STARTING
            "error" -> TailscaleConnectionState.ERROR
            else -> TailscaleConnectionState.STOPPED
        }
        _recentLogs.value = dto.recentLogs
        val stateLogs = dto.recentLogs.takeLast(40)
        val next = TailscaleUiState(
            isSupported = TailscalePlatformBridge.isSupported,
            state = mappedState,
            authUrl = dto.authUrl?.takeIf { it.isNotBlank() },
            selfIp = dto.selfIp?.takeIf { it.isNotBlank() },
            hostname = dto.hostname?.takeIf { it.isNotBlank() },
            tailnetName = dto.tailnetName?.takeIf { it.isNotBlank() },
            socksPort = dto.socksPort.takeIf { it > 0 },
            peers = dto.peers,
            errorMessage = dto.error?.takeIf { it.isNotBlank() },
            lastDialError = dto.lastDialError?.takeIf { it.isNotBlank() },
            recentLogs = stateLogs
        )
        if (_uiState.value != next) {
            _uiState.value = next
        }
        if (mappedState != TailscaleConnectionState.CONNECTED && previous.state == TailscaleConnectionState.CONNECTED) {
            SmbPlatformBackend.clearBridgePreferredHosts()
        }
        if (mappedState == TailscaleConnectionState.STOPPED) {
            stopPolling()
        }
        if (mappedState == TailscaleConnectionState.CONNECTED &&
            (previous.state != TailscaleConnectionState.CONNECTED || previous.peers != next.peers)
        ) {
            onIndexNotify?.invoke()
        }
    }

    private fun stoppedState() = TailscaleUiState(
        isSupported = TailscalePlatformBridge.isSupported,
        state = if (TailscalePlatformBridge.isSupported) {
            TailscaleConnectionState.STOPPED
        } else {
            TailscaleConnectionState.UNAVAILABLE
        }
    )
}
