package com.example.engines.ssh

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
import com.example.engines.adapter.TunnelBotCallbacks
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.IdentityHashMap
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Thread-safe, dynamically resizable concurrency limiter for simultaneous SSH direct-tcpip channels.
 * Supports reserving dedicated slots for priority DNS channels so web bursts never starve DNS.
 */
internal class DynamicChannelLimiter(
    initialLimit: Int = 24,
    private val reservedDnsSlots: Int = 0
) {
    private val lock = ReentrantLock()
    private val slotAvailable = lock.newCondition()
    private var maxPermits: Int = initialLimit.coerceIn(8, 64)
    private var activeCount: Int = 0

    fun setLimit(newLimit: Int) {
        lock.lock()
        try {
            maxPermits = newLimit.coerceIn(8, 64)
            slotAvailable.signalAll()
        } finally {
            lock.unlock()
        }
    }

    fun getLimit(): Int {
        lock.lock()
        return try {
            maxPermits
        } finally {
            lock.unlock()
        }
    }

    fun getActiveCount(): Int {
        lock.lock()
        return try {
            activeCount
        } finally {
            lock.unlock()
        }
    }

    fun acquire(timeoutMs: Long) = acquire(timeoutMs, isDnsPriority = false)

    fun acquire(timeoutMs: Long, isDnsPriority: Boolean) {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1_000L))
        lock.lock()
        try {
            while (true) {
                val effectiveLimit = if (isDnsPriority || reservedDnsSlots <= 0) {
                    maxPermits
                } else {
                    (maxPermits - reservedDnsSlots).coerceAtLeast(1)
                }
                if (activeCount < effectiveLimit) break
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    throw IOException("Cola de canales SSH saturada ($activeCount/$effectiveLimit activos)")
                }
                slotAvailable.awaitNanos(remainingNs)
            }
            activeCount++
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Espera de canal SSH interrumpida", ie)
        } finally {
            lock.unlock()
        }
    }

    fun release() {
        lock.lock()
        try {
            if (activeCount > 0) {
                activeCount--
            }
            slotAvailable.signalAll()
        } finally {
            lock.unlock()
        }
    }

    fun reset() {
        lock.lock()
        try {
            activeCount = 0
            slotAvailable.signalAll()
        } finally {
            lock.unlock()
        }
    }
}

