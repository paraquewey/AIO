package com.example.vpn.tun

import android.os.ParcelFileDescriptor
import com.example.core.logger.AppLogger
import com.example.core.stats.StatisticsManager
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.UdpRelaySession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal class DynamicBoundedPacketQueue(initialCapacity: Int = 64) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val notFull = lock.newCondition()
    private val urgentDeque = ArrayDeque<ByteArray>()
    private val deque = ArrayDeque<ByteArray>()
    private var maxCapacity: Int = initialCapacity.coerceIn(32, 256)

    fun setCapacity(newCapacity: Int) {
        lock.lock()
        try {
            maxCapacity = newCapacity.coerceIn(32, 256)
            notFull.signalAll()
        } finally {
            lock.unlock()
        }
    }

    fun capacity(): Int {
        lock.lock()
        return try {
            maxCapacity
        } finally {
            lock.unlock()
        }
    }

    fun size(): Int {
        lock.lock()
        return try {
            deque.size
        } finally {
            lock.unlock()
        }
    }

    fun putUrgent(packet: ByteArray) {
        lock.lock()
        try {
            urgentDeque.addLast(packet)
            notEmpty.signal()
        } finally {
            lock.unlock()
        }
    }

    fun put(packet: ByteArray) {
        lock.lockInterruptibly()
        try {
            while (deque.size >= maxCapacity) {
                notFull.await()
            }
            deque.addLast(packet)
            notEmpty.signal()
        } finally {
            lock.unlock()
        }
    }

    fun take(): ByteArray {
        lock.lockInterruptibly()
        try {
            while (urgentDeque.isEmpty() && deque.isEmpty()) {
                notEmpty.await()
            }
            if (urgentDeque.isNotEmpty()) {
                return urgentDeque.removeFirst()
            }
            val pkt = deque.removeFirst()
            notFull.signal()
            return pkt
        } finally {
            lock.unlock()
        }
    }

    fun clear() {
        lock.lock()
        try {
            urgentDeque.clear()
            deque.clear()
            notFull.signalAll()
        } finally {
            lock.unlock()
        }
    }
}

