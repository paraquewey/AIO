package com.example.vpn.tun

import android.os.ParcelFileDescriptor
import com.example.core.connection.DataPlaneProgressKind
import com.example.core.connection.OutboundDemandKind
import com.example.core.connection.TrafficStallWatchdog
import com.example.core.logger.AppLogger
import com.example.core.stats.StatisticsManager
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.MonotonicClock
import com.example.engines.adapter.TransportHealthState
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.TunnelTransportHolder
import com.example.engines.adapter.UdpRelaySession
import com.example.engines.ssh.BadVpnUdpgwClient
import com.example.engines.ssh.SshTunnelEngine
import com.example.engines.ssh.UdpgwProbeResult
import com.example.engines.ssh.UdpgwState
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

    fun pollImmediateForTest(): ByteArray? {
        lock.lock()
        return try {
            urgentDeque.pollFirst() ?: deque.pollFirst()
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

internal class BoundedByteArrayPool(
    initialMaxBuffers: Int = 24,
    private val maxTotalBytes: Int = 768 * 1024
) {
    private val lock = Any()
    private val pool = ArrayDeque<ByteArray>()
    private var maxBuffers = initialMaxBuffers.coerceIn(4, 48)
    private var currentBufferSize = 0
    private var lastAcquireLogMs = 0L
    private var lastReleaseLogMs = 0L

    fun setMaxBuffers(limit: Int) {
        synchronized(lock) {
            maxBuffers = limit.coerceIn(4, 48)
            while (pool.size > maxBuffers) {
                pool.removeLast()
            }
        }
    }

    fun acquire(bufferSize: Int): ByteArray {
        val now = System.currentTimeMillis()
        var reused = false
        val buf = synchronized(lock) {
            if (currentBufferSize != bufferSize) {
                pool.clear()
                currentBufferSize = bufferSize
            }
            val pooled = pool.pollFirst()
            if (pooled != null) {
                reused = true
                pooled
            } else {
                ByteArray(bufferSize)
            }
        }
        if (now - lastAcquireLogMs >= 15_000L) {
            lastAcquireLogMs = now
            AppLogger.debug(
                "TunPacketRouter",
                "BUFFER_POOL_ACQUIRED size=${bufferSize} reused=$reused"
            )
        }
        return buf
    }

    fun release(buffer: ByteArray) {
        val now = System.currentTimeMillis()
        var stored = false
        synchronized(lock) {
            if (buffer.size == currentBufferSize &&
                pool.size < maxBuffers &&
                ((pool.size + 1) * buffer.size) <= maxTotalBytes
            ) {
                pool.addLast(buffer)
                stored = true
            }
        }
        if (now - lastReleaseLogMs >= 15_000L) {
            lastReleaseLogMs = now
            AppLogger.debug(
                "TunPacketRouter",
                "BUFFER_POOL_RELEASED size=${buffer.size} pooled=$stored"
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            pool.clear()
        }
    }
}

class TunPacketRouter(
    private val tunFd: ParcelFileDescriptor,
    private val profile: TunnelProfile,
    private val dnsConfig: DnsManager.ResolvedDnsConfig,
    engine: TunnelEngine,
    private val dnsManager: DnsManager,
    private val statisticsManager: StatisticsManager,
    initialTuning: EngineTuningConfig = EngineTuningConfig(),
    private val onUdpgwStatusChanged: ((Boolean) -> Unit)? = null,
    private val onThroughputSample: ((Long) -> Unit)? = null,
    transportHolder: TunnelTransportHolder? = null,
    private val clockMs: () -> Long = { MonotonicClock.elapsedRealtimeMs() },
    trafficStallWatchdog: TrafficStallWatchdog? = null
) {
    @Volatile
    private var tuningConfig: EngineTuningConfig = initialTuning

    @Volatile
    private var stallWatchdog: TrafficStallWatchdog? = trafficStallWatchdog

    fun attachWatchdog(watchdog: TrafficStallWatchdog?) {
        stallWatchdog = watchdog
    }

    private val activeTransportHolder: TunnelTransportHolder = transportHolder ?: TunnelTransportHolder(0L).apply {
        activate(engine, 0L, dnsConfig)
    }

    init {
        dnsManager.attachTransportHolder(activeTransportHolder)
    }

    @Volatile
    private var activeEngine: TunnelEngine = engine

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dnsSemaphore = Semaphore(24)
    private val running = AtomicBoolean(false)
    private val outputStream = FileOutputStream(tunFd.fileDescriptor)
    private val inputStream = FileInputStream(tunFd.fileDescriptor)
    private val tunOutputLock = Any()
    private val tcpSessions = ConcurrentHashMap<TcpFlowKey, TcpSession>()
    private val udpFlowClients = ConcurrentHashMap<UdpFlowKey, UdpClientEndpoints>()

    // Bounded channels: never use Channel.UNLIMITED; overflow triggers explicit SERVFAIL / TCP RST
    private val dnsOutboundChannel = Channel<OutboundTask.DnsQuery>(capacity = DNS_OUTBOUND_QUEUE_CAPACITY)
    private val outboundChannel = Channel<OutboundTask>(capacity = OUTBOUND_QUEUE_CAPACITY)

    // Dynamically bounded FIFO TUN write queue providing real blocking backpressure to SSH channel readers
    private val tunWriteQueue = DynamicBoundedPacketQueue(initialTuning.clampedTunQueueCapacity)
    private val bufferPool = BoundedByteArrayPool(
        initialMaxBuffers = if (initialTuning.transferBufferKb <= 8) 12 else 24
    )
    private val maxInFlightTcpOpens = AtomicInteger((initialTuning.clampedConcurrency * 2).coerceIn(16, 128))
    private val inFlightTcpOpens = AtomicInteger(0)

    fun updateTuning(config: EngineTuningConfig) {
        tuningConfig = config
        tunWriteQueue.setCapacity(config.clampedTunQueueCapacity)
        maxInFlightTcpOpens.set((config.clampedConcurrency * 2).coerceIn(16, 128))
        bufferPool.setMaxBuffers(if (config.transferBufferKb <= 8) 12 else 24)
    }

    internal fun currentTunQueueCapacity(): Int = tunWriteQueue.capacity()

    @Volatile
    private var udpRelaySession: UdpRelaySession? = null
    @Volatile
    private var udpRelayEpoch: Long = -1L
    @Volatile
    private var udpgwState: UdpgwState = UdpgwState.UNKNOWN
    private val udpgwProbeInFlight = AtomicBoolean(false)

    @Volatile
    private var nextUdpgwProbeAtMs: Long = 0L

    @Volatile
    private var udpgwFailureCount: Int = 0
    @Volatile
    private var udpgwRefusedCount: Int = 0
    private val icmpRateLimitLock = Any()
    private var lastIcmpSentAtMs: Long = 0L
    private val throughputWindowBytes = AtomicLong(0L)
    private val lastThroughputSampleMs = AtomicLong(System.currentTimeMillis())

    fun currentUdpgwState(): UdpgwState = udpgwState

    fun isUdpgwAvailable(): Boolean = udpgwState == UdpgwState.AVAILABLE

    internal data class TcpSessionMetricsSnapshot(
        val lastClientPayloadTxMs: Long,
        val lastUpstreamPayloadRxMs: Long,
        val lastTcpAckProgressMs: Long,
        val txBytes: Long,
        val rxBytes: Long,
        val lastClientAckedSeq: Long
    )

    internal fun inspectFirstTcpSessionMetricsForTest(): TcpSessionMetricsSnapshot? {
        val s = tcpSessions.values.firstOrNull() ?: return null
        return TcpSessionMetricsSnapshot(
            lastClientPayloadTxMs = s.lastClientPayloadTxMs,
            lastUpstreamPayloadRxMs = s.lastUpstreamPayloadRxMs,
            lastTcpAckProgressMs = s.lastTcpAckProgressMs,
            txBytes = s.txBytes,
            rxBytes = s.rxBytes,
            lastClientAckedSeq = s.clientLastAckedSeq
        )
    }

    internal fun nextUdpgwProbeAtMsForTest(): Long = nextUdpgwProbeAtMs

    internal var udpgwProberOverride: (suspend (epoch: Long, engine: TunnelEngine, onDisconnected: (String, Long) -> Unit) -> UdpgwProbeResult)? = null

    internal suspend fun runUdpgwProbeForTest(epoch: Long = activeTransportHolder.currentEpoch, engine: TunnelEngine = activeEngine) {
        probeUdpgw(epoch, engine)
    }

    internal suspend fun injectTcpPacketForTest(packet: ByteArray) {
        val ip = IpPacketParser.parseIpv4(packet, packet.size) ?: return
        if (ip.protocol == IpPacketParser.PROTO_TCP) {
            handleTcpPacket(packet, ip)
        }
    }

    internal var allowQueueWhenStoppedForTest: Boolean = false

    internal fun pollTunControlPacketForTest(): ByteArray? = tunWriteQueue.pollImmediateForTest()

    internal fun activeTcpSessionCountForTest(): Int = tcpSessions.size

    private var udpReceiverJob: Job? = null
    private var readLoopJob: Job? = null
    private var tunWriterThread: Thread? = null
    private val workerJobs = mutableListOf<Job>()
    private val seqSeed = AtomicLong(1_000_000L)

    data class TcpFlowKey(
        val srcIp: String,
        val srcPort: Int,
        val dstIp: String,
        val dstPort: Int
    )

    data class UdpFlowKey(
        val clientIp: String,
        val clientPort: Int
    )

    data class UdpClientEndpoints(
        val clientIpBytes: ByteArray,
        val clientPort: Int
    )

    private sealed interface OutboundTask {
        data class DnsQuery(
            val payload: ByteArray,
            val ip: IpPacketParser.Ipv4Packet,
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
        val clientIpBytes: ByteArray,
        val serverIpBytes: ByteArray,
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

        private val closedFlag = AtomicBoolean(false)
        val closed: Boolean
            get() = closedFlag.get()

        @Volatile
        var connected: Boolean = false

        @Volatile
        var clientFinReceived: Boolean = false

        @Volatile
        var halfClosedSent: Boolean = false

        @Volatile
        var serverFinSent: Boolean = false

        @Volatile
        var rstSent: Boolean = false

        @Volatile
        var clientWindow: Int = 65535

        @Volatile
        var clientLastAckedSeq: Long = mySeq

        @Volatile
        var lastClientPayloadTxMs: Long = 0L

        @Volatile
        var lastUpstreamPayloadRxMs: Long = 0L

        @Volatile
        var lastTcpAckProgressMs: Long = 0L

        @Volatile
        var txBytes: Long = 0L

        @Volatile
        var rxBytes: Long = 0L

        @Volatile
        var lastIoErrorMs: Long = 0L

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
            if (!closedFlag.compareAndSet(false, true)) return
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

        val socksPort = activeEngine.getLocalSocksPort()
        if (socksPort != null) {
            AppLogger.info(TAG, "SSH Port Forwarding (direct-tcpip / SOCKS5 127.0.0.1:$socksPort) listo")
        }
        AppLogger.info(
            TAG,
            "Router TUN FIFO activo (buf=${tuningConfig.transferBufferKb} KB, flush=${if (tuningConfig.immediateFlush) "inmediato" else "agrupado"}, cola TUN=${tunWriteQueue.capacity()}, DNS Fast-Lane UDP/53, DNS1=${dnsConfig.primaryDns}, DNS2=${dnsConfig.secondaryDns}, modo=${dnsConfig.dnsMode.name})"
        )

        startTunWriterLoop()
        startWorkers()

        scope.launch {
            probeUdpgw(activeTransportHolder.currentEpoch, activeEngine)
        }

        readLoopJob = scope.launch {
            val buffer = ByteArray(maxOf(profile.mtu + 128, 4096))
            AppLogger.info(TAG, "Router TUN iniciado (MTU=${profile.mtu})")
            while (isActive && running.get()) {
                val bytesRead = try {
                    inputStream.read(buffer)
                } catch (e: IOException) {
                    if (running.get()) AppLogger.warn(TAG, "Lectura TUN finalizada: ${e.message}")
                    break
                }
                if (bytesRead <= 0) continue
                val ipVersion = IpPacketParser.extractIpVersion(buffer, bytesRead)
                when (ipVersion) {
                    6 -> {
                        statisticsManager.recordIpv6PacketDropped()
                        AppLogger.warnRateLimited(
                            TAG,
                            "ipv6_packet_dropped",
                            "Paquete IPv6 descartado en router TUN (política fail-closed, Etapa A)"
                        )
                        continue
                    }
                    4 -> {
                        statisticsManager.recordPacketForwarded()
                        val ip = IpPacketParser.parseIpv4(buffer, bytesRead) ?: continue
                        when (ip.protocol) {
                            IpPacketParser.PROTO_UDP -> handleUdpPacket(buffer, ip)
                            IpPacketParser.PROTO_TCP -> handleTcpPacket(buffer, ip)
                        }
                    }
                    else -> continue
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
        if (!running.get() && !allowQueueWhenStoppedForTest) return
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
                dnsConfig = dnsConfig,
                engine = activeEngine,
                udpRelay = udpRelaySession
            ) ?: return@withPermit
            if (!running.get()) return@withPermit
            statisticsManager.recordDnsQuery()
            statisticsManager.recordBytesReceived(dnsResp.size.toLong())
            statisticsManager.recordPacketForwarded()
            stallWatchdog?.recordDataPlaneProgress(
                activeTransportHolder.currentEpoch,
                DataPlaneProgressKind.DNS_RESPONSE,
                dnsResp.size.toLong()
            )
            val replyPacket = IpPacketParser.buildIpv4UdpPacket(
                srcIpBytes = task.ip.dstIpBytes,
                dstIpBytes = task.ip.srcIpBytes,
                srcPort = 53,
                dstPort = task.udpSrcPort,
                payload = dnsResp
            )
            // DNS UDP/53 replies bypass bulk download queues to keep resolution snappy
            runCatching { writePacketToTun(replyPacket) }
        }
    }

    private suspend fun processUdpForward(task: OutboundTask.UdpForward) {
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
            AppLogger.warnRateLimited(
                TAG,
                "udp_relay_send",
                "Error enviando UDP vía UDPGW (${task.dstIp}:${task.dstPort}): ${err.message}"
            )
            if (udpRelaySession === task.relay) {
                markUdpgwUnavailable(task.relay, udpRelayEpoch)
            }
        }
    }

    private suspend fun processOpenTcp(session: TcpSession, initialAck: Long) {
        if (session.closed || !running.get()) return
        val currentOpening = inFlightTcpOpens.incrementAndGet()
        if (currentOpening > maxInFlightTcpOpens.get()) {
            inFlightTcpOpens.decrementAndGet()
            AppLogger.warnRateLimited(
                TAG,
                "tcp_open_gate_saturated",
                "Límite de apertura TCP en vuelo alcanzado ($currentOpening/${maxInFlightTcpOpens.get()})"
            )
            emitInitialRstAndClose(session, initialAck)
            return
        }
        try {
            val tunnelStream = activeTransportHolder.openTcpTunnel(session.key.dstIp, session.key.dstPort)
            if (session.closed || !running.get()) {
                runCatching { tunnelStream.close() }
                return
            }
            session.stream = tunnelStream
            session.connected = true
            session.streamReady.complete(tunnelStream)

            val synAck = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = session.serverIpBytes,
                dstIpBytes = session.clientIpBytes,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seqNum = session.initialServerSeq,
                ackNum = initialAck,
                flags = IpPacketParser.TCP_SYN or IpPacketParser.TCP_ACK,
                mssOption = calculateTunMss()
            )
            enqueueTunControlPacket(synAck)
            startTunnelReader(session, tunnelStream)

            // Flush any early TCP payload that arrived before streamReady completed
            val hasPending = synchronized(session.stateLock) { session.pendingOutbound.isNotEmpty() || session.clientFinReceived }
            if (hasPending) {
                scheduleTcpFlush(session)
            }
        } catch (e: Throwable) {
            session.streamReady.completeExceptionally(e)
            AppLogger.debug(TAG, "TCP ${session.key.dstIp}:${session.key.dstPort} falló: ${e.message}")
            emitInitialRstAndClose(session, initialAck)
        } finally {
            inFlightTcpOpens.decrementAndGet()
        }
    }

    private fun emitInitialRstAndClose(session: TcpSession, initialAck: Long) {
        val shouldSend = synchronized(session.stateLock) {
            if (session.closed || session.rstSent) false else {
                session.rstSent = true
                true
            }
        }
        if (shouldSend) {
            val rst = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = session.serverIpBytes,
                dstIpBytes = session.clientIpBytes,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seqNum = 0L,
                ackNum = initialAck,
                flags = IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK
            )
            enqueueTunControlPacket(rst)
        }
        closeSession(session.key)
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
                        session.lastClientPayloadTxMs = clockMs()
                        session.txBytes += chunk.size.toLong()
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
            session.lastIoErrorMs = clockMs()
            if (!session.closed) sendRstAndClose(session)
        }
    }

    private fun scheduleTcpFlush(session: TcpSession) {
        if (session.closed || !running.get()) return
        if (!session.flushQueued.compareAndSet(false, true)) return
        if (outboundChannel.trySend(OutboundTask.FlushTcp(session)).isFailure) {
            session.flushQueued.set(false)
            AppLogger.warnRateLimited(TAG, "outbound_flush_drop", "Cola de escritura TCP llena; reintento diferido")
        }
    }

    private fun startUdpRelayReceiver(relay: UdpRelaySession, relayEpoch: Long) {
        udpReceiverJob?.cancel()
        udpReceiverJob = scope.launch {
            val buf = ByteArray(maxOf(profile.mtu + 256, 4096))
            try {
                while (isActive && running.get()) {
                    val pkt = try {
                        relay.receiveUdpPacket(buf)
                    } catch (_: Throwable) {
                        null
                    } ?: break

                    val clientIp = pkt.clientIp ?: continue
                    val clientPort = pkt.clientPort ?: continue
                    val client = udpFlowClients[UdpFlowKey(clientIp, clientPort)] ?: continue
                    if (pkt.length <= 0) continue

                    val remoteIpBytes = IpPacketParser.ipStringToBytes(pkt.remoteIp)
                    val replyPacket = IpPacketParser.buildIpv4UdpPacket(
                        srcIpBytes = remoteIpBytes,
                        dstIpBytes = client.clientIpBytes,
                        srcPort = pkt.remotePort,
                        dstPort = client.clientPort,
                        payload = buf,
                        payloadLength = pkt.length
                    )
                    statisticsManager.recordBytesReceived(pkt.length.toLong())
                    statisticsManager.recordPacketForwarded()
                    val progressKind = if (pkt.remotePort == 443) {
                        DataPlaneProgressKind.QUIC_INBOUND
                    } else {
                        DataPlaneProgressKind.UDP_INBOUND
                    }
                    stallWatchdog?.recordDataPlaneProgress(relayEpoch, progressKind, pkt.length.toLong())
                    enqueueTunWriteBlocking(replyPacket)
                }
            } finally {
                if (running.get() && udpRelaySession === relay && activeTransportHolder.currentEpoch == relayEpoch) {
                    markUdpgwUnavailable(relay, relayEpoch)
                }
            }
        }
    }

    private fun computeUdpgwBackoffMs(failureCount: Int): Long {
        val idx = (failureCount - 1).coerceIn(0, UDPGW_BACKOFF_SCHEDULE_MS.lastIndex)
        return UDPGW_BACKOFF_SCHEDULE_MS[idx]
    }

    private fun markUdpgwUnavailable(brokenRelay: UdpRelaySession?, expectedEpoch: Long) {
        if (expectedEpoch != activeTransportHolder.currentEpoch) {
            AppLogger.debug(TAG, "UDPGW disconnect de generación antigua ignorado (expected=$expectedEpoch, current=${activeTransportHolder.currentEpoch})")
            runCatching { brokenRelay?.close() }
            return
        }
        val prevState = udpgwState
        if (udpRelaySession === brokenRelay || brokenRelay == null) {
            udpRelaySession = null
        }
        runCatching { brokenRelay?.close() }
        udpgwFailureCount++
        val backoff = computeUdpgwBackoffMs(udpgwFailureCount)
        nextUdpgwProbeAtMs = clockMs() + backoff
        if (udpgwState != UdpgwState.UNAVAILABLE) {
            udpgwState = UdpgwState.TEMPORARILY_UNAVAILABLE
        }
        if (prevState == UdpgwState.AVAILABLE) {
            AppLogger.warn(TAG, "UDPGW_TEMPORARILY_UNAVAILABLE (reintento en ${backoff / 1000}s)")
            onUdpgwStatusChanged?.invoke(false)
        }
    }

    fun resetUdpgwStateOnEnvironmentChange(reason: String, triggerProbe: Boolean = false) {
        AppLogger.info(TAG, "UDPGW reset a UNKNOWN ($reason)")
        udpgwState = UdpgwState.UNKNOWN
        udpgwRefusedCount = 0
        udpgwFailureCount = 0
        nextUdpgwProbeAtMs = 0L
        if (triggerProbe && running.get() && activeTransportHolder.currentState == TransportHealthState.ACTIVE) {
            maybeTriggerUdpgwRecoveryProbe()
        }
    }

    private suspend fun probeUdpgw(epoch: Long, engine: TunnelEngine) {
        if (activeTransportHolder.currentEpoch != epoch) return
        if (activeTransportHolder.currentState != TransportHealthState.ACTIVE) return
        udpgwState = UdpgwState.CONNECTING
        try {
            val onDisconnectCb: (String, Long) -> Unit = { reason, genId ->
                if (genId == activeTransportHolder.currentEpoch &&
                    activeTransportHolder.currentState == TransportHealthState.ACTIVE
                ) {
                    AppLogger.warn(TAG, "UDPGW desconectado en epoch=$genId: $reason")
                    markUdpgwUnavailable(null, genId)
                } else {
                    AppLogger.debug(
                        TAG,
                        "UDPGW callback obsoleto ignorado (callbackGen=$genId, activeEpoch=${activeTransportHolder.currentEpoch})"
                    )
                }
            }
            val result = udpgwProberOverride?.invoke(epoch, engine, onDisconnectCb)
                ?: if (engine is SshTunnelEngine) {
                    engine.openUdpRelayWithResult(generationId = epoch, onDisconnected = onDisconnectCb)
                } else {
                    val relay = runCatching { engine.openUdpRelay() }.getOrNull()
                    if (relay != null) {
                        UdpgwProbeResult.Success(relay)
                    } else {
                        UdpgwProbeResult.ServerRefused("UDPGW no configurado")
                    }
                }

            when (result) {
                is UdpgwProbeResult.Success -> {
                    if (activeTransportHolder.currentEpoch == epoch &&
                        activeTransportHolder.currentState == TransportHealthState.ACTIVE
                    ) {
                        val old = udpRelaySession
                        if (old !== result.relay) {
                            runCatching { old?.close() }
                        }
                        udpRelaySession = result.relay
                        udpRelayEpoch = epoch
                        udpgwState = UdpgwState.AVAILABLE
                        udpgwFailureCount = 0
                        udpgwRefusedCount = 0
                        nextUdpgwProbeAtMs = 0L
                        if (running.get()) {
                            startUdpRelayReceiver(result.relay, epoch)
                        }
                        onUdpgwStatusChanged?.invoke(true)
                        AppLogger.info(TAG, "UDPGW_AVAILABLE en epoch=$epoch")
                    } else {
                        runCatching { result.relay.close() }
                    }
                }
                is UdpgwProbeResult.ServerRefused -> {
                    if (activeTransportHolder.currentEpoch != epoch) return
                    udpgwRefusedCount++
                    if (udpgwRefusedCount < 2) {
                        // Do not interpret a single SSH_OPEN_CONNECT_FAILED as permanent daemon absence
                        udpgwFailureCount++
                        val backoff = computeUdpgwBackoffMs(udpgwFailureCount)
                        udpgwState = UdpgwState.TEMPORARILY_UNAVAILABLE
                        nextUdpgwProbeAtMs = clockMs() + backoff
                        AppLogger.info(TAG, "UDPGW rechazo inicial en epoch=$epoch; reintento en ${backoff / 1000}s: ${result.reason}")
                    } else {
                        udpgwState = UdpgwState.UNAVAILABLE
                        nextUdpgwProbeAtMs = Long.MAX_VALUE
                        AppLogger.info(TAG, "UDPGW confirmado UNAVAILABLE en epoch=$epoch: ${result.reason}")
                    }
                    onUdpgwStatusChanged?.invoke(false)
                }
                is UdpgwProbeResult.Timeout,
                is UdpgwProbeResult.Error -> {
                    if (activeTransportHolder.currentEpoch != epoch) return
                    AppLogger.warn(TAG, "Sondeo UDPGW falló temporalmente en epoch=$epoch: $result")
                    markUdpgwUnavailable(null, epoch)
                }
                is UdpgwProbeResult.TransportDead -> {
                    if (activeTransportHolder.currentEpoch == epoch) {
                        udpgwState = UdpgwState.TEMPORARILY_UNAVAILABLE
                        onUdpgwStatusChanged?.invoke(false)
                    }
                }
            }
        } catch (t: Throwable) {
            AppLogger.warn(TAG, "Excepción sondeando UDPGW: ${t.message}")
            markUdpgwUnavailable(null, epoch)
        }
    }

    private fun maybeTriggerUdpgwRecoveryProbe() {
        if (!running.get()) return
        val state = udpgwState
        if (state == UdpgwState.AVAILABLE || state == UdpgwState.UNAVAILABLE || state == UdpgwState.CONNECTING) return
        if (activeTransportHolder.currentState != TransportHealthState.ACTIVE) return
        val now = clockMs()
        if (now < nextUdpgwProbeAtMs) return
        if (!udpgwProbeInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                if (!running.get() || udpgwState == UdpgwState.AVAILABLE || udpgwState == UdpgwState.UNAVAILABLE) return@launch
                probeUdpgw(activeTransportHolder.currentEpoch, activeEngine)
            } finally {
                udpgwProbeInFlight.set(false)
            }
        }
    }

    private fun handleUdpPacket(buffer: ByteArray, ip: IpPacketParser.Ipv4Packet) {
        val udp = IpPacketParser.parseUdp(buffer, ip) ?: return
        if (udp.payloadLength <= 0) return

        if (udp.dstPort == 53) {
            val payload = buffer.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
            statisticsManager.recordBytesSent(payload.size.toLong())
            stallWatchdog?.recordOutboundDemand(
                activeTransportHolder.currentEpoch,
                OutboundDemandKind.DNS_QUERY_TX,
                payload.size.toLong()
            )
            // Priority fast-lane exclusively for UDP port 53 DNS queries
            if (dnsOutboundChannel.trySend(OutboundTask.DnsQuery(payload, ip, udp.srcPort)).isFailure) {
                AppLogger.warnRateLimited(TAG, "dns_queue_full", "Cola DNS saturada; devolviendo SERVFAIL")
                emitDnsServfail(ip, udp.srcPort, payload)
            }
            return
        }

        val relay = udpRelaySession
        if (relay == null || udpgwState != UdpgwState.AVAILABLE) {
            maybeTriggerUdpgwRecoveryProbe()
            if (udp.dstPort == 443) {
                AppLogger.warnRateLimited(
                    TAG,
                    "quic_dropped_${ip.dstIp}",
                    "QUIC_PACKET_DROPPED (${ip.dstIp}:443 sin UDPGW [$udpgwState]; forzando fallback TCP)"
                )
                maybeSendIcmpPortUnreachable(buffer, ip)
            }
            return
        }

        val payload = buffer.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
        statisticsManager.recordBytesSent(payload.size.toLong())
        val isQuic = udp.dstPort == 443 ||
            (udp.dstPort == 8443 && payload.isNotEmpty() && (payload[0].toInt() and 0x80) != 0)
        stallWatchdog?.recordOutboundDemand(
            activeTransportHolder.currentEpoch,
            if (isQuic) OutboundDemandKind.QUIC_PAYLOAD_TX else OutboundDemandKind.UDP_PAYLOAD_TX,
            payload.size.toLong()
        )
        val flowKey = UdpFlowKey(ip.srcIp, udp.srcPort)
        udpFlowClients.putIfAbsent(flowKey, UdpClientEndpoints(ip.srcIpBytes, udp.srcPort))
        if (outboundChannel.trySend(
                OutboundTask.UdpForward(
                    relay = relay,
                    srcIp = ip.srcIp,
                    srcPort = udp.srcPort,
                    dstIp = ip.dstIp,
                    dstPort = udp.dstPort,
                    payload = payload
                )
            ).isFailure
        ) {
            AppLogger.warnRateLimited(TAG, "udp_outbound_full", "Cola de salida UDP saturada")
        }
    }

    private fun emitDnsServfail(ip: IpPacketParser.Ipv4Packet, clientPort: Int, query: ByteArray) {
        if (query.size < 12) return
        val servfail = query.copyOf()
        servfail[2] = ((query[2].toInt() and 0xFF) or 0x80).toByte() // QR=1
        servfail[3] = (((query[3].toInt() and 0x70) or 0x82)).toByte() // RA=1, RCODE=2 (SERVFAIL)
        for (i in 6..11) {
            servfail[i] = 0
        }
        val pkt = IpPacketParser.buildIpv4UdpPacket(
            srcIpBytes = ip.dstIpBytes,
            dstIpBytes = ip.srcIpBytes,
            srcPort = 53,
            dstPort = clientPort,
            payload = servfail
        )
        enqueueTunControlPacket(pkt)
    }

    private fun maybeSendIcmpPortUnreachable(originalPacket: ByteArray, ip: IpPacketParser.Ipv4Packet) {
        if (ip.ihlBytes < 20 || ip.totalLength < ip.ihlBytes + 8 || originalPacket.size < ip.totalLength) return
        val now = System.currentTimeMillis()
        synchronized(icmpRateLimitLock) {
            if (now - lastIcmpSentAtMs < ICMP_UNREACHABLE_COOLDOWN_MS) return
            lastIcmpSentAtMs = now
        }
        val embeddedLen = minOf(ip.totalLength, ip.ihlBytes + 8)
        val icmpLen = 8 + embeddedLen
        val totalLen = 20 + icmpLen
        val packet = ByteArray(totalLen)
        val buf = ByteBuffer.wrap(packet)

        // IPv4 Header (20 bytes)
        buf.put(0x45.toByte())
        buf.put(0x00)
        buf.putShort(totalLen.toShort())
        buf.putShort(0)
        buf.putShort(0x4000.toShort())
        buf.put(64.toByte())
        buf.put(IpPacketParser.PROTO_ICMP.toByte())
        buf.putShort(0)
        buf.put(ip.dstIpBytes, 0, 4)
        buf.put(ip.srcIpBytes, 0, 4)
        val ipChecksum = IpPacketParser.computeChecksum(packet, 0, 20)
        packet[10] = (ipChecksum ushr 8).toByte()
        packet[11] = (ipChecksum and 0xFF).toByte()

        // ICMPv4 Header: Type 3 (Destination Unreachable), Code 3 (Port Unreachable)
        buf.put(3.toByte())
        buf.put(3.toByte())
        buf.putShort(0) // Checksum placeholder
        buf.putInt(0) // Unused
        buf.put(originalPacket, 0, embeddedLen)

        val icmpChecksum = IpPacketParser.computeChecksum(packet, 20, icmpLen)
        packet[22] = (icmpChecksum ushr 8).toByte()
        packet[23] = (icmpChecksum and 0xFF).toByte()

        enqueueTunControlPacket(packet)
    }

    private suspend fun handleTcpPacket(buffer: ByteArray, ip: IpPacketParser.Ipv4Packet) {
        val tcp = IpPacketParser.parseTcp(buffer, ip) ?: return
        val key = TcpFlowKey(ip.srcIp, tcp.srcPort, ip.dstIp, tcp.dstPort)
        val isSyn = (tcp.flags and IpPacketParser.TCP_SYN) != 0
        val isAck = (tcp.flags and IpPacketParser.TCP_ACK) != 0
        val isRst = (tcp.flags and IpPacketParser.TCP_RST) != 0
        val isFin = (tcp.flags and IpPacketParser.TCP_FIN) != 0

        if (isSyn && !isAck) {
            if (activeTransportHolder.currentState == TransportHealthState.RECONNECTING) {
                val rst = buildRfc9293RstForIncoming(
                    srcIpBytes = ip.srcIpBytes,
                    dstIpBytes = ip.dstIpBytes,
                    srcPort = tcp.srcPort,
                    dstPort = tcp.dstPort,
                    incomingSeq = tcp.seqNum,
                    incomingAck = tcp.ackNum,
                    incomingFlags = tcp.flags,
                    incomingPayloadLen = tcp.payloadLength
                )
                enqueueTunControlPacket(rst)
                return
            }

            val existing = tcpSessions[key]
            if (existing != null && !existing.closed && existing.initialClientSeq == tcp.seqNum) {
                if (existing.connected) {
                    val synAck = IpPacketParser.buildIpv4TcpPacket(
                        srcIpBytes = existing.serverIpBytes,
                        dstIpBytes = existing.clientIpBytes,
                        srcPort = key.dstPort,
                        dstPort = key.srcPort,
                        seqNum = existing.initialServerSeq,
                        ackNum = (existing.initialClientSeq + 1L) and 0xFFFFFFFFL,
                        flags = IpPacketParser.TCP_SYN or IpPacketParser.TCP_ACK,
                        mssOption = calculateTunMss()
                    )
                    enqueueTunControlPacket(synAck)
                }
                return
            }

            tcpSessions.remove(key)?.close()
            val initialMySeq = seqSeed.addAndGet(65536L) and 0xFFFFFFFFL
            val initialAck = (tcp.seqNum + 1L) and 0xFFFFFFFFL
            val session = TcpSession(
                key = key,
                clientIpBytes = ip.srcIpBytes,
                serverIpBytes = ip.dstIpBytes,
                initialClientSeq = tcp.seqNum,
                initialServerSeq = initialMySeq,
                clientNextSeq = initialAck,
                mySeq = (initialMySeq + 1L) and 0xFFFFFFFFL
            ).apply {
                clientWindow = tcp.windowSize.coerceAtLeast(4096)
            }
            tcpSessions[key] = session
            statisticsManager.setActiveTcpConnections(tcpSessions.size)
            if (outboundChannel.trySend(OutboundTask.OpenTcp(session, initialAck)).isFailure) {
                AppLogger.warnRateLimited(TAG, "outbound_queue_full_tcp", "Cola TCP saturada; emitiendo RST explícito")
                emitInitialRstAndClose(session, initialAck)
            }
            return
        }

        val session = tcpSessions[key]
        if (session == null) {
            if (!isRst) {
                val rst = buildRfc9293RstForIncoming(
                    srcIpBytes = ip.srcIpBytes,
                    dstIpBytes = ip.dstIpBytes,
                    srcPort = tcp.srcPort,
                    dstPort = tcp.dstPort,
                    incomingSeq = tcp.seqNum,
                    incomingAck = tcp.ackNum,
                    incomingFlags = tcp.flags,
                    incomingPayloadLen = tcp.payloadLength
                )
                enqueueTunControlPacket(rst)
            }
            return
        }
        if (isRst) {
            closeSession(key)
            return
        }

        var notifyWindow = false
        var ackProgressed = false
        synchronized(session.stateLock) {
            if (session.clientWindow != tcp.windowSize) {
                session.clientWindow = tcp.windowSize
                notifyWindow = true
            }
            if (isAck) {
                val ackAdvance = seqDiff(tcp.ackNum, session.clientLastAckedSeq)
                val withinSent = seqDiff(tcp.ackNum, session.mySeq) <= 0
                if (ackAdvance > 0 && withinSent) {
                    session.clientLastAckedSeq = tcp.ackNum
                    session.lastTcpAckProgressMs = clockMs()
                    ackProgressed = true
                    notifyWindow = true
                }
            }
        }
        if (ackProgressed) {
            stallWatchdog?.recordDataPlaneProgress(
                activeTransportHolder.currentEpoch,
                DataPlaneProgressKind.TCP_ACK_ADVANCE
            )
        }
        if (notifyWindow) {
            session.signalWindowChange()
        }

        if (tcp.payloadLength > 0) {
            val payload = buffer.copyOfRange(tcp.payloadOffset, tcp.payloadOffset + tcp.payloadLength)
            session.lastClientPayloadTxMs = clockMs()
            stallWatchdog?.recordOutboundDemand(
                activeTransportHolder.currentEpoch,
                OutboundDemandKind.TCP_PAYLOAD_TX,
                payload.size.toLong()
            )
            var shouldAck = false
            var shouldFlush = false
            var seqNumForAck = 0L
            var ackNumForAck = 0L

            synchronized(session.stateLock) {
                val expected = session.clientNextSeq
                val diff = seqDiff(tcp.seqNum, expected)
                when {
                    diff == 0 -> {
                        enqueueInOrderLocked(session, payload)
                        drainOutOfOrderBufferLocked(session)
                        shouldAck = true
                        shouldFlush = session.pendingOutbound.isNotEmpty()
                    }
                    diff < 0 -> {
                        val endDiff = seqDiff((tcp.seqNum + payload.size.toLong()) and 0xFFFFFFFFL, expected)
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
                            session.outOfOrder[tcp.seqNum] = payload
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
                val ackPkt = IpPacketParser.buildIpv4TcpPacket(
                    srcIpBytes = session.serverIpBytes,
                    dstIpBytes = session.clientIpBytes,
                    srcPort = key.dstPort,
                    dstPort = key.srcPort,
                    seqNum = seqNumForAck,
                    ackNum = ackNumForAck,
                    flags = IpPacketParser.TCP_ACK
                )
                enqueueTunControlPacket(ackPkt)
            }
        }

        if (isFin) {
            var seqNumForFinAck: Long
            var ackNumForFinAck: Long
            var bothFinDone = false
            synchronized(session.stateLock) {
                val expectedEnd = (tcp.seqNum + tcp.payloadLength.toLong()) and 0xFFFFFFFFL
                if (seqDiff(expectedEnd, session.clientNextSeq) == 0) {
                    session.clientNextSeq = (session.clientNextSeq + 1L) and 0xFFFFFFFFL
                }
                session.clientFinReceived = true
                seqNumForFinAck = session.mySeq
                ackNumForFinAck = session.clientNextSeq
                bothFinDone = session.serverFinSent && session.pendingOutbound.isEmpty()
            }
            scheduleTcpFlush(session)
            val finAck = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = session.serverIpBytes,
                dstIpBytes = session.clientIpBytes,
                srcPort = key.dstPort,
                dstPort = key.srcPort,
                seqNum = seqNumForFinAck,
                ackNum = ackNumForFinAck,
                flags = IpPacketParser.TCP_ACK
            )
            enqueueTunControlPacket(finAck)
            if (bothFinDone) {
                closeSession(key)
            }
        } else if (isAck && session.serverFinSent && tcp.payloadLength == 0) {
            val shouldClose = synchronized(session.stateLock) {
                session.clientFinReceived || seqDiff(tcp.ackNum, session.mySeq) >= 0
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
            var readBuf = bufferPool.acquire(tuningConfig.transferBufferBytes)
            try {
                while (isActive && running.get() && !session.closed) {
                    val targetSize = tuningConfig.transferBufferBytes
                    if (readBuf.size != targetSize) {
                        bufferPool.release(readBuf)
                        readBuf = bufferPool.acquire(targetSize)
                    }
                    val n = runInterruptible(Dispatchers.IO) {
                        stream.inputStream.read(readBuf)
                    }
                    if (n == -1) {
                        emitServerFin(session)
                        break
                    }
                    if (n > 0) {
                        session.lastUpstreamPayloadRxMs = clockMs()
                        session.rxBytes += n.toLong()
                        statisticsManager.recordBytesReceived(n.toLong())
                        recordThroughputSample(n.toLong())
                        stallWatchdog?.recordDataPlaneProgress(
                            activeTransportHolder.currentEpoch,
                            DataPlaneProgressKind.TCP_UPSTREAM_RX,
                            n.toLong()
                        )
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
                                dataPkt = IpPacketParser.buildIpv4TcpPacket(
                                    srcIpBytes = session.serverIpBytes,
                                    dstIpBytes = session.clientIpBytes,
                                    srcPort = session.key.dstPort,
                                    dstPort = session.key.srcPort,
                                    seqNum = session.mySeq,
                                    ackNum = session.clientNextSeq,
                                    flags = tcpFlags,
                                    payload = readBuf,
                                    payloadLength = segLen,
                                    payloadOffset = offset
                                )
                                session.mySeq = (session.mySeq + segLen.toLong()) and 0xFFFFFFFFL
                            }
                            offset += segLen
                            // Blocking put into bounded queue provides real SSH window backpressure
                            enqueueTunWriteBlocking(dataPkt)
                        }
                    }
                }
            } catch (_: Throwable) {
                session.lastIoErrorMs = clockMs()
                if (!session.closed && running.get()) {
                    if (session.clientFinReceived && !session.serverFinSent) {
                        runCatching { emitServerFin(session) }
                    } else if (!session.serverFinSent) {
                        runCatching { sendRstAndClose(session) }
                    }
                }
            } finally {
                bufferPool.release(readBuf)
            }
        }
    }

    private fun recordThroughputSample(bytes: Long) {
        val cb = onThroughputSample ?: return
        val accumulated = throughputWindowBytes.addAndGet(bytes)
        val now = System.currentTimeMillis()
        val prev = lastThroughputSampleMs.get()
        val elapsed = now - prev
        if (elapsed >= 2_000L && lastThroughputSampleMs.compareAndSet(prev, now)) {
            val total = throughputWindowBytes.getAndSet(0L).coerceAtLeast(accumulated)
            val bytesPerSec = ((total * 1000L) / elapsed.coerceAtLeast(1L)).coerceAtLeast(0L)
            cb.invoke(bytesPerSec)
        }
    }

    private fun emitServerFin(session: TcpSession) {
        var finPkt: ByteArray
        var closeNow: Boolean
        synchronized(session.stateLock) {
            if (session.serverFinSent || session.closed) return
            session.serverFinSent = true
            finPkt = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = session.serverIpBytes,
                dstIpBytes = session.clientIpBytes,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seqNum = session.mySeq,
                ackNum = session.clientNextSeq,
                flags = IpPacketParser.TCP_FIN or IpPacketParser.TCP_ACK
            )
            session.mySeq = (session.mySeq + 1L) and 0xFFFFFFFFL
            closeNow = session.clientFinReceived
        }
        enqueueTunControlPacket(finPkt)
        if (closeNow) {
            closeSession(session.key)
        }
    }

    private fun sendRstAndClose(session: TcpSession) {
        val rst = synchronized(session.stateLock) {
            if (session.closed || session.rstSent) null else {
                session.rstSent = true
                IpPacketParser.buildIpv4TcpPacket(
                    srcIpBytes = session.serverIpBytes,
                    dstIpBytes = session.clientIpBytes,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    seqNum = session.mySeq,
                    ackNum = session.clientNextSeq,
                    flags = IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK
                )
            }
        }
        if (rst != null) {
            enqueueTunControlPacket(rst)
        }
        closeSession(session.key)
    }

    private fun closeSession(key: TcpFlowKey) {
        tcpSessions.remove(key)?.close()
        statisticsManager.setActiveTcpConnections(tcpSessions.size)
    }

    private fun calculateTunMss(): Int = (profile.mtu - 60).coerceIn(512, 1400)

    private fun seqDiff(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

    fun onTransportReconnecting(newEpoch: Long) {
        AppLogger.info(TAG, "onTransportReconnecting epoch=$newEpoch: cerrando flujos antiguos y emitiendo TCP RST RFC 9293")
        val sessionsToReset = tcpSessions.values.toList()
        sessionsToReset.forEach { session ->
            val rst = synchronized(session.stateLock) {
                if (session.closed || session.rstSent) {
                    null
                } else {
                    session.rstSent = true
                    if (session.connected) {
                        IpPacketParser.buildIpv4TcpPacket(
                            srcIpBytes = session.serverIpBytes,
                            dstIpBytes = session.clientIpBytes,
                            srcPort = session.key.dstPort,
                            dstPort = session.key.srcPort,
                            seqNum = session.mySeq,
                            ackNum = session.clientNextSeq,
                            flags = IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK
                        )
                    } else {
                        IpPacketParser.buildIpv4TcpPacket(
                            srcIpBytes = session.serverIpBytes,
                            dstIpBytes = session.clientIpBytes,
                            srcPort = session.key.dstPort,
                            dstPort = session.key.srcPort,
                            seqNum = 0L,
                            ackNum = session.clientNextSeq,
                            flags = IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK
                        )
                    }
                }
            }
            if (rst != null) {
                enqueueTunControlPacket(rst)
            }
            closeSession(session.key)
        }
        tcpSessions.clear()
        statisticsManager.setActiveTcpConnections(0)

        val oldRelay = udpRelaySession
        udpRelaySession = null
        udpRelayEpoch = -1L
        runCatching { oldRelay?.close() }
        udpReceiverJob?.cancel()
        udpReceiverJob = null
        udpFlowClients.clear()
        udpgwState = UdpgwState.TEMPORARILY_UNAVAILABLE
        udpgwFailureCount = 0
        udpgwRefusedCount = 0
        nextUdpgwProbeAtMs = 0L
        onUdpgwStatusChanged?.invoke(false)

        dnsManager.onTransportReconnecting(newEpoch)
    }

    fun onTransportRestored(newEpoch: Long, newEngine: TunnelEngine) {
        AppLogger.info(TAG, "onTransportRestored epoch=$newEpoch engine=${newEngine.engineName}")
        activeEngine = newEngine
        dnsManager.onTransportRestored(newEpoch, newEngine)
        udpgwState = UdpgwState.UNKNOWN
        udpgwRefusedCount = 0
        udpgwFailureCount = 0
        nextUdpgwProbeAtMs = 0L

        if (running.get()) {
            maybeTriggerUdpgwRecoveryProbe()
        }
    }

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
        bufferPool.clear()
        statisticsManager.setActiveTcpConnections(0)
        runCatching { udpRelaySession?.close() }
        udpRelaySession = null
        udpRelayEpoch = -1L
        udpgwState = UdpgwState.UNKNOWN
        runCatching { dnsManager.close() }
        runCatching { inputStream.close() }
        runCatching { outputStream.close() }
        scope.cancel()
        AppLogger.info(TAG, "Router TUN detenido y recursos liberados.")
    }

    companion object {
        private const val TAG = "TunPacketRouter"
        internal const val COPY_BUFFER_BYTES = 16_384
        internal const val TUN_WRITE_QUEUE_CAPACITY = 64
        private const val DNS_OUTBOUND_QUEUE_CAPACITY = 64
        private const val OUTBOUND_QUEUE_CAPACITY = 256
        private const val CLIENT_WINDOW_WAIT_CAP_MS = 1_200L
        private const val DNS_WORKER_COUNT = 4
        private const val OUTBOUND_WORKER_COUNT = 16
        private val UDPGW_BACKOFF_SCHEDULE_MS = longArrayOf(5_000L, 15_000L, 30_000L)
        private const val ICMP_UNREACHABLE_COOLDOWN_MS = 1_200L

        /**
         * Builds an RFC 9293 §3.5.3 compliant TCP RST segment for an incoming packet that has no active session
         * (e.g. SYN during RECONNECTING or orphaned packets from stale KEEP_VPN sessions).
         */
        internal fun buildRfc9293RstForIncoming(
            srcIpBytes: ByteArray,
            dstIpBytes: ByteArray,
            srcPort: Int,
            dstPort: Int,
            incomingSeq: Long,
            incomingAck: Long,
            incomingFlags: Int,
            incomingPayloadLen: Int
        ): ByteArray {
            val hasAck = (incomingFlags and IpPacketParser.TCP_ACK) != 0
            return if (hasAck) {
                IpPacketParser.buildIpv4TcpPacket(
                    srcIpBytes = dstIpBytes,
                    dstIpBytes = srcIpBytes,
                    srcPort = dstPort,
                    dstPort = srcPort,
                    seqNum = incomingAck and 0xFFFFFFFFL,
                    ackNum = 0L,
                    flags = IpPacketParser.TCP_RST
                )
            } else {
                val synLen = if ((incomingFlags and IpPacketParser.TCP_SYN) != 0) 1L else 0L
                val finLen = if ((incomingFlags and IpPacketParser.TCP_FIN) != 0) 1L else 0L
                val segLen = synLen + finLen + incomingPayloadLen.toLong()
                val ackNum = (incomingSeq + segLen) and 0xFFFFFFFFL
                IpPacketParser.buildIpv4TcpPacket(
                    srcIpBytes = dstIpBytes,
                    dstIpBytes = srcIpBytes,
                    srcPort = dstPort,
                    dstPort = srcPort,
                    seqNum = 0L,
                    ackNum = ackNum,
                    flags = IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK
                )
            }
        }
    }
}