class SshTunnelEngine(
    private val hostKeyStore: SshHostKeyStore
) : TunnelEngine {
    override val engineFamily: EngineFamily = EngineFamily.SSH
    override val engineName: String = "JSch SSH2 Engine (Direct & Jump Host)"

    private val _status = MutableStateFlow(EngineStatus.IDLE)
    override val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private class TrackedSshChannel(
        val id: Long,
        val channel: ChannelDirectTCPIP,
        val isDnsPriority: Boolean,
        @Volatile var lastActivityMs: Long,
        val releaseOnce: () -> Unit
    )

    private var context: EngineContext? = null
    private var activeProfile: TunnelProfile? = null
    private var jumpSession: Session? = null
    private var primarySession: Session? = null
    private var localSocksServer: LocalSocks5Server? = null
    private var forwardedLocalPort: Int = -1

    @Volatile
    private var tuningConfig: EngineTuningConfig = EngineTuningConfig()

    // Always reserve 2 exclusive channel slots for DnsManager / DNS Fast-Lane
    private val channelLimiter = DynamicChannelLimiter(
        initialLimit = tuningConfig.clampedConcurrency,
        reservedDnsSlots = RESERVED_DNS_SLOTS
    )
    private val channelIdSeed = AtomicLong(0L)
    private val trackedChannels = ConcurrentHashMap<Long, TrackedSshChannel>()

    @Volatile
    private var botCallbacks: TunnelBotCallbacks? = null

    @Volatile
    private var udpgwDisabledForSession: Boolean = false

    @Volatile
    private var lastServerBanner: String? = null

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

            return@withContext runCatching {
                stopInternal()
                channelLimiter.setLimit(tuning.clampedConcurrency)
                val jsch = JSch()
                jsch.hostKeyRepository = createVerifiedHostKeyRepository(ctx)

                val useJump = profile.jumpHostEnabled || profile.protocol == TunnelProtocol.SSH_JUMP
                if (useJump) {
                    val jumpJsch = JSch()
                    jumpJsch.hostKeyRepository = createVerifiedHostKeyRepository(ctx)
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
                            tcpNoDelayProvider = { tuningConfig.tcpNoDelay },
                            botCallbacksProvider = { botCallbacks }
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
                            tcpNoDelayProvider = { tuningConfig.tcpNoDelay },
                            botCallbacksProvider = { botCallbacks }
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

                AppLogger.info(TAG, "Autenticando sesión SSH contra ${profile.host}:${profile.port} (timeout=${timeoutMs} ms)...")
                session.connect(timeoutMs)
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
                AppLogger.info(
                    TAG,
                    "Sesión SSH establecida (win=${tuningConfig.sshWindowKb}KB, buf=${tuningConfig.transferBufferKb}KB, concurrencia=${tuningConfig.clampedConcurrency}, keepAlive=${tuningConfig.sshKeepAliveSeconds}s)."
                )
                AppLogger.info(TAG, "SSH Port Forwarding (direct-tcpip / SOCKS5 127.0.0.1:$socksPort) listo")
            }.onFailure { err ->
                stopInternal()
                _status.value = EngineStatus.ERROR
                AppLogger.error(TAG, "Error estableciendo túnel SSH", err)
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
        runCatching { localSocksServer?.close() }
        localSocksServer = null
        activeProfile = null
        lastServerBanner = null
        udpgwDisabledForSession = false
        trackedChannels.values.toList().forEach { tracked ->
            trackedChannels.remove(tracked.id)
            runCatching { tracked.channel.disconnect() }
            tracked.releaseOnce()
        }
        trackedChannels.clear()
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
    }

    override fun setBotCallbacks(callbacks: TunnelBotCallbacks?) {
        botCallbacks = callbacks
    }

    override fun isUdpgwAvailable(): Boolean = !udpgwDisabledForSession

    override fun activeChannelCountSnapshot(): Int = channelLimiter.getActiveCount()

    override fun maxChannelLimitSnapshot(): Int = channelLimiter.getLimit()

    override fun evictIdleChannels(minIdleMs: Long): Int {
        val now = System.currentTimeMillis()
        var evicted = 0
        for (entry in trackedChannels.values.toList()) {
            if (entry.isDnsPriority) continue
            if ((now - entry.lastActivityMs) >= minIdleMs) {
                if (trackedChannels.remove(entry.id, entry)) {
                    runCatching { entry.channel.disconnect() }
                    entry.releaseOnce()
                    evicted++
                }
            }
        }
        return evicted
    }

    override suspend fun sendKeepAliveNow(): Boolean = withContext(Dispatchers.IO) {
        val session = primarySession ?: return@withContext false
        if (!session.isConnected) return@withContext false
        runCatching {
            session.sendKeepAliveMsg()
            true
        }.getOrDefault(false)
    }

    override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream =
        openTcpTunnel(targetHost, targetPort, isDnsPriority = (targetPort == 53))

    override suspend fun openTcpTunnel(
        targetHost: String,
        targetPort: Int,
        isDnsPriority: Boolean
    ): TunnelStream =
        withContext(Dispatchers.IO) {
            val session = primarySession ?: throw IOException("Sesión SSH no conectada.")
            if (!session.isConnected) throw IOException("Sesión SSH desconectada.")

            val effectiveDnsPriority = isDnsPriority || targetPort == 53
            val timeoutMs = (context?.connectionTimeoutMs ?: CONNECT_TIMEOUT_MS).coerceIn(1_000, 999_000)
            val tuning = tuningConfig

            // Concurrency pool prevents Chrome fast-browsing channel floods from stalling SSH daemon
            try {
                runInterruptible(Dispatchers.IO) {
                    channelLimiter.acquire(timeoutMs.toLong(), isDnsPriority = effectiveDnsPriority)
                }
            } catch (satErr: IOException) {
                botCallbacks?.onChannelSaturation(
                    activeChannels = channelLimiter.getActiveCount(),
                    maxChannels = channelLimiter.getLimit(),
                    reason = satErr.message ?: "Cola de canales SSH saturada"
                )
                throw satErr
            }

            val released = AtomicBoolean(false)
            fun releasePermitOnce() {
                if (released.compareAndSet(false, true)) {
                    channelLimiter.release()
                }
            }

            var channel: ChannelDirectTCPIP? = null
            var trackedId: Long = -1L
            try {
                val activeSession = primarySession ?: throw IOException("Sesión SSH cerrada.")
                if (!activeSession.isConnected) throw IOException("Sesión SSH desconectada.")

                val ch = activeSession.openChannel("direct-tcpip") as ChannelDirectTCPIP
                channel = ch
                ch.setHost(targetHost)
                ch.setPort(targetPort)
                ch.setOrgIPAddress("127.0.0.1")
                ch.setOrgPort(0)
                configureChannelWindow(ch, tuning.sshWindowBytes)
                val rawInput = ch.inputStream
                val rawOutput = ch.outputStream
                ch.connect(timeoutMs)

                val id = channelIdSeed.incrementAndGet()
                val tracked = TrackedSshChannel(
                    id = id,
                    channel = ch,
                    isDnsPriority = effectiveDnsPriority,
                    lastActivityMs = System.currentTimeMillis(),
                    releaseOnce = ::releasePermitOnce
                )
                trackedId = id
                trackedChannels[id] = tracked

                val trackedInput = object : FilterInputStream(rawInput) {
                    override fun read(): Int {
                        val b = super.read()
                        if (b >= 0) tracked.lastActivityMs = System.currentTimeMillis()
                        return b
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) tracked.lastActivityMs = System.currentTimeMillis()
                        return n
                    }
                }
                val trackedOutput = object : FilterOutputStream(rawOutput) {
                    override fun write(b: Int) {
                        out.write(b)
                        tracked.lastActivityMs = System.currentTimeMillis()
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        out.write(b, off, len)
                        tracked.lastActivityMs = System.currentTimeMillis()
                    }

                    override fun flush() {
                        out.flush()
                    }
                }

                object : TunnelStream {
                    override val inputStream: InputStream = trackedInput
                    override val outputStream: OutputStream = trackedOutput
                    override fun halfCloseOutput() {
                        runCatching { trackedOutput.close() }
                    }
                    override fun close() {
                        trackedChannels.remove(id)
                        runCatching { ch.disconnect() }
                        releasePermitOnce()
                    }
                }
            } catch (t: Throwable) {
                if (trackedId > 0L) trackedChannels.remove(trackedId)
                runCatching { channel?.disconnect() }
                releasePermitOnce()
                val msg = t.message.orEmpty()
                if (isChannelRejectionError(msg)) {
                    botCallbacks?.onChannelSaturation(
                        activeChannels = channelLimiter.getActiveCount(),
                        maxChannels = channelLimiter.getLimit(),
                        reason = msg
                    )
                }
                throw t
            }
        }

    private fun isChannelRejectionError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("channel") ||
            lower.contains("administratively prohibited") ||
            lower.contains("open failed") ||
            lower.contains("max") ||
            lower.contains("saturada")
    }

    override suspend fun openUdpRelay(): UdpRelaySession? = withContext(Dispatchers.IO) {
        if (udpgwDisabledForSession) return@withContext null
        val session = primarySession ?: return@withContext null
        if (!session.isConnected) return@withContext null
        val udpgwPort = activeProfile?.udpgwPort ?: 7300
        if (udpgwPort !in 1..65535) return@withContext null

        val client = BadVpnUdpgwClient {
            openTcpTunnel("127.0.0.1", udpgwPort)
        }
        val connected = withTimeoutOrNull(UDPGW_PROBE_TIMEOUT_MS) {
            client.connectInitial()
        } == true
        if (connected) {
            AppLogger.info(TAG, "UDPGW conectado al puerto remoto $udpgwPort")
            client
        } else {
            udpgwDisabledForSession = true
            client.close()
            val cb = botCallbacks
            if (cb != null) {
                cb.onUdpgwUnavailable(udpgwPort)
            } else {
                AppLogger.info(
                    "BotIA",
                    "[BOT IA] UDPGW no disponible en 127.0.0.1:$udpgwPort (probe 1500 ms): desactivado para la sesión; tráfico QUIC UDP/443 redirigido a TCP."
                )
            }
            null
        }
    }

    override fun getLocalSocksPort(): Int? = localSocksServer?.localPort?.takeIf { it > 0 }

    override fun getServerBanner(): String? = lastServerBanner

    internal fun activeChannelCount(): Int = channelLimiter.getActiveCount()

    internal fun currentConcurrencyLimit(): Int = channelLimiter.getLimit()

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

    private fun createVerifiedHostKeyRepository(ctx: EngineContext): HostKeyRepository {
        return object : HostKeyRepository {
            override fun check(host: String?, key: ByteArray?): Int {
                if (host == null || key == null) return HostKeyRepository.NOT_INCLUDED
                val (parsedHost, parsedPort) = parseHostPortAlias(host)
                val hk = HostKey(host, key)
                return when (val result = hostKeyStore.verify(parsedHost, parsedPort, hk.type, key)) {
                    is HostKeyVerificationResult.Trusted -> HostKeyRepository.OK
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
        private val tcpNoDelayProvider: () -> Boolean,
        private val botCallbacksProvider: () -> TunnelBotCallbacks?
    ) : SocketFactory {
        private val bufferedInputs = IdentityHashMap<Socket, InputStream>()

        override fun createSocket(host: String?, port: Int): Socket {
            val targetHost = host ?: profile.host
            val useNoDelay = tcpNoDelayProvider()
            val botCb = botCallbacksProvider()
            if (!applyPayload) {
                val resolved = RawTcpPayloadExecutor.resolveHostWithBotFallback(
                    host = targetHost,
                    protectSocket = protectSocket,
                    onBotNotice = { msg -> AppLogger.info("BotIA", msg) }
                )
                if (resolved.fallbackResolver != null) {
                    botCb?.onInitialDnsFallback(
                        targetHost,
                        resolved.address.hostAddress ?: targetHost,
                        resolved.fallbackResolver
                    )
                }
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
                socket.connect(InetSocketAddress(resolved.address, port), timeoutMs)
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
                protectSocket = protectSocket,
                onBotDnsNotice = { h, ip, resolver ->
                    botCb?.onInitialDnsFallback(h, ip, resolver)
                }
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
        stopInternal()
        _status.value = EngineStatus.IDLE
    }

    companion object {
        private const val TAG = "SshTunnelEngine"
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val UDPGW_PROBE_TIMEOUT_MS = 1_500L
        private const val RESERVED_DNS_SLOTS = 2
        internal const val SSH_LOCAL_WINDOW_BYTES = 262_144
        internal const val SSH_LOCAL_PACKET_BYTES = 32_768
        internal const val SSH_SERVER_ALIVE_INTERVAL_MS = 15_000
        private const val SSH_SERVER_ALIVE_COUNT_MAX = 3
        private const val HANDSHAKE_BUFFER_BYTES = 16_384
        private const val SOCKET_BUFFER_BYTES = 262_144
    }
}
