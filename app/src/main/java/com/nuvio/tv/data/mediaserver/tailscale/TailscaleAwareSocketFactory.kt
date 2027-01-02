package com.nuvio.tv.data.mediaserver.tailscale

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.runBlocking

internal class TailscaleAwareSocketFactory(
    private val socksEndpointProvider: () -> Pair<Int, String>? = { TailscaleRepository.activeSocksEndpoint() },
    private val isTailscaleHost: (String) -> Boolean = { TailscaleRepository.isTailscaleHost(it) },
    private val directConnectTimeoutMs: Int = 10_000,
    private val socksConnectTimeoutMs: Int = 32_000,
    private val awaitSocksEndpoint: ((String, Long) -> Pair<Int, String>?)? = { host, timeoutMs ->
        runBlocking { TailscaleRepository.awaitSocksEndpoint(host, timeoutMs) }
    },
    private val peerIpResolver: (String) -> String? = { TailscaleRepository.resolvePeerIp(it) },
    private val startupWaitTimeoutMs: Long = 15_000L,
    private val isOverlayHost: (String) -> Boolean = { TailscaleRepository.isTailscaleOverlayHost(it) },
    private val lastDialErrorProvider: () -> String? = { TailscaleRepository.lastDialError() },
    private val onDialFailure: (() -> Unit)? = { TailscaleRepository.refreshStatus() }
) : SocketFactory() {

    override fun createSocket(): Socket = configureSocket(Socket())

    override fun createSocket(host: String, port: Int): Socket =
        connectWithRouting(host, port)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connectWithRouting(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        connectWithRouting(host.hostAddress ?: host.hostName, port)

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int
    ): Socket = connectWithRouting(address.hostAddress ?: address.hostName, port)

    internal fun connectSocket(host: String, port: Int): Socket = connectWithRouting(host, port)

    private fun connectWithRouting(host: String, port: Int): Socket {
        var socks = socksEndpointProvider()
        if (isOverlayHost(host)) {
            if (socks == null && awaitSocksEndpoint != null) {
                socks = awaitSocksEndpoint.invoke(host, startupWaitTimeoutMs)
            }
            val effectiveHost = peerIpResolver(host) ?: host
            if (socks != null) {
                return connectViaSocks5(
                    socks.first,
                    socks.second,
                    effectiveHost,
                    port,
                    socksConnectTimeoutMs,
                    lastDialErrorProvider,
                    onDialFailure
                )
            }
            val directSocket = configureSocket(Socket())
            return try {
                directSocket.connect(InetSocketAddress(effectiveHost, port), directConnectTimeoutMs)
                directSocket
            } catch (err: IOException) {
                runCatching { directSocket.close() }
                throw err
            }
        }

        val tailscaleTarget = isTailscaleHost(host)
        val effectiveHost = if (tailscaleTarget) peerIpResolver(host) ?: host else host
        val probeTimeoutMs = effectiveDirectProbeTimeoutMs(
            tailscaleTarget = tailscaleTarget,
            socksAvailable = socks != null
        )
        var directSocket: Socket? = null
        val directErr: IOException = try {
            directSocket = configureSocket(Socket())
            directSocket.connect(InetSocketAddress(effectiveHost, port), probeTimeoutMs)
            return directSocket
        } catch (err: IOException) {
            runCatching { directSocket?.close() }
            err
        }

        if (socks == null && awaitSocksEndpoint != null) {
            socks = awaitSocksEndpoint.invoke(host, startupWaitTimeoutMs)
        }
        if (socks != null) {
            val resolvedHost = peerIpResolver(host) ?: effectiveHost
            return try {
                connectViaSocks5(
                    socks.first,
                    socks.second,
                    resolvedHost,
                    port,
                    socksConnectTimeoutMs,
                    lastDialErrorProvider,
                    onDialFailure
                )
            } catch (socksErr: IOException) {
                socksErr.addSuppressed(directErr)
                throw socksErr
            }
        }
        throw directErr
    }

    internal fun effectiveDirectProbeTimeoutMs(
        tailscaleTarget: Boolean,
        socksAvailable: Boolean
    ): Int = if (socksAvailable || tailscaleTarget) {
        minOf(directConnectTimeoutMs, 2_500)
    } else {
        directConnectTimeoutMs
    }

    internal companion object {
        private const val SMB_SOCKET_RECEIVE_BUFFER_BYTES = 512 * 1024

        private fun configureSocket(socket: Socket): Socket = socket.apply {
            tcpNoDelay = true
            runCatching { receiveBufferSize = SMB_SOCKET_RECEIVE_BUFFER_BYTES }
        }

        internal fun describeSocks5Status(code: Int): String = when (code) {
            0x01 -> "general failure"
            0x02 -> "connection not allowed by ruleset"
            0x03 -> "network unreachable"
            0x04 -> "host unreachable"
            0x05 -> "connection refused"
            0x06 -> "TTL expired / timeout"
            0x07 -> "command not supported"
            0x08 -> "address type not supported"
            else -> "status $code"
        }

        fun connectViaSocks5(
            proxyPort: Int,
            authToken: String,
            targetHost: String,
            targetPort: Int,
            connectTimeoutMs: Int = 10_000,
            lastDialErrorProvider: (() -> String?)? = null,
            onDialFailure: (() -> Unit)? = null
        ): Socket {
            val hostBytes = targetHost.trim().removePrefix("[").removeSuffix("]").trim().encodeToByteArray()
            require(hostBytes.size in 1..255) { "Invalid SOCKS5 target host length" }
            val tokenBytes = authToken.encodeToByteArray()
            val userBytes = "nuvio".encodeToByteArray()
            require(tokenBytes.size in 1..255) { "Invalid SOCKS5 auth token length" }

            val socket = configureSocket(Socket())
            try {
                socket.connect(InetSocketAddress("127.0.0.1", proxyPort), connectTimeoutMs)
                socket.soTimeout = connectTimeoutMs
                val out = socket.getOutputStream()
                val input = socket.getInputStream()

                out.write(byteArrayOf(0x05, 0x01, 0x02))
                out.flush()
                val greetingResp = readExact(input, 2)
                if (greetingResp[0] != 0x05.toByte() || greetingResp[1] != 0x02.toByte()) {
                    throw IOException("SOCKS5 proxy rejected authentication method")
                }

                val authBuf = ByteArray(3 + userBytes.size + tokenBytes.size)
                authBuf[0] = 0x01
                authBuf[1] = userBytes.size.toByte()
                userBytes.copyInto(authBuf, 2)
                authBuf[2 + userBytes.size] = tokenBytes.size.toByte()
                tokenBytes.copyInto(authBuf, 3 + userBytes.size)
                out.write(authBuf)
                out.flush()
                val authResp = readExact(input, 2)
                if (authResp[1] != 0x00.toByte()) {
                    throw IOException("SOCKS5 proxy authentication failed")
                }

                val connectReq = ByteArray(7 + hostBytes.size)
                connectReq[0] = 0x05
                connectReq[1] = 0x01
                connectReq[2] = 0x00
                connectReq[3] = 0x03
                connectReq[4] = hostBytes.size.toByte()
                hostBytes.copyInto(connectReq, 5)
                connectReq[5 + hostBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
                connectReq[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
                out.write(connectReq)
                out.flush()

                val replyHeader = readExact(input, 4)
                if (replyHeader[0] != 0x05.toByte() || replyHeader[1] != 0x00.toByte()) {
                    val code = replyHeader[1].toInt() and 0xFF
                    onDialFailure?.invoke()
                    val reason = describeSocks5Status(code)
                    val detail = lastDialErrorProvider?.invoke()?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                    throw IOException("Tailscale SOCKS5 CONNECT failed: $reason (code $code)$detail")
                }
                when (replyHeader[3].toInt() and 0xFF) {
                    0x01 -> readExact(input, 4 + 2)
                    0x04 -> readExact(input, 16 + 2)
                    0x03 -> {
                        val len = readExact(input, 1)[0].toInt() and 0xFF
                        readExact(input, len + 2)
                    }
                    else -> throw IOException("Unsupported SOCKS5 reply ATYP")
                }
                socket.soTimeout = 0
                return socket
            } catch (error: Throwable) {
                runCatching { socket.close() }
                if (error is IOException) throw error
                throw IOException(error.message ?: "SOCKS5 connection error", error)
            }
        }

        private fun readExact(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(buf, offset, count - offset)
                if (read < 0) throw EOFException("Unexpected EOF from SOCKS5 proxy")
                offset += read
            }
            return buf
        }
    }
}
