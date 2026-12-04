package com.example.vpn.tun

import com.example.core.logger.AppLogger
import com.example.core.network.VpnRouteHelper
import com.example.domain.models.AppSettings
import com.example.domain.models.DnsMode
import com.example.domain.models.DnsSlotSource
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.TunnelTransportHolder
import com.example.engines.adapter.UdpRelaySession
import com.example.engines.ssh.SshTunnelEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.random.Random

class DnsManager(
    private val protectSocket: (Socket) -> Boolean = { true },
    private val protectDatagramSocket: (DatagramSocket) -> Boolean = { true },
    internal val dohSslSocketFactoryOverride: SSLSocketFactory? = null,
    internal val dohTrustManagerOverride: X509TrustManager? = null,
    initialSmartCacheEnabled: Boolean = true,
    private val onDnsTelemetry: ((dnsLatencyMs: Long?, isTimeout: Boolean, fallbackActive: Boolean) -> Unit)? = null,
    transportHolder: TunnelTransportHolder? = null
) : Closeable {
    @Volatile
    private var smartCacheEnabled: Boolean = initialSmartCacheEnabled

    @Volatile
    private var transportHolderRef: TunnelTransportHolder? = transportHolder

    fun attachTransportHolder(holder: TunnelTransportHolder?) {
        transportHolderRef = holder
    }

    fun updateTuning(config: EngineTuningConfig) {
        smartCacheEnabled = config.smartDnsCacheEnabled
    }

    fun isSmartCacheEnabled(): Boolean = smartCacheEnabled

    data class ResolvedDnsConfig(
        val dnsMode: DnsMode,
        val primaryDns: String,
        val secondaryDns: String,
        val dohUrl: String
    )

    data class DnsResolutionResult(
        val responseBytes: ByteArray?,
        val serverLabel: String,
        val usedFallback: Boolean = false,
        val errorSummary: String? = null,
        val fromCache: Boolean = false,
        val terminalRefused: Boolean = false
    )

    data class TunnelExitProbeResult(
        val ttfbMs: Long,
        val statusCode: Int,
        val endpointLabel: String,
        val exitIp: String? = null
    )

    private data class DohEndpointTarget(
        val url: String,
        val connectIp: String,
        val port: Int,
        val hostHeader: String
    )

    private data class CachedDnsEntry(
        val responseBytes: ByteArray,
        val expiresAtMs: Long
    )

    private data class CacheLookupResult(
        val cacheKey: String,
        val bytes: ByteArray,
        val isStale: Boolean
    )

    private data class DnsQuestionKey(
        val qName: String,
        val qType: Int,
        val qClass: Int
    )

    private class PendingDnsQuery(
        val wireTxId: Int,
        val originalTxId: Int,
        val questionKey: DnsQuestionKey?,
        val deferred: CompletableDeferred<ByteArray>
    )

    private sealed interface TcpFrameReadResult {
        data class Frame(val body: ByteArray) : TcpFrameReadResult
        data object CleanEof : TcpFrameReadResult
        data object PartialEof : TcpFrameReadResult
        data class InvalidFrameLength(val length: Int) : TcpFrameReadResult
        data class TransportError(val error: Throwable) : TcpFrameReadResult
    }

    private sealed interface PersistentQueryOutcome {
        data class Success(val response: ByteArray, val latencyMs: Long) : PersistentQueryOutcome
        data class Timeout(val latencyMs: Long) : PersistentQueryOutcome
        data class Error(val reason: String, val countsTowardBreaker: Boolean) : PersistentQueryOutcome
    }

    internal sealed interface TransportDnsOutcome {
        data class Answer(val wireBytes: ByteArray, val rcode: Int, val latencyMs: Long = 0L) : TransportDnsOutcome
        data class Refused(val wireBytes: ByteArray, val latencyMs: Long = 0L) : TransportDnsOutcome
        data class Servfail(val wireBytes: ByteArray?, val latencyMs: Long = 0L) : TransportDnsOutcome
        data class TransportFailure(
            val reason: String,
            val isTimeout: Boolean = false,
            val countsTowardBreaker: Boolean = true
        ) : TransportDnsOutcome
    }

    private class DohHttpStatusException(val statusCode: Int, message: String) : IOException(message)

    private class ResolverCircuitBreaker(
        private val resolverId: String,
        private val failureThreshold: Int = CIRCUIT_BREAKER_THRESHOLD,
        private val openCooldownMs: Long = CIRCUIT_BREAKER_COOLDOWN_MS
    ) {
        enum class State { CLOSED, OPEN, HALF_OPEN }

        private val lock = Any()
        private var state = State.CLOSED
        private var consecutiveFailures = 0
        private var openedAtMs = 0L
        private var halfOpenProbeInFlight = false

        fun currentState(): State = synchronized(lock) { state }

        fun isFallbackActive(): Boolean = synchronized(lock) { state == State.OPEN }

        fun allowPrimaryAttempt(): Boolean {
            synchronized(lock) {
                return when (state) {
                    State.CLOSED -> true
                    State.OPEN -> {
                        val now = System.currentTimeMillis()
                        if (now - openedAtMs >= openCooldownMs) {
                            state = State.HALF_OPEN
                            halfOpenProbeInFlight = true
                            true
                        } else {
                            false
                        }
                    }
                    State.HALF_OPEN -> {
                        if (!halfOpenProbeInFlight) {
                            halfOpenProbeInFlight = true
                            true
                        } else {
                            false
                        }
                    }
                }
            }
        }

        fun recordSuccess(): Boolean {
            synchronized(lock) {
                val recovered = state != State.CLOSED
                state = State.CLOSED
                consecutiveFailures = 0
                halfOpenProbeInFlight = false
                return recovered
            }
        }

        fun recordFailure(): Boolean {
            synchronized(lock) {
                halfOpenProbeInFlight = false
                if (state == State.HALF_OPEN) {
                    state = State.OPEN
                    openedAtMs = System.currentTimeMillis()
                    return true
                }
                consecutiveFailures++
                if (consecutiveFailures >= failureThreshold && state == State.CLOSED) {
                    state = State.OPEN
                    openedAtMs = System.currentTimeMillis()
                    return true
                }
                return false
            }
        }
    }

    private inner class PersistentTcpDnsSession(
        private val dnsIp: String,
        private val engine: TunnelEngine,
        private val sessionEpoch: Long
    ) : Closeable {
        private val connectMutex = Mutex()
        private val writeMutex = Mutex()
        private val inFlightLock = Any()
        private val inFlightQueries = HashMap<Int, PendingDnsQuery>()
        private val txIdCursor = AtomicInteger(Random.nextInt(1, 0xFFFF))
        private val closedFlag = AtomicBoolean(false)

        @Volatile
        private var activeStream: TunnelStream? = null
        @Volatile
        private var activeReaderStream: TunnelStream? = null
        private var readerJob: Job? = null
        private var hasEverConnected = false
        private var consecutiveTransportFailures = 0
        private var nextReconnectAllowedAtMs = 0L
        private var queriesSentOnCurrentStream = 0

        suspend fun query(queryBytes: ByteArray, timeoutMs: Long): PersistentQueryOutcome {
            if (closedFlag.get()) {
                return PersistentQueryOutcome.Error("Sesión DNS cerrada por cambio de época", countsTowardBreaker = false)
            }
            if (queryBytes.size < 12) {
                return PersistentQueryOutcome.Error("Consulta DNS inválida (<12 bytes)", countsTowardBreaker = false)
            }
            val startMs = System.currentTimeMillis()
            val deadlineMs = startMs + timeoutMs.coerceAtLeast(300L)

            // Allow at most 1 controlled retry ONLY if an already-reused stream closed cleanly mid-flight
            var attempt = 0
            while (attempt < 2 && !closedFlag.get()) {
                attempt++
                val remainingMs = deadlineMs - System.currentTimeMillis()
                if (remainingMs <= 0L) {
                    return PersistentQueryOutcome.Timeout(System.currentTimeMillis() - startMs)
                }

                val streamAcquisition = ensureStreamConnected(remainingMs)
                val currentStream = streamAcquisition.first
                val wasReused = streamAcquisition.second
                if (currentStream == null) {
                    return PersistentQueryOutcome.Error(
                        "No se pudo abrir canal DNS-over-TCP hacia $dnsIp:53",
                        countsTowardBreaker = !closedFlag.get() && (transportHolderRef?.isEpochActive(sessionEpoch) != false)
                    )
                }

                val originalTxId = ((queryBytes[0].toInt() and 0xFF) shl 8) or (queryBytes[1].toInt() and 0xFF)
                val questionKey = parseDnsQuestion(queryBytes)
                val pending = registerInFlightQuery(originalTxId, questionKey)
                val wireQuery = if (pending.wireTxId == originalTxId) {
                    queryBytes
                } else {
                    queryBytes.copyOf().apply {
                        this[0] = ((pending.wireTxId ushr 8) and 0xFF).toByte()
                        this[1] = (pending.wireTxId and 0xFF).toByte()
                    }
                }

                val framed = ByteArray(2 + wireQuery.size)
                framed[0] = ((wireQuery.size ushr 8) and 0xFF).toByte()
                framed[1] = (wireQuery.size and 0xFF).toByte()
                System.arraycopy(wireQuery, 0, framed, 2, wireQuery.size)

                try {
                    writeMutex.withLock {
                        if (activeStream !== currentStream) {
                            throw IOException("Sesión DNS-over-TCP cerrada antes de escribir")
                        }
                        val out = currentStream.outputStream
                        out.write(framed)
                        out.flush()
                        if (activeReaderStream !== currentStream && !closedFlag.get()) {
                            activeReaderStream = currentStream
                            startReaderLoop(currentStream)
                        }
                    }
                } catch (ce: CancellationException) {
                    removeInFlightQuery(pending)
                    throw ce
                } catch (writeErr: Throwable) {
                    removeInFlightQuery(pending)
                    invalidateBrokenStream(currentStream, writeErr, isCleanClose = false)
                    if (wasReused && attempt == 1) {
                        continue
                    }
                    return PersistentQueryOutcome.Error(
                        writeErr.message ?: writeErr.javaClass.simpleName,
                        countsTowardBreaker = true
                    )
                }

                val waitBudgetMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(50L)
                val response = try {
                    withTimeoutOrNull(waitBudgetMs) {
                        pending.deferred.await()
                    }
                } catch (ce: CancellationException) {
                    removeInFlightQuery(pending)
                    throw ce
                } catch (err: Throwable) {
                    removeInFlightQuery(pending)
                    val isEofWithPending = err is DnsPendingEofException
                    if (isEofWithPending && wasReused && attempt == 1) {
                        continue
                    }
                    return PersistentQueryOutcome.Error(
                        err.message ?: err.javaClass.simpleName,
                        countsTowardBreaker = err !is DnsInvalidResponseException && err !is DnsSessionInvalidatedException
                    )
                }

                if (response != null) {
                    val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    return PersistentQueryOutcome.Success(response, elapsedMs)
                }

                // Timeout waiting for response: remove only this pending query so pipeline stays alive
                removeInFlightQuery(pending)
                val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                return PersistentQueryOutcome.Timeout(elapsedMs)
            }
            return PersistentQueryOutcome.Timeout(System.currentTimeMillis() - startMs)
        }

        private suspend fun ensureStreamConnected(budgetMs: Long): Pair<TunnelStream?, Boolean> {
            if (closedFlag.get()) return null to false
            activeStream?.let { existing ->
                return existing to true
            }
            return connectMutex.withLock {
                if (closedFlag.get()) return@withLock null to false
                activeStream?.let { existing ->
                    return@withLock existing to true
                }
                val now = System.currentTimeMillis()
                if (now < nextReconnectAllowedAtMs) {
                    return@withLock null to false
                }
                val holder = transportHolderRef
                if (holder != null && (!holder.isEpochActive(sessionEpoch) || holder.currentEngine !== engine)) {
                    return@withLock null to false
                }
                val opened = runCatching {
                    withTimeoutOrNull(budgetMs.coerceAtLeast(300L)) {
                        if (holder != null) {
                            holder.openControlTcpTunnel(dnsIp, 53, budgetMs.toInt())
                        } else if (engine is SshTunnelEngine) {
                            engine.openControlTcpTunnel(dnsIp, 53)
                        } else {
                            engine.openTcpTunnel(dnsIp, 53)
                        }
                    }
                }.getOrNull()

                if (opened == null) {
                    if (holder == null || holder.isEpochActive(sessionEpoch)) {
                        consecutiveTransportFailures++
                        if (consecutiveTransportFailures >= CIRCUIT_BREAKER_THRESHOLD) {
                            val backoffMs = computeReconnectBackoffMs(
                                consecutiveTransportFailures - CIRCUIT_BREAKER_THRESHOLD + 1
                            )
                            nextReconnectAllowedAtMs = System.currentTimeMillis() + backoffMs
                        }
                    }
                    return@withLock null to false
                }
                if (closedFlag.get()) {
                    runCatching { opened.close() }
                    return@withLock null to false
                }

                consecutiveTransportFailures = 0
                nextReconnectAllowedAtMs = 0L
                synchronized(inFlightLock) {
                    queriesSentOnCurrentStream = 0
                }
                activeReaderStream = null
                activeStream = opened
                if (hasEverConnected) {
                    AppLogger.info(TAG, "DNS_CHANNEL_RECONNECTED ($dnsIp:53, epoch=$sessionEpoch)")
                } else {
                    hasEverConnected = true
                    AppLogger.info(TAG, "DNS_PRIMARY_CONNECTED ($dnsIp:53, epoch=$sessionEpoch)")
                }
                opened to false
            }
        }

        private fun startReaderLoop(stream: TunnelStream) {
            readerJob?.cancel()
            readerJob = sessionScope.launch {
                try {
                    val input = stream.inputStream
                    while (true) {
                        when (val readRes = readNextTcpDnsFrame(input)) {
                            is TcpFrameReadResult.Frame -> {
                                dispatchResponseFrame(readRes.body)
                            }
                            TcpFrameReadResult.CleanEof -> {
                                handleReaderCleanEof(stream)
                                break
                            }
                            TcpFrameReadResult.PartialEof -> {
                                handleReaderFailure(stream, EOFException("EOF parcial en trama DNS-over-TCP ($dnsIp:53)"))
                                break
                            }
                            is TcpFrameReadResult.InvalidFrameLength -> {
                                handleReaderFailure(
                                    stream,
                                    DnsInvalidResponseException("Longitud DNS-over-TCP inválida (${readRes.length}) desde $dnsIp:53")
                                )
                                break
                            }
                            is TcpFrameReadResult.TransportError -> {
                                handleReaderFailure(stream, readRes.error)
                                break
                            }
                        }
                    }
                } catch (_: CancellationException) {
                    // Normal shutdown
                } catch (t: Throwable) {
                    handleReaderFailure(stream, t)
                }
            }
        }

        private fun dispatchResponseFrame(body: ByteArray) {
            if (body.size < 12) return
            val wireTxId = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
            var matchedExact = false
            val pending = synchronized(inFlightLock) {
                val isPipelinedOrReused = queriesSentOnCurrentStream > 1 || inFlightQueries.size > 1
                val candidate = inFlightQueries[wireTxId]
                if (candidate != null) {
                    matchedExact = true
                    val respQdCount = ((body[4].toInt() and 0xFF) shl 8) or (body[5].toInt() and 0xFF)
                    if (isPipelinedOrReused && candidate.questionKey != null && respQdCount >= 1) {
                        val respQ = parseDnsQuestion(body)
                        if (respQ != null && respQ != candidate.questionKey) {
                            inFlightQueries.remove(wireTxId)
                            candidate.deferred.completeExceptionally(
                                DnsInvalidResponseException("Respuesta DNS no coincide con la pregunta ($dnsIp:53)")
                            )
                            return
                        }
                    }
                    inFlightQueries.remove(wireTxId)
                    candidate
                } else if (!isPipelinedOrReused && inFlightQueries.size == 1) {
                    val sole = inFlightQueries.values.first()
                    inFlightQueries.remove(sole.wireTxId)
                    sole
                } else {
                    return
                }
            }

            if (!matchedExact || pending.wireTxId != pending.originalTxId) {
                body[0] = ((pending.originalTxId ushr 8) and 0xFF).toByte()
                body[1] = (pending.originalTxId and 0xFF).toByte()
            }
            pending.deferred.complete(body)
        }

        private fun handleReaderCleanEof(stream: TunnelStream) {
            val pendingList = drainInFlightQueriesOnDisconnect(stream)
            if (pendingList.isEmpty()) {
                // Clean server idle/post-response close with zero pending queries:
                // NEVER increment failure counters or trigger circuit breaker.
                consecutiveTransportFailures = 0
                nextReconnectAllowedAtMs = 0L
                return
            }
            // Server closed while queries were still awaiting answers: explicitly fail pending queries
            val err = DnsPendingEofException("EOF limpio DNS-over-TCP con ${pendingList.size} consulta(s) pendiente(s)")
            pendingList.forEach { it.deferred.completeExceptionally(err) }
        }

        private fun handleReaderFailure(stream: TunnelStream, error: Throwable) {
            val pendingList = drainInFlightQueriesOnDisconnect(stream)
            if (error !is DnsInvalidResponseException) {
                consecutiveTransportFailures++
                nextReconnectAllowedAtMs = System.currentTimeMillis() + computeReconnectBackoffMs(consecutiveTransportFailures)
            }
            pendingList.forEach { it.deferred.completeExceptionally(error) }
        }

        private fun invalidateBrokenStream(stream: TunnelStream, error: Throwable, isCleanClose: Boolean) {
            val pendingList = drainInFlightQueriesOnDisconnect(stream)
            if (!isCleanClose) {
                consecutiveTransportFailures++
                nextReconnectAllowedAtMs = System.currentTimeMillis() + computeReconnectBackoffMs(consecutiveTransportFailures)
            }
            pendingList.forEach { it.deferred.completeExceptionally(error) }
        }

        private fun drainInFlightQueriesOnDisconnect(stream: TunnelStream): List<PendingDnsQuery> {
            if (activeStream === stream) {
                activeStream = null
            }
            if (activeReaderStream === stream) {
                activeReaderStream = null
            }
            runCatching { stream.close() }
            return synchronized(inFlightLock) {
                if (inFlightQueries.isEmpty()) {
                    emptyList()
                } else {
                    val copy = inFlightQueries.values.toList()
                    inFlightQueries.clear()
                    copy
                }
            }
        }

        private fun registerInFlightQuery(originalTxId: Int, questionKey: DnsQuestionKey?): PendingDnsQuery {
            synchronized(inFlightLock) {
                val wireTxId = if (!inFlightQueries.containsKey(originalTxId)) {
                    originalTxId
                } else {
                    var candidate = (txIdCursor.incrementAndGet() and 0xFFFF)
                    var guard = 0
                    while (inFlightQueries.containsKey(candidate) && guard++ < 65536) {
                        candidate = (txIdCursor.incrementAndGet() and 0xFFFF)
                    }
                    candidate
                }
                val pending = PendingDnsQuery(
                    wireTxId = wireTxId,
                    originalTxId = originalTxId,
                    questionKey = questionKey,
                    deferred = CompletableDeferred()
                )
                inFlightQueries[wireTxId] = pending
                queriesSentOnCurrentStream++
                return pending
            }
        }

        private fun removeInFlightQuery(pending: PendingDnsQuery) {
            synchronized(inFlightLock) {
                val current = inFlightQueries[pending.wireTxId]
                if (current === pending) {
                    inFlightQueries.remove(pending.wireTxId)
                }
            }
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            readerJob?.cancel()
            readerJob = null
            val streamToClose = activeStream
            activeStream = null
            activeReaderStream = null
            runCatching { streamToClose?.close() }
            val pending = synchronized(inFlightLock) {
                val list = inFlightQueries.values.toList()
                inFlightQueries.clear()
                list
            }
            val err = DnsSessionInvalidatedException("Sesión DNS invalidada por cambio de época ($sessionEpoch)")
            pending.forEach { it.deferred.completeExceptionally(err) }
        }
    }

    private class DnsPendingEofException(message: String) : IOException(message)
    private class DnsInvalidResponseException(message: String) : IOException(message)
    private class DnsSessionInvalidatedException(message: String) : IOException(message)

    private val cacheLock = Any()
    private val dnsCache = object : LinkedHashMap<String, CachedDnsEntry>(MAX_DNS_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDnsEntry>?): Boolean =
            size > MAX_DNS_CACHE_ENTRIES
    }
    private val refreshingKeys = ConcurrentHashMap.newKeySet<String>()
    private val swrScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionsLock = Any()
    private val tcpSessions = HashMap<String, PersistentTcpDnsSession>()
    private val circuitBreakers = ConcurrentHashMap<String, ResolverCircuitBreaker>()
    private var activeSessionEngine: TunnelEngine? = null
    private var activeSessionEpoch: Long = -1L
    private val dohBridgeInFlightHosts = ThreadLocal.withInitial { HashSet<String>() }
    private val bridgeLock = Any()

    @Volatile
    private var activeBridge: TunnelSocketBridge? = null

    @Volatile
    private var tunnelHttpClient: OkHttpClient? = null

    @Volatile
    private var tunnelProbesClient: OkHttpClient? = null

    // Used ONLY for disconnected-mode direct probes (never for user TUN traffic when VPN is active)
    private val protectedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(DNS_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(DNS_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .socketFactory(object : SocketFactory() {
                override fun createSocket(): Socket = Socket().apply { tcpNoDelay = true }.also { protectSocket(it) }
                override fun createSocket(host: String?, port: Int): Socket =
                    Socket(host, port).apply { tcpNoDelay = true }.also { protectSocket(it) }
                override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                    Socket(host, port, localHost, localPort).apply { tcpNoDelay = true }.also { protectSocket(it) }
                override fun createSocket(host: InetAddress?, port: Int): Socket =
                    Socket(host, port).apply { tcpNoDelay = true }.also { protectSocket(it) }
                override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                    Socket(address, port, localAddress, localPort).apply { tcpNoDelay = true }.also { protectSocket(it) }
            })
            .hostnameVerifier(HostnameVerifier { hostname, session ->
                verifyDohHostnameOrIpSan(hostname, session)
            })
            .build()
    }

    fun clearCache() {
        synchronized(cacheLock) {
            dnsCache.clear()
        }
    }

    fun cacheSize(): Int = synchronized(cacheLock) { dnsCache.size }

    private fun getOrCreatePersistentSession(dnsIp: String, engine: TunnelEngine): PersistentTcpDnsSession {
        val currentEpoch = transportHolderRef?.currentEpoch ?: 0L
        val oldToClose: List<PersistentTcpDnsSession>
        val session: PersistentTcpDnsSession
        synchronized(sessionsLock) {
            if (activeSessionEngine !== engine || activeSessionEpoch != currentEpoch) {
                oldToClose = tcpSessions.values.toList()
                tcpSessions.clear()
                activeSessionEngine = engine
                activeSessionEpoch = currentEpoch
            } else {
                oldToClose = emptyList()
            }
            session = tcpSessions.getOrPut(dnsIp) {
                PersistentTcpDnsSession(dnsIp = dnsIp, engine = engine, sessionEpoch = currentEpoch)
            }
        }
        oldToClose.forEach { runCatching { it.close() } }
        return session
    }

    private fun getCircuitBreaker(resolverKey: String): ResolverCircuitBreaker =
        circuitBreakers.getOrPut(resolverKey) { ResolverCircuitBreaker(resolverKey) }

    internal fun isPrimaryCircuitOpen(dnsIp: String): Boolean =
        circuitBreakers[dnsIp]?.isFallbackActive() == true

    private fun getOrCreateTunnelDohClient(engine: TunnelEngine): OkHttpClient {
        synchronized(bridgeLock) {
            val currentBridge = activeBridge
            if (currentBridge != null && currentBridge.engine === engine) {
                tunnelHttpClient?.let { return it }
            }
            closeTunnelClientsLocked()

            val bridge = TunnelSocketBridge(engine, transportHolderRef)
            val socketFactory = bridge.createSocketFactory()
            val tunnelDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    resolveHostnameSynchronouslyForBridge(hostname, engine)
            }
            val verifier = HostnameVerifier { hostname, session ->
                verifyDohHostnameOrIpSan(hostname, session)
            }

            val dohClient = OkHttpClient.Builder()
                .socketFactory(socketFactory)
                .dns(tunnelDns)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
                .connectTimeout(DNS_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(DNS_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(DNS_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .hostnameVerifier(verifier)
                .apply {
                    if (dohSslSocketFactoryOverride != null && dohTrustManagerOverride != null) {
                        sslSocketFactory(dohSslSocketFactoryOverride, dohTrustManagerOverride)
                    }
                }
                .build()

            val probeClient = OkHttpClient.Builder()
                .socketFactory(socketFactory)
                .dns(tunnelDns)
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
                .connectTimeout(5_000L, TimeUnit.MILLISECONDS)
                .readTimeout(5_000L, TimeUnit.MILLISECONDS)
                .writeTimeout(5_000L, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .hostnameVerifier(verifier)
                .build()

            activeBridge = bridge
            tunnelHttpClient = dohClient
            tunnelProbesClient = probeClient
            return dohClient
        }
    }

    private fun getOrCreateTunnelProbeClient(engine: TunnelEngine): OkHttpClient {
        getOrCreateTunnelDohClient(engine)
        return synchronized(bridgeLock) {
            tunnelProbesClient ?: getOrCreateTunnelDohClient(engine)
        }
    }

    private fun resolveHostnameSynchronouslyForBridge(hostname: String, engine: TunnelEngine): List<InetAddress> {
        val clean = hostname.trim()
        if (isValidIpv4(clean)) {
            return listOf(ipv4ToInetAddress(clean, clean))
        }
        val knownIps = WELL_KNOWN_DOH_HOST_TO_IPS[clean.lowercase()]
            ?: WELL_KNOWN_PROBE_HOST_TO_IPS[clean.lowercase()]
        if (!knownIps.isNullOrEmpty()) {
            return knownIps.map { ip -> ipv4ToInetAddress(clean, ip) }
        }
        val activeHosts = dohBridgeInFlightHosts.get() ?: HashSet<String>().also { dohBridgeInFlightHosts.set(it) }
        val normalizedHost = clean.lowercase()
        if (!activeHosts.add(normalizedHost)) {
            throw IOException("Recursión DNS bloqueada para '$clean'")
        }
        try {
            val resolved = kotlinx.coroutines.runBlocking {
                resolveHostnameToIpv4ViaTunnelTcp(
                    hostname = clean,
                    dnsConfig = ResolvedDnsConfig(
                        dnsMode = DnsMode.PLAIN_DNS,
                        primaryDns = DEFAULT_PRIMARY_DNS,
                        secondaryDns = DEFAULT_SECONDARY_DNS,
                        dohUrl = DEFAULT_DOH_URL
                    ),
                    engine = engine
                )
            }
            if (resolved != null && isValidIpv4(resolved)) {
                return listOf(ipv4ToInetAddress(clean, resolved))
            }
            throw IOException("No se pudo resolver '$clean' dentro del túnel sin DNS del sistema.")
        } finally {
            activeHosts.remove(normalizedHost)
        }
    }

    private fun ipv4ToInetAddress(hostname: String, ipLiteral: String): InetAddress {
        val parts = ipLiteral.trim().split('.')
        val raw = ByteArray(4) { idx -> (parts[idx].toInt() and 0xFF).toByte() }
        return InetAddress.getByAddress(hostname, raw)
    }

    private fun closeTunnelClientsLocked() {
        runCatching { tunnelHttpClient?.connectionPool?.evictAll() }
        runCatching { tunnelProbesClient?.connectionPool?.evictAll() }
        tunnelHttpClient = null
        tunnelProbesClient = null
        runCatching { activeBridge?.close() }
        activeBridge = null
    }

    fun onTransportReconnecting(newEpoch: Long) {
        AppLogger.info("DnsManager", "onTransportReconnecting epoch=$newEpoch: purgando sesiones TCP DNS y puente DoH")
        val toClose = synchronized(sessionsLock) {
            val list = tcpSessions.values.toList()
            tcpSessions.clear()
            activeSessionEngine = null
            activeSessionEpoch = newEpoch
            list
        }
        toClose.forEach { runCatching { it.close() } }
        synchronized(bridgeLock) {
            closeTunnelClientsLocked()
        }
        refreshingKeys.clear()
    }

    fun onTransportRestored(newEpoch: Long, newEngine: TunnelEngine) {
        AppLogger.info("DnsManager", "onTransportRestored epoch=$newEpoch engine=${newEngine.engineName}")
        synchronized(sessionsLock) {
            activeSessionEngine = newEngine
            activeSessionEpoch = newEpoch
        }
    }

    override fun close() {
        swrScope.cancel()
        sessionScope.cancel()
        refreshingKeys.clear()
        val toClose = synchronized(sessionsLock) {
            val list = tcpSessions.values.toList()
            tcpSessions.clear()
            activeSessionEngine = null
            list
        }
        toClose.forEach { runCatching { it.close() } }
        synchronized(bridgeLock) {
            closeTunnelClientsLocked()
        }
    }

    /**
     * Resolves active DNS queries coming from tun0 strictly through the active TunnelEngine:
     *  - Checks thread-safe LRU+TTL in-memory cache first (< 2 ms).
     *  - DNS_OVER_HTTPS -> DoH inside tunnel TLS+TCP (HTTP/2 keep-alive), falling back to DNS-over-TCP and UDPGW.
     *  - PLAIN_DNS -> DNS-over-TCP (RFC 1035 2-byte framing) with primaryDns -> secondaryDns fallback,
     *    falling back to UDPGW if TCP/53 is blocked.
     *  - SYSTEM_DEFAULT -> Active interception (NEVER passive bypass): tries BadVPN UDPGW if connected,
     *    then DNS-over-TCP (RFC 1035) via direct-tcpip -> primaryDns/secondaryDns.
     * NEVER bypasses the VPN via VpnService.protect() or direct UDP.
     */
    suspend fun resolveWireQueryThroughTunnel(
        queryBytes: ByteArray,
        dnsConfig: ResolvedDnsConfig,
        engine: TunnelEngine,
        udpRelay: UdpRelaySession? = null,
        bypassCache: Boolean = false
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (queryBytes.size < 12) return@withContext null

        val cacheScopeKey = "${dnsConfig.dnsMode.name}:${dnsConfig.primaryDns}:${dnsConfig.secondaryDns}:${dnsConfig.dohUrl}"
        val useCache = !bypassCache && smartCacheEnabled
        if (useCache) {
            lookupCachedResponseWithStale(queryBytes, cacheScopeKey)?.let { hit ->
                if (hit.isStale) {
                    scheduleBackgroundCacheRefresh(
                        cacheKey = hit.cacheKey,
                        cacheScopeKey = cacheScopeKey,
                        queryBytes = queryBytes.copyOf(),
                        dnsConfig = dnsConfig,
                        engine = engine,
                        udpRelay = udpRelay
                    )
                }
                return@withContext hit.bytes
            }
        }

        val resolvedResult = queryUpstreamByModeWithDetails(queryBytes, dnsConfig, engine, udpRelay)
        val resolved = resolvedResult.responseBytes

        if (resolved != null && useCache && !resolvedResult.terminalRefused) {
            // Isolate fallback answers from primary cache scope so fallback cannot pollute primary cache
            val targetScope = if (resolvedResult.usedFallback) {
                "FALLBACK:${resolvedResult.serverLabel}|$cacheScopeKey"
            } else {
                cacheScopeKey
            }
            storeCachedResponse(queryBytes, resolved, targetScope)
        }
        resolved
    }

    private suspend fun queryUpstreamByModeWithDetails(
        queryBytes: ByteArray,
        dnsConfig: ResolvedDnsConfig,
        engine: TunnelEngine,
        udpRelay: UdpRelaySession?
    ): DnsResolutionResult = when (dnsConfig.dnsMode) {
        DnsMode.DNS_OVER_HTTPS -> {
            val dohRes = resolveViaTunnelDohWithDetails(queryBytes, dnsConfig, engine, bypassCache = true)
            if (dohRes.responseBytes != null || dohRes.terminalRefused) {
                dohRes
            } else {
                val tcpRes = resolveViaTunnelTcpWithFallback(
                    queryBytes = queryBytes,
                    primaryDns = dnsConfig.primaryDns,
                    secondaryDns = dnsConfig.secondaryDns,
                    engine = engine,
                    bypassCache = true
                )
                if (tcpRes.responseBytes != null || tcpRes.terminalRefused) {
                    tcpRes
                } else {
                    val udpRes = resolveViaUdpgwWithOutcome(queryBytes, dnsConfig, udpRelay)
                    if (udpRes.responseBytes != null) {
                        udpRes.copy(usedFallback = true)
                    } else {
                        DnsResolutionResult(null, "UDPGW", usedFallback = true, errorSummary = udpRes.errorSummary)
                    }
                }
            }
        }
        DnsMode.PLAIN_DNS -> {
            val tcpRes = resolveViaTunnelTcpWithFallback(
                queryBytes = queryBytes,
                primaryDns = dnsConfig.primaryDns,
                secondaryDns = dnsConfig.secondaryDns,
                engine = engine,
                bypassCache = true
            )
            if (tcpRes.responseBytes != null || tcpRes.terminalRefused) {
                tcpRes
            } else {
                val udpRes = resolveViaUdpgwWithOutcome(queryBytes, dnsConfig, udpRelay)
                if (udpRes.responseBytes != null) {
                    udpRes.copy(usedFallback = true)
                } else {
                    DnsResolutionResult(null, "UDPGW", usedFallback = true, errorSummary = udpRes.errorSummary)
                }
            }
        }
        DnsMode.SYSTEM_DEFAULT -> {
            val udpRes = resolveViaUdpgwWithOutcome(queryBytes, dnsConfig, udpRelay)
            if (udpRes.responseBytes != null || udpRes.terminalRefused) {
                udpRes
            } else {
                resolveViaTunnelTcpWithFallback(
                    queryBytes = queryBytes,
                    primaryDns = dnsConfig.primaryDns,
                    secondaryDns = dnsConfig.secondaryDns,
                    engine = engine,
                    bypassCache = true
                )
            }
        }
    }

    private fun scheduleBackgroundCacheRefresh(
        cacheKey: String,
        cacheScopeKey: String,
        queryBytes: ByteArray,
        dnsConfig: ResolvedDnsConfig,
        engine: TunnelEngine,
        udpRelay: UdpRelaySession?
    ) {
        if (!refreshingKeys.add(cacheKey)) return
        swrScope.launch {
            try {
                val refreshed = queryUpstreamByModeWithDetails(queryBytes, dnsConfig, engine, udpRelay)
                val bytes = refreshed.responseBytes
                if (bytes != null) {
                    val targetScope = if (refreshed.usedFallback) {
                        "FALLBACK:${refreshed.serverLabel}|$cacheScopeKey"
                    } else {
                        cacheScopeKey
                    }
                    storeCachedResponse(queryBytes, bytes, targetScope)
                }
            } catch (_: Throwable) {
            } finally {
                refreshingKeys.remove(cacheKey)
            }
        }
    }

    internal fun seedCacheEntryForTesting(
        queryBytes: ByteArray,
        responseBytes: ByteArray,
        scopeKey: String,
        expiresAtMs: Long
    ) {
        val qKey = buildDnsCacheKey(queryBytes, scopeKey) ?: return
        synchronized(cacheLock) {
            dnsCache[qKey] = CachedDnsEntry(
                responseBytes = responseBytes.copyOf(),
                expiresAtMs = expiresAtMs
            )
        }
    }

    private fun lookupCachedResponseWithStale(
        queryBytes: ByteArray,
        cacheScopeKey: String
    ): CacheLookupResult? {
        val qKey = buildDnsCacheKey(queryBytes, cacheScopeKey) ?: return null
        val now = System.currentTimeMillis()
        val entry = synchronized(cacheLock) {
            val hit = dnsCache[qKey] ?: return null
            if (now >= hit.expiresAtMs + STALE_GRACE_MS) {
                dnsCache.remove(qKey)
                return null
            }
            hit
        }
        val copy = entry.responseBytes.copyOf()
        if (copy.size >= 2) {
            copy[0] = queryBytes[0]
            copy[1] = queryBytes[1]
        }
        return CacheLookupResult(
            cacheKey = qKey,
            bytes = copy,
            isStale = now >= entry.expiresAtMs
        )
    }

    private fun lookupCachedResponse(queryBytes: ByteArray, cacheScopeKey: String): ByteArray? =
        lookupCachedResponseWithStale(queryBytes, cacheScopeKey)?.bytes

    private fun storeCachedResponse(queryBytes: ByteArray, responseBytes: ByteArray, cacheScopeKey: String) {
        if (responseBytes.size < 12) return
        val rcode = responseBytes[3].toInt() and 0x0F
        val anCount = ((responseBytes[6].toInt() and 0xFF) shl 8) or (responseBytes[7].toInt() and 0xFF)
        if (rcode != 0 || anCount <= 0) return

        val qKey = buildDnsCacheKey(queryBytes, cacheScopeKey) ?: return
        val ttlSec = extractMinDnsTtlSeconds(responseBytes).coerceIn(MIN_CACHE_TTL_SECONDS, MAX_CACHE_TTL_SECONDS)
        val now = System.currentTimeMillis()
        val entry = CachedDnsEntry(
            responseBytes = responseBytes.copyOf(),
            expiresAtMs = now + (ttlSec * 1_000L)
        )
        synchronized(cacheLock) {
            if (dnsCache.size >= MAX_DNS_CACHE_ENTRIES && !dnsCache.containsKey(qKey)) {
                evictExpiredEntriesLocked(now)
            }
            dnsCache[qKey] = entry
        }
    }

    private fun evictExpiredEntriesLocked(nowMs: Long) {
        val iter = dnsCache.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.expiresAtMs + STALE_GRACE_MS <= nowMs) {
                iter.remove()
            }
        }
    }

    internal fun buildDnsCacheKey(queryBytes: ByteArray, scopeKey: String): String? {
        if (queryBytes.size < 13) return null
        val qdCount = ((queryBytes[4].toInt() and 0xFF) shl 8) or (queryBytes[5].toInt() and 0xFF)
        if (qdCount != 1) return null
        val nameBuilder = StringBuilder()
        var pos = 12
        var hops = 0
        while (pos < queryBytes.size && hops++ < 64) {
            val len = queryBytes[pos].toInt() and 0xFF
            if (len == 0) {
                pos++
                break
            }
            if ((len and 0xC0) != 0) return null // Queries should not start with compression pointer
            pos++
            if (pos + len > queryBytes.size) return null
            if (nameBuilder.isNotEmpty()) nameBuilder.append('.')
            nameBuilder.append(String(queryBytes, pos, len, StandardCharsets.US_ASCII).lowercase())
            pos += len
        }
        if (pos + 4 > queryBytes.size) return null
        val qType = ((queryBytes[pos].toInt() and 0xFF) shl 8) or (queryBytes[pos + 1].toInt() and 0xFF)
        val qClass = ((queryBytes[pos + 2].toInt() and 0xFF) shl 8) or (queryBytes[pos + 3].toInt() and 0xFF)
        return "$scopeKey|${nameBuilder}|$qType|$qClass"
    }

    internal fun extractMinDnsTtlSeconds(dnsResponse: ByteArray): Long {
        if (dnsResponse.size < 12) return MIN_CACHE_TTL_SECONDS
        val qdCount = ((dnsResponse[4].toInt() and 0xFF) shl 8) or (dnsResponse[5].toInt() and 0xFF)
        val anCount = ((dnsResponse[6].toInt() and 0xFF) shl 8) or (dnsResponse[7].toInt() and 0xFF)
        if (anCount <= 0) return MIN_CACHE_TTL_SECONDS

        var pos = 12
        repeat(qdCount) {
            pos = skipDnsName(dnsResponse, pos)
            if (pos < 0 || pos + 4 > dnsResponse.size) return MIN_CACHE_TTL_SECONDS
            pos += 4
        }

        var minTtl = Long.MAX_VALUE
        repeat(anCount) {
            pos = skipDnsName(dnsResponse, pos)
            if (pos < 0 || pos + 10 > dnsResponse.size) return MIN_CACHE_TTL_SECONDS
            val ttl = ((dnsResponse[pos + 4].toLong() and 0xFF) shl 24) or
                ((dnsResponse[pos + 5].toLong() and 0xFF) shl 16) or
                ((dnsResponse[pos + 6].toLong() and 0xFF) shl 8) or
                (dnsResponse[pos + 7].toLong() and 0xFF)
            val rdLength = ((dnsResponse[pos + 8].toInt() and 0xFF) shl 8) or (dnsResponse[pos + 9].toInt() and 0xFF)
            pos += 10
            if (pos + rdLength > dnsResponse.size) return MIN_CACHE_TTL_SECONDS
            minTtl = minOf(minTtl, ttl)
            pos += rdLength
        }
        return if (minTtl == Long.MAX_VALUE) MIN_CACHE_TTL_SECONDS else minTtl.coerceAtLeast(MIN_CACHE_TTL_SECONDS)
    }

    internal fun classifyDnsWireResponse(bytes: ByteArray, latencyMs: Long = 0L): TransportDnsOutcome {
        if (bytes.size < 12) {
            return TransportDnsOutcome.TransportFailure(
                reason = "Respuesta DNS truncada (${bytes.size} bytes)",
                countsTowardBreaker = false
            )
        }
        return when (val rcode = bytes[3].toInt() and 0x0F) {
            DNS_RCODE_REFUSED -> TransportDnsOutcome.Refused(bytes, latencyMs)
            DNS_RCODE_SERVFAIL -> TransportDnsOutcome.Servfail(bytes, latencyMs)
            else -> TransportDnsOutcome.Answer(bytes, rcode, latencyMs)
        }
    }

    private suspend fun resolveViaUdpgwWithOutcome(
        queryBytes: ByteArray,
        dnsConfig: ResolvedDnsConfig,
        udpRelay: UdpRelaySession?
    ): DnsResolutionResult {
        if (udpRelay == null || !udpRelay.isDnsCapable) {
            return DnsResolutionResult(null, "UDPGW", errorSummary = "UDPGW no disponible")
        }
        val configuredSlots = buildList {
            dnsConfig.primaryDns.trim().takeIf { it.isNotBlank() }?.let { add(it) }
            dnsConfig.secondaryDns.trim().takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
        }
        val targets = configuredSlots.ifEmpty { listOf(DEFAULT_PRIMARY_DNS, FALLBACK_GOOGLE_DNS) }

        var sawRefused = false
        var sawNonRefusalFailure = false
        var lastRefusedBytes: ByteArray? = null

        targets.forEachIndexed { idx, slotIp ->
            val raw = udpRelay.resolveDnsQuery(slotIp, queryBytes, DNS_QUERY_TIMEOUT_MS)
            if (raw == null || raw.size < 12) {
                sawNonRefusalFailure = true
                return@forEachIndexed
            }
            when (val outcome = classifyDnsWireResponse(raw)) {
                is TransportDnsOutcome.Answer -> {
                    return DnsResolutionResult(
                        responseBytes = outcome.wireBytes,
                        serverLabel = "UDPGW ($slotIp)",
                        usedFallback = idx > 0 || configuredSlots.isEmpty()
                    )
                }
                is TransportDnsOutcome.Refused -> {
                    sawRefused = true
                    lastRefusedBytes = outcome.wireBytes
                }
                is TransportDnsOutcome.Servfail -> {
                    sawNonRefusalFailure = true
                }
                is TransportDnsOutcome.TransportFailure -> {
                    sawNonRefusalFailure = true
                }
            }
        }

        if (configuredSlots.isNotEmpty() && sawRefused && !sawNonRefusalFailure && lastRefusedBytes != null) {
            return DnsResolutionResult(
                responseBytes = lastRefusedBytes,
                serverLabel = "UDPGW (${configuredSlots.joinToString(" / ")})",
                usedFallback = false,
                terminalRefused = true
            )
        }
        return DnsResolutionResult(
            responseBytes = null,
            serverLabel = "UDPGW",
            errorSummary = "Sin respuesta válida por UDPGW"
        )
    }

    private suspend fun resolveViaUdpgwWithFallback(
        queryBytes: ByteArray,
        dnsConfig: ResolvedDnsConfig,
        udpRelay: UdpRelaySession?
    ): ByteArray? = resolveViaUdpgwWithOutcome(queryBytes, dnsConfig, udpRelay).responseBytes

    suspend fun resolveViaTunnelTcpWithFallback(
        queryBytes: ByteArray,
        primaryDns: String,
        secondaryDns: String,
        engine: TunnelEngine,
        bypassCache: Boolean = false
    ): DnsResolutionResult = withContext(Dispatchers.IO) {
        val rawPrimary = primaryDns.trim()
        val rawSecondary = secondaryDns.trim()
        val configuredSlots = buildList {
            if (rawPrimary.isNotBlank()) add(rawPrimary)
            if (rawSecondary.isNotBlank() && rawSecondary != rawPrimary) add(rawSecondary)
        }
        val effectivePrimaryForKey = configuredSlots.firstOrNull() ?: DEFAULT_PRIMARY_DNS
        val scopeKey = "TCP:$rawPrimary:$rawSecondary"
        val breaker = getCircuitBreaker(effectivePrimaryForKey)

        val useCache = !bypassCache && smartCacheEnabled
        if (useCache && !breaker.isFallbackActive()) {
            lookupCachedResponse(queryBytes, scopeKey)?.let { cached ->
                return@withContext DnsResolutionResult(
                    responseBytes = cached,
                    serverLabel = "$effectivePrimaryForKey:53 (Caché local)",
                    usedFallback = false,
                    fromCache = true
                )
            }
        }

        var sawRefused = false
        var sawNonRefusalFailure = false
        var lastRefusedBytes: ByteArray? = null

        configuredSlots.forEachIndexed { idx, slotIp ->
            val isPrimarySlot = idx == 0
            if (isPrimarySlot && !breaker.allowPrimaryAttempt()) {
                sawNonRefusalFailure = true
                AppLogger.warnRateLimited(
                    TAG,
                    "dns_fallback_active_$slotIp",
                    "DNS_FALLBACK_ACTIVATED (usando respaldo temporal sin mutar perfil)"
                )
                onDnsTelemetry?.invoke(null, false, true)
                return@forEachIndexed
            }

            val session = getOrCreatePersistentSession(slotIp, engine)
            when (val queryOutcome = session.query(queryBytes, DNS_QUERY_TIMEOUT_MS)) {
                is PersistentQueryOutcome.Success -> {
                    when (val classified = classifyDnsWireResponse(queryOutcome.response, queryOutcome.latencyMs)) {
                        is TransportDnsOutcome.Answer -> {
                            if (isPrimarySlot) {
                                val recovered = breaker.recordSuccess()
                                if (recovered) {
                                    AppLogger.info(TAG, "DNS_FALLBACK_RECOVERED ($slotIp:53)")
                                }
                            }
                            onDnsTelemetry?.invoke(queryOutcome.latencyMs, false, !isPrimarySlot)
                            if (useCache) storeCachedResponse(queryBytes, classified.wireBytes, scopeKey)
                            return@withContext DnsResolutionResult(
                                responseBytes = classified.wireBytes,
                                serverLabel = if (isPrimarySlot) "$slotIp:53 (TCP)" else "$slotIp:53 (TCP fallback)",
                                usedFallback = !isPrimarySlot
                            )
                        }
                        is TransportDnsOutcome.Refused -> {
                            if (isPrimarySlot) {
                                breaker.recordSuccess()
                            }
                            sawRefused = true
                            lastRefusedBytes = classified.wireBytes
                            AppLogger.warnRateLimited(
                                TAG,
                                "dns_tcp_refused_$slotIp",
                                "DNS_RCODE_REFUSED ($slotIp:53)"
                            )
                        }
                        is TransportDnsOutcome.Servfail -> {
                            sawNonRefusalFailure = true
                            if (isPrimarySlot) {
                                val tripped = breaker.recordFailure()
                                if (tripped) {
                                    AppLogger.warnRateLimited(
                                        TAG,
                                        "dns_fallback_activated_$slotIp",
                                        "DNS_FALLBACK_ACTIVATED (circuito abierto para $slotIp:53)"
                                    )
                                }
                            }
                            onDnsTelemetry?.invoke(queryOutcome.latencyMs, false, breaker.isFallbackActive())
                            AppLogger.warnRateLimited(
                                TAG,
                                "dns_tcp_servfail_$slotIp",
                                "DNS_RCODE_SERVFAIL ($slotIp:53)"
                            )
                        }
                        is TransportDnsOutcome.TransportFailure -> {
                            sawNonRefusalFailure = true
                        }
                    }
                }
                is PersistentQueryOutcome.Timeout -> {
                    sawNonRefusalFailure = true
                    if (isPrimarySlot) {
                        val tripped = breaker.recordFailure()
                        AppLogger.warnRateLimited(
                            TAG,
                            "dns_tcp_timeout_$slotIp",
                            "DNS_PRIMARY_TIMEOUT ($slotIp:53, ${DNS_QUERY_TIMEOUT_MS} ms)"
                        )
                        if (tripped) {
                            AppLogger.warnRateLimited(
                                TAG,
                                "dns_fallback_activated_$slotIp",
                                "DNS_FALLBACK_ACTIVATED (circuito abierto para $slotIp:53)"
                            )
                        }
                        onDnsTelemetry?.invoke(queryOutcome.latencyMs, true, breaker.isFallbackActive())
                    } else {
                        AppLogger.warnRateLimited(
                            TAG,
                            "dns_tcp_timeout_$slotIp",
                            "Timeout DNS-over-TCP fallback ($slotIp:53, ${DNS_QUERY_TIMEOUT_MS} ms)"
                        )
                    }
                }
                is PersistentQueryOutcome.Error -> {
                    sawNonRefusalFailure = true
                    if (isPrimarySlot) {
                        val tripped = if (queryOutcome.countsTowardBreaker) breaker.recordFailure() else false
                        AppLogger.warnRateLimited(
                            TAG,
                            "dns_tcp_err_$slotIp",
                            "Error DNS-over-TCP ($slotIp:53): ${queryOutcome.reason}"
                        )
                        if (tripped) {
                            AppLogger.warnRateLimited(
                                TAG,
                                "dns_fallback_activated_$slotIp",
                                "DNS_FALLBACK_ACTIVATED (circuito abierto para $slotIp:53)"
                            )
                        }
                        onDnsTelemetry?.invoke(null, false, breaker.isFallbackActive())
                    } else {
                        AppLogger.warnRateLimited(
                            TAG,
                            "dns_tcp_err_$slotIp",
                            "Error DNS-over-TCP fallback ($slotIp:53): ${queryOutcome.reason}"
                        )
                    }
                }
            }
        }

        // Strict policy: if all configured slots returned REFUSED (and zero SERVFAIL/Timeout),
        // propagate the REFUSED packet without activating internal public DNS fallback.
        if (configuredSlots.isNotEmpty() && sawRefused && !sawNonRefusalFailure && lastRefusedBytes != null) {
            return@withContext DnsResolutionResult(
                responseBytes = lastRefusedBytes,
                serverLabel = configuredSlots.joinToString(" / "),
                usedFallback = false,
                terminalRefused = true
            )
        }

        val publicFallbackServers = buildList {
            if (DEFAULT_PRIMARY_DNS !in configuredSlots) add(DEFAULT_PRIMARY_DNS)
            if (FALLBACK_GOOGLE_DNS !in configuredSlots) add(FALLBACK_GOOGLE_DNS)
        }.distinct()

        for (fallbackIp in publicFallbackServers) {
            val session = getOrCreatePersistentSession(fallbackIp, engine)
            when (val outcome = session.query(queryBytes, DNS_QUERY_TIMEOUT_MS)) {
                is PersistentQueryOutcome.Success -> {
                    when (val classified = classifyDnsWireResponse(outcome.response, outcome.latencyMs)) {
                        is TransportDnsOutcome.Answer -> {
                            onDnsTelemetry?.invoke(outcome.latencyMs, false, true)
                            if (useCache) {
                                storeCachedResponse(queryBytes, classified.wireBytes, "FALLBACK:$fallbackIp|$scopeKey")
                            }
                            return@withContext DnsResolutionResult(
                                responseBytes = classified.wireBytes,
                                serverLabel = "$fallbackIp:53 (TCP fallback)",
                                usedFallback = true
                            )
                        }
                        is TransportDnsOutcome.Refused -> {
                            AppLogger.warnRateLimited(
                                TAG,
                                "dns_tcp_refused_fallback_$fallbackIp",
                                "DNS fallback REFUSED ($fallbackIp:53)"
                            )
                        }
                        is TransportDnsOutcome.Servfail -> {
                            AppLogger.warnRateLimited(
                                TAG,
                                "dns_tcp_servfail_fallback_$fallbackIp",
                                "DNS fallback SERVFAIL ($fallbackIp:53)"
                            )
                        }
                        is TransportDnsOutcome.TransportFailure -> Unit
                    }
                }
                is PersistentQueryOutcome.Timeout -> {
                    AppLogger.warnRateLimited(
                        TAG,
                        "dns_tcp_timeout_$fallbackIp",
                        "Timeout DNS-over-TCP fallback ($fallbackIp:53, ${DNS_QUERY_TIMEOUT_MS} ms)"
                    )
                }
                is PersistentQueryOutcome.Error -> {
                    AppLogger.warnRateLimited(
                        TAG,
                        "dns_tcp_err_$fallbackIp",
                        "Error DNS-over-TCP fallback ($fallbackIp:53): ${outcome.reason}"
                    )
                }
            }
        }

        val label = if (configuredSlots.isNotEmpty()) configuredSlots.joinToString(" / ") else "$DEFAULT_PRIMARY_DNS / $FALLBACK_GOOGLE_DNS"
        DnsResolutionResult(
            responseBytes = null,
            serverLabel = label,
            usedFallback = publicFallbackServers.isNotEmpty(),
            errorSummary = "Timeout o rechazo DNS-over-TCP en $label y respaldos"
        )
    }

    /**
     * RFC 1035 Section 4.2.2 DNS-over-TCP strictly through a persistent pipelined TunnelStream.
     */
    suspend fun resolveViaTunnelTcp(
        queryBytes: ByteArray,
        dnsIp: String,
        engine: TunnelEngine,
        timeoutMs: Long = DNS_QUERY_TIMEOUT_MS
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (queryBytes.size < 12) return@withContext null
        try {
            val session = getOrCreatePersistentSession(dnsIp, engine)
            when (val outcome = session.query(queryBytes, timeoutMs)) {
                is PersistentQueryOutcome.Success -> outcome.response
                is PersistentQueryOutcome.Timeout -> {
                    AppLogger.warnRateLimited(
                        TAG,
                        "dns_tcp_timeout_$dnsIp",
                        "Timeout DNS-over-TCP ($dnsIp:53, ${timeoutMs} ms)"
                    )
                    null
                }
                is PersistentQueryOutcome.Error -> {
                    AppLogger.warnRateLimited(
                        TAG,
                        "dns_tcp_err_$dnsIp",
                        "Error DNS-over-TCP ($dnsIp:53): ${outcome.reason}"
                    )
                    null
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            AppLogger.warnRateLimited(
                TAG,
                "dns_tcp_err_$dnsIp",
                "Error DNS-over-TCP ($dnsIp:53): ${err.message ?: err.javaClass.simpleName}"
            )
            null
        }
    }

    /**
     * RFC 8484 DoH POST (application/dns-message) over dedicated OkHttp TLS HTTP/2+HTTP/1.1 client
     * bridged through [TunnelSocketBridge] with single sequential socket reader & IP SAN validation.
     */
    suspend fun resolveViaTunnelDohWithDetails(
        queryBytes: ByteArray,
        dnsConfig: ResolvedDnsConfig,
        engine: TunnelEngine,
        timeoutMs: Long = DNS_QUERY_TIMEOUT_MS,
        bypassCache: Boolean = false
    ): DnsResolutionResult = withContext(Dispatchers.IO) {
        val scopeKey = "DOH:${dnsConfig.primaryDns}:${dnsConfig.secondaryDns}:${dnsConfig.dohUrl}"
        val useCache = !bypassCache && smartCacheEnabled
        if (useCache) {
            lookupCachedResponse(queryBytes, scopeKey)?.let { cached ->
                return@withContext DnsResolutionResult(
                    responseBytes = cached,
                    serverLabel = "DoH caché local (< 2 ms)",
                    usedFallback = false,
                    fromCache = true
                )
            }
        }

        val candidates = resolveDohTargets(dnsConfig, engine)
        if (candidates.isEmpty()) {
            return@withContext DnsResolutionResult(
                responseBytes = null,
                serverLabel = dnsConfig.dohUrl,
                errorSummary = "URL DoH inválida o sin resolución IP previa"
            )
        }

        val client = getOrCreateTunnelDohClient(engine)
        var lastError: String? = null
        var sawRefused = false
        var sawNonRefusalFailure = false
        var lastRefusedBytes: ByteArray? = null

        candidates.forEachIndexed { idx, candidate ->
            try {
                val startMs = System.currentTimeMillis()
                val resp = withTimeoutOrNull(timeoutMs) {
                    executeDohOkHttpPost(client, candidate, queryBytes)
                }
                val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                if (resp == null) {
                    sawNonRefusalFailure = true
                    val errMsg = "Timeout DoH (${timeoutMs} ms) hacia ${candidate.connectIp}"
                    lastError = errMsg
                    AppLogger.warnRateLimited(TAG, "dns_doh_timeout_${candidate.connectIp}", errMsg)
                    return@forEachIndexed
                }

                when (val outcome = classifyDnsWireResponse(resp, elapsedMs)) {
                    is TransportDnsOutcome.Answer -> {
                        if (useCache) storeCachedResponse(queryBytes, outcome.wireBytes, scopeKey)
                        return@withContext DnsResolutionResult(
                            responseBytes = outcome.wireBytes,
                            serverLabel = candidate.url,
                            usedFallback = idx > 0
                        )
                    }
                    is TransportDnsOutcome.Refused -> {
                        sawRefused = true
                        lastRefusedBytes = outcome.wireBytes
                        lastError = "DNS REFUSED desde ${candidate.url}"
                    }
                    is TransportDnsOutcome.Servfail -> {
                        sawNonRefusalFailure = true
                        lastError = "DNS SERVFAIL desde ${candidate.url}"
                    }
                    is TransportDnsOutcome.TransportFailure -> {
                        sawNonRefusalFailure = true
                        lastError = outcome.reason
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (httpErr: DohHttpStatusException) {
                sawNonRefusalFailure = true
                lastError = httpErr.message ?: "HTTP ${httpErr.statusCode}"
                AppLogger.warnRateLimited(
                    TAG,
                    "dns_doh_http_${httpErr.statusCode}_${candidate.connectIp}",
                    "Fallo transporte DoH HTTP ${httpErr.statusCode} (${candidate.connectIp}): $lastError"
                )
            } catch (err: Throwable) {
                sawNonRefusalFailure = true
                lastError = err.message ?: err.javaClass.simpleName
                AppLogger.warnRateLimited(
                    TAG,
                    "dns_doh_err_${candidate.connectIp}",
                    "Error DoH en túnel (${candidate.connectIp}): $lastError"
                )
            }
        }

        if (sawRefused && !sawNonRefusalFailure && lastRefusedBytes != null) {
            return@withContext DnsResolutionResult(
                responseBytes = lastRefusedBytes,
                serverLabel = candidates.first().url,
                usedFallback = false,
                terminalRefused = true
            )
        }

        DnsResolutionResult(
            responseBytes = null,
            serverLabel = candidates.first().url,
            usedFallback = candidates.size > 1,
            errorSummary = lastError ?: "DoH inaccesible dentro del túnel"
        )
    }

    private fun executeDohOkHttpPost(
        client: OkHttpClient,
        target: DohEndpointTarget,
        queryBytes: ByteArray
    ): ByteArray {
        val request = Request.Builder()
            .url(target.url)
            .header("Accept", DOH_MEDIA_TYPE)
            .header("Host", target.hostHeader)
            .post(queryBytes.toRequestBody(DOH_MEDIA_TYPE.toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            if (response.code != 200) {
                throw DohHttpStatusException(
                    response.code,
                    "HTTP ${response.code} (${response.message}) desde ${target.url}"
                )
            }
            val bodyBytes = response.body?.bytes()
                ?: throw IOException("Respuesta DoH vacía desde ${target.url}")
            if (bodyBytes.size < 12) {
                throw IOException("Respuesta DNS DoH truncada (${bodyBytes.size} bytes)")
            }
            return bodyBytes
        }
    }

    private suspend fun resolveDohTargets(
        dnsConfig: ResolvedDnsConfig,
        engine: TunnelEngine
    ): List<DohEndpointTarget> {
        val rawUrl = dnsConfig.dohUrl.trim().ifBlank { DEFAULT_DOH_URL }
        val usingDefaultCloudflareUrl = rawUrl.equals(DEFAULT_DOH_URL, ignoreCase = true)

        // When user relies on default DoH URL and sets custom DNS IP (e.g. 94.140.14.14 / 94.140.15.15),
        // route directly via https://<DNS_IP>/dns-query (RFC 8484 + IP/DNS SAN verified) with secondary fallback.
        if (usingDefaultCloudflareUrl && isValidIpv4(dnsConfig.primaryDns)) {
            val list = mutableListOf(
                DohEndpointTarget(
                    url = "https://${dnsConfig.primaryDns}/dns-query",
                    connectIp = dnsConfig.primaryDns,
                    port = 443,
                    hostHeader = WELL_KNOWN_IP_TO_DOH_HOST[dnsConfig.primaryDns] ?: dnsConfig.primaryDns
                )
            )
            if (isValidIpv4(dnsConfig.secondaryDns) && dnsConfig.secondaryDns != dnsConfig.primaryDns) {
                list.add(
                    DohEndpointTarget(
                        url = "https://${dnsConfig.secondaryDns}/dns-query",
                        connectIp = dnsConfig.secondaryDns,
                        port = 443,
                        hostHeader = WELL_KNOWN_IP_TO_DOH_HOST[dnsConfig.secondaryDns] ?: dnsConfig.secondaryDns
                    )
                )
            }
            return list
        }

        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return emptyList()
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return emptyList()
        val port = if (uri.port in 1..65535) uri.port else 443
        val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/dns-query"
        val querySuffix = uri.rawQuery?.let { "?$it" } ?: ""
        val fullUrl = "https://$host${if (port == 443) "" else ":$port"}$path$querySuffix"

        val resolvedIp = when {
            isValidIpv4(host) -> host
            else -> WELL_KNOWN_DOH_HOST_TO_IPS[host.lowercase()]?.firstOrNull()
                ?: resolveHostnameToIpv4ViaTunnelTcp(host, dnsConfig, engine)
        } ?: return emptyList()

        val hostHeader = if (port == 443) host else "$host:$port"
        return listOf(
            DohEndpointTarget(
                url = fullUrl,
                connectIp = resolvedIp,
                port = port,
                hostHeader = hostHeader
            )
        )
    }

    suspend fun resolveHostnameAddressesThroughTunnel(
        hostname: String,
        dnsConfig: ResolvedDnsConfig,
        engine: TunnelEngine
    ): List<InetAddress>? {
        val clean = hostname.trim()
        if (clean.isBlank()) return null
        if (isValidIpv4(clean)) {
            return listOf(ipv4ToInetAddress(clean, clean))
        }
        val ip = resolveHostnameToIpv4ViaTunnelTcp(clean, dnsConfig, engine) ?: return null
        if (!isValidIpv4(ip)) return null
        return listOf(ipv4ToInetAddress(clean, ip))
    }

    private suspend fun resolveHostnameToIpv4ViaTunnelTcp(
        hostname: String,
        dnsConfig: ResolvedDnsConfig,
        engine: TunnelEngine
    ): String? {
        val query = buildSampleDnsQuery(hostname)
        val resp = resolveViaTunnelTcpWithFallback(
            queryBytes = query,
            primaryDns = dnsConfig.primaryDns,
            secondaryDns = dnsConfig.secondaryDns,
            engine = engine,
            bypassCache = true
        ).responseBytes ?: return null
        return extractFirstARecordIp(resp)
    }

    /**
     * Measures lightweight TTFB (HTTP HEAD / 204 without body download) over a pooled/warm
     * tunnel connection, excluding cold SSH channel setup or full JSON body transfers.
     */
    suspend fun probeTunnelExitTtfb(
        engine: TunnelEngine,
        cachedExitIp: String? = null
    ): TunnelExitProbeResult? = withContext(Dispatchers.IO) {
        val client = getOrCreateTunnelProbeClient(engine)
        val candidates = listOf(
            "http://cp.cloudflare.com/generate_204",
            "http://connectivitycheck.gstatic.com/generate_204"
        )

        for (probeUrl in candidates) {
            val result = runCatching {
                withTimeoutOrNull(4_000L) {
                    // Warm up connection if pool has no idle socket so TTFB reflects real round-trip latency
                    if (client.connectionPool.idleConnectionCount() == 0) {
                        val warmReq = Request.Builder()
                            .url(probeUrl)
                            .head()
                            .header("Connection", "keep-alive")
                            .build()
                        runCatching { client.newCall(warmReq).execute().close() }
                    }

                    var reqSentNs = 0L
                    var respFirstByteNs = 0L
                    val ttfbListener = object : EventListener() {
                        override fun requestHeadersEnd(call: Call, request: Request) {
                            reqSentNs = System.nanoTime()
                        }

                        override fun responseHeadersStart(call: Call) {
                            if (respFirstByteNs == 0L) {
                                respFirstByteNs = System.nanoTime()
                            }
                        }
                    }

                    val ttfbCallClient = client.newBuilder()
                        .eventListener(ttfbListener)
                        .build()

                    val req = Request.Builder()
                        .url(probeUrl)
                        .head()
                        .header("Connection", "keep-alive")
                        .build()

                    val fallbackStartNs = System.nanoTime()
                    ttfbCallClient.newCall(req).execute().use { resp ->
                        val fallbackEndNs = System.nanoTime()
                        if (resp.code !in 100..499) {
                            throw IOException("HTTP ${resp.code}")
                        }
                        val elapsedNs = if (reqSentNs > 0L && respFirstByteNs >= reqSentNs) {
                            respFirstByteNs - reqSentNs
                        } else {
                            fallbackEndNs - fallbackStartNs
                        }
                        val ttfbMs = TimeUnit.NANOSECONDS.toMillis(elapsedNs).coerceAtLeast(1L)
                        TunnelExitProbeResult(
                            ttfbMs = ttfbMs,
                            statusCode = resp.code,
                            endpointLabel = probeUrl,
                            exitIp = cachedExitIp
                        )
                    }
                }
            }.getOrNull()

            if (result != null) {
                return@withContext result
            }
        }
        null
    }

    /**
     * Direct DoH probe ONLY for disconnected-mode Diagnostics (never used when VPN tunnel is active).
     */
    fun resolveViaDohDirect(queryBytes: ByteArray, dohUrl: String): ByteArray? {
        val url = dohUrl.ifBlank { DEFAULT_DOH_URL }
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Accept", DOH_MEDIA_TYPE)
                .post(queryBytes.toRequestBody(DOH_MEDIA_TYPE.toMediaType()))
                .build()
            protectedHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLogger.warnRateLimited(TAG, "direct_doh_http_$url", "DoH directo HTTP ${response.code} desde $url")
                    return null
                }
                response.body?.bytes()
            }
        }.onFailure { err ->
            AppLogger.warnRateLimited(TAG, "direct_doh_err_$url", "DoH directo sin túnel ($url): ${err.message}")
        }.getOrNull()
    }

    /**
     * Direct UDP probe ONLY for disconnected-mode Diagnostics (never used when VPN tunnel is active).
     */
    fun resolveViaProtectedUdpWithFallback(
        queryBytes: ByteArray,
        primaryDns: String,
        secondaryDns: String
    ): DnsResolutionResult {
        val first = resolveViaProtectedUdp(queryBytes, primaryDns)
        if (first != null) {
            return DnsResolutionResult(first, "$primaryDns:53 (UDP directo)", usedFallback = false)
        }
        if (secondaryDns.isNotBlank() && secondaryDns != primaryDns) {
            val second = resolveViaProtectedUdp(queryBytes, secondaryDns)
            if (second != null) {
                return DnsResolutionResult(second, "$secondaryDns:53 (UDP directo fallback)", usedFallback = true)
            }
        }
        return DnsResolutionResult(
            responseBytes = null,
            serverLabel = "$primaryDns / $secondaryDns",
            errorSummary = "Sin salida UDP directa"
        )
    }

    fun resolveViaProtectedUdp(queryBytes: ByteArray, dnsIp: String): ByteArray? {
        return runCatching {
            val socket = DatagramSocket()
            if (!protectDatagramSocket(socket)) {
                socket.close()
                return null
            }
            socket.use { sock ->
                sock.soTimeout = DNS_QUERY_TIMEOUT_MS.toInt()
                val addr = InetAddress.getByName(dnsIp)
                sock.send(DatagramPacket(queryBytes, queryBytes.size, addr, 53))
                val respBuf = ByteArray(4096)
                val respPacket = DatagramPacket(respBuf, respBuf.size)
                sock.receive(respPacket)
                respBuf.copyOf(respPacket.length)
            }
        }.onFailure { err ->
            AppLogger.warnRateLimited(
                TAG,
                "direct_udp_$dnsIp",
                "DNS UDP directo sin túnel ($dnsIp): ${err.message}"
            )
        }.getOrNull()
    }

    data class ExitIpInfo(
        val ip: String,
        val country: String? = null,
        val countryCode: String? = null,
        val city: String? = null,
        val isp: String? = null,
        val asn: String? = null
    )

    /**
     * Queries public exit IP + country/city/ISP/ASN through the active TunnelEngine.
     * Uses pooled HTTP client over [TunnelSocketBridge] or fallback direct TCP stream.
     */
    suspend fun fetchExitIpInfoThroughTunnel(engine: TunnelEngine): ExitIpInfo? = withContext(Dispatchers.IO) {
        val probeClient = getOrCreateTunnelProbeClient(engine)

        val fromIpApi = runCatching {
            withTimeoutOrNull(4_500L) {
                val req = Request.Builder()
                    .url("http://ip-api.com/json/?fields=status,country,countryCode,city,isp,as,query")
                    .header("Accept", "application/json")
                    .header("User-Agent", "AIOTunnelVPN/1.0")
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    parseIpApiJson(body)
                }
            }
        }.getOrNull()
        if (fromIpApi != null) return@withContext fromIpApi

        // Direct fallback for lightweight mock engines in unit tests that return raw HTTP over openTcpTunnel
        val fromDirectIpApi = runCatching {
            withTimeoutOrNull(4_000L) {
                engine.openTcpTunnel("ip-api.com", 80).use { stream ->
                    val req = "GET /json/?fields=status,country,countryCode,city,isp,as,query HTTP/1.1\r\n" +
                        "Host: ip-api.com\r\n" +
                        "Accept: application/json\r\n" +
                        "Connection: close\r\n" +
                        "User-Agent: AIOTunnelVPN/1.0\r\n\r\n"
                    stream.outputStream.write(req.toByteArray(StandardCharsets.US_ASCII))
                    stream.outputStream.flush()
                    val raw = stream.inputStream.readBytes()
                    val bodyBytes = decodeHttpBody(raw)
                    parseIpApiJson(String(bodyBytes, StandardCharsets.UTF_8))
                }
            }
        }.getOrNull()
        if (fromDirectIpApi != null) return@withContext fromDirectIpApi

        val fromIpWho = runCatching {
            withTimeoutOrNull(5_000L) {
                val req = Request.Builder()
                    .url("https://ipwho.is/")
                    .header("Accept", "application/json")
                    .header("User-Agent", "AIOTunnelVPN/1.0")
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    parseIpWhoJson(body)
                }
            }
        }.getOrNull()
        if (fromIpWho != null) return@withContext fromIpWho

        val ipOnly = runCatching {
            withTimeoutOrNull(4_000L) {
                val req = Request.Builder()
                    .url("http://api.ipify.org/")
                    .header("User-Agent", "AIOTunnelVPN/1.0")
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string()?.trim().orEmpty()
                    if (isValidIpLiteral(body)) body else null
                }
            }
        }.getOrNull()
        ipOnly?.let { ExitIpInfo(ip = it) }
    }

    suspend fun fetchExitIpThroughTunnel(engine: TunnelEngine): String? =
        fetchExitIpInfoThroughTunnel(engine)?.ip

    private fun decodeHttpBody(raw: ByteArray): ByteArray {
        val sepIdx = indexOfCrlfCrlf(raw)
        if (sepIdx < 0) throw IOException("Respuesta HTTP incompleta")
        val headerStr = String(raw, 0, sepIdx, StandardCharsets.ISO_8859_1)
        val lines = headerStr.lines()
        val statusLine = lines.firstOrNull().orEmpty()
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
        if (statusCode !in 200..299) {
            throw IOException("HTTP $statusCode ($statusLine)")
        }
        val bodyStart = sepIdx + 4
        val contentLength = lines
            .firstOrNull { it.lowercase().startsWith("content-length:") }
            ?.substringAfter(':')
            ?.trim()
            ?.toIntOrNull()
        if (contentLength != null && raw.size >= bodyStart + contentLength) {
            return raw.copyOfRange(bodyStart, bodyStart + contentLength)
        }
        val bodyRaw = raw.copyOfRange(bodyStart, raw.size)
        return bodyRaw
    }

    fun buildSampleDnsQuery(domain: String = "example.com"): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x13)
        out.write(0x37) // Transaction ID
        out.write(0x01)
        out.write(0x00) // Standard recursive query
        out.write(0x00)
        out.write(0x01) // QDCOUNT = 1
        out.write(0x00)
        out.write(0x00) // ANCOUNT = 0
        out.write(0x00)
        out.write(0x00) // NSCOUNT = 0
        out.write(0x00)
        out.write(0x00) // ARCOUNT = 0
        for (label in domain.split('.').filter { it.isNotEmpty() }) {
            val bytes = label.toByteArray(StandardCharsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00) // Root label
        out.write(0x00)
        out.write(0x01) // QTYPE = A
        out.write(0x00)
        out.write(0x01) // QCLASS = IN
        return out.toByteArray()
    }

    internal fun extractFirstARecordIp(dnsResponse: ByteArray): String? {
        if (dnsResponse.size < 12) return null
        val qdCount = ((dnsResponse[4].toInt() and 0xFF) shl 8) or (dnsResponse[5].toInt() and 0xFF)
        val anCount = ((dnsResponse[6].toInt() and 0xFF) shl 8) or (dnsResponse[7].toInt() and 0xFF)
        if (anCount <= 0) return null

        var pos = 12
        repeat(qdCount) {
            pos = skipDnsName(dnsResponse, pos)
            if (pos < 0 || pos + 4 > dnsResponse.size) return null
            pos += 4
        }

        repeat(anCount) {
            pos = skipDnsName(dnsResponse, pos)
            if (pos < 0 || pos + 10 > dnsResponse.size) return null
            val rType = ((dnsResponse[pos].toInt() and 0xFF) shl 8) or (dnsResponse[pos + 1].toInt() and 0xFF)
            val rdLength = ((dnsResponse[pos + 8].toInt() and 0xFF) shl 8) or (dnsResponse[pos + 9].toInt() and 0xFF)
            pos += 10
            if (pos + rdLength > dnsResponse.size) return null
            if (rType == 1 && rdLength == 4) {
                return "${dnsResponse[pos].toInt() and 0xFF}.${dnsResponse[pos + 1].toInt() and 0xFF}." +
                    "${dnsResponse[pos + 2].toInt() and 0xFF}.${dnsResponse[pos + 3].toInt() and 0xFF}"
            }
            pos += rdLength
        }
        return null
    }

    private fun skipDnsName(buf: ByteArray, start: Int): Int {
        var pos = start
        while (pos < buf.size) {
            val len = buf[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) {
                return if (pos + 2 <= buf.size) pos + 2 else -1
            }
            pos += 1 + len
        }
        return -1
    }

    private fun parseDnsQuestion(packet: ByteArray): DnsQuestionKey? {
        if (packet.size < 17) return null
        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        if (qdCount < 1) return null
        val nameBuilder = StringBuilder()
        var pos = 12
        var hops = 0
        while (pos < packet.size && hops++ < 64) {
            val len = packet[pos].toInt() and 0xFF
            if (len == 0) {
                pos++
                break
            }
            if ((len and 0xC0) != 0) return null
            pos++
            if (pos + len > packet.size) return null
            if (nameBuilder.isNotEmpty()) nameBuilder.append('.')
            nameBuilder.append(String(packet, pos, len, StandardCharsets.US_ASCII).lowercase())
            pos += len
        }
        if (pos + 4 > packet.size) return null
        val qType = ((packet[pos].toInt() and 0xFF) shl 8) or (packet[pos + 1].toInt() and 0xFF)
        val qClass = ((packet[pos + 2].toInt() and 0xFF) shl 8) or (packet[pos + 3].toInt() and 0xFF)
        return DnsQuestionKey(nameBuilder.toString(), qType, qClass)
    }

    private fun computeReconnectBackoffMs(failureCount: Int): Long {
        val exp = (failureCount - 1).coerceIn(0, 5)
        val base = (150L shl exp).coerceAtMost(4_000L)
        return base + Random.nextLong(0L, 100L)
    }

    private fun readNextTcpDnsFrame(input: InputStream): TcpFrameReadResult {
        return try {
            val b0 = input.read()
            if (b0 == -1) return TcpFrameReadResult.CleanEof
            val b1 = input.read()
            if (b1 == -1) return TcpFrameReadResult.PartialEof
            val respLen = ((b0 and 0xFF) shl 8) or (b1 and 0xFF)
            if (respLen !in 12..65535) {
                return TcpFrameReadResult.InvalidFrameLength(respLen)
            }
            val body = ByteArray(respLen)
            var offset = 0
            while (offset < respLen) {
                val read = input.read(body, offset, respLen - offset)
                if (read == -1) return TcpFrameReadResult.PartialEof
                offset += read
            }
            TcpFrameReadResult.Frame(body)
        } catch (t: Throwable) {
            TcpFrameReadResult.TransportError(t)
        }
    }

    private fun indexOfCrlfCrlf(data: ByteArray): Int {
        for (i in 0..(data.size - 4)) {
            if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte() &&
                data[i + 2] == '\r'.code.toByte() && data[i + 3] == '\n'.code.toByte()
            ) return i
        }
        return -1
    }

    companion object {
        private const val TAG = "DnsManager"
        private const val DOH_MEDIA_TYPE = "application/dns-message"
        const val DNS_QUERY_TIMEOUT_MS = 2_500L
        const val MIN_CACHE_TTL_SECONDS = 60L
        const val MAX_CACHE_TTL_SECONDS = 3_600L
        const val STALE_GRACE_MS = 300_000L // Bounded 5-minute stale-while-revalidate grace window
        const val MAX_DNS_CACHE_ENTRIES = 512
        const val DEFAULT_PRIMARY_DNS = "1.1.1.1"
        const val DEFAULT_SECONDARY_DNS = "1.0.0.1"
        const val FALLBACK_GOOGLE_DNS = "8.8.8.8"
        const val DEFAULT_DOH_URL = "https://cloudflare-dns.com/dns-query"
        private const val DNS_RCODE_SERVFAIL = 2
        private const val DNS_RCODE_REFUSED = 5
        private const val CIRCUIT_BREAKER_THRESHOLD = 3
        private const val CIRCUIT_BREAKER_COOLDOWN_MS = 25_000L

        private val WELL_KNOWN_IP_TO_DOH_HOST = mapOf(
            "1.1.1.1" to "cloudflare-dns.com",
            "1.0.0.1" to "cloudflare-dns.com",
            "8.8.8.8" to "dns.google",
            "8.8.4.4" to "dns.google",
            "94.140.14.14" to "dns.adguard-dns.com",
            "94.140.15.15" to "dns.adguard-dns.com",
            "94.140.14.15" to "family.adguard-dns.com",
            "94.140.15.16" to "family.adguard-dns.com",
            "9.9.9.9" to "dns.quad9.net",
            "149.112.112.112" to "dns.quad9.net"
        )

        private val WELL_KNOWN_DOH_HOST_TO_IPS = mapOf(
            "cloudflare-dns.com" to listOf("1.1.1.1", "1.0.0.1"),
            "dns.google" to listOf("8.8.8.8", "8.8.4.4"),
            "dns.adguard-dns.com" to listOf("94.140.14.14", "94.140.15.15"),
            "dns.adguard.com" to listOf("94.140.14.14", "94.140.15.15"),
            "family.adguard-dns.com" to listOf("94.140.14.15", "94.140.15.16"),
            "dns.quad9.net" to listOf("9.9.9.9", "149.112.112.112")
        )

        private val WELL_KNOWN_PROBE_HOST_TO_IPS = mapOf(
            "cp.cloudflare.com" to listOf("1.1.1.1", "1.0.0.1"),
            "connectivitycheck.gstatic.com" to listOf("142.250.190.99"),
            "api.ipify.org" to listOf("104.26.13.205")
        )

        /**
         * Verifies TLS hostname or IP SAN (e.g. 94.140.14.15 / 94.140.15.15 / 1.1.1.1)
         * after X.509 CA chain validation has succeeded.
         */
        fun verifyDohHostnameOrIpSan(hostOrIp: String, session: SSLSession): Boolean {
            val clean = hostOrIp.trim().removePrefix("[").substringBefore("]")
            if (clean.isEmpty()) return false

            if (runCatching { HttpsURLConnection.getDefaultHostnameVerifier().verify(clean, session) }.getOrDefault(false)) {
                return true
            }

            val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                ?: return false

            val sans = runCatching { leaf.subjectAlternativeNames }.getOrNull().orEmpty()
            if (isValidIpv4(clean)) {
                val targetBytes = runCatching { InetAddress.getByName(clean).address }.getOrNull()
                val ipMatched = sans.any { entry ->
                    val type = entry.getOrNull(0) as? Int
                    val value = entry.getOrNull(1) as? String
                    if (type == 7 && value != null && targetBytes != null) {
                        runCatching { InetAddress.getByName(value).address.contentEquals(targetBytes) }.getOrDefault(false)
                    } else {
                        false
                    }
                }
                if (ipMatched) return true

                // If a trusted CA certificate for a known DoH IP only lists its DNS SAN (e.g. dns.adguard-dns.com)
                val mappedDnsHost = WELL_KNOWN_IP_TO_DOH_HOST[clean]
                if (mappedDnsHost != null) {
                    return sans.any { entry ->
                        val type = entry.getOrNull(0) as? Int
                        val value = entry.getOrNull(1) as? String
                        type == 2 && value != null && matchesDnsName(mappedDnsHost, value)
                    }
                }
            } else {
                val dnsMatched = sans.any { entry ->
                    val type = entry.getOrNull(0) as? Int
                    val value = entry.getOrNull(1) as? String
                    type == 2 && value != null && matchesDnsName(clean, value)
                }
                if (dnsMatched) return true
            }
            return false
        }

        private fun matchesDnsName(host: String, pattern: String): Boolean {
            val h = host.lowercase()
            val p = pattern.lowercase()
            if (h == p) return true
            if (p.startsWith("*.")) {
                val suffix = p.substring(1) // ".domain.com"
                return h.endsWith(suffix) && h.indexOf('.') == h.length - suffix.length
            }
            return false
        }

        @Serializable
        private data class IpApiResponse(
            val status: String = "",
            val country: String = "",
            val countryCode: String = "",
            val city: String = "",
            val isp: String = "",
            @kotlinx.serialization.SerialName("as")
            val asn: String = "",
            val query: String = ""
        )

        @Serializable
        private data class IpWhoConnection(
            val asn: Long? = null,
            val isp: String = ""
        )

        @Serializable
        private data class IpWhoResponse(
            val success: Boolean = false,
            val ip: String = "",
            val country: String = "",
            val country_code: String = "",
            val city: String = "",
            val connection: IpWhoConnection? = null
        )

        private val jsonParser = Json { ignoreUnknownKeys = true }

        fun countryCodeToFlagEmoji(countryCode: String?): String {
            val code = countryCode?.trim()?.uppercase().orEmpty()
            if (code.length != 2 || !code[0].isLetter() || !code[1].isLetter()) return "🌐"
            val first = 0x1F1E6 + (code[0].code - 'A'.code)
            val second = 0x1F1E6 + (code[1].code - 'A'.code)
            return String(Character.toChars(first)) + String(Character.toChars(second))
        }

        internal fun parseIpApiJson(jsonText: String): ExitIpInfo? = runCatching {
            val obj = jsonParser.decodeFromString<IpApiResponse>(jsonText)
            if (!obj.status.equals("success", ignoreCase = true)) return null
            val ip = obj.query.trim()
            if (!isValidIpLiteral(ip)) return null
            ExitIpInfo(
                ip = ip,
                country = obj.country.trim().ifBlank { null },
                countryCode = obj.countryCode.trim().ifBlank { null },
                city = obj.city.trim().ifBlank { null },
                isp = obj.isp.trim().ifBlank { null },
                asn = obj.asn.trim().ifBlank { null }
            )
        }.getOrNull()

        internal fun parseIpWhoJson(jsonText: String): ExitIpInfo? = runCatching {
            val obj = jsonParser.decodeFromString<IpWhoResponse>(jsonText)
            if (!obj.success) return null
            val ip = obj.ip.trim()
            if (!isValidIpLiteral(ip)) return null
            ExitIpInfo(
                ip = ip,
                country = obj.country.trim().ifBlank { null },
                countryCode = obj.country_code.trim().ifBlank { null },
                city = obj.city.trim().ifBlank { null },
                isp = obj.connection?.isp?.trim()?.ifBlank { null },
                asn = obj.connection?.asn?.let { "AS$it" }
            )
        }.getOrNull()

        internal fun isValidIpLiteral(value: String): Boolean =
            value.matches(Regex("""^(\d{1,3}\.){3}\d{1,3}$|^[0-9a-fA-F:]+$"""))

        fun isValidIpv4(ip: String): Boolean {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                val num = part.toIntOrNull() ?: return@all false
                num in 0..255
            }
        }

        fun resolveActiveDnsConfig(
            profile: TunnelProfile?,
            settings: AppSettings,
            physicalDns: List<String> = emptyList()
        ): ResolvedDnsConfig {
            val usablePhysical = physicalDns
                .asSequence()
                .mapNotNull { raw -> VpnRouteHelper.sanitizeIpv4Address(raw) }
                .filter { VpnRouteHelper.isUsablePublicDnsIpv4(it) }
                .distinct()
                .toList()

            val globalDoh = settings.defaultDohUrl.trim().ifBlank { DEFAULT_DOH_URL }
            val (globalPrimary, globalSecondary) = resolveGlobalPositionalSlots(settings, usablePhysical)

            if (profile == null || !profile.useCustomDns) {
                return ResolvedDnsConfig(
                    dnsMode = settings.defaultDnsMode,
                    primaryDns = globalPrimary,
                    secondaryDns = globalSecondary,
                    dohUrl = globalDoh
                )
            }

            val profilePrimaryValid = profile.dnsServer.trim().takeIf { isValidIpv4(it) }
            val profileSecondaryValid = profile.dnsServerSecondary.trim().takeIf { isValidIpv4(it) }
            val profileDoh = profile.dohUrl.trim().ifBlank { globalDoh }

            val rawSlots = if (profile.dnsMode == DnsMode.SYSTEM_DEFAULT) {
                val chosen = mutableListOf<String>()
                val p1 = profilePrimaryValid ?: usablePhysical.firstOrNull()
                if (p1 != null) chosen.add(p1)
                val p2 = profileSecondaryValid ?: usablePhysical.firstOrNull { it !in chosen }
                if (p2 != null && p2 !in chosen) chosen.add(p2)
                chosen
            } else {
                listOfNotNull(profilePrimaryValid, profileSecondaryValid).distinct()
            }

            val (effectivePrimary, effectiveSecondary) = normalizeResolvedSlots(rawSlots)
            return ResolvedDnsConfig(
                dnsMode = profile.dnsMode,
                primaryDns = effectivePrimary,
                secondaryDns = effectiveSecondary,
                dohUrl = profileDoh
            )
        }

        private fun resolveGlobalPositionalSlots(
            settings: AppSettings,
            usablePhysical: List<String>
        ): Pair<String, String> {
            val explicit1 = settings.defaultDnsServer.trim().takeIf { isValidIpv4(it) }
            val explicit2 = settings.defaultDnsServerSecondary.trim().takeIf { isValidIpv4(it) }

            val resolvedSlot1 = when (settings.dns1Source) {
                DnsSlotSource.EMPTY -> null
                DnsSlotSource.SYSTEM -> explicit1 ?: usablePhysical.firstOrNull()
                DnsSlotSource.PRESET, DnsSlotSource.CUSTOM, DnsSlotSource.LEGACY -> explicit1
            }

            val resolvedSlot2 = when (settings.dns2Source) {
                DnsSlotSource.EMPTY -> null
                DnsSlotSource.SYSTEM -> explicit2 ?: usablePhysical.firstOrNull { it != resolvedSlot1 }
                DnsSlotSource.PRESET, DnsSlotSource.CUSTOM, DnsSlotSource.LEGACY -> explicit2
            }

            val combined = buildList {
                resolvedSlot1?.let { add(it) }
                if (resolvedSlot2 != null && resolvedSlot2 != resolvedSlot1) {
                    add(resolvedSlot2)
                }
            }
            return normalizeResolvedSlots(combined)
        }

        private fun normalizeResolvedSlots(slots: List<String>): Pair<String, String> {
            val cleaned = slots
                .asSequence()
                .map { it.trim() }
                .filter { isValidIpv4(it) }
                .distinct()
                .toList()
            if (cleaned.isEmpty()) {
                return DEFAULT_PRIMARY_DNS to FALLBACK_GOOGLE_DNS
            }
            val primary = cleaned[0]
            val secondary = cleaned.getOrNull(1).orEmpty()
            return primary to secondary
        }
    }
}
