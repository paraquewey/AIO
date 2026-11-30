package com.example.engines.ssh

import com.example.core.logger.AppLogger
import com.example.domain.models.EngineTuningConfig
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.UdpRelaySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

interface SocksUdpDnsBridge {
    suspend fun resolveDnsQuery(queryBytes: ByteArray): ByteArray?
    suspend fun openUdpRelay(): UdpRelaySession? = null
    fun onUdpgwStatusChanged(available: Boolean) {}
    fun onBytesSent(bytes: Long) {}
    fun onBytesReceived(bytes: Long) {}
    fun onPacketForwarded() {}
    fun onDnsQuery() {}
    fun onActiveTcpCountChanged(count: Int) {}
    fun onThroughputSample(bytesPerSec: Long) {}
}

internal class SocksBufferPool(
    private val maxBuffers: Int = 24,
    private val maxTotalBytes: Int = 1_048_576
) {
    private val lock = Any()
    private val pool = ArrayDeque<ByteArray>()
    private var currentSize = 0

    fun acquire(bufferSize: Int): ByteArray {
        val target = bufferSize.coerceIn(1024, 131_072)
        synchronized(lock) {
            if (currentSize != target) {
                pool.clear()
                currentSize = target
            }
            return pool.pollFirst() ?: ByteArray(target)
        }
    }

    fun release(buffer: ByteArray) {
        synchronized(lock) {
            if (buffer.size == currentSize &&
                pool.size < maxBuffers &&
                ((pool.size + 1) * buffer.size) <= maxTotalBytes
            ) {
                pool.addLast(buffer)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            pool.clear()
        }
    }
}

class LocalSocks5Server(
    initialTuning: EngineTuningConfig = EngineTuningConfig(),
    private val openTunnel: suspend (targetHost: String, targetPort: Int) -> TunnelStream
) : Closeable {

    private data class ParsedSocksUdpPacket(
        val atyp: Int,
        val dstHost: String,
        val dstPort: Int,
        val headerSlice: ByteArray,
        val payload: ByteArray
    )

    private inner class UdpAssociateSession(
        val assocPort: Int,
        val udpSocket: DatagramSocket,
        private val expectedClientIpBytes: ByteArray?,
        private val expectedClientPort: Int
    ) : Closeable {
        private val closed = AtomicBoolean(false)
        private val sendLock = Any()
        private val lockedPeer = AtomicReference<InetSocketAddress?>(null)

        fun isValidOrigin(addr: InetAddress?, port: Int): Boolean {
            if (addr == null || !addr.isLoopbackAddress) return false
            if (expectedClientPort > 0 && port != expectedClientPort) return false
            if (expectedClientIpBytes != null && !addr.address.contentEquals(expectedClientIpBytes)) {
                return false
            }
            val currentPeer = lockedPeer.get()
            if (currentPeer != null) {
                return currentPeer.port == port && currentPeer.address == addr
            }
            val candidate = InetSocketAddress(addr, port)
            return lockedPeer.compareAndSet(null, candidate) || lockedPeer.get() == candidate
        }

        fun currentPeer(): InetSocketAddress? = lockedPeer.get()

        fun sendReply(bytes: ByteArray, targetPeer: InetSocketAddress? = currentPeer()) {
            if (closed.get() || udpSocket.isClosed || targetPeer == null) return
            synchronized(sendLock) {
                if (!closed.get() && !udpSocket.isClosed) {
                    runCatching {
                        udpSocket.send(DatagramPacket(bytes, bytes.size, targetPeer))
                    }
                }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { udpSocket.close() }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    private val clientSemaphore = Semaphore(MAX_CONCURRENT_CLIENT_HANDLERS)
    private val dnsSemaphore = Semaphore(MAX_CONCURRENT_DNS_QUERIES)
    private val bufferPool = SocksBufferPool()
    private val activeTcpCount = AtomicInteger(0)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeUdpSessions = ConcurrentHashMap<Int, UdpAssociateSession>()

    private val udpRelayMutex = Mutex()
    @Volatile
    private var udpRelaySession: UdpRelaySession? = null
    @Volatile
    private var udpRelayReceiverJob: Job? = null
    @Volatile
    private var udpgwUnavailableUntilMs: Long = 0L
    @Volatile
    private var udpgwFailureCount: Int = 0

    private val throughputWindowBytes = AtomicLong(0L)
    private val lastThroughputSampleMs = AtomicLong(System.currentTimeMillis())

    @Volatile
    private var tuningConfig: EngineTuningConfig = initialTuning

    @Volatile
    private var udpDnsBridge: SocksUdpDnsBridge? = null

    fun updateTuning(config: EngineTuningConfig) {
        tuningConfig = config
    }

    fun setUdpDnsBridge(bridge: SocksUdpDnsBridge?) {
        udpDnsBridge = bridge
        if (bridge == null) {
            resetUdpRelay()
        }
    }

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.get() && localPort > 0) return localPort
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64)
        serverSocket = ss
        running.set(true)
        acceptJob = scope.launch {
            while (isActive && running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                activeSockets.add(client)
                launch {
                    try {
                        clientSemaphore.withPermit {
                            handleClient(client)
                        }
                    } finally {
                        activeSockets.remove(client)
                    }
                }
            }
        }
        return ss.localPort
    }

    private suspend fun handleClient(client: Socket) {
        try {
            runCatching { client.reuseAddress = true }
            client.tcpNoDelay = tuningConfig.tcpNoDelay
            client.keepAlive = true
            runCatching { client.receiveBufferSize = 256 * 1024 }
            runCatching { client.sendBufferSize = 256 * 1024 }
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val ver = input.readUnsignedByte()
            if (ver != SOCKS_VERSION) return
            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)
            if (!methods.contains(AUTH_NONE.toByte())) {
                output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_REJECTED.toByte()))
                output.flush()
                return
            }
            // Select NO AUTHENTICATION REQUIRED
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NONE.toByte()))
            output.flush()

            val reqVer = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val atyp = input.readUnsignedByte()
            if (reqVer != SOCKS_VERSION || (cmd != CMD_CONNECT && cmd != CMD_UDP_ASSOCIATE)) {
                sendErrorReply(output, REP_COMMAND_NOT_SUPPORTED)
                return
            }

            var expectedIpv4OrIpv6Bytes: ByteArray? = null
            val targetHost = when (atyp) {
                ATYP_IPV4 -> {
                    val addr = ByteArray(4)
                    input.readFully(addr)
                    if (!addr.all { it == 0.toByte() }) {
                        expectedIpv4OrIpv6Bytes = addr
                    }
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                ATYP_DOMAIN -> {
                    val len = input.readUnsignedByte()
                    val domain = ByteArray(len)
                    input.readFully(domain)
                    String(domain, StandardCharsets.UTF_8)
                }
                ATYP_IPV6 -> {
                    val addr = ByteArray(16)
                    input.readFully(addr)
                    if (!addr.all { it == 0.toByte() }) {
                        expectedIpv4OrIpv6Bytes = addr
                    }
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                else -> {
                    sendErrorReply(output, REP_ADDRESS_TYPE_NOT_SUPPORTED)
                    return
                }
            }
            val targetPort = (input.readUnsignedByte() shl 8) or input.readUnsignedByte()

            when (cmd) {
                CMD_CONNECT -> handleTcpConnect(client, input, output, targetHost, targetPort)
                CMD_UDP_ASSOCIATE -> handleUdpAssociate(
                    controlSocket = client,
                    controlInput = input,
                    controlOutput = output,
                    expectedClientIpBytes = expectedIpv4OrIpv6Bytes,
                    expectedClientPort = targetPort
                )
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { client.close() }
        }
    }

    private suspend fun handleTcpConnect(
        client: Socket,
        input: DataInputStream,
        output: java.io.OutputStream,
        targetHost: String,
        targetPort: Int
    ) {
        var tunnel: TunnelStream? = null
        var countedConnection = false
        try {
            tunnel = try {
                openTunnel(targetHost, targetPort)
            } catch (e: Throwable) {
                sendErrorReply(output, REP_CONNECTION_REFUSED)
                AppLogger.debug(TAG, "SOCKS5 local -> $targetHost:$targetPort falló: ${e.message}")
                return
            }

            // Success reply
            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
            client.soTimeout = 0

            countedConnection = true
            val currentCount = activeTcpCount.incrementAndGet()
            udpDnsBridge?.onActiveTcpCountChanged(currentCount)

            val activeTunnel = tunnel
            val upstreamJob = scope.launch {
                var buf = bufferPool.acquire(tuningConfig.transferBufferBytes)
                try {
                    while (isActive && running.get()) {
                        val tuning = tuningConfig
                        val desiredSize = tuning.transferBufferBytes
                        if (buf.size != desiredSize) {
                            bufferPool.release(buf)
                            buf = bufferPool.acquire(desiredSize)
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        activeTunnel.outputStream.write(buf, 0, n)
                        if (tuning.immediateFlush) {
                            activeTunnel.outputStream.flush()
                        }
                        udpDnsBridge?.onBytesSent(n.toLong())
                        udpDnsBridge?.onPacketForwarded()
                        recordThroughputSample(n.toLong())
                    }
                } catch (_: Throwable) {
                } finally {
                    bufferPool.release(buf)
                    activeTunnel.halfCloseOutput()
                }
            }

            val downstreamJob = scope.launch {
                var buf = bufferPool.acquire(tuningConfig.transferBufferBytes)
                try {
                    while (isActive && running.get()) {
                        val tuning = tuningConfig
                        val desiredSize = tuning.transferBufferBytes
                        if (buf.size != desiredSize) {
                            bufferPool.release(buf)
                            buf = bufferPool.acquire(desiredSize)
                        }
                        val n = activeTunnel.inputStream.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        if (tuning.immediateFlush) {
                            output.flush()
                        }
                        udpDnsBridge?.onBytesReceived(n.toLong())
                        udpDnsBridge?.onPacketForwarded()
                        recordThroughputSample(n.toLong())
                    }
                } catch (_: Throwable) {
                } finally {
                    bufferPool.release(buf)
                    runCatching { client.shutdownOutput() }
                }
            }

            downstreamJob.join()
            upstreamJob.join()
        } finally {
            if (countedConnection) {
                val updated = activeTcpCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                udpDnsBridge?.onActiveTcpCountChanged(updated)
            }
            runCatching { tunnel?.close() }
        }
    }

    private suspend fun handleUdpAssociate(
        controlSocket: Socket,
        controlInput: DataInputStream,
        controlOutput: java.io.OutputStream,
        expectedClientIpBytes: ByteArray?,
        expectedClientPort: Int
    ) {
        val udpSocket = try {
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
                runCatching { receiveBufferSize = 256 * 1024 }
                runCatching { sendBufferSize = 256 * 1024 }
            }
        } catch (err: Throwable) {
            AppLogger.warn(TAG, "No se pudo abrir DatagramSocket local para UDP ASSOCIATE: ${err.message}")
            sendErrorReply(controlOutput, REP_GENERAL_FAILURE)
            return
        }

        val boundPort = udpSocket.localPort
        val assocSession = UdpAssociateSession(
            assocPort = boundPort,
            udpSocket = udpSocket,
            expectedClientIpBytes = expectedClientIpBytes,
            expectedClientPort = expectedClientPort
        )
        activeUdpSessions[boundPort] = assocSession

        try {
            controlOutput.write(
                byteArrayOf(
                    SOCKS_VERSION.toByte(),
                    0x00,
                    0x00,
                    ATYP_IPV4.toByte(),
                    127,
                    0,
                    0,
                    1,
                    ((boundPort ushr 8) and 0xFF).toByte(),
                    (boundPort and 0xFF).toByte()
                )
            )
            controlOutput.flush()
            controlSocket.soTimeout = 0

            val udpPumpJob = scope.launch {
                val recvBuf = ByteArray(MAX_UDP_DATAGRAM_BYTES)
                val packet = DatagramPacket(recvBuf, recvBuf.size)
                while (isActive && running.get() && !udpSocket.isClosed) {
                    try {
                        packet.length = recvBuf.size
                        udpSocket.receive(packet)
                    } catch (_: IOException) {
                        break
                    }
                    if (!assocSession.isValidOrigin(packet.address, packet.port)) {
                        continue
                    }
                    val peer = assocSession.currentPeer() ?: continue
                    val parsed = parseSocks5UdpPacket(recvBuf, packet.length) ?: continue
                    if (parsed.payload.isEmpty()) continue

                    val bridge = udpDnsBridge ?: continue
                    bridge.onBytesSent(parsed.payload.size.toLong())
                    bridge.onPacketForwarded()

                    if (parsed.dstPort == 53) {
                        bridge.onDnsQuery()
                        scope.launch {
                            dnsSemaphore.withPermit {
                                val dnsReply = runCatching {
                                    bridge.resolveDnsQuery(parsed.payload)
                                }.getOrNull()
                                if (dnsReply != null && dnsReply.isNotEmpty() && !udpSocket.isClosed) {
                                    val replyBytes = ByteArray(parsed.headerSlice.size + dnsReply.size)
                                    System.arraycopy(parsed.headerSlice, 0, replyBytes, 0, parsed.headerSlice.size)
                                    replyBytes[0] = 0
                                    replyBytes[1] = 0
                                    replyBytes[2] = 0
                                    System.arraycopy(
                                        dnsReply,
                                        0,
                                        replyBytes,
                                        parsed.headerSlice.size,
                                        dnsReply.size
                                    )
                                    assocSession.sendReply(replyBytes, peer)
                                    bridge.onBytesReceived(dnsReply.size.toLong())
                                    bridge.onPacketForwarded()
                                }
                            }
                        }
                    } else if (parsed.atyp == ATYP_IPV4 || parsed.atyp == ATYP_IPV6) {
                        val relay = ensureUdpRelay(bridge)
                        if (relay != null) {
                            runCatching {
                                relay.sendUdpPacket(
                                    srcClientIp = "127.0.0.1",
                                    srcClientPort = boundPort,
                                    destIp = parsed.dstHost,
                                    destPort = parsed.dstPort,
                                    payload = parsed.payload,
                                    isDns = false
                                )
                            }.onFailure { err ->
                                AppLogger.warnRateLimited(
                                    TAG,
                                    "socks_udpgw_send_fail",
                                    "Error enviando UDP hacia UDPGW (${parsed.dstHost}:${parsed.dstPort}): ${err.message}"
                                )
                                invalidateUdpRelay(relay, bridge)
                            }
                        }
                    }
                }
            }

            // RFC 1928: UDP association terminates when the TCP control connection closes.
            try {
                while (running.get() && !controlSocket.isClosed) {
                    val b = controlInput.read()
                    if (b == -1) break
                }
            } catch (_: Throwable) {
            } finally {
                udpPumpJob.cancel()
            }
        } finally {
            activeUdpSessions.remove(boundPort)
            assocSession.close()
        }
    }

    private suspend fun ensureUdpRelay(bridge: SocksUdpDnsBridge): UdpRelaySession? {
        udpRelaySession?.let { return it }
        val now = System.currentTimeMillis()
        if (now < udpgwUnavailableUntilMs) return null

        return udpRelayMutex.withLock {
            udpRelaySession?.let { return@withLock it }
            val nowLocked = System.currentTimeMillis()
            if (nowLocked < udpgwUnavailableUntilMs) return@withLock null
            val relay = runCatching { bridge.openUdpRelay() }.getOrNull()
            if (relay != null) {
                udpRelaySession = relay
                udpgwFailureCount = 0
                udpgwUnavailableUntilMs = 0L
                bridge.onUdpgwStatusChanged(true)
                startUdpRelayReceiverLocked(relay, bridge)
                relay
            } else {
                udpgwFailureCount++
                val backoff = (UDPGW_RETRY_BASE_MS shl (udpgwFailureCount - 1).coerceIn(0, 2))
                    .coerceAtMost(UDPGW_RETRY_MAX_MS)
                udpgwUnavailableUntilMs = nowLocked + backoff
                bridge.onUdpgwStatusChanged(false)
                null
            }
        }
    }

    private fun startUdpRelayReceiverLocked(relay: UdpRelaySession, bridge: SocksUdpDnsBridge) {
        udpRelayReceiverJob?.cancel()
        udpRelayReceiverJob = scope.launch {
            val recvBuf = ByteArray(MAX_UDP_DATAGRAM_BYTES)
            try {
                while (isActive && running.get() && udpRelaySession === relay) {
                    val pkt = relay.receiveUdpPacket(recvBuf) ?: break
                    if (pkt.length <= 0) continue
                    val targetPort = pkt.clientPort ?: continue
                    val session = activeUdpSessions[targetPort] ?: continue
                    val framed = encodeSocks5UdpReply(
                        remoteIp = pkt.remoteIp,
                        remotePort = pkt.remotePort,
                        payload = recvBuf,
                        payloadLength = pkt.length
                    ) ?: continue
                    session.sendReply(framed)
                    bridge.onBytesReceived(pkt.length.toLong())
                    bridge.onPacketForwarded()
                }
            } catch (_: Throwable) {
            } finally {
                if (udpRelaySession === relay) {
                    invalidateUdpRelay(relay, bridge)
                }
            }
        }
    }

    private fun invalidateUdpRelay(broken: UdpRelaySession, bridge: SocksUdpDnsBridge) {
        if (udpRelaySession === broken) {
            udpRelaySession = null
            udpgwFailureCount++
            val backoff = (UDPGW_RETRY_BASE_MS shl (udpgwFailureCount - 1).coerceIn(0, 2))
                .coerceAtMost(UDPGW_RETRY_MAX_MS)
            udpgwUnavailableUntilMs = System.currentTimeMillis() + backoff
            bridge.onUdpgwStatusChanged(false)
        }
        runCatching { broken.close() }
    }

    private fun resetUdpRelay() {
        udpRelayReceiverJob?.cancel()
        udpRelayReceiverJob = null
        runCatching { udpRelaySession?.close() }
        udpRelaySession = null
        udpgwUnavailableUntilMs = 0L
        udpgwFailureCount = 0
    }

    private fun recordThroughputSample(bytes: Long) {
        val bridge = udpDnsBridge ?: return
        val accumulated = throughputWindowBytes.addAndGet(bytes)
        val now = System.currentTimeMillis()
        val prev = lastThroughputSampleMs.get()
        val elapsed = now - prev
        if (elapsed >= 2_000L && lastThroughputSampleMs.compareAndSet(prev, now)) {
            val total = throughputWindowBytes.getAndSet(0L).coerceAtLeast(accumulated)
            val bytesPerSec = ((total * 1000L) / elapsed.coerceAtLeast(1L)).coerceAtLeast(0L)
            bridge.onThroughputSample(bytesPerSec)
        }
    }

    private fun parseSocks5UdpPacket(buffer: ByteArray, length: Int): ParsedSocksUdpPacket? {
        if (length < 7) return null
        // RSV (bytes 0..1) must be 0x0000, FRAG (byte 2) != 0x00 is rejected per RFC 1928 / spec
        if (buffer[0] != 0.toByte() || buffer[1] != 0.toByte()) return null
        if (buffer[2] != 0.toByte()) return null

        val atyp = buffer[3].toInt() and 0xFF
        var offset = 4
        val dstHost = when (atyp) {
            ATYP_IPV4 -> {
                if (length < offset + 4 + 2) return null
                val addr = buffer.copyOfRange(offset, offset + 4)
                offset += 4
                InetAddress.getByAddress(addr).hostAddress ?: return null
            }
            ATYP_DOMAIN -> {
                if (length < offset + 1) return null
                val domainLen = buffer[offset].toInt() and 0xFF
                offset += 1
                if (domainLen == 0 || length < offset + domainLen + 2) return null
                val host = String(buffer, offset, domainLen, StandardCharsets.UTF_8)
                offset += domainLen
                host
            }
            ATYP_IPV6 -> {
                if (length < offset + 16 + 2) return null
                val addr = buffer.copyOfRange(offset, offset + 16)
                offset += 16
                InetAddress.getByAddress(addr).hostAddress ?: return null
            }
            else -> return null
        }

        val dstPort = ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)
        offset += 2

        val headerSlice = buffer.copyOfRange(0, offset)
        val payload = buffer.copyOfRange(offset, length)
        return ParsedSocksUdpPacket(
            atyp = atyp,
            dstHost = dstHost,
            dstPort = dstPort,
            headerSlice = headerSlice,
            payload = payload
        )
    }

    private fun encodeSocks5UdpReply(
        remoteIp: String,
        remotePort: Int,
        payload: ByteArray,
        payloadLength: Int
    ): ByteArray? {
        val ipBytes = runCatching { InetAddress.getByName(remoteIp).address }.getOrNull() ?: return null
        val atyp = when (ipBytes.size) {
            4 -> ATYP_IPV4
            16 -> ATYP_IPV6
            else -> return null
        }
        val totalLen = 4 + ipBytes.size + 2 + payloadLength
        val out = ByteArray(totalLen)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = atyp.toByte()
        System.arraycopy(ipBytes, 0, out, 4, ipBytes.size)
        val portOff = 4 + ipBytes.size
        out[portOff] = ((remotePort ushr 8) and 0xFF).toByte()
        out[portOff + 1] = (remotePort and 0xFF).toByte()
        System.arraycopy(payload, 0, out, portOff + 2, payloadLength)
        return out
    }

    private fun sendErrorReply(output: java.io.OutputStream, repCode: Int) {
        runCatching {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), repCode.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeUdpSessions.values.forEach { runCatching { it.close() } }
        activeUdpSessions.clear()
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        resetUdpRelay()
        udpDnsBridge = null
        bufferPool.clear()
        activeTcpCount.set(0)
        scope.cancel()
    }

    companion object {
        private const val TAG = "LocalSocks5"
        private const val SOCKS_VERSION = 0x05
        private const val AUTH_NONE = 0x00
        private const val AUTH_REJECTED = 0xFF
        private const val CMD_CONNECT = 0x01
        private const val CMD_UDP_ASSOCIATE = 0x03
        private const val ATYP_IPV4 = 0x01
        private const val ATYP_DOMAIN = 0x03
        private const val ATYP_IPV6 = 0x04
        private const val REP_GENERAL_FAILURE = 0x01
        private const val REP_CONNECTION_REFUSED = 0x05
        private const val REP_COMMAND_NOT_SUPPORTED = 0x07
        private const val REP_ADDRESS_TYPE_NOT_SUPPORTED = 0x08
        private const val HANDSHAKE_TIMEOUT_MS = 30_000
        private const val MAX_UDP_DATAGRAM_BYTES = 65_535
        private const val MAX_CONCURRENT_CLIENT_HANDLERS = 128
        private const val MAX_CONCURRENT_DNS_QUERIES = 24
        private const val UDPGW_RETRY_BASE_MS = 15_000L
        private const val UDPGW_RETRY_MAX_MS = 60_000L
    }
}
