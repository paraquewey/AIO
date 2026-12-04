package com.example.engines.ssh

import com.example.core.connection.ReconnectCoordinator
import com.example.core.logger.AppLogger
import com.example.data.security.HostKeyVerificationResult
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.EngineFamily
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.ServerMessageMode
import com.example.domain.models.SshAuthMethod
import com.example.domain.models.SshHostKeyChallenge
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.TunnelStatistics
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.LocalSocks5UpstreamEndpoint
import com.example.engines.adapter.MonotonicClock
import com.example.engines.adapter.TransportDropCause
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.UdpRelaySession
import com.example.engines.http.RawTcpPayloadExecutor
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe, suspendible, dynamically resizable concurrency limiter for simultaneous SSH direct-tcpip channels.
 * Uses a bounded FIFO waiter queue with cancellation/timeout permit recovery so Dispatchers.IO threads are never blocked.
 */
internal class DynamicChannelLimiter(
    initialLimit: Int = 24,
    private val minLimit: Int = 8,
    private val maxLimitBound: Int = 64
) {
    private class Waiter(
        val deferred: CompletableDeferred<Boolean>,
        var cancelled: Boolean = false,
        var granted: Boolean = false
    )

    private val stateLock = Any()
    private val waitQueue = ArrayDeque<Waiter>()
    private var maxPermits: Int = initialLimit.coerceIn(minLimit, maxLimitBound)
    private var activeCount: Int = 0

    private val limitAtomic = AtomicInteger(maxPermits)
    private val activeAtomic = AtomicInteger(0)
    private val pendingAtomic = AtomicInteger(0)
    private val timeoutsAtomic = AtomicInteger(0)

    private fun maxQueueCapacityLocked(): Int = (maxPermits * 2).coerceIn(16, 128)

    fun setLimit(newLimit: Int) {
        val toWake = mutableListOf<CompletableDeferred<Boolean>>()
        synchronized(stateLock) {
            maxPermits = newLimit.coerceIn(minLimit, maxLimitBound)
            limitAtomic.set(maxPermits)
            while (activeCount < maxPermits && waitQueue.isNotEmpty()) {
                val next = waitQueue.removeFirst()
                if (!next.cancelled) {
                    activeCount++
                    next.granted = true
                    toWake.add(next.deferred)
                }
            }
            activeAtomic.set(activeCount)
            pendingAtomic.set(waitQueue.size)
        }
        toWake.forEach { it.complete(true) }
    }

    fun getLimit(): Int = limitAtomic.get()

    fun getActiveCount(): Int = activeAtomic.get()

    fun getPendingQueueCount(): Int = pendingAtomic.get()

    fun getTotalTimeouts(): Int = timeoutsAtomic.get()

    fun acquire(timeoutMs: Long) {
        runBlocking {
            acquireSuspend(timeoutMs)
        }
    }

    suspend fun acquireSuspend(timeoutMs: Long): Long {
        val effectiveTimeout = timeoutMs.coerceAtLeast(250L)
        val startMs = System.currentTimeMillis()
        var waiter: Waiter? = null

        synchronized(stateLock) {
            if (activeCount < maxPermits && waitQueue.isEmpty()) {
                activeCount++
                activeAtomic.set(activeCount)
                return 0L
            }
            val queueCap = maxQueueCapacityLocked()
            if (waitQueue.size >= queueCap) {
                timeoutsAtomic.incrementAndGet()
                throw IOException("Cola de canales SSH saturada ($activeCount/$maxPermits activos, cola=${waitQueue.size}/$queueCap)")
            }
            val w = Waiter(CompletableDeferred())
            waitQueue.addLast(w)
            pendingAtomic.set(waitQueue.size)
            waiter = w
        }

        val currentWaiter = waiter!!
        var outcome: Boolean? = null
        try {
            outcome = withTimeoutOrNull(effectiveTimeout) {
                currentWaiter.deferred.await()
            }
            if (outcome == true) {
                return (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            }
            val toWake = mutableListOf<CompletableDeferred<Boolean>>()
            synchronized(stateLock) {
                currentWaiter.cancelled = true
                waitQueue.remove(currentWaiter)
                if (currentWaiter.granted) {
                    releasePermitLocked(toWake)
                }
                pendingAtomic.set(waitQueue.size)
            }
            toWake.forEach { it.complete(true) }
            timeoutsAtomic.incrementAndGet()
            throw IOException(
                if (outcome == false) {
                    "Cola de canales SSH reiniciada durante la espera"
                } else {
                    "Timeout esperando canal SSH (${effectiveTimeout}ms, ${activeAtomic.get()}/${limitAtomic.get()} activos)"
                }
            )
        } catch (t: Throwable) {
            if (outcome != true) {
                val toWake = mutableListOf<CompletableDeferred<Boolean>>()
                synchronized(stateLock) {
                    currentWaiter.cancelled = true
                    waitQueue.remove(currentWaiter)
                    if (currentWaiter.granted) {
                        releasePermitLocked(toWake)
                    }
                    pendingAtomic.set(waitQueue.size)
                }
                toWake.forEach { it.complete(true) }
            }
            throw t
        }
    }

    fun release() {
        val toWake = mutableListOf<CompletableDeferred<Boolean>>()
        synchronized(stateLock) {
            releasePermitLocked(toWake)
        }
        toWake.forEach { it.complete(true) }
    }

    private fun releasePermitLocked(toWake: MutableList<CompletableDeferred<Boolean>>) {
        while (waitQueue.isNotEmpty()) {
            val next = waitQueue.removeFirst()
            if (!next.cancelled) {
                next.granted = true
                toWake.add(next.deferred)
                pendingAtomic.set(waitQueue.size)
                return
            }
        }
        if (activeCount > 0) {
            activeCount--
        }
        activeAtomic.set(activeCount)
        pendingAtomic.set(waitQueue.size)
    }

    fun reset() {
        val toCancel = mutableListOf<CompletableDeferred<Boolean>>()
        synchronized(stateLock) {
            while (waitQueue.isNotEmpty()) {
                val next = waitQueue.removeFirst()
                next.cancelled = true
                toCancel.add(next.deferred)
            }
            activeCount = 0
            activeAtomic.set(0)
            pendingAtomic.set(0)
        }
        toCancel.forEach { it.complete(false) }
    }
}

class SshAuthenticationExpiredException(
    message: String = SshTunnelEngine.SERVER_EXPIRED_MESSAGE,
    cause: Throwable? = null
) : IOException(message, cause)

class SshTunnelEngine(
    private val hostKeyStore: SshHostKeyStore,
    private val clockMs: () -> Long = { MonotonicClock.elapsedRealtimeMs() }
) : TunnelEngine {
    override val engineFamily: EngineFamily = EngineFamily.SSH
    override val engineName: String = "JSch SSH2 Engine (Direct & Jump Host)"
    override val supportsLocalSocks5Upstream: Boolean = true

    private val _status = MutableStateFlow(EngineStatus.IDLE)
    override val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transportDeadFired = AtomicBoolean(false)
    private var watchdogJob: Job? = null

    @Volatile
    var currentSessionEpoch: Long = 0L

    @Volatile
    var lastSshControlActivityMs: Long = 0L
        private set

    var onTransportDead: ((cause: TransportDropCause, sessionEpoch: Long) -> Unit)? = null

    fun notifyTransportDead(cause: TransportDropCause) {
        if (transportDeadFired.compareAndSet(false, true)) {
            _status.value = EngineStatus.ERROR
            AppLogger.warn(TAG, "SSH_TRANSPORT_DEAD cause=$cause epoch=$currentSessionEpoch")
            val cb = onTransportDead
            cb?.invoke(cause, currentSessionEpoch)
        }
    }

    internal fun classifyFailureCause(t: Throwable?, primaryDisconnected: Boolean, jumpDisconnected: Boolean): TransportDropCause {
        val msg = t?.message?.lowercase().orEmpty()
        return when {
            jumpDisconnected -> TransportDropCause.JUMP_SESSION_CLOSED
            primaryDisconnected -> when {
                t is java.io.EOFException || msg.contains("eof") -> TransportDropCause.EXPLICIT_EOF
                t is java.net.SocketTimeoutException || msg.contains("timeout") -> TransportDropCause.KEEPALIVE_TIMEOUT
                msg.contains("reset") -> TransportDropCause.CONNECTION_RESET
                else -> TransportDropCause.PRIMARY_SESSION_CLOSED
            }
            t is java.io.EOFException || msg.contains("eof") -> TransportDropCause.EXPLICIT_EOF
            t is java.net.SocketTimeoutException || msg.contains("keepalive") -> TransportDropCause.KEEPALIVE_TIMEOUT
            msg.contains("reset") -> TransportDropCause.CONNECTION_RESET
            t is java.net.SocketException -> TransportDropCause.SOCKET_EXCEPTION
            t is IOException -> TransportDropCause.IO_EXCEPTION
            else -> TransportDropCause.UNKNOWN
        }
    }

    private fun startTransportWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = engineScope.launch {
            while (isActive && _status.value == EngineStatus.RUNNING) {
                delay(WATCHDOG_CHECK_INTERVAL_MS)
                val primary = primarySession
                val jump = jumpSession
                if (jump != null && !jump.isConnected) {
                    AppLogger.warn(TAG, "Watchdog SSH detectó jumpSession desconectada en caliente (< 500 ms)")
                    notifyTransportDead(TransportDropCause.JUMP_SESSION_CLOSED)
                    break
                }
                if (primary != null && !primary.isConnected) {
                    AppLogger.warn(TAG, "Watchdog SSH detectó primarySession desconectada en caliente (< 500 ms)")
                    notifyTransportDead(TransportDropCause.PRIMARY_SESSION_CLOSED)
                    break
                }
            }
        }
    }

    private var context: EngineContext? = null
    private var activeProfile: TunnelProfile? = null
    private var jumpSession: Session? = null
    private var primarySession: Session? = null
    private var localSocksServer: LocalSocks5Server? = null
    private var forwardedLocalPort: Int = -1

    @Volatile
    private var tuningConfig: EngineTuningConfig = EngineTuningConfig()

    private val channelLimiter = DynamicChannelLimiter(tuningConfig.clampedConcurrency)
    private val controlLimiter = DynamicChannelLimiter(
        initialLimit = MAX_CONTROL_CHANNELS,
        minLimit = 1,
        maxLimitBound = MAX_CONTROL_CHANNELS
    )
    private val openingChannels = AtomicInteger(0)
    private val establishedChannels = AtomicInteger(0)

    @Volatile
    private var channelTelemetryListener: ((
        activeChannels: Int,
        pendingQueue: Int,
        acquireWaitMs: Long?,
        channelTimeout: Boolean,
        sshError: Boolean
    ) -> Unit)? = null

    @Volatile
    private var lastServerBanner: String? = null

    internal fun setChannelTelemetryListener(
        listener: ((
            activeChannels: Int,
            pendingQueue: Int,
            acquireWaitMs: Long?,
            channelTimeout: Boolean,
            sshError: Boolean
        ) -> Unit)?
    ) {
        channelTelemetryListener = listener
    }

    private fun reportChannelTelemetry(
        acquireWaitMs: Long? = null,
        channelTimeout: Boolean = false,
        sshError: Boolean = false
    ) {
        channelTelemetryListener?.invoke(
            channelLimiter.getActiveCount(),
            channelLimiter.getPendingQueueCount(),
            acquireWaitMs,
            channelTimeout,
            sshError
        )
    }

    override suspend fun validateConfiguration(
        profile: TunnelProfile,
        secrets: ProfileSecrets
    ): Result<Unit> {
        if (profile.host.isBlank()) {
            return Result.failure(IllegalArgumentException("El servidor SSH no puede estar vacío."))
        }
        if (profile.port !in 1..65535) {
            return Result.failure(IllegalArgumentException("Puerto SSH inválido."))
        }
        if (profile.username.isBlank()) {
            return Result.failure(IllegalArgumentException("El usuario SSH es obligatorio."))
        }
        if (profile.authMethod == SshAuthMethod.PRIVATE_KEY && secrets.privateKeyPem.isBlank()) {
            return Result.failure(IllegalArgumentException("Se seleccionó clave privada, pero no hay clave configurada."))
        }
        if (profile.protocol == TunnelProtocol.SSH_JUMP || profile.jumpHostEnabled) {
            if (profile.jumpHost.isBlank() || profile.jumpUsername.isBlank()) {
                return Result.failure(IllegalArgumentException("Completa host y usuario del Jump Host SSH."))
            }
            if (profile.jumpPort !in 1..65535) {
                return Result.failure(IllegalArgumentException("Puerto del Jump Host inválido."))
            }
        }
        return Result.success(Unit)
    }

    override suspend fun initialize(context: EngineContext) {
        this.context = context
        updateTuning(context.tuningConfig)
        _status.value = EngineStatus.INITIALIZED
    }

    override fun updateTuning(config: EngineTuningConfig) {
        tuningConfig = config
        channelLimiter.setLimit(config.clampedConcurrency)
        runCatching { primarySession?.serverAliveInterval = config.sshKeepAliveMs }
        runCatching { jumpSession?.serverAliveInterval = config.sshKeepAliveMs }
        localSocksServer?.updateTuning(config)
    }

    override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets): Result<Unit> =
        withContext(Dispatchers.IO) {
            val validation = validateConfiguration(profile, secrets)
            if (validation.isFailure) return@withContext validation

            val ctx = context ?: return@withContext Result.failure(IllegalStateException("EngineContext ausente."))
            val timeoutMs = ctx.connectionTimeoutMs.coerceIn(1_000, 999_000)
            val tuning = tuningConfig
            _status.value = EngineStatus.STARTING

            return@withContext try {
                stopInternal()
                channelLimiter.setLimit(tuning.clampedConcurrency)
                val primaryFpRef = AtomicReference<String?>(null)
                val jsch = JSch()
                jsch.hostKeyRepository = createVerifiedHostKeyRepository(ctx, primaryFpRef)

                val useJump = profile.jumpHostEnabled || profile.protocol == TunnelProtocol.SSH_JUMP
                if (useJump) {
                    val jumpFpRef = AtomicReference<String?>(null)
                    val jumpJsch = JSch()
                    jumpJsch.hostKeyRepository = createVerifiedHostKeyRepository(ctx, jumpFpRef)
                    if (profile.jumpAuthMethod == SshAuthMethod.PRIVATE_KEY && secrets.jumpPrivateKeyPem.isNotBlank()) {
                        jumpJsch.addIdentity(
                            "jump-key",
                            secrets.jumpPrivateKeyPem.toByteArray(StandardCharsets.UTF_8),
                            null,
                            secrets.keyPassphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                        )
                    }
                    val jSession = jumpJsch.getSession(profile.jumpUsername, profile.jumpHost, profile.jumpPort)
                    jSession.setSocketFactory(
                        ProtectedSocketFactory(
                            protectSocket = ctx.protectSocket,
                            profile = profile,
                            secrets = secrets,
                            applyPayload = false,
                            timeoutMs = timeoutMs,
                            tcpNoDelayProvider = { tuningConfig.tcpNoDelay }
                        )
                    )
                    if (profile.jumpAuthMethod == SshAuthMethod.PASSWORD) {
                        jSession.setPassword(secrets.jumpPassword.toByteArray(StandardCharsets.UTF_8))
                    }
                    configureSession(jSession, profile.serverMessageMode, profile.jumpHost, profile.jumpPort, tuning)
                    AppLogger.info(TAG, "Conectando Jump Host SSH ${profile.jumpHost}:${profile.jumpPort} (timeout=${timeoutMs} ms)...")
                    jSession.connect(timeoutMs)
                    jSession.serverAliveInterval = tuningConfig.sshKeepAliveMs
                    jSession.serverAliveCountMax = SSH_SERVER_ALIVE_COUNT_MAX
                    jumpSession = jSession
                    forwardedLocalPort = jSession.setPortForwardingL("127.0.0.1", 0, profile.host, profile.port)
                    AppLogger.info(TAG, "Túnel Jump Host activo en loopback:$forwardedLocalPort")
                }

                if (profile.authMethod == SshAuthMethod.PRIVATE_KEY && secrets.privateKeyPem.isNotBlank()) {
                    jsch.addIdentity(
                        "primary-key",
                        secrets.privateKeyPem.toByteArray(StandardCharsets.UTF_8),
                        null,
                        secrets.keyPassphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                    )
                }

                val targetHost = if (useJump) "127.0.0.1" else profile.host
                val targetPort = if (useJump) forwardedLocalPort else profile.port
                val session = jsch.getSession(profile.username, targetHost, targetPort)
                if (!useJump) {
                    session.setSocketFactory(
                        ProtectedSocketFactory(
                            protectSocket = ctx.protectSocket,
                            profile = profile,
                            secrets = secrets,
                            applyPayload = profile.rawHttpPayload.isNotEmpty() || profile.tlsEnabled,
                            timeoutMs = timeoutMs,
                            tcpNoDelayProvider = { tuningConfig.tcpNoDelay }
                        )
                    )
                } else {
                    session.setSocketFactory(TcpNoDelaySocketFactory(timeoutMs) { tuningConfig.tcpNoDelay })
                }
                if (profile.authMethod == SshAuthMethod.PASSWORD) {
                    session.setPassword(secrets.password.toByteArray(StandardCharsets.UTF_8))
                }
                session.hostKeyAlias = "${profile.host}:${profile.port}"
                configureSession(session, profile.serverMessageMode, profile.host, profile.port, tuning)

                AppLogger.info(TAG, "Iniciando sesión SSH")
                AppLogger.info(TAG, "Autenticando sesión SSH contra ${profile.host}:${profile.port} (timeout=${timeoutMs} ms)...")
                session.connect(timeoutMs)
                logNegotiatedSshParameters(jsch, session, primaryFpRef.get())
                session.serverAliveInterval = tuningConfig.sshKeepAliveMs
                session.serverAliveCountMax = SSH_SERVER_ALIVE_COUNT_MAX
                primarySession = session
                activeProfile = profile

                val socksServer = LocalSocks5Server(
                    openTunnel = { dstHost, dstPort -> openTcpTunnel(dstHost, dstPort) },
                    initialTuning = tuningConfig
                )
                val socksPort = socksServer.start()
                localSocksServer = socksServer

                _status.value = EngineStatus.RUNNING
                transportDeadFired.set(false)
                lastSshControlActivityMs = clockMs()
                startTransportWatchdog()
                AppLogger.info(
                    TAG,
                    "Sesión SSH establecida (win=${tuningConfig.sshWindowKb}KB, buf=${tuningConfig.transferBufferKb}KB, concurrencia=${tuningConfig.clampedConcurrency}, keepAlive=${tuningConfig.sshKeepAliveSeconds}s)."
                )
                AppLogger.info(TAG, "SSH Port Forwarding (direct-tcpip / SOCKS5 127.0.0.1:$socksPort) listo")
                AppLogger.info(TAG, "CONECTADO")
                Result.success(Unit)
            } catch (err: Throwable) {
                if (err is kotlinx.coroutines.CancellationException) throw err
                stopInternal()
                _status.value = EngineStatus.ERROR
                if (isAuthenticationFailure(err)) {
                    AppLogger.error(TAG, SERVER_EXPIRED_MESSAGE)
                    Result.failure(SshAuthenticationExpiredException(cause = err))
                } else {
                    AppLogger.error(TAG, "Error estableciendo túnel SSH", err)
                    Result.failure(err)
                }
            }
        }

    override suspend fun stop() {
        _status.value = EngineStatus.STOPPING
        withContext(Dispatchers.IO) {
            stopInternal()
        }
        _status.value = EngineStatus.IDLE
    }

    private fun stopInternal() {
        watchdogJob?.cancel()
        watchdogJob = null
        runCatching { localSocksServer?.close() }
        localSocksServer = null
        activeProfile = null
        lastServerBanner = null
        runCatching { primarySession?.disconnect() }
        primarySession = null
        runCatching {
            if (forwardedLocalPort > 0) {
                jumpSession?.delPortForwardingL("127.0.0.1", forwardedLocalPort)
            }
        }
        forwardedLocalPort = -1
        runCatching { jumpSession?.disconnect() }
        jumpSession = null
        channelLimiter.reset()
        controlLimiter.reset()
        openingChannels.set(0)
        establishedChannels.set(0)
    }

    override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream =
        openDirectTcpIpInternal(
            targetHost = targetHost,
            targetPort = targetPort,
            limiter = channelLimiter,
            isControl = false
        )

    /**
     * Opens a dedicated control/DNS direct-tcpip channel decoupled from the data-plane pool
     * so DNS resolution and control probes remain responsive even under heavy browsing concurrency.
     */
    suspend fun openControlTcpTunnel(
        targetHost: String,
        targetPort: Int,
        timeoutOverrideMs: Int? = null
    ): TunnelStream =
        openDirectTcpIpInternal(
            targetHost = targetHost,
            targetPort = targetPort,
            limiter = controlLimiter,
            isControl = true,
            timeoutOverrideMs = timeoutOverrideMs
        )

    private suspend fun openDirectTcpIpInternal(
        targetHost: String,
        targetPort: Int,
        limiter: DynamicChannelLimiter,
        isControl: Boolean,
        timeoutOverrideMs: Int? = null
    ): TunnelStream = withContext(Dispatchers.IO) {
        val jump = jumpSession
        if (jump != null && !jump.isConnected) {
            notifyTransportDead(TransportDropCause.JUMP_SESSION_CLOSED)
            throw IOException("Jump Host SSH desconectado.")
        }
        val session = primarySession ?: throw IOException("Sesión SSH no conectada.")
        if (!session.isConnected) {
            notifyTransportDead(TransportDropCause.PRIMARY_SESSION_CLOSED)
            throw IOException("Sesión SSH desconectada.")
        }
        if (isControl) {
            lastSshControlActivityMs = clockMs()
        }

        val baseTimeout = timeoutOverrideMs ?: (context?.connectionTimeoutMs ?: CONNECT_TIMEOUT_MS)
        val timeoutMs = baseTimeout.coerceIn(1_000, 999_000)
        val tuning = tuningConfig

        val waitMs = try {
            limiter.acquireSuspend(timeoutMs.toLong())
        } catch (ioe: IOException) {
            if (!isControl) {
                AppLogger.warnRateLimited(
                    TAG,
                    "ssh_channel_timeout",
                    "SSH_CHANNEL_TIMEOUT (${limiter.getActiveCount()}/${limiter.getLimit()} activos, cola=${limiter.getPendingQueueCount()})"
                )
                reportChannelTelemetry(acquireWaitMs = timeoutMs.toLong(), channelTimeout = true)
            }
            throw ioe
        }

        if (!isControl && waitMs >= 50L) {
            AppLogger.warnRateLimited(
                TAG,
                "ssh_channel_queue_wait",
                "SSH_CHANNEL_QUEUE_WAIT wait=${waitMs}ms activos=${limiter.getActiveCount()}/${limiter.getLimit()} cola=${limiter.getPendingQueueCount()}"
            )
        }
        AppLogger.debug(
            TAG,
            "SSH_CHANNEL_ACQUIRED kind=${if (isControl) "control" else "data"} activos=${limiter.getActiveCount()}/${limiter.getLimit()} wait=${waitMs}ms"
        )

        val released = AtomicBoolean(false)
        val isEstablished = AtomicBoolean(false)
        var countingAsOpening = false

        fun releasePermitOnce() {
            if (released.compareAndSet(false, true)) {
                if (countingAsOpening) {
                    countingAsOpening = false
                    openingChannels.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
                if (isEstablished.compareAndSet(true, false)) {
                    establishedChannels.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
                limiter.release()
                AppLogger.debug(
                    TAG,
                    "SSH_CHANNEL_RELEASED kind=${if (isControl) "control" else "data"} activos=${limiter.getActiveCount()}/${limiter.getLimit()}"
                )
                if (!isControl) {
                    reportChannelTelemetry()
                }
            }
        }

        var channel: ChannelDirectTCPIP? = null
        try {
            val activeSession = primarySession ?: throw IOException("Sesión SSH cerrada.")
            if (!activeSession.isConnected) {
                notifyTransportDead(TransportDropCause.EXPLICIT_EOF)
                throw IOException("Sesión SSH desconectada.")
            }

            openingChannels.incrementAndGet()
            countingAsOpening = true
            val ch = activeSession.openChannel("direct-tcpip") as ChannelDirectTCPIP
            channel = ch
            ch.setHost(targetHost)
            ch.setPort(targetPort)
            ch.setOrgIPAddress("127.0.0.1")
            ch.setOrgPort(0)
            val windowBytes = if (isControl) minOf(tuning.sshWindowBytes, 131_072) else tuning.sshWindowBytes
            configureChannelWindow(ch, windowBytes)
            val input = ch.inputStream
            val output = ch.outputStream
            ch.connect(timeoutMs)

            countingAsOpening = false
            openingChannels.updateAndGet { (it - 1).coerceAtLeast(0) }
            establishedChannels.incrementAndGet()
            isEstablished.set(true)
            if (!isControl) {
                reportChannelTelemetry(acquireWaitMs = waitMs)
            }

            object : TunnelStream {
                override val inputStream: InputStream = input
                override val outputStream: OutputStream = output
                override fun halfCloseOutput() {
                    runCatching { output.close() }
                }
                override fun close() {
                    runCatching { ch.disconnect() }
                    releasePermitOnce()
                }
            }
        } catch (t: Throwable) {
            runCatching { channel?.disconnect() }
            releasePermitOnce()
            val sess = primarySession
            val jump = jumpSession
            val jumpDead = jump != null && !jump.isConnected
            val primaryDead = sess == null || !sess.isConnected
            if (jumpDead || primaryDead) {
                notifyTransportDead(classifyFailureCause(t, primaryDead, jumpDead))
            }
            if (!isControl && t !is kotlinx.coroutines.CancellationException) {
                reportChannelTelemetry(sshError = true)
            }
            throw t
        }
    }

    suspend fun openUdpRelayWithResult(
        generationId: Long,
        onDisconnected: ((reason: String, generationId: Long) -> Unit)? = null
    ): UdpgwProbeResult = withContext(Dispatchers.IO) {
        val jump = jumpSession
        if (jump != null && !jump.isConnected) {
            notifyTransportDead(TransportDropCause.JUMP_SESSION_CLOSED)
            return@withContext UdpgwProbeResult.TransportDead(
                TransportDropCause.JUMP_SESSION_CLOSED,
                "Jump Host SSH desconectado"
            )
        }
        val session = primarySession ?: return@withContext UdpgwProbeResult.TransportDead(
            TransportDropCause.PRIMARY_SESSION_CLOSED,
            "Sesión SSH no conectada"
        )
        if (!session.isConnected) {
            notifyTransportDead(TransportDropCause.PRIMARY_SESSION_CLOSED)
            return@withContext UdpgwProbeResult.TransportDead(
                TransportDropCause.PRIMARY_SESSION_CLOSED,
                "Sesión SSH desconectada"
            )
        }
        lastSshControlActivityMs = clockMs()
        val udpgwPort = activeProfile?.udpgwPort ?: 7300
        if (udpgwPort !in 1..65535) {
            return@withContext UdpgwProbeResult.ServerRefused("Puerto UDPGW fuera de rango: $udpgwPort")
        }

        // Open direct-tcpip channel using controlLimiter with short timeout (3_000 ms) without reporting sshError to tuner
        val streamResult = runCatching {
            openDirectTcpIpInternal(
                targetHost = "127.0.0.1",
                targetPort = udpgwPort,
                limiter = controlLimiter,
                isControl = true,
                timeoutOverrideMs = UDPGW_PROBE_TIMEOUT_MS
            )
        }

        val rawStream = streamResult.getOrElse { err ->
            val msg = err.message.orEmpty()
            val isSessionDead = !session.isConnected ||
                msg.contains("Sesión SSH desconectada", ignoreCase = true) ||
                msg.contains("Sesión SSH cerrada", ignoreCase = true)
            if (isSessionDead) {
                notifyTransportDead(TransportDropCause.SOCKET_EXCEPTION)
                return@withContext UdpgwProbeResult.TransportDead(
                    TransportDropCause.SOCKET_EXCEPTION,
                    "Sesión SSH caída al conectar UDPGW: $msg"
                )
            }
            val isRefused = msg.contains("SSH_OPEN_CONNECT_FAILED", ignoreCase = true) ||
                msg.contains("Connection refused", ignoreCase = true) ||
                msg.contains("open failed", ignoreCase = true)
            if (isRefused) {
                return@withContext UdpgwProbeResult.ServerRefused("Demonio UDPGW no responde en 127.0.0.1:$udpgwPort ($msg)")
            }
            if (err is java.net.SocketTimeoutException || msg.contains("Timeout", ignoreCase = true) || err is kotlinx.coroutines.CancellationException) {
                return@withContext UdpgwProbeResult.Timeout("Timeout conectando canal UDPGW ($msg)")
            }
            return@withContext UdpgwProbeResult.Error("Error abriendo UDPGW: $msg")
        }

        val client = BadVpnUdpgwClient(
            generationId = generationId,
            openChannel = {
                openDirectTcpIpInternal(
                    targetHost = "127.0.0.1",
                    targetPort = udpgwPort,
                    limiter = controlLimiter,
                    isControl = true,
                    timeoutOverrideMs = UDPGW_PROBE_TIMEOUT_MS
                )
            },
            onDisconnected = onDisconnected
        )

        if (client.connectInitial(rawStream)) {
            AppLogger.info(TAG, "UDPGW conectado al puerto remoto $udpgwPort (gen=$generationId)")
            UdpgwProbeResult.Success(client)
        } else {
            client.close()
            UdpgwProbeResult.Error("Fallo inicializando BadVpnUdpgwClient en 127.0.0.1:$udpgwPort")
        }
    }

    override suspend fun openUdpRelay(): UdpRelaySession? {
        val result = openUdpRelayWithResult(currentSessionEpoch)
        return (result as? UdpgwProbeResult.Success)?.relay
    }

    override fun getLocalSocks5Upstream(): LocalSocks5UpstreamEndpoint? =
        localSocksServer?.localPort?.takeIf { it in 1..65535 }?.let { port ->
            LocalSocks5UpstreamEndpoint(host = "127.0.0.1", port = port)
        }

    internal fun getLocalSocksServer(): LocalSocks5Server? = localSocksServer

    override fun getServerBanner(): String? = lastServerBanner

    internal fun activeChannelCount(): Int = channelLimiter.getActiveCount()

    internal fun currentConcurrencyLimit(): Int = channelLimiter.getLimit()

    internal fun pendingChannelQueueCount(): Int = channelLimiter.getPendingQueueCount()

    internal fun activeControlChannelCount(): Int = controlLimiter.getActiveCount()

    internal fun openingChannelCount(): Int = openingChannels.get()

    internal fun establishedChannelCount(): Int = establishedChannels.get()

    private fun configureChannelWindow(channel: Channel, windowBytes: Int) {
        val clampedWindow = windowBytes.coerceIn(65_536, 1_048_576)
        runCatching {
            val setLwSize = Channel::class.java.getDeclaredMethod("setLocalWindowSize", Int::class.javaPrimitiveType)
            setLwSize.isAccessible = true
            setLwSize.invoke(channel, clampedWindow)
        }
        runCatching {
            val lwMaxField = Channel::class.java.getDeclaredField("lwsize_max")
            lwMaxField.isAccessible = true
            lwMaxField.setInt(channel, clampedWindow)
        }
        runCatching {
            val setPktSize = Channel::class.java.getDeclaredMethod("setLocalPacketSize", Int::class.javaPrimitiveType)
            setPktSize.isAccessible = true
            setPktSize.invoke(channel, SSH_LOCAL_PACKET_BYTES)
        }
    }

    private fun configureSession(
        session: Session,
        messageMode: ServerMessageMode,
        realHost: String,
        realPort: Int,
        tuning: EngineTuningConfig
    ) {
        val config = Properties()
        config["StrictHostKeyChecking"] = "yes"
        config["PreferredAuthentications"] = "publickey,password,keyboard-interactive"
        val compValue = if (tuning.sshCompression) "zlib@openssh.com,zlib,none" else "none"
        config["compression.s2c"] = compValue
        config["compression.c2s"] = compValue
        session.setConfig(config)
        session.serverAliveInterval = tuning.sshKeepAliveMs
        session.serverAliveCountMax = SSH_SERVER_ALIVE_COUNT_MAX
        session.userInfo = object : UserInfo {
            override fun getPassphrase(): String? = null
            override fun getPassword(): String? = null
            override fun promptPassword(message: String?): Boolean = false
            override fun promptPassphrase(message: String?): Boolean = false
            override fun promptYesNo(message: String?): Boolean = false
            override fun showMessage(message: String?) {
                if (!message.isNullOrBlank()) {
                    when (messageMode) {
                        ServerMessageMode.ORIGINAL -> {
                            lastServerBanner = message.trim()
                            AppLogger.info(TAG, "SSH Banner ($realHost:$realPort): $message")
                        }
                        ServerMessageMode.HIDDEN,
                        ServerMessageMode.CUSTOM_HTML -> {
                            // Suppressed: console hides or replaces banner with custom HTML/CSS
                        }
                    }
                }
            }
        }
    }

    private fun logNegotiatedSshParameters(
        jsch: JSch,
        session: Session,
        verifiedFingerprint: String?
    ) {
        val fingerprint = verifiedFingerprint?.takeIf { it.isNotBlank() }
            ?: runCatching {
                session.hostKey?.let { hk ->
                    runCatching {
                        val decoded = android.util.Base64.decode(hk.key, android.util.Base64.DEFAULT)
                        hostKeyStore.computeSha256Fingerprint(decoded)
                    }.getOrNull() ?: hk.getFingerPrint(jsch)
                }
            }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

        if (fingerprint != null) {
            AppLogger.info(TAG, "Finger Print: $fingerprint")
        }

        val kex = runCatching { session.kexAlgorithm }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (kex != null) {
            AppLogger.info(TAG, "Key exchange algorithm: $kex")
        }

        val cipher = runCatching {
            session.cipherAlgorithmC2S?.trim()?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
                ?: session.cipherAlgorithmS2C?.trim()?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
        }.getOrNull()

        val mac = runCatching {
            session.macAlgorithmC2S?.trim()?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
                ?: session.macAlgorithmS2C?.trim()?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
        }.getOrNull()

        val usingAlgo = listOfNotNull(cipher, mac).joinToString(" ").trim()
        if (usingAlgo.isNotEmpty()) {
            AppLogger.info(TAG, "Using algorithm: $usingAlgo")
        }
    }

    private fun createVerifiedHostKeyRepository(
        ctx: EngineContext,
        verifiedFingerprintRef: AtomicReference<String?>? = null
    ): HostKeyRepository {
        return object : HostKeyRepository {
            override fun check(host: String?, key: ByteArray?): Int {
                if (host == null || key == null) return HostKeyRepository.NOT_INCLUDED
                val (parsedHost, parsedPort) = parseHostPortAlias(host)
                val hk = HostKey(host, key)
                return when (val result = hostKeyStore.verify(parsedHost, parsedPort, hk.type, key)) {
                    is HostKeyVerificationResult.Trusted -> {
                        verifiedFingerprintRef?.set(hostKeyStore.computeSha256Fingerprint(key))
                        HostKeyRepository.OK
                    }
                    is HostKeyVerificationResult.UnknownHost -> {
                        val approved = runBlocking {
                            ctx.onSshHostKeyChallenge(
                                SshHostKeyChallenge(
                                    host = parsedHost,
                                    port = parsedPort,
                                    keyType = hk.type,
                                    sha256Fingerprint = result.sha256Fingerprint,
                                    isMismatchWarning = false
                                )
                            )
                        }
                        if (approved) {
                            hostKeyStore.trustHostKey(parsedHost, parsedPort, hk.type, result.sha256Fingerprint)
                            verifiedFingerprintRef?.set(result.sha256Fingerprint)
                            HostKeyRepository.OK
                        } else {
                            HostKeyRepository.NOT_INCLUDED
                        }
                    }
                    is HostKeyVerificationResult.HostKeyMismatch -> {
                        val approved = runBlocking {
                            ctx.onSshHostKeyChallenge(
                                SshHostKeyChallenge(
                                    host = parsedHost,
                                    port = parsedPort,
                                    keyType = hk.type,
                                    sha256Fingerprint = result.actualFingerprint,
                                    isMismatchWarning = true,
                                    previousFingerprint = result.expectedFingerprint
                                )
                            )
                        }
                        if (approved) {
                            hostKeyStore.trustHostKey(parsedHost, parsedPort, hk.type, result.actualFingerprint)
                            verifiedFingerprintRef?.set(result.actualFingerprint)
                            HostKeyRepository.OK
                        } else {
                            HostKeyRepository.CHANGED
                        }
                    }
                }
            }

            override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
            override fun remove(host: String?, type: String?) = Unit
            override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
            override fun getKnownHostsRepositoryID(): String = "AioSshHostKeyStore"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        }
    }

    private fun parseHostPortAlias(alias: String): Pair<String, Int> {
        val clean = alias.removePrefix("[").substringBefore("]")
        val idx = clean.lastIndexOf(':')
        return if (idx > 0) {
            val h = clean.substring(0, idx)
            val p = clean.substring(idx + 1).toIntOrNull() ?: 22
            h to p
        } else clean to 22
    }

    private class ProtectedSocketFactory(
        private val protectSocket: (Socket) -> Boolean,
        private val profile: TunnelProfile,
        private val secrets: ProfileSecrets,
        private val applyPayload: Boolean,
        private val timeoutMs: Int,
        private val tcpNoDelayProvider: () -> Boolean
    ) : SocketFactory {
        private val bufferedInputs = IdentityHashMap<Socket, InputStream>()

        override fun createSocket(host: String?, port: Int): Socket {
            val targetHost = host ?: profile.host
            val useNoDelay = tcpNoDelayProvider()
            if (!applyPayload) {
                val socket = Socket()
                runCatching { socket.reuseAddress = true }
                socket.tcpNoDelay = useNoDelay
                socket.keepAlive = true
                runCatching { socket.receiveBufferSize = SOCKET_BUFFER_BYTES }
                runCatching { socket.sendBufferSize = SOCKET_BUFFER_BYTES }
                if (!protectSocket(socket)) {
                    socket.close()
                    throw IOException("VpnService.protect() rechazó socket SSH.")
                }
                socket.connect(InetSocketAddress(targetHost, port), timeoutMs)
                return socket
            }

            val socket = RawTcpPayloadExecutor.connectRawSocket(
                host = targetHost,
                port = port,
                useTls = profile.tlsEnabled,
                sniHost = profile.tlsServerName.ifBlank { profile.host.trim() },
                verifyTlsCertificate = profile.verifyTlsCertificate,
                connectTimeoutMs = timeoutMs,
                readTimeoutMs = timeoutMs,
                protectSocket = protectSocket
            )
            runCatching { socket.tcpNoDelay = useNoDelay }
            try {
                if (profile.rawHttpPayload.isNotEmpty()) {
                    val bufferedIn = BufferedInputStream(socket.getInputStream(), HANDSHAKE_BUFFER_BYTES)
                    val statusLine = RawTcpPayloadExecutor.executeRawPayloadHandshake(
                        socket = socket,
                        bufferedIn = bufferedIn,
                        profile = profile,
                        secrets = secrets,
                        targetHost = targetHost,
                        targetPort = port,
                        baseReadTimeoutMs = timeoutMs
                    )
                    AppLogger.info(TAG, "Payload SSH/WS aceptado: $statusLine")
                    synchronized(bufferedInputs) {
                        bufferedInputs[socket] = bufferedIn
                    }
                }
                socket.soTimeout = 0
                return socket
            } catch (t: Throwable) {
                runCatching { socket.close() }
                throw t
            }
        }

        override fun getInputStream(socket: Socket): InputStream =
            synchronized(bufferedInputs) { bufferedInputs[socket] } ?: socket.getInputStream()

        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
    }

    private class TcpNoDelaySocketFactory(
        private val timeoutMs: Int,
        private val tcpNoDelayProvider: () -> Boolean
    ) : SocketFactory {
        override fun createSocket(host: String?, port: Int): Socket {
            val socket = Socket()
            runCatching { socket.reuseAddress = true }
            socket.tcpNoDelay = tcpNoDelayProvider()
            socket.keepAlive = true
            runCatching { socket.receiveBufferSize = SOCKET_BUFFER_BYTES }
            runCatching { socket.sendBufferSize = SOCKET_BUFFER_BYTES }
            socket.connect(InetSocketAddress(host ?: "127.0.0.1", port), timeoutMs)
            return socket
        }

        override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
    }

    override fun getStatistics(): TunnelStatistics =
        context?.statisticsManager?.stats?.value ?: TunnelStatistics()

    override fun release() {
        watchdogJob?.cancel()
        watchdogJob = null
        engineScope.cancel()
        stopInternal()
        _status.value = EngineStatus.IDLE
    }

    /*
     * Comportamiento real de JSch 2.28.8 y gestión de keepalive:
     * 1. session.setServerAliveInterval(ms): En JSch 2.28.8, este método configura el SO_TIMEOUT
     *    del socket de transporte subyacente. Cuando el hilo lector Session.run() pasa ese tiempo
     *    sin recibir ningún byte de red, envía un paquete SSH keepalive global
     *    ("keepalive@jcraft.com" con want_reply = 1).
     * 2. Cualquier paquete SSH recibido (datos de canales, respuestas de control o keepalive) reinicia
     *    el contador de expiraciones a 0 en JSch; no existe correlación 1:1 por mensaje ni sensibilidad
     *    automática a tráfico saliente.
     * 3. Si transcurren serverAliveCountMax (3) intervalos consecutivos sin recibir respuesta del servidor,
     *    Session.run() cierra el socket y marca session.isConnected = false.
     * 4. Compromiso entre batería y rapidez ante blackholes:
     *    - Mantener serverAliveInterval en 10-20 s y serverAliveCountMax en 3 para evitar despertar
     *      excesivamente la radio móvil en reposo.
     *    - Distinción fundamental: Session.isConnected() es solo una bandera en memoria que indica
     *      que el socket local no se ha cerrado; no garantiza que la ruta de red siga viva (blackholes).
     *      Por ello, ante caídas silenciosas de red (blackhole), la expiración del timeout de keepalive
     *      disparará la desconexión del Session en JSch, y nuestro watchdog reactivo (< 500 ms tras el cierre)
     *      notificará onTransportDead(TransportDropCause.KEEPALIVE_TIMEOUT).
     */
    companion object {
        private const val TAG = "SshTunnelEngine"
        const val SERVER_EXPIRED_MESSAGE = ReconnectCoordinator.SERVER_EXPIRED_MESSAGE
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val UDPGW_PROBE_TIMEOUT_MS = 3_000
        private const val WATCHDOG_CHECK_INTERVAL_MS = 250L
        private const val MAX_CONTROL_CHANNELS = 4
        internal const val SSH_LOCAL_WINDOW_BYTES = 262_144
        internal const val SSH_LOCAL_PACKET_BYTES = 32_768
        internal const val SSH_SERVER_ALIVE_INTERVAL_MS = 15_000
        private const val SSH_SERVER_ALIVE_COUNT_MAX = 3
        private const val HANDSHAKE_BUFFER_BYTES = 16_384
        private const val SOCKET_BUFFER_BYTES = 262_144

        fun isAuthenticationFailure(throwable: Throwable?): Boolean {
            var current: Throwable? = throwable
            var depth = 0
            while (current != null && depth < 6) {
                if (current is SshAuthenticationExpiredException) return true
                if (ReconnectCoordinator.isAuthenticationFailureMessage(current.message)) return true
                current = current.cause
                depth++
            }
            return false
        }
    }
}
