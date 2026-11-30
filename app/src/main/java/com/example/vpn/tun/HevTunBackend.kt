package com.example.vpn.tun

import android.os.ParcelFileDescriptor
import com.example.core.logger.AppLogger
import com.example.core.stats.StatisticsManager
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.TunEngineMode
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.UdpRelaySession
import com.example.engines.ssh.SocksUdpDnsBridge
import com.example.engines.ssh.SshTunnelEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class HevTunBackend(
    private val configDir: File,
    private val profile: TunnelProfile,
    private val dnsConfig: DnsManager.ResolvedDnsConfig,
    private val engine: TunnelEngine,
    private val dnsManager: DnsManager,
    private val statisticsManager: StatisticsManager,
    private val verboseLogs: Boolean = false,
    private val bridge: HevTProxyBridge = HevReflectiveBridge,
    private val dupAndDetachFd: (ParcelFileDescriptor) -> Int = { pfd ->
        val dupPfd = pfd.dup()
        try {
            dupPfd.detachFd()
        } catch (t: Throwable) {
            runCatching { dupPfd.close() }
            throw t
        }
    },
    private val onUdpgwStatusChanged: ((Boolean) -> Unit)? = null,
    private val onThroughputSample: ((Long) -> Unit)? = null
) : TunPacketBackend {

    override val backendName: String = "Hev Nativo (C / lwIP)"
    override val mode: TunEngineMode = TunEngineMode.HEV_NATIVE

    private val lifecycleMutex = Mutex()
    private val workerActive = AtomicBoolean(false)

    @Volatile
    private var started: Boolean = false
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var activeConfigFile: File? = null
    @Volatile
    private var duplicatedFdToCloseIfUnowned: Int = -1

    override suspend fun start(tunFd: ParcelFileDescriptor): TunBackendStartResult =
        lifecycleMutex.withLock {
            if (started) return@withLock TunBackendStartResult.Started

            if (!engine.supportsLocalSocks5Upstream) {
                return@withLock TunBackendStartResult.Failed(
                    reason = "El transporte ${engine.engineName} no declara soporte de SOCKS5 local para Hev.",
                    originalTunFdIntact = true
                )
            }
            val upstream = engine.getLocalSocks5Upstream()
                ?: return@withLock TunBackendStartResult.Failed(
                    reason = "Puerto SOCKS5 local no disponible en ${engine.engineName}.",
                    originalTunFdIntact = true
                )

            when (val availability = bridge.probeAvailability()) {
                is HevNativeAvailability.Unavailable -> {
                    return@withLock TunBackendStartResult.Failed(
                        reason = availability.reason,
                        originalTunFdIntact = true,
                        cause = availability.cause
                    )
                }
                is HevNativeAvailability.Available -> Unit
            }

            if (bridge.isRunning() == true) {
                bridge.stopService()
                val cleared = waitForHevStopped(threadToJoin = workerThread)
                if (!cleared) {
                    return@withLock TunBackendStartResult.Failed(
                        reason = "Instancia previa de Hev sigue activa; no se puede reutilizar el servicio nativo.",
                        originalTunFdIntact = true
                    )
                }
            }

            attachSocksUdpDnsBridge()

            val configFile = try {
                writeConfigFile(upstream.host, upstream.port)
            } catch (t: Throwable) {
                detachSocksUdpDnsBridge()
                return@withLock TunBackendStartResult.Failed(
                    reason = "No se pudo escribir configuración YAML de Hev: ${t.message}",
                    originalTunFdIntact = true,
                    cause = t
                )
            }
            activeConfigFile = configFile

            val dupRawFd = try {
                dupAndDetachFd(tunFd)
            } catch (t: Throwable) {
                cleanupConfigFile()
                detachSocksUdpDnsBridge()
                return@withLock TunBackendStartResult.Failed(
                    reason = "No se pudo duplicar/desacoplar descriptor TUN para Hev: ${t.message}",
                    originalTunFdIntact = true,
                    cause = t
                )
            }
            duplicatedFdToCloseIfUnowned = dupRawFd

            val outcomeDeferred = CompletableDeferred<HevStartOutcome>()
            workerActive.set(true)
            val thread = Thread(
                {
                    try {
                        val outcome = bridge.startService(configFile.absolutePath, dupRawFd)
                        outcomeDeferred.complete(outcome)
                    } catch (t: Throwable) {
                        outcomeDeferred.complete(
                            HevStartOutcome.Failed(
                                reason = t.message ?: t.javaClass.simpleName,
                                enteredNativeLoop = false,
                                cause = t
                            )
                        )
                    } finally {
                        workerActive.set(false)
                    }
                },
                "AioHevTunWorker"
            ).apply {
                isDaemon = true
            }
            workerThread = thread
            thread.start()

            val earlyOutcome = withTimeoutOrNull(STARTUP_GRACE_MS) {
                outcomeDeferred.await()
            }

            when (earlyOutcome) {
                null -> {
                    // Blocking native event loop is running on AioHevTunWorker.
                    if (bridge.isRunning() == false) {
                        return@withLock handleStartupFailure(
                            reason = "Hev informó TProxyIsRunning=false tras arrancar.",
                            enteredNativeLoop = true,
                            thread = thread
                        )
                    }
                    duplicatedFdToCloseIfUnowned = -1
                    started = true
                    AppLogger.info(
                        TAG,
                        "HevTunBackend activo (SOCKS5 ${upstream.host}:${upstream.port}, MTU=${profile.mtu.coerceIn(1280, 9000)}, IPv6 deshabilitado por política estricta)"
                    )
                    TunBackendStartResult.Started
                }
                is HevStartOutcome.CompletedCleanly -> {
                    // Support async AAR variants only if TProxyIsRunning explicitly confirms active state.
                    if (bridge.isRunning() == true) {
                        duplicatedFdToCloseIfUnowned = -1
                        started = true
                        AppLogger.info(
                            TAG,
                            "HevTunBackend activo en modo asíncrono (SOCKS5 ${upstream.host}:${upstream.port})"
                        )
                        TunBackendStartResult.Started
                    } else {
                        handleStartupFailure(
                            reason = "TProxyStartService terminó prematuramente sin mantener ejecución activa.",
                            enteredNativeLoop = true,
                            thread = thread
                        )
                    }
                }
                is HevStartOutcome.Failed -> {
                    handleStartupFailure(
                        reason = earlyOutcome.reason,
                        enteredNativeLoop = earlyOutcome.enteredNativeLoop,
                        thread = thread,
                        cause = earlyOutcome.cause
                    )
                }
            }
        }

    private suspend fun handleStartupFailure(
        reason: String,
        enteredNativeLoop: Boolean,
        thread: Thread,
        cause: Throwable? = null
    ): TunBackendStartResult.Failed {
        runCatching { bridge.stopService() }
        val confirmedStopped = waitForHevStopped(thread)
        if (confirmedStopped) {
            val fdToClose = duplicatedFdToCloseIfUnowned
            duplicatedFdToCloseIfUnowned = -1
            if (fdToClose >= 0 && !enteredNativeLoop) {
                runCatching { ParcelFileDescriptor.adoptFd(fdToClose).close() }
            }
        }
        workerThread = null
        cleanupConfigFile()
        detachSocksUdpDnsBridge()
        return TunBackendStartResult.Failed(
            reason = if (confirmedStopped) {
                reason
            } else {
                "$reason (Hev no confirmó liberación de hilos/FD dentro de ${STOP_CONFIRM_TIMEOUT_MS}ms)"
            },
            originalTunFdIntact = confirmedStopped,
            cause = cause
        )
    }

    override fun updateTuning(config: EngineTuningConfig) {
        // Hev YAML parameters apply at service start; upstream SSH/LocalSocks5Server handles live tuning.
    }

    override suspend fun stop() = lifecycleMutex.withLock {
        detachSocksUdpDnsBridge()
        if (started || workerActive.get() || bridge.isRunning() == true) {
            runCatching { bridge.stopService() }
            val confirmed = waitForHevStopped(workerThread)
            if (!confirmed) {
                AppLogger.warn(TAG, "HevTunBackend no confirmó parada completa dentro de ${STOP_CONFIRM_TIMEOUT_MS}ms.")
            } else {
                AppLogger.info(TAG, "HevTunBackend detenido limpiamente.")
            }
        }
        started = false
        workerThread = null
        duplicatedFdToCloseIfUnowned = -1
        cleanupConfigFile()
    }

    private suspend fun waitForHevStopped(threadToJoin: Thread?): Boolean = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + STOP_CONFIRM_TIMEOUT_MS
        if (threadToJoin != null && threadToJoin.isAlive) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            runCatching { threadToJoin.join(remaining) }
        }
        while (System.currentTimeMillis() < deadline) {
            val runningNative = bridge.isRunning()
            if (!workerActive.get() && (runningNative == null || !runningNative)) {
                return@withContext true
            }
            delay(35L)
        }
        val finalNative = bridge.isRunning()
        !workerActive.get() && (finalNative == null || !finalNative)
    }

    private fun attachSocksUdpDnsBridge() {
        val socksServer = (engine as? SshTunnelEngine)?.getLocalSocksServer() ?: return
        socksServer.setUdpDnsBridge(
            object : SocksUdpDnsBridge {
                override suspend fun resolveDnsQuery(queryBytes: ByteArray): ByteArray? =
                    dnsManager.resolveWireQueryThroughTunnel(
                        queryBytes = queryBytes,
                        dnsConfig = dnsConfig,
                        engine = engine,
                        udpRelay = null
                    )

                override suspend fun openUdpRelay(): UdpRelaySession? = engine.openUdpRelay()

                override fun onUdpgwStatusChanged(available: Boolean) {
                    onUdpgwStatusChanged?.invoke(available)
                }

                override fun onBytesSent(bytes: Long) {
                    statisticsManager.recordBytesSent(bytes)
                }

                override fun onBytesReceived(bytes: Long) {
                    statisticsManager.recordBytesReceived(bytes)
                }

                override fun onPacketForwarded() {
                    statisticsManager.recordPacketForwarded()
                }

                override fun onDnsQuery() {
                    statisticsManager.recordDnsQuery()
                }

                override fun onActiveTcpCountChanged(count: Int) {
                    statisticsManager.setActiveTcpConnections(count)
                }

                override fun onThroughputSample(bytesPerSec: Long) {
                    onThroughputSample?.invoke(bytesPerSec)
                }
            }
        )
    }

    private fun detachSocksUdpDnsBridge() {
        (engine as? SshTunnelEngine)?.getLocalSocksServer()?.setUdpDnsBridge(null)
    }

    private fun writeConfigFile(socksHost: String, socksPort: Int): File {
        if (!configDir.exists()) {
            configDir.mkdirs()
        }
        val file = File(configDir, "hev_tunnel.yml")
        val mtu = profile.mtu.coerceIn(1280, 9000)
        val logLevel = if (verboseLogs) "debug" else "warn"
        // Strict IPv6 policy: omit tunnel.ipv6 until full IPv6 upstream + DNSv6 + route parity are verified.
        val yaml = buildString {
            appendLine("tunnel:")
            appendLine("  mtu: $mtu")
            appendLine("  ipv4: 10.89.0.2")
            appendLine("socks5:")
            appendLine("  port: $socksPort")
            appendLine("  address: $socksHost")
            appendLine("  udp: 'udp'")
            appendLine("misc:")
            appendLine("  task-stack-size: 81920")
            appendLine("  log-level: $logLevel")
        }
        file.writeText(yaml)
        return file
    }

    private fun cleanupConfigFile() {
        runCatching { activeConfigFile?.delete() }
        activeConfigFile = null
    }

    companion object {
        private const val TAG = "HevTunBackend"
        private const val STARTUP_GRACE_MS = 200L
        private const val STOP_CONFIRM_TIMEOUT_MS = 1_500L
    }
}