class TunPacketRouter(
    private val tunFd: ParcelFileDescriptor,
    private val profile: TunnelProfile,
    private val dnsConfig: DnsManager.ResolvedDnsConfig,
    private val engine: TunnelEngine,
    private val dnsManager: DnsManager,
    private val statisticsManager: StatisticsManager,
    initialTuning: EngineTuningConfig = EngineTuningConfig()
) {
    @Volatile
    private var tuningConfig: EngineTuningConfig = initialTuning

    @Volatile
    private var activeDnsConfig: DnsManager.ResolvedDnsConfig = dnsConfig

    @Volatile
    private var udpgwDisabledForSession: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dnsSemaphore = Semaphore(24)
    private val running = AtomicBoolean(false)
    private val outputStream = FileOutputStream(tunFd.fileDescriptor)
    private val inputStream = FileInputStream(tunFd.fileDescriptor)
    private val tunOutputLock = Any()
    private val nativeBuildLock = Any()
    // Reusable session-scoped DirectByteBuffer pair (zero per-packet native heap allocations)
    private val tunReadDirectBuffer: ByteBuffer = ByteBuffer.allocateDirect(DIRECT_PACKET_BUFFER_BYTES)
    private val tunWriteDirectBuffer: ByteBuffer = ByteBuffer.allocateDirect(DIRECT_PACKET_BUFFER_BYTES)
    private val tcpSessions = ConcurrentHashMap<TcpFlowKey, TcpSession>()
    private val udpFlowClients = ConcurrentHashMap<UdpFlowKey, UdpClientEndpoints>()

    // Dedicated fast-lane for UDP port 53 DNS queries; strictly ordered FIFO for all TCP & bulk UDP flows
    private val dnsOutboundChannel = Channel<OutboundTask.DnsQuery>(capacity = Channel.UNLIMITED)
    private val outboundChannel = Channel<OutboundTask>(capacity = Channel.UNLIMITED)

    // Dynamically bounded FIFO TUN write queue providing real blocking backpressure to SSH channel readers
    private val tunWriteQueue = DynamicBoundedPacketQueue(initialTuning.clampedTunQueueCapacity)

    fun updateTuning(config: EngineTuningConfig) {
        tuningConfig = config
        tunWriteQueue.setCapacity(config.clampedTunQueueCapacity)
    }

    fun updateDnsConfig(newConfig: DnsManager.ResolvedDnsConfig) {
        activeDnsConfig = newConfig
    }

    fun currentDnsConfig(): DnsManager.ResolvedDnsConfig = activeDnsConfig

    fun disableUdpgwForSession() {
        udpgwDisabledForSession = true
        udpReceiverJob?.cancel()
        udpReceiverJob = null
        runCatching { udpRelaySession?.close() }
        udpRelaySession = null
    }

    internal fun currentTunQueueCapacity(): Int = tunWriteQueue.capacity()

    @Volatile
    private var udpRelaySession: UdpRelaySession? = null
    private var udpReceiverJob: Job? = null
    private var readLoopJob: Job? = null
    private var tunWriterThread: Thread? = null
    private val workerJobs = mutableListOf<Job>()
    private val seqSeed = AtomicLong(1_000_000L)

    data class TcpFlowKey(
        val srcIpBits: Int,
        val srcPort: Int,
        val dstIpBits: Int,
        val dstPort: Int
    )

    data class UdpFlowKey(
        val clientIpBits: Int,
        val clientPort: Int
    )

    data class UdpClientEndpoints(
        val clientIpBits: Int,
        val clientPort: Int
    )

    private sealed interface OutboundTask {
        data class DnsQuery(
            val payload: ByteArray,
            val clientIpBits: Int,
            val dnsServerIpBits: Int,
            val udpSrcPort: Int
        ) : OutboundTask

        data class UdpForward(
            val relay: UdpRelaySession,
            val srcIp: String,
            val srcPort: Int,
            val dstIp: String,
            val dstPort: Int,
            val payload: ByteArray
        ) : OutboundTask

        data class OpenTcp(val session: TcpSession, val initialAck: Long) : OutboundTask

        data class FlushTcp(val session: TcpSession) : OutboundTask
    }

    private inner class TcpSession(
        val key: TcpFlowKey,
        val dstIp: String,
        val initialClientSeq: Long,
        val initialServerSeq: Long,
        var clientNextSeq: Long,
        var mySeq: Long
    ) {
        val streamReady = CompletableDeferred<TunnelStream>()
        val stateLock = Any()
        val streamWriteMutex = Mutex()
        val outOfOrder = TreeMap<Long, ByteArray>()
        val pendingOutbound = ArrayDeque<ByteArray>()
        val flushQueued = AtomicBoolean(false)

        @Volatile
        var stream: TunnelStream? = null

        @Volatile
        var connected: Boolean = false

        @Volatile
        var closed: Boolean = false

        @Volatile
        var clientFinReceived: Boolean = false

        @Volatile
        var halfClosedSent: Boolean = false

        @Volatile
        var serverFinSent: Boolean = false

        @Volatile
        var clientWindow: Int = 65535

        @Volatile
        var clientLastAckedSeq: Long = mySeq

        val windowLock = ReentrantLock()
        val windowCondition = windowLock.newCondition()

        var readerJob: Job? = null

        fun signalWindowChange() {
            windowLock.lock()
            try {
                windowCondition.signalAll()
            } finally {
                windowLock.unlock()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            synchronized(stateLock) {
                outOfOrder.clear()
                pendingOutbound.clear()
            }
            signalWindowChange()
            readerJob?.cancel()
            if (!streamReady.isCompleted) {
                streamReady.cancel()
            }
            runCatching { stream?.close() }
            stream = null
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val socksPort = engine.getLocalSocksPort()
        if (socksPort != null) {
            AppLogger.info(TAG, "SSH Port Forwarding (direct-tcpip / SOCKS5 127.0.0.1:$socksPort) listo")
        }
        AppLogger.info(
            TAG,
            "Router TUN FIFO activo (buf=${tuningConfig.transferBufferKb} KB, flush=${if (tuningConfig.immediateFlush) "inmediato" else "agrupado"}, cola TUN=${tunWriteQueue.capacity()}, DNS Fast-Lane UDP/53, DNS1=${activeDnsConfig.primaryDns}, DNS2=${activeDnsConfig.secondaryDns}, modo=${activeDnsConfig.dnsMode.name})"
        )

        startTunWriterLoop()
        startWorkers()

        scope.launch {
            if (udpgwDisabledForSession) return@launch
            val relay = runCatching { engine.openUdpRelay() }.getOrNull()
            if (!running.get()) {
                runCatching { relay?.close() }
                return@launch
            }
            if (relay == null) {
                udpgwDisabledForSession = true
                udpRelaySession = null
            } else {
                udpRelaySession = relay
                startUdpRelayReceiver(relay)
            }
        }

        readLoopJob = scope.launch {
            val readChannel = inputStream.channel
            val parseMeta = IntArray(NativePacketBridge.META_ARRAY_SIZE)
            val parseSeqAck = LongArray(NativePacketBridge.SEQ_ACK_ARRAY_SIZE)
            AppLogger.info(
                TAG,
                "Router TUN iniciado (MTU=${profile.mtu}, C++ JNI=${if (NativePacketBridge.isNativeAvailable) "activo" else "fallback Kotlin"})"
            )
            while (isActive && running.get()) {
                tunReadDirectBuffer.clear()
                val bytesRead = try {
                    readChannel.read(tunReadDirectBuffer)
                } catch (e: IOException) {
                    if (running.get()) AppLogger.warn(TAG, "Lectura TUN finalizada: ${e.message}")
                    break
                }
                if (bytesRead <= 0) continue
                statisticsManager.recordPacketForwarded()
                if (NativePacketBridge.parsePacket(tunReadDirectBuffer, bytesRead, parseMeta, parseSeqAck) < 0) {
                    continue
                }
                when (parseMeta[NativePacketBridge.META_PROTOCOL]) {
                    IpPacketParser.PROTO_UDP -> handleUdpPacket(tunReadDirectBuffer, parseMeta)
                    IpPacketParser.PROTO_TCP -> handleTcpPacket(tunReadDirectBuffer, parseMeta, parseSeqAck)
                }
            }
        }
    }

    private fun startTunWriterLoop() {
        tunWriterThread?.interrupt()
        tunWriterThread = Thread({
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val pkt = try {
                    tunWriteQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                runCatching {
                    writePacketToTun(pkt)
                }
            }
        }, "AioTunWriter").apply {
            isDaemon = true
            start()
        }
    }

    private fun writePacketToTun(packet: ByteArray) {
        synchronized(tunOutputLock) {
            outputStream.write(packet)
            outputStream.flush()
        }
    }

    private suspend fun enqueueTunWriteBlocking(packet: ByteArray) {
        if (!running.get()) return
        runInterruptible(Dispatchers.IO) {
            if (running.get()) {
                tunWriteQueue.put(packet)
            }
        }
    }

    private fun enqueueTunControlPacket(packet: ByteArray) {
        if (!running.get()) return
        tunWriteQueue.putUrgent(packet)
    }

    private fun startWorkers() {
        workerJobs.forEach { it.cancel() }
        workerJobs.clear()

        // Dedicated fast-lane workers exclusively for UDP port 53 DNS queries
        repeat(DNS_WORKER_COUNT) {
            val dnsJob = scope.launch {
                for (task in dnsOutboundChannel) {
                    if (!isActive || !running.get()) break
                    processDnsQuery(task)
                }
            }
            workerJobs.add(dnsJob)
        }

        // Strict FIFO workers for TCP & non-DNS UDP flows
        repeat(OUTBOUND_WORKER_COUNT) {
            val job = scope.launch {
                for (task in outboundChannel) {
                    if (!isActive || !running.get()) break
                    when (task) {
                        is OutboundTask.DnsQuery -> processDnsQuery(task)
                        is OutboundTask.UdpForward -> processUdpForward(task)
                        is OutboundTask.OpenTcp -> processOpenTcp(task.session, task.initialAck)
                        is OutboundTask.FlushTcp -> processFlushTcp(task.session)
                    }
                }
            }
            workerJobs.add(job)
        }
    }

    private suspend fun processDnsQuery(task: OutboundTask.DnsQuery) {
        if (!running.get()) return
        dnsSemaphore.withPermit {
            if (!running.get()) return@withPermit
            val dnsResp = dnsManager.resolveWireQueryThroughTunnel(
                queryBytes = task.payload,
                dnsConfig = activeDnsConfig,
                engine = engine,
                udpRelay = if (udpgwDisabledForSession) null else udpRelaySession
            ) ?: return@withPermit
            if (!running.get()) return@withPermit
            statisticsManager.recordDnsQuery()
            statisticsManager.recordBytesReceived(dnsResp.size.toLong())
            statisticsManager.recordPacketForwarded()
            val replyPacket = buildUdpPacketNative(
                srcIpBits = task.dnsServerIpBits,
                dstIpBits = task.clientIpBits,
                srcPort = 53,
                dstPort = task.udpSrcPort,
                payload = dnsResp,
                payloadOffset = 0,
                payloadLength = dnsResp.size
            ) ?: return@withPermit
            // DNS UDP/53 replies bypass bulk download queues to keep resolution snappy
            runCatching { writePacketToTun(replyPacket) }
        }
    }

    private suspend fun processUdpForward(task: OutboundTask.UdpForward) {
        if (udpgwDisabledForSession) return
        runCatching {
            task.relay.sendUdpPacket(
                srcClientIp = task.srcIp,
                srcClientPort = task.srcPort,
                destIp = task.dstIp,
                destPort = task.dstPort,
                payload = task.payload,
                isDns = false
            )
        }.onFailure { err ->
            if (!udpgwDisabledForSession) {
                AppLogger.warnRateLimited(
                    TAG,
                    "udp_relay_send",
                    "Error enviando UDP vía UDPGW (${task.dstIp}:${task.dstPort}): ${err.message}"
                )
            }
        }
    }

    private suspend fun processOpenTcp(session: TcpSession, initialAck: Long) {
        try {
            val tunnelStream = engine.openTcpTunnel(session.dstIp, session.key.dstPort)
            if (session.closed || !running.get()) {
                runCatching { tunnelStream.close() }
                return
            }
            session.stream = tunnelStream
            session.connected = true
            session.streamReady.complete(tunnelStream)

            buildTcpPacketNative(
                srcIpBits = session.key.dstIpBits,
                dstIpBits = session.key.srcIpBits,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seqNum = session.initialServerSeq,
                ackNum = initialAck,
                flags = IpPacketParser.TCP_SYN or IpPacketParser.TCP_ACK,
                mssOption = calculateTunMss()
            )?.let { enqueueTunControlPacket(it) }
            startTunnelReader(session, tunnelStream)

            // Flush any early TCP payload that arrived before streamReady completed
            val hasPending = synchronized(session.stateLock) { session.pendingOutbound.isNotEmpty() || session.clientFinReceived }
            if (hasPending) {
                scheduleTcpFlush(session)
            }
        } catch (e: Throwable) {
            session.streamReady.completeExceptionally(e)
            AppLogger.debug(TAG, "TCP ${session.dstIp}:${session.key.dstPort} falló: ${e.message}")
            buildTcpPacketNative(
                srcIpBits = session.key.dstIpBits,
                dstIpBits = session.key.srcIpBits,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seqNum = 0L,
                ackNum = initialAck,
                flags = IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK
            )?.let { enqueueTunControlPacket(it) }
            closeSession(session.key)
        }
    }

    private suspend fun processFlushTcp(session: TcpSession) {
        val stream = runCatching { session.streamReady.await() }.getOrNull() ?: return
        if (session.closed || !running.get()) return
        try {
            session.streamWriteMutex.withLock {
                while (!session.closed && running.get()) {
                    session.flushQueued.set(false)
                    val immediate = tuningConfig.immediateFlush
                    var wroteAny = false
                    while (!session.closed && running.get()) {
                        val chunk = synchronized(session.stateLock) {
                            session.pendingOutbound.pollFirst()
                        } ?: break
                        stream.outputStream.write(chunk)
                        if (immediate) {
                            stream.outputStream.flush()
                        } else {
                            wroteAny = true
                        }
                        statisticsManager.recordBytesSent(chunk.size.toLong())
                    }
                    if (!immediate && wroteAny && !session.closed && running.get()) {
                        stream.outputStream.flush()
                    }
                    if (session.clientFinReceived && !session.halfClosedSent && !session.closed) {
                        val stillEmpty = synchronized(session.stateLock) { session.pendingOutbound.isEmpty() }
                        if (stillEmpty) {
                            session.halfClosedSent = true
                            stream.halfCloseOutput()
                        }
                    }
                    val moreQueued = synchronized(session.stateLock) { session.pendingOutbound.isNotEmpty() }
                    if (!moreQueued) break
                }
            }
        } catch (_: Throwable) {
            if (!session.closed) sendRstAndClose(session)
        }
    }

    private fun scheduleTcpFlush(session: TcpSession) {
        if (session.closed || !running.get()) return
        if (!session.flushQueued.compareAndSet(false, true)) return
        outboundChannel.trySend(OutboundTask.FlushTcp(session))
    }

    private fun startUdpRelayReceiver(relay: UdpRelaySession) {
        udpReceiverJob?.cancel()
        udpReceiverJob = scope.launch {
            val buf = ByteArray(maxOf(profile.mtu + 256, 4096))
            while (isActive && running.get()) {
                val pkt = try {
                    relay.receiveUdpPacket(buf)
                } catch (_: Throwable) {
                    null
                } ?: break

                val clientIp = pkt.clientIp ?: continue
                val clientPort = pkt.clientPort ?: continue
                val clientIpBits = NativePacketBridge.ipStringToBits(clientIp)
                val client = udpFlowClients[UdpFlowKey(clientIpBits, clientPort)] ?: continue
                if (pkt.length <= 0) continue

                val remoteIpBits = NativePacketBridge.ipStringToBits(pkt.remoteIp)
                val replyPacket = buildUdpPacketNative(
                    srcIpBits = remoteIpBits,
                    dstIpBits = client.clientIpBits,
                    srcPort = pkt.remotePort,
                    dstPort = client.clientPort,
                    payload = buf,
                    payloadOffset = 0,
                    payloadLength = pkt.length
                ) ?: continue
                statisticsManager.recordBytesReceived(pkt.length.toLong())
                statisticsManager.recordPacketForwarded()
                enqueueTunWriteBlocking(replyPacket)
            }
        }
    }

    private fun handleUdpPacket(directBuffer: ByteBuffer, meta: IntArray) {
        val payloadLength = meta[NativePacketBridge.META_PAYLOAD_LENGTH]
        if (payloadLength <= 0) return
        val payloadOffset = meta[NativePacketBridge.META_PAYLOAD_OFFSET]
        val srcIpBits = meta[NativePacketBridge.META_SRC_IP_BITS]
        val dstIpBits = meta[NativePacketBridge.META_DST_IP_BITS]
        val srcPort = meta[NativePacketBridge.META_SRC_PORT]
        val dstPort = meta[NativePacketBridge.META_DST_PORT]

        if (dstPort == 53) {
            val payload = extractDirectSlice(directBuffer, payloadOffset, payloadLength)
            statisticsManager.recordBytesSent(payload.size.toLong())
            // Priority fast-lane exclusively for UDP port 53 DNS queries
            dnsOutboundChannel.trySend(
                OutboundTask.DnsQuery(
                    payload = payload,
                    clientIpBits = srcIpBits,
                    dnsServerIpBits = dstIpBits,
                    udpSrcPort = srcPort
                )
            )
        } else {
            // Silent QUIC / non-DNS UDP drop when UDPGW is unavailable so Chrome/apps fall back to TCP cleanly
            if (udpgwDisabledForSession) return
            val relay = udpRelaySession ?: return
            val payload = extractDirectSlice(directBuffer, payloadOffset, payloadLength)
            statisticsManager.recordBytesSent(payload.size.toLong())
            val flowKey = UdpFlowKey(srcIpBits, srcPort)
            udpFlowClients.putIfAbsent(flowKey, UdpClientEndpoints(srcIpBits, srcPort))
            outboundChannel.trySend(
                OutboundTask.UdpForward(
                    relay = relay,
                    srcIp = NativePacketBridge.ipBitsToString(srcIpBits),
                    srcPort = srcPort,
                    dstIp = NativePacketBridge.ipBitsToString(dstIpBits),
                    dstPort = dstPort,
                    payload = payload
                )
            )
        }
    }

    private suspend fun handleTcpPacket(
        directBuffer: ByteBuffer,
        meta: IntArray,
        seqAck: LongArray
    ) {
        val srcIpBits = meta[NativePacketBridge.META_SRC_IP_BITS]
        val dstIpBits = meta[NativePacketBridge.META_DST_IP_BITS]
        val srcPort = meta[NativePacketBridge.META_SRC_PORT]
        val dstPort = meta[NativePacketBridge.META_DST_PORT]
        val flags = meta[NativePacketBridge.META_FLAGS]
        val windowSize = meta[NativePacketBridge.META_WINDOW_SIZE]
        val payloadOffset = meta[NativePacketBridge.META_PAYLOAD_OFFSET]
        val payloadLength = meta[NativePacketBridge.META_PAYLOAD_LENGTH]
        val seqNum = seqAck[NativePacketBridge.SEQ_INDEX]
        val ackNum = seqAck[NativePacketBridge.ACK_INDEX]

        val key = TcpFlowKey(srcIpBits, srcPort, dstIpBits, dstPort)
        val isSyn = (flags and IpPacketParser.TCP_SYN) != 0
        val isAck = (flags and IpPacketParser.TCP_ACK) != 0
        val isRst = (flags and IpPacketParser.TCP_RST) != 0
        val isFin = (flags and IpPacketParser.TCP_FIN) != 0

        if (isSyn && !isAck) {
            val existing = tcpSessions[key]
            if (existing != null && !existing.closed && existing.initialClientSeq == seqNum) {
                if (existing.connected) {
                    buildTcpPacketNative(
                        srcIpBits = dstIpBits,
                        dstIpBits = srcIpBits,
                        srcPort = dstPort,
                        dstPort = srcPort,
                        seqNum = existing.initialServerSeq,
                        ackNum = (existing.initialClientSeq + 1L) and 0xFFFFFFFFL,
                        flags = IpPacketParser.TCP_SYN or IpPacketParser.TCP_ACK,
                        mssOption = calculateTunMss()
                    )?.let { enqueueTunControlPacket(it) }
                }
                return
            }

            tcpSessions.remove(key)?.close()
            val initialMySeq = seqSeed.addAndGet(65536L) and 0xFFFFFFFFL
            val initialAck = (seqNum + 1L) and 0xFFFFFFFFL
            val session = TcpSession(
                key = key,
                dstIp = NativePacketBridge.ipBitsToString(dstIpBits),
                initialClientSeq = seqNum,
                initialServerSeq = initialMySeq,
                clientNextSeq = initialAck,
                mySeq = (initialMySeq + 1L) and 0xFFFFFFFFL
            ).apply {
                clientWindow = windowSize.coerceAtLeast(4096)
            }
            tcpSessions[key] = session
            statisticsManager.setActiveTcpConnections(tcpSessions.size)
            outboundChannel.trySend(OutboundTask.OpenTcp(session, initialAck))
            return
        }

        val session = tcpSessions[key] ?: return
        if (isRst) {
            closeSession(key)
            return
        }

        var notifyWindow = false
        synchronized(session.stateLock) {
            if (session.clientWindow != windowSize) {
                session.clientWindow = windowSize
                notifyWindow = true
            }
            if (isAck) {
                val ackAdvance = seqDiff(ackNum, session.clientLastAckedSeq)
                val withinSent = seqDiff(ackNum, session.mySeq) <= 0
                if (ackAdvance > 0 && withinSent) {
                    session.clientLastAckedSeq = ackNum
                    notifyWindow = true
                }
            }
        }
        if (notifyWindow) {
            session.signalWindowChange()
        }

        if (payloadLength > 0) {
            val payload = extractDirectSlice(directBuffer, payloadOffset, payloadLength)
            var shouldAck = false
            var shouldFlush = false
            var seqNumForAck = 0L
            var ackNumForAck = 0L

            synchronized(session.stateLock) {
                val expected = session.clientNextSeq
                val diff = seqDiff(seqNum, expected)
                when {
                    diff == 0 -> {
                        enqueueInOrderLocked(session, payload)
                        drainOutOfOrderBufferLocked(session)
                        shouldAck = true
                        shouldFlush = session.pendingOutbound.isNotEmpty()
                    }
                    diff < 0 -> {
                        val endDiff = seqDiff((seqNum + payload.size.toLong()) and 0xFFFFFFFFL, expected)
                        if (endDiff > 0) {
                            val overlap = (-diff).coerceAtLeast(0)
                            if (overlap < payload.size) {
                                enqueueInOrderLocked(session, payload.copyOfRange(overlap, payload.size))
                                drainOutOfOrderBufferLocked(session)
                                shouldFlush = session.pendingOutbound.isNotEmpty()
                            }
                        }
                        shouldAck = true
                    }
                    diff in 1..65536 -> {
                        if (session.outOfOrder.size < 64) {
                            session.outOfOrder[seqNum] = payload
                        }
                        shouldAck = true
                    }
                }
                if (shouldAck) {
                    seqNumForAck = session.mySeq
                    ackNumForAck = session.clientNextSeq
                }
            }

            if (shouldFlush) {
                scheduleTcpFlush(session)
            }
            if (shouldAck) {
                buildTcpPacketNative(
                    srcIpBits = dstIpBits,
                    dstIpBits = srcIpBits,
                    srcPort = dstPort,
                    dstPort = srcPort,
                    seqNum = seqNumForAck,
                    ackNum = ackNumForAck,
                    flags = IpPacketParser.TCP_ACK
                )?.let { enqueueTunControlPacket(it) }
            }
        }

        if (isFin) {
            var seqNumForFinAck: Long
            var ackNumForFinAck: Long
            var bothFinDone = false
            synchronized(session.stateLock) {
                val expectedEnd = (seqNum + payloadLength.toLong()) and 0xFFFFFFFFL
                if (seqDiff(expectedEnd, session.clientNextSeq) == 0) {
                    session.clientNextSeq = (session.clientNextSeq + 1L) and 0xFFFFFFFFL
                }
                session.clientFinReceived = true
                seqNumForFinAck = session.mySeq
                ackNumForFinAck = session.clientNextSeq
                bothFinDone = session.serverFinSent && session.pendingOutbound.isEmpty()
            }
            scheduleTcpFlush(session)
            buildTcpPacketNative(
                srcIpBits = dstIpBits,
                dstIpBits = srcIpBits,
                srcPort = dstPort,
                dstPort = srcPort,
                seqNum = seqNumForFinAck,
                ackNum = ackNumForFinAck,
                flags = IpPacketParser.TCP_ACK
            )?.let { enqueueTunControlPacket(it) }
            if (bothFinDone) {
                closeSession(key)
            }
        } else if (isAck && session.serverFinSent && payloadLength == 0) {
            val shouldClose = synchronized(session.stateLock) {
                session.clientFinReceived || seqDiff(ackNum, session.mySeq) >= 0
            }
            if (shouldClose) {
                closeSession(key)
            }
        }
    }

    private fun enqueueInOrderLocked(session: TcpSession, data: ByteArray) {
        if (data.isEmpty()) return
        session.clientNextSeq = (session.clientNextSeq + data.size.toLong()) and 0xFFFFFFFFL
        session.pendingOutbound.addLast(data)
    }

    private fun drainOutOfOrderBufferLocked(session: TcpSession) {
        while (session.outOfOrder.isNotEmpty()) {
            val nextSeq = session.clientNextSeq
            val exact = session.outOfOrder.remove(nextSeq)
            if (exact != null) {
                enqueueInOrderLocked(session, exact)
                continue
            }
            var earliestKey: Long? = null
            var earliestDiff = Int.MAX_VALUE
            for (k in session.outOfOrder.keys) {
                val d = seqDiff(k, nextSeq)
                if (d <= 0 && d < earliestDiff) {
                    earliestKey = k
                    earliestDiff = d
                }
            }
            val key = earliestKey ?: break
            val buffered = session.outOfOrder.remove(key) ?: break
            val overlap = (-earliestDiff).coerceAtLeast(0)
            if (overlap < buffered.size) {
                enqueueInOrderLocked(session, buffered.copyOfRange(overlap, buffered.size))
            }
        }
    }

    private fun waitForClientWindowIfNeeded(session: TcpSession, desiredLen: Int) {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLIENT_WINDOW_WAIT_CAP_MS)
        while (!session.closed && running.get()) {
            val canSend = synchronized(session.stateLock) {
                val win = session.clientWindow
                val inFlight = seqDiff(session.mySeq, session.clientLastAckedSeq).coerceAtLeast(0)
                if (win <= 0) {
                    false
                } else {
                    inFlight == 0 || (inFlight + desiredLen <= win) || (win - inFlight > 0)
                }
            }
            if (canSend) return
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) return
            session.windowLock.lock()
            try {
                session.windowCondition.await(minOf(remainingNs, 100_000_000L), TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                return
            } finally {
                session.windowLock.unlock()
            }
        }
    }

    private fun startTunnelReader(session: TcpSession, stream: TunnelStream) {
        val mss = calculateTunMss()
        session.readerJob = scope.launch {
            var readBuf = ByteArray(tuningConfig.transferBufferBytes)
            try {
                while (isActive && running.get() && !session.closed) {
                    val targetSize = tuningConfig.transferBufferBytes
                    if (readBuf.size != targetSize) {
                        readBuf = ByteArray(targetSize)
                    }
                    val n = runInterruptible(Dispatchers.IO) {
                        stream.inputStream.read(readBuf)
                    }
                    if (n == -1) {
                        emitServerFin(session)
                        break
                    }
                    if (n > 0) {
                        statisticsManager.recordBytesReceived(n.toLong())
                        var offset = 0
                        while (offset < n && isActive && running.get() && !session.closed) {
                            val candidateLen = minOf(mss, n - offset)
                            runInterruptible(Dispatchers.IO) {
                                waitForClientWindowIfNeeded(session, candidateLen)
                            }
                            if (!isActive || !running.get() || session.closed) break

                            var segLen = candidateLen
                            var dataPkt: ByteArray
                            synchronized(session.stateLock) {
                                val win = session.clientWindow
                                val inFlight = seqDiff(session.mySeq, session.clientLastAckedSeq).coerceAtLeast(0)
                                val avail = win - inFlight
                                if (win > 0 && inFlight > 0 && avail in 1 until segLen) {
                                    segLen = avail
                                }
                                val isChunkTail = (offset + segLen >= n)
                                val tcpFlags = if (isChunkTail) {
                                    IpPacketParser.TCP_PSH or IpPacketParser.TCP_ACK
                                } else {
                                    IpPacketParser.TCP_ACK
                                }
                                dataPkt = buildTcpPacketNative(
                                    srcIpBits = session.key.dstIpBits,
                                    dstIpBits = session.key.srcIpBits,
                                    srcPort = session.key.dstPort,
                                    dstPort = session.key.srcPort,
                                    seqNum = session.mySeq,
                                    ackNum = session.clientNextSeq,
                                    flags = tcpFlags,
                                    payload = readBuf,
                                    payloadOffset = offset,
                                    payloadLength = segLen
                                ) ?: break
                                session.mySeq = (session.mySeq + segLen.toLong()) and 0xFFFFFFFFL
                            }
                            offset += segLen
                            // Blocking put into bounded queue provides real SSH window backpressure
                            enqueueTunWriteBlocking(dataPkt)
                        }
                    }
                }
            } catch (_: Throwable) {
                if (!session.closed && running.get()) {
                    if (session.clientFinReceived && !session.serverFinSent) {
                        runCatching { emitServerFin(session) }
                    } else if (!session.serverFinSent) {
                        runCatching { sendRstAndClose(session) }
                    }
                }
            }
        }
    }

    private fun emitServerFin(session: TcpSession) {
        var finPkt: ByteArray?
        var closeNow: Boolean
        synchronized(session.stateLock) {
            if (session.serverFinSent || session.closed) return
            session.serverFinSent = true
            finPkt = buildTcpPacketNative(
                srcIpBits = session.key.dstIpBits,
                dstIpBits = session.key.srcIpBits,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seqNum = session.mySeq,
                ackNum = session.clientNextSeq,
                flags = IpPacketParser.TCP_FIN or IpPacketParser.TCP_ACK
            )
            session.mySeq = (session.mySeq + 1L) and 0xFFFFFFFFL
            closeNow = session.clientFinReceived
        }
        finPkt?.let { enqueueTunControlPacket(it) }
        if (closeNow) {
            closeSession(session.key)
        }
    }

    private fun sendRstAndClose(session: TcpSession) {
        val rst = synchronized(session.stateLock) {
            buildTcpPacketNative(
                srcIpBits = session.key.dstIpBits,
                dstIpBits = session.key.srcIpBits,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seqNum = session.mySeq,
                ackNum = session.clientNextSeq,
                flags = IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK
            )
        }
        rst?.let { enqueueTunControlPacket(it) }
        closeSession(session.key)
    }

    private fun extractDirectSlice(directBuffer: ByteBuffer, offset: Int, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val out = ByteArray(length)
        directBuffer.limit(directBuffer.capacity())
        directBuffer.position(offset)
        directBuffer.get(out, 0, length)
        return out
    }

    private fun buildTcpPacketNative(
        srcIpBits: Int,
        dstIpBits: Int,
        srcPort: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        windowSize: Int = 65535,
        payload: ByteArray? = null,
        payloadOffset: Int = 0,
        payloadLength: Int = payload?.size ?: 0,
        mssOption: Int = 0
    ): ByteArray? {
        synchronized(nativeBuildLock) {
            val len = NativePacketBridge.buildTcpPacket(
                outDirectBuffer = tunWriteDirectBuffer,
                srcIpBits = srcIpBits,
                dstIpBits = dstIpBits,
                srcPort = srcPort,
                dstPort = dstPort,
                seqNum = seqNum,
                ackNum = ackNum,
                flags = flags,
                windowSize = windowSize,
                payload = payload,
                payloadOffset = payloadOffset,
                payloadLength = payloadLength,
                mssOption = mssOption
            )
            if (len <= 0) return null
            val packet = ByteArray(len)
            tunWriteDirectBuffer.limit(tunWriteDirectBuffer.capacity())
            tunWriteDirectBuffer.position(0)
            tunWriteDirectBuffer.get(packet, 0, len)
            return packet
        }
    }

    private fun buildUdpPacketNative(
        srcIpBits: Int,
        dstIpBits: Int,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray?,
        payloadOffset: Int = 0,
        payloadLength: Int = payload?.size ?: 0
    ): ByteArray? {
        synchronized(nativeBuildLock) {
            val len = NativePacketBridge.buildUdpPacket(
                outDirectBuffer = tunWriteDirectBuffer,
                srcIpBits = srcIpBits,
                dstIpBits = dstIpBits,
                srcPort = srcPort,
                dstPort = dstPort,
                payload = payload,
                payloadOffset = payloadOffset,
                payloadLength = payloadLength
            )
            if (len <= 0) return null
            val packet = ByteArray(len)
            tunWriteDirectBuffer.limit(tunWriteDirectBuffer.capacity())
            tunWriteDirectBuffer.position(0)
            tunWriteDirectBuffer.get(packet, 0, len)
            return packet
        }
    }

    private fun closeSession(key: TcpFlowKey) {
        tcpSessions.remove(key)?.close()
        statisticsManager.setActiveTcpConnections(tcpSessions.size)
    }

    private fun calculateTunMss(): Int = (profile.mtu - 60).coerceIn(512, 1400)

    private fun seqDiff(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        readLoopJob?.cancel()
        tunWriterThread?.interrupt()
        tunWriterThread = null
        workerJobs.forEach { it.cancel() }
        workerJobs.clear()
        dnsOutboundChannel.close()
        outboundChannel.close()
        udpReceiverJob?.cancel()
        tcpSessions.values.forEach { it.close() }
        tcpSessions.clear()
        udpFlowClients.clear()
        tunWriteQueue.clear()
        statisticsManager.setActiveTcpConnections(0)
        runCatching { udpRelaySession?.close() }
        udpRelaySession = null
        runCatching { dnsManager.close() }
        runCatching { inputStream.close() }
        runCatching { outputStream.close() }
        scope.cancel()
        AppLogger.info(TAG, "Router TUN detenido y recursos liberados.")
    }

    companion object {
        private const val TAG = "TunPacketRouter"
        internal const val DIRECT_PACKET_BUFFER_BYTES = 65_535
        internal const val COPY_BUFFER_BYTES = 16_384
        internal const val TUN_WRITE_QUEUE_CAPACITY = 64
        private const val CLIENT_WINDOW_WAIT_CAP_MS = 1_200L
        private const val DNS_WORKER_COUNT = 4
        private const val OUTBOUND_WORKER_COUNT = 16
    }
}
