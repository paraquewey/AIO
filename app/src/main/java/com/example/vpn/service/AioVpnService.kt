package com.example.vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.AioTunnelApplication
import com.example.MainActivity
import com.example.R
import com.example.core.connection.ConnectionManager
import com.example.core.connection.ReconnectCoordinator
import com.example.core.connection.ReconnectOutcome
import com.example.core.connection.ReconnectReason
import com.example.core.connection.TrafficStallWatchdog
import com.example.core.logger.AppLogger
import com.example.core.network.VpnRouteHelper
import com.example.core.network.VpnSplitTunnelHelper
import com.example.core.stats.StatisticsManager
import com.example.domain.models.AppSettings
import com.example.domain.models.ConnectionState
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.ServerMessageMode
import com.example.domain.models.TunEngineMode
import com.example.domain.models.TunReconnectPolicy
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.TransportDropCause
import com.example.engines.adapter.TunnelEngine
import com.example.engines.proxy.WifiShareProxyServer
import com.example.engines.ssh.SshAuthenticationExpiredException
import com.example.engines.ssh.SshTunnelEngine
import com.example.engines.ssh.UdpgwState
import com.example.vpn.monitor.NetworkMonitor
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.HevTunBackend
import com.example.vpn.tun.KotlinTunBackend
import com.example.vpn.tun.TunBackendStartResult
import com.example.vpn.tun.TunPacketBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AioVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val wifiProxyMutex = Mutex()

    private var tunInterface: ParcelFileDescriptor? = null
    private var tunBackend: TunPacketBackend? = null
    @Volatile
    private var activeEngine: TunnelEngine? = null
    private var activeDnsManager: DnsManager? = null
    private var activeDnsConfig: DnsManager.ResolvedDnsConfig? = null
    private var networkMonitor: NetworkMonitor? = null
    private var wifiShareProxy: WifiShareProxyServer? = null
    private var wifiShareObserverJob: Job? = null
    private var tuningObserverJob: Job? = null
    private var engineStatusWatcherJob: Job? = null
    private var notificationUpdaterJob: Job? = null
    private var activeProfileId: String? = null
    @Volatile
    private var disconnectingFlag = false
    @Volatile
    private var currentEffectivePolicy: TunReconnectPolicy = TunReconnectPolicy.RELEASE_VPN
    private var trafficStallWatchdog: TrafficStallWatchdog? = null
    private val wakeLockMutex = Any()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val watchdog = TrafficStallWatchdog(
            scope = serviceScope,
            sshControlActivityProvider = { (activeEngine as? SshTunnelEngine)?.lastSshControlActivityMs ?: 0L },
            activeFlowsCountProvider = { app.statisticsManager.stats.value.activeTcpConnections },
            udpgwStateProvider = {
                tunBackend?.currentUdpgwState() ?: UdpgwState.UNKNOWN
            },
            transportStateProvider = { connMgr.transportHolder.currentState },
            tunPolicyProvider = { currentEffectivePolicy },
            networkTypeProvider = { if (networkMonitor?.hasActiveNetworks == true) "ACTIVE" else "NONE" },
            hasPendingBackoffProvider = { connMgr.reconnectCoordinator.currentConsecutiveFailures > 0 },
            probeRunner = { expectedEpoch, timeoutMs ->
                TrafficStallWatchdog.probeThroughTransportHolder(
                    transportHolder = connMgr.transportHolder,
                    expectedEpoch = expectedEpoch,
                    dnsConfig = activeDnsConfig ?: connMgr.activeDnsConfig,
                    timeoutMs = timeoutMs
                )
            },
            onStableDataPlaneProgress = { epoch, continuousMs ->
                connMgr.reconnectCoordinator.reportStableDataPlaneProgress(epoch, continuousMs)
            },
            onTrafficStallConfirmed = { expectedEpoch, stallDurationMs, detail ->
                connMgr.reconnectCoordinator.onTrafficStallConfirmed(expectedEpoch, stallDurationMs, detail)
            }
        )
        trafficStallWatchdog = watchdog
        connMgr.onStopWatchdogRequested = { watchdog.stop() }
        connMgr.reconnectCoordinator.registerExecutor { profileId, profileName, attempt, newEpoch, reason ->
            executeReconnect(profileId, profileName, attempt, newEpoch, reason)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                serviceScope.launch {
                    connMgr.markUserStopped()
                    disconnectInternal(userRequested = true)
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_CONNECT, null -> {
                val requestedProfileId = intent?.getStringExtra(EXTRA_PROFILE_ID)
                val sessionRequestId = intent?.getStringExtra(EXTRA_SESSION_REQUEST_ID)
                val expectedEpoch = if (intent?.hasExtra(EXTRA_EXPECTED_EPOCH) == true) {
                    intent.getLongExtra(EXTRA_EXPECTED_EPOCH, -1L).takeIf { it > 0L }
                } else {
                    null
                }
                promoteToForeground("Preparando túnel VPN...")
                serviceScope.launch {
                    val profileId = requestedProfileId
                        ?: app.settingsRepository.settings.first().selectedProfileId
                    if (profileId == null) {
                        sessionRequestId?.let { app.vpnSessionCoordinator.cancelPreparing(it) }
                        connMgr.reportError("No hay ningún perfil seleccionado para Always-on o conexión rápida.")
                        stopForegroundAndSelf()
                        return@launch
                    }
                    connectProfile(profileId, expectedEpoch, sessionRequestId)
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun connectProfile(
        profileId: String,
        expectedEpoch: Long?,
        sessionRequestId: String? = null
    ) {
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val coordinator = connMgr.reconnectCoordinator

        val shouldStopService = coordinator.lifecycleMutex.withLock {
            if (connMgr.userRequestedStop) {
                sessionRequestId?.let { app.vpnSessionCoordinator.cancelPreparing(it) }
                return@withLock true
            }
            if (expectedEpoch != null && !coordinator.isEpochCurrent(expectedEpoch)) {
                sessionRequestId?.let { app.vpnSessionCoordinator.cancelPreparing(it) }
                AppLogger.info(
                    TAG,
                    "connectProfile ignorado por época obsoleta (expected=$expectedEpoch, current=${coordinator.currentEpoch})"
                )
                return@withLock false
            }

            val materialResult = app.profileRepository.loadSessionMaterialForVpn(profileId)
            if (materialResult.isFailure) {
                sessionRequestId?.let { app.vpnSessionCoordinator.cancelPreparing(it) }
                val errMsg = materialResult.exceptionOrNull()?.message
                    ?: "El perfil seleccionado ya no existe o sus credenciales no están disponibles."
                connMgr.reportError(errMsg)
                return@withLock true
            }
            val (profile, secrets) = materialResult.getOrThrow()
            val epoch = expectedEpoch ?: coordinator.onExplicitConnect(profile.id, profile.name)
            val appSettings = app.settingsRepository.settings.first()

            val outcome = connectProfileLocked(
                profile = profile,
                secrets = secrets,
                appSettings = appSettings,
                epoch = epoch,
                isReconnect = false,
                sessionRequestId = sessionRequestId
            )
            if (outcome is ReconnectOutcome.Failed) {
                connMgr.handleUnexpectedDisconnectOrFailure(
                    profileId = profile.id,
                    profileName = profile.name,
                    reason = outcome.reason,
                    expectedEpoch = epoch,
                    initialFailure = true,
                    reconnectReason = ReconnectReason.CONNECTION_FAILED,
                    recoverable = outcome.recoverable
                )
                !outcome.recoverable || (!coordinator.isReconnecting && !coordinator.isAwaitingNetworkResume)
            } else {
                outcome is ReconnectOutcome.Aborted
            }
        }
        if (shouldStopService) {
            stopForegroundAndSelf()
        }
    }

    private suspend fun executeReconnect(
        profileId: String,
        profileName: String,
        attempt: Int,
        newEpoch: Long,
        reason: ReconnectReason
    ): ReconnectOutcome {
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val coordinator = connMgr.reconnectCoordinator
        val statsMgr = app.statisticsManager

        return coordinator.lifecycleMutex.withLock {
            if (connMgr.userRequestedStop || !coordinator.isEpochCurrent(newEpoch)) {
                return@withLock ReconnectOutcome.Aborted
            }
            if (!connMgr.hasValidConnectivityProvider()) {
                return@withLock ReconnectOutcome.PausedNoNetwork
            }

            val snapshot = app.vpnSessionCoordinator.currentActiveSnapshot()
                ?.takeIf { it.hydratedProfile.id == profileId }
            val (profile, secrets) = if (snapshot != null) {
                snapshot.hydratedProfile to snapshot.secrets
            } else {
                app.profileRepository.loadSessionMaterialForVpn(profileId).getOrElse { err ->
                    AppLogger.warn(TAG, "No se pudo hidratar material VPN para reconexión: ${err.message}")
                    return@withLock ReconnectOutcome.Aborted
                }
            }
            val appSettings = app.settingsRepository.settings.first()
            val effectivePolicy = appSettings.effectiveTunReconnectPolicy()

            AppLogger.info(
                TAG,
                "Ejecutando reconexión #$attempt (epoch=$newEpoch, reason=$reason, policy=$effectivePolicy, mode=${appSettings.tunEngineMode})"
            )

            val canHotSwap = effectivePolicy == TunReconnectPolicy.KEEP_VPN &&
                tunBackend is KotlinTunBackend &&
                tunInterface != null &&
                activeDnsManager != null

            val outcome = if (canHotSwap) {
                performKeepVpnHotSwapLocked(
                    profile = profile,
                    secrets = secrets,
                    appSettings = appSettings,
                    newEpoch = newEpoch,
                    connMgr = connMgr,
                    statsMgr = statsMgr
                ) ?: run {
                    AppLogger.warn(TAG, "Hot-swap KEEP_VPN degradado a reconstrucción completa TUN (epoch=$newEpoch)")
                    connectProfileLocked(
                        profile = profile,
                        secrets = secrets,
                        appSettings = appSettings,
                        epoch = newEpoch,
                        isReconnect = true
                    )
                }
            } else {
                connectProfileLocked(
                    profile = profile,
                    secrets = secrets,
                    appSettings = appSettings,
                    epoch = newEpoch,
                    isReconnect = true
                )
            }
            if (outcome is ReconnectOutcome.Failed && !outcome.recoverable) {
                disconnectLocked(
                    userRequested = false,
                    stopNetworkMonitor = true,
                    epoch = newEpoch
                )
                serviceScope.launch { stopForegroundAndSelf() }
            }
            outcome
        }
    }

    private suspend fun performKeepVpnHotSwapLocked(
        profile: TunnelProfile,
        secrets: ProfileSecrets,
        appSettings: AppSettings,
        newEpoch: Long,
        connMgr: ConnectionManager,
        statsMgr: StatisticsManager
    ): ReconnectOutcome? {
        val app = application as AioTunnelApplication
        val coordinator = connMgr.reconnectCoordinator
        val backend = tunBackend as? KotlinTunBackend ?: return null
        val existingTun = tunInterface ?: return null
        if (!existingTun.fileDescriptor.valid()) {
            return null
        }

        disconnectingFlag = false
        currentEffectivePolicy = appSettings.effectiveTunReconnectPolicy()
        engineStatusWatcherJob?.cancel()
        engineStatusWatcherJob = null

        trafficStallWatchdog?.pauseForReconnect(newEpoch)
        backend.onTransportReconnecting(newEpoch)
        connMgr.transportHolder.markReconnecting(newEpoch, 300L) { oldEngine ->
            releaseEngineSafe(oldEngine)
        }
        activeEngine = null

        if (connMgr.userRequestedStop || !coordinator.isEpochCurrent(newEpoch)) {
            return ReconnectOutcome.Aborted
        }
        if (!connMgr.hasValidConnectivityProvider()) {
            return ReconnectOutcome.PausedNoNetwork
        }

        val timeoutMs = appSettings.connectionTimeoutSeconds.coerceIn(1, 999) * 1_000
        val adaptiveResult = if (appSettings.adaptiveAutoTuningEnabled) {
            app.adaptiveNetworkTuner.computeForSettings(appSettings)
        } else {
            null
        }
        val tuningConfig = adaptiveResult?.effectiveConfig ?: appSettings.toEngineTuningConfig()
        val newEngine = buildAndInitializeEngine(
            app = app,
            connMgr = connMgr,
            statsMgr = statsMgr,
            profile = profile,
            epoch = newEpoch,
            timeoutMs = timeoutMs,
            tuningConfig = tuningConfig
        )

        updateNotification("Reconectando ${profile.name} (KEEP_VPN)...")
        val startResult = newEngine.start(profile, secrets)
        if (startResult.isFailure) {
            val err = startResult.exceptionOrNull()
            val isAuthFailure = SshTunnelEngine.isAuthenticationFailure(err)
            val errMsg = err?.message ?: "Fallo al reconectar el transporte."
            releaseEngineSafe(newEngine)
            return when {
                isAuthFailure -> {
                    if (err !is SshAuthenticationExpiredException) {
                        AppLogger.error(TAG, ReconnectCoordinator.SERVER_EXPIRED_MESSAGE)
                    }
                    ReconnectOutcome.Failed(
                        reason = ReconnectCoordinator.SERVER_EXPIRED_MESSAGE,
                        recoverable = false
                    )
                }
                !connMgr.hasValidConnectivityProvider() -> ReconnectOutcome.PausedNoNetwork
                else -> ReconnectOutcome.Failed(errMsg)
            }
        }

        val tunStillValid = tunInterface != null &&
            tunInterface?.fileDescriptor?.valid() == true &&
            tunBackend is KotlinTunBackend
        if (connMgr.userRequestedStop || !coordinator.isEpochCurrent(newEpoch)) {
            releaseEngineSafe(newEngine)
            return ReconnectOutcome.Aborted
        }
        if (!tunStillValid) {
            releaseEngineSafe(newEngine)
            return null
        }

        val physicalDns = resolveCurrentPhysicalDnsList()
        val dnsConfig = DnsManager.resolveActiveDnsConfig(profile, appSettings, physicalDns)
        val dnsManager = activeDnsManager ?: return null.also { releaseEngineSafe(newEngine) }
        activeDnsConfig = dnsConfig
        activeEngine = newEngine
        connMgr.transportHolder.activate(newEngine, newEpoch, dnsConfig)
        connMgr.setActiveTunnel(newEngine, dnsConfig, newEpoch)
        connMgr.setLocalSocksPort(newEngine.getLocalSocksPort())

        backend.updateTuning(tuningConfig)
        newEngine.updateTuning(tuningConfig)
        dnsManager.updateTuning(tuningConfig)
        backend.attachWatchdog(trafficStallWatchdog)
        backend.onTransportRestored(newEpoch, newEngine)
        trafficStallWatchdog?.startSession(newEpoch)

        startEngineDropWatcher(newEngine, newEpoch, profile.id, profile.name, connMgr)

        val originalBanner = if (profile.serverMessageMode == ServerMessageMode.ORIGINAL) {
            newEngine.getServerBanner()
        } else {
            null
        }
        connMgr.setStateIfEpochMatches(
            newEpoch,
            ConnectionState.Connected(
                profileId = profile.id,
                profileName = profile.name,
                protocol = profile.protocol,
                serverEndpoint = "${profile.host}:${profile.port}",
                exitIp = null,
                latencyMs = profile.lastLatencyMs,
                serverMessageMode = profile.serverMessageMode,
                customServerMessageHtml = profile.customServerMessageHtml,
                originalServerBanner = originalBanner
            )
        )
        updateNotification("Conectado · ${profile.name} (${profile.protocol.badgeCode})")
        startNotificationTicker(profile.name)
        launchExitIpProbe(profile, newEngine, dnsManager, newEpoch)
        AppLogger.info(TAG, "Hot-swap KEEP_VPN completado con éxito en epoch=$newEpoch")
        return ReconnectOutcome.Restored
    }

    private suspend fun connectProfileLocked(
        profile: TunnelProfile,
        secrets: ProfileSecrets,
        appSettings: AppSettings,
        epoch: Long,
        isReconnect: Boolean,
        sessionRequestId: String? = null
    ): ReconnectOutcome {
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val coordinator = connMgr.reconnectCoordinator
        val statsMgr = app.statisticsManager

        if (connMgr.userRequestedStop || !coordinator.isEpochCurrent(epoch)) {
            sessionRequestId?.let { app.vpnSessionCoordinator.cancelPreparing(it) }
            return ReconnectOutcome.Aborted
        }
        if (!profile.protocol.isSupportedSsh) {
            val errMsg = "El perfil '${profile.name}' (${profile.effectiveProtocolLabel()}) usa un protocolo legado no soportado. Edítalo como SSH para conectar."
            AppLogger.error(TAG, errMsg)
            sessionRequestId?.let { app.vpnSessionCoordinator.cancelPreparing(it) }
            return ReconnectOutcome.Failed(reason = errMsg, recoverable = false)
        }

        val timeoutMs = appSettings.connectionTimeoutSeconds.coerceIn(1, 999) * 1_000
        disconnectLocked(
            userRequested = false,
            stopNetworkMonitor = !isReconnect,
            epoch = epoch
        )
        val sessionId = UUID.randomUUID().toString()
        val sessionGen = app.vpnSessionCoordinator.beginStarting(
            profileId = profile.id,
            remoteId = profile.remoteId,
            requestId = sessionRequestId,
            sessionId = sessionId,
            hydratedProfile = profile,
            secrets = secrets
        )
        activeProfileId = profile.id
        disconnectingFlag = false

        connMgr.setStateIfEpochMatches(epoch, ConnectionState.Preparing(profile.name))
        updateNotification("Preparando ${profile.name} (${profile.protocol.badgeCode})...")

        val adaptiveResult = if (appSettings.adaptiveAutoTuningEnabled) {
            app.adaptiveNetworkTuner.computeForSettings(appSettings)
        } else {
            null
        }
        val tuningConfig = adaptiveResult?.effectiveConfig ?: appSettings.toEngineTuningConfig()

        val engine = buildAndInitializeEngine(
            app = app,
            connMgr = connMgr,
            statsMgr = statsMgr,
            profile = profile,
            epoch = epoch,
            timeoutMs = timeoutMs,
            tuningConfig = tuningConfig
        )
        val dnsManager = DnsManager(
            protectSocket = { sock -> protect(sock) },
            protectDatagramSocket = { ds -> protect(ds) },
            initialSmartCacheEnabled = appSettings.smartDnsCacheEnabled,
            onDnsTelemetry = { dnsLatencyMs, isTimeout, fallbackActive ->
                app.adaptiveNetworkTuner.recordDnsMetrics(
                    dnsLatencyMs = dnsLatencyMs,
                    isTimeout = isTimeout,
                    fallbackActive = fallbackActive
                )
            },
            transportHolder = connMgr.transportHolder
        )
        val physicalDns = resolveCurrentPhysicalDnsList()
        val dnsConfig = DnsManager.resolveActiveDnsConfig(profile, appSettings, physicalDns)
        AppLogger.info(
            TAG,
            adaptiveResult?.summaryText ?: "Ajuste manual · Ventana ${tuningConfig.sshWindowKb} KB, Búfer ${tuningConfig.transferBufferKb} KB"
        )

        connMgr.setStateIfEpochMatches(
            epoch,
            ConnectionState.Connecting(profile.name, "Autenticando ${profile.host}:${profile.port}")
        )
        updateNotification("Conectando a ${profile.host}:${profile.port}...")

        val startResult = engine.start(profile, secrets)
        if (connMgr.userRequestedStop || !coordinator.isEpochCurrent(epoch)) {
            releaseEngineSafe(engine)
            dnsManager.close()
            app.vpnSessionCoordinator.transitionToDisconnected(sessionGen)
            return ReconnectOutcome.Aborted
        }
        if (startResult.isFailure) {
            val err = startResult.exceptionOrNull()
            val isAuthFailure = SshTunnelEngine.isAuthenticationFailure(err)
            val errMsg = err?.message ?: "No se pudo iniciar el motor de túnel."
            if (isAuthFailure) {
                if (err !is SshAuthenticationExpiredException) {
                    AppLogger.error(TAG, ReconnectCoordinator.SERVER_EXPIRED_MESSAGE)
                }
            } else {
                AppLogger.error(TAG, "Conexión fallida para ${profile.name}: $errMsg")
            }
            releaseEngineSafe(engine)
            dnsManager.close()
            connMgr.clearActiveTunnel(epoch)
            app.vpnSessionCoordinator.transitionToDisconnected(sessionGen)
            return when {
                isAuthFailure -> ReconnectOutcome.Failed(
                    reason = ReconnectCoordinator.SERVER_EXPIRED_MESSAGE,
                    recoverable = false
                )
                !connMgr.hasValidConnectivityProvider() -> ReconnectOutcome.PausedNoNetwork
                else -> ReconnectOutcome.Failed(errMsg)
            }
        }

        val effectiveBypassLan = !appSettings.strictKillSwitch && appSettings.bypassLan && profile.bypassLan
        // Única fuente de decisión para la Etapa A: captura IPv6 obligatoria fail-closed en KotlinTunBackend
        val ipv6FailClosedActive = true
        val hasLocalSocks5Upstream = engine.supportsLocalSocks5Upstream &&
            engine.getLocalSocks5Upstream() != null
        val useHevCandidate = !ipv6FailClosedActive &&
            appSettings.tunEngineMode == TunEngineMode.HEV_NATIVE &&
            hasLocalSocks5Upstream
        if (appSettings.tunEngineMode == TunEngineMode.HEV_NATIVE && !useHevCandidate) {
            val skipReason = if (ipv6FailClosedActive) {
                "política de protección IPv6 fail-closed activa"
            } else {
                "sin soporte SOCKS5 local"
            }
            AppLogger.info(
                TAG,
                "HevTunBackend omitido para ${engine.engineName} ($skipReason); utilizando KotlinTunBackend."
            )
        }
        val tunFd = establishTunInterface(
            profile = profile,
            dnsConfig = dnsConfig,
            bypassLan = effectiveBypassLan,
            ipv6FailClosedActive = ipv6FailClosedActive
        )
        if (tunFd == null) {
            releaseEngineSafe(engine)
            dnsManager.close()
            connMgr.clearActiveTunnel(epoch)
            app.vpnSessionCoordinator.transitionToDisconnected(sessionGen)
            return ReconnectOutcome.Failed(
                if (ipv6FailClosedActive) {
                    "No se pudo establecer la interfaz TUN con captura IPv6 fail-closed (verifica permisos VPN y soporte IPv6)."
                } else {
                    "Android rechazó la creación de la interfaz TUN (verifica permisos VPN)."
                }
            )
        }

        tunInterface = tunFd
        activeEngine = engine
        activeDnsManager = dnsManager
        activeDnsConfig = dnsConfig
        statsMgr.startSession()
        connMgr.transportHolder.activate(engine, epoch, dnsConfig)

        val kotlinBackendFactory = {
            KotlinTunBackend(
                profile = profile,
                dnsConfig = dnsConfig,
                engine = engine,
                dnsManager = dnsManager,
                statisticsManager = statsMgr,
                initialTuning = tuningConfig,
                onUdpgwStatusChanged = { available ->
                    app.adaptiveNetworkTuner.recordUdpgwStatus(available)
                },
                onThroughputSample = { bytesPerSec ->
                    app.adaptiveNetworkTuner.recordDataMetrics(throughputBytesPerSec = bytesPerSec)
                },
                transportHolder = connMgr.transportHolder,
                watchdog = trafficStallWatchdog
            )
        }

        var selectedBackend: TunPacketBackend? = null
        if (useHevCandidate) {
            val hevBackend = HevTunBackend(
                configDir = cacheDir,
                profile = profile,
                dnsConfig = dnsConfig,
                engine = engine,
                dnsManager = dnsManager,
                statisticsManager = statsMgr,
                verboseLogs = appSettings.verboseDebugLogs,
                onUdpgwStatusChanged = { available ->
                    app.adaptiveNetworkTuner.recordUdpgwStatus(available)
                },
                onThroughputSample = { bytesPerSec ->
                    app.adaptiveNetworkTuner.recordDataMetrics(throughputBytesPerSec = bytesPerSec)
                }
            )
            when (val res = hevBackend.start(tunFd)) {
                is TunBackendStartResult.Started -> selectedBackend = hevBackend
                is TunBackendStartResult.Failed -> {
                    if (!res.originalTunFdIntact) {
                        val errMsg = "Error crítico al iniciar HevTunBackend (${res.reason}); abortando para proteger el TUN."
                        AppLogger.error(TAG, errMsg, res.cause)
                        disconnectLocked(userRequested = false, stopNetworkMonitor = !isReconnect, epoch = epoch)
                        return ReconnectOutcome.Failed(errMsg)
                    }
                    AppLogger.warn(TAG, "HevTunBackend no disponible (${res.reason}); activando respaldo KotlinTunBackend.")
                }
            }
        }

        if (selectedBackend == null) {
            val kotlinBackend = kotlinBackendFactory()
            when (val res = kotlinBackend.start(tunFd)) {
                is TunBackendStartResult.Started -> selectedBackend = kotlinBackend
                is TunBackendStartResult.Failed -> {
                    val errMsg = res.reason
                    AppLogger.error(TAG, "No se pudo iniciar KotlinTunBackend: $errMsg", res.cause)
                    disconnectLocked(userRequested = false, stopNetworkMonitor = !isReconnect, epoch = epoch)
                    return ReconnectOutcome.Failed(errMsg)
                }
            }
        }

        tunBackend = selectedBackend
        currentEffectivePolicy = appSettings.effectiveTunReconnectPolicy()
        AppLogger.info(TAG, "Plano de datos TUN activo: ${selectedBackend.backendName} (epoch=$epoch)")
        connMgr.setActiveTunnel(engine, dnsConfig, epoch)
        connMgr.setLocalSocksPort(engine.getLocalSocksPort())

        if (networkMonitor == null) {
            startNetworkMonitor(profile.id, profile.name)
        }
        updateUnderlyingNetworksIfVpnActive()
        startWifiProxyObserver(dnsManager, statsMgr, connMgr, profile.bypassLan)
        startEngineDropWatcher(engine, epoch, profile.id, profile.name, connMgr)
        if (selectedBackend is KotlinTunBackend) {
            trafficStallWatchdog?.startSession(epoch)
        } else {
            trafficStallWatchdog?.stop()
        }

        val originalBanner = if (profile.serverMessageMode == ServerMessageMode.ORIGINAL) {
            engine.getServerBanner()
        } else {
            null
        }
        connMgr.setStateIfEpochMatches(
            epoch,
            ConnectionState.Connected(
                profileId = profile.id,
                profileName = profile.name,
                protocol = profile.protocol,
                serverEndpoint = "${profile.host}:${profile.port}",
                exitIp = null,
                latencyMs = profile.lastLatencyMs,
                serverMessageMode = profile.serverMessageMode,
                customServerMessageHtml = profile.customServerMessageHtml,
                originalServerBanner = originalBanner
            )
        )
        connMgr.setLocalSocksPort(engine.getLocalSocksPort())
        AppLogger.info(
            TAG,
            "Túnel activo (DNS1=${dnsConfig.primaryDns}, DNS2=${dnsConfig.secondaryDns}, modo=${dnsConfig.dnsMode.name}, timeout=${appSettings.connectionTimeoutSeconds}s, epoch=$epoch)"
        )
        if (appSettings.wakeLockEnabled) {
            acquireVpnWakeLock()
        }
        updateNotification("Conectado · ${profile.name} (${profile.protocol.badgeCode})")
        startNotificationTicker(profile.name)
        launchExitIpProbe(profile, engine, dnsManager, epoch)
        app.vpnSessionCoordinator.promoteToActive(sessionId, sessionGen)
        return ReconnectOutcome.Restored
    }

    private suspend fun buildAndInitializeEngine(
        app: AioTunnelApplication,
        connMgr: ConnectionManager,
        statsMgr: StatisticsManager,
        profile: TunnelProfile,
        epoch: Long,
        timeoutMs: Int,
        tuningConfig: EngineTuningConfig
    ): TunnelEngine {
        val engine = app.engineFactory.createForProtocol(profile.protocol)
        if (engine is SshTunnelEngine) {
            engine.currentSessionEpoch = epoch
            engine.onTransportDead = { cause, deadEpoch ->
                AppLogger.warn(TAG, "Detección reactiva de caída SSH ($cause, epoch=$deadEpoch)")
                connMgr.reconnectCoordinator.requestReconnect(
                    reason = if (cause == TransportDropCause.NETWORK_LOST) {
                        ReconnectReason.NETWORK_LOST
                    } else {
                        ReconnectReason.TRANSPORT_DEAD
                    },
                    expectedEpoch = deadEpoch,
                    profileId = profile.id,
                    profileName = profile.name,
                    initialFailure = false
                )
            }
            engine.setChannelTelemetryListener { activeChannels, pendingQueue, acquireWaitMs, channelTimeout, sshError ->
                app.adaptiveNetworkTuner.recordDataMetrics(
                    activeChannels = activeChannels,
                    pendingChannelQueue = pendingQueue,
                    channelAcquireWaitMs = acquireWaitMs,
                    channelTimeout = channelTimeout,
                    sshError = sshError
                )
            }
        }
        val engineContext = EngineContext(
            protectSocket = { sock -> protect(sock) },
            protectDatagramSocket = { ds -> protect(ds) },
            statisticsManager = statsMgr,
            onSshHostKeyChallenge = { challenge ->
                connMgr.requestSshHostKeyConfirmation(challenge)
            },
            connectionTimeoutMs = timeoutMs,
            tuningConfig = tuningConfig
        )
        engine.initialize(engineContext)
        return engine
    }

    private fun launchExitIpProbe(
        profile: TunnelProfile,
        engine: TunnelEngine,
        dnsManager: DnsManager,
        probeEpoch: Long
    ) {
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val coordinator = connMgr.reconnectCoordinator
        serviceScope.launch(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            val exitInfo = dnsManager.fetchExitIpInfoThroughTunnel(engine)
            val measuredLatency = if (exitInfo != null) System.currentTimeMillis() - t0 else profile.lastLatencyMs
            if (!coordinator.isEpochCurrent(probeEpoch)) {
                AppLogger.debug(
                    TAG,
                    "Sonda Exit-IP/latencia descartada por época obsoleta (probeEpoch=$probeEpoch, current=${coordinator.currentEpoch})"
                )
                return@launch
            }
            var updatedLatency = false
            coordinator.runIfEpochMatches(probeEpoch) {
                val current = connMgr.connectionState.value
                if (current is ConnectionState.Connected && current.profileId == profile.id) {
                    connMgr.setState(
                        current.copy(
                            exitIp = exitInfo?.ip,
                            exitCountry = exitInfo?.country,
                            exitCountryCode = exitInfo?.countryCode,
                            exitCity = exitInfo?.city,
                            latencyMs = measuredLatency
                        )
                    )
                    updatedLatency = measuredLatency != null
                }
            }
            if (updatedLatency && measuredLatency != null && coordinator.isEpochCurrent(probeEpoch)) {
                app.profileRepository.updateLatency(profile.id, measuredLatency)
                app.adaptiveNetworkTuner.recordDataMetrics(rttMs = measuredLatency)
            }
        }
    }

    private fun startWifiProxyObserver(
        dnsManager: DnsManager,
        statsMgr: StatisticsManager,
        connMgr: ConnectionManager,
        profileBypassLan: Boolean
    ) {
        tuningObserverJob?.cancel()
        wifiShareObserverJob?.cancel()
        val app = application as AioTunnelApplication
        val bypassFlag = AtomicBoolean(profileBypassLan)
        val currentTuningRef = AtomicReference(EngineTuningConfig())

        tuningObserverJob = serviceScope.launch(Dispatchers.IO) {
            var lastSeenSettings: AppSettings? = null
            combine(
                app.settingsRepository.settings,
                app.adaptiveNetworkTuner.state
            ) { settings, adaptiveResult -> settings to adaptiveResult }
                .distinctUntilChanged()
                .collect { (settings, adaptiveResult) ->
                    val effectiveAdaptiveResult = if (settings != lastSeenSettings) {
                        lastSeenSettings = settings
                        app.adaptiveNetworkTuner.computeForSettings(settings)
                    } else {
                        adaptiveResult
                    }
                    val tuning = if (settings.adaptiveAutoTuningEnabled) {
                        effectiveAdaptiveResult.effectiveConfig
                    } else {
                        settings.toEngineTuningConfig()
                    }
                    currentTuningRef.set(tuning)
                    bypassFlag.set(!settings.strictKillSwitch && settings.bypassLan && profileBypassLan)
                    val currentEngine = connMgr.transportHolder.currentEngine ?: activeEngine
                    if (!disconnectingFlag && currentEngine != null) {
                        currentEngine.updateTuning(tuning)
                        tunBackend?.updateTuning(tuning)
                        (activeDnsManager ?: dnsManager).updateTuning(tuning)
                        if (settings.wakeLockEnabled) {
                            acquireVpnWakeLock()
                        } else {
                            releaseVpnWakeLock()
                        }
                    }
                }
        }

        wifiShareObserverJob = serviceScope.launch(Dispatchers.IO) {
            app.settingsRepository.settings
                .map { settings ->
                    val enabled = settings.wifiProxyShareEnabled && !settings.strictKillSwitch
                    val port = if (enabled) settings.wifiProxySharePort.coerceIn(1024, 65535) else null
                    val timeoutMs = settings.connectionTimeoutSeconds.coerceIn(1, 999) * 1_000
                    port to timeoutMs
                }
                .distinctUntilChanged()
                .collect { (desiredPort, timeoutMs) ->
                    wifiProxyMutex.withLock {
                        if (disconnectingFlag) return@withLock
                        val existing = wifiShareProxy
                        if (desiredPort == null) {
                            if (existing != null) {
                                runCatching { existing.close() }
                                wifiShareProxy = null
                            }
                            connMgr.setWifiProxyActivePort(null)
                            return@withLock
                        }

                        if (existing != null &&
                            existing.currentState() == WifiShareProxyServer.ProxyState.RUNNING &&
                            existing.boundPort == desiredPort
                        ) {
                            connMgr.setWifiProxyActivePort(existing.boundPort)
                            return@withLock
                        }

                        runCatching { existing?.close() }
                        wifiShareProxy = null

                        val server = WifiShareProxyServer(
                            listenPort = desiredPort,
                            openTunnel = { host, port -> connMgr.transportHolder.openTcpTunnel(host, port) },
                            statisticsManager = statsMgr,
                            context = applicationContext,
                            protectSocket = { sock -> protect(sock) },
                            isBypassLanEnabled = { bypassFlag.get() },
                            connectTimeoutMs = timeoutMs,
                            getTuningConfig = { currentTuningRef.get() }
                        )
                        runCatching {
                            val bound = server.start()
                            wifiShareProxy = server
                            connMgr.setWifiProxyActivePort(bound)
                        }.onFailure { err ->
                            runCatching { server.close() }
                            wifiShareProxy = null
                            connMgr.setWifiProxyActivePort(null)
                            AppLogger.error(TAG, "No se pudo iniciar Proxy Wi-Fi en 0.0.0.0:$desiredPort", err)
                        }
                    }
                }
        }
    }

    private fun startEngineDropWatcher(
        engine: TunnelEngine,
        epoch: Long,
        profileId: String,
        profileName: String,
        connMgr: ConnectionManager
    ) {
        engineStatusWatcherJob?.cancel()
        engineStatusWatcherJob = serviceScope.launch {
            engine.status.collect { st ->
                val coordinator = connMgr.reconnectCoordinator
                if (!disconnectingFlag &&
                    !connMgr.userRequestedStop &&
                    coordinator.isEpochCurrent(epoch) &&
                    activeEngine === engine &&
                    (st == EngineStatus.ERROR || st == EngineStatus.IDLE)
                ) {
                    AppLogger.warn(TAG, "El motor del túnel se detuvo inesperadamente ($st, epoch=$epoch).")
                    coordinator.requestReconnect(
                        reason = ReconnectReason.TRANSPORT_DEAD,
                        expectedEpoch = epoch,
                        profileId = profileId,
                        profileName = profileName,
                        initialFailure = false
                    )
                }
            }
        }
    }

    private fun establishTunInterface(
        profile: TunnelProfile,
        dnsConfig: DnsManager.ResolvedDnsConfig,
        bypassLan: Boolean,
        ipv6FailClosedActive: Boolean
    ): ParcelFileDescriptor? {
        return runCatching {
            val tunLocalIp = VpnRouteHelper.sanitizeIpv4Address(DEFAULT_TUN_IPV4) ?: DEFAULT_TUN_IPV4
            val primaryDnsIp = VpnRouteHelper.sanitizeIpv4Address(dnsConfig.primaryDns)
                ?.takeIf { VpnRouteHelper.isUsablePublicDnsIpv4(it) }
                ?: DnsManager.DEFAULT_PRIMARY_DNS
            val secondaryDnsIp = VpnRouteHelper.sanitizeIpv4Address(dnsConfig.secondaryDns)
                ?.takeIf { it != primaryDnsIp && VpnRouteHelper.isUsablePublicDnsIpv4(it) }

            if (primaryDnsIp != dnsConfig.primaryDns.trim()) {
                AppLogger.warn(
                    TAG,
                    "DNS primario '${dnsConfig.primaryDns}' sanitizado a '$primaryDnsIp' antes de Builder.addDnsServer()."
                )
            }

            val builder = Builder()
                .setSession("AIO Tunnel - ${profile.name}")
                .setMtu(profile.mtu.coerceIn(1280, 9000))
                .addAddress(tunLocalIp, DEFAULT_TUN_PREFIX)
                .addDnsServer(primaryDnsIp)
                .apply {
                    if (secondaryDnsIp != null) {
                        addDnsServer(secondaryDnsIp)
                    }
                }

            if (bypassLan) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    builder.addRoute("0.0.0.0", 0)
                    var excludedCount = 0
                    VpnRouteHelper.EXCLUDED_LAN_CGNAT_CIDRS.forEach { rawCidr ->
                        val cidr = rawCidr.normalized()
                        if (!VpnRouteHelper.canPassToVpnBuilder(cidr, isExcludeRoute = true)) {
                            AppLogger.info(
                                TAG,
                                "Omitiendo $cidr en excludeRoute() (manejado nativamente por el sistema)."
                            )
                            return@forEach
                        }
                        val added = runCatching {
                            val mask = VpnRouteHelper.maskForPrefix(cidr.prefixLength)
                            val maskedIp = VpnRouteHelper.longToIpv4(cidr.addressLong and mask)
                            builder.excludeRoute(IpPrefix(InetAddress.getByName(maskedIp), cidr.prefixLength))
                        }.onFailure { err ->
                            AppLogger.warn(
                                TAG,
                                "excludeRoute($cidr) rechazado por el sistema: ${err.message}"
                            )
                        }.isSuccess
                        if (added) excludedCount++
                    }
                    AppLogger.info(
                        TAG,
                        "Bypass LAN/CGNAT activo (Android 13+, $excludedCount prefijos excluidos)"
                    )
                } else {
                    val allowedPublicRoutes = VpnRouteHelper.computeAllowedPublicIpv4Routes()
                    var addedCount = 0
                    allowedPublicRoutes.forEach { rawCidr ->
                        val cidr = rawCidr.normalized()
                        if (!VpnRouteHelper.canPassToVpnBuilder(cidr, isExcludeRoute = false)) {
                            AppLogger.warn(TAG, "Omitiendo ruta CIDR inválida en addRoute(): $cidr")
                            return@forEach
                        }
                        val added = runCatching {
                            val mask = VpnRouteHelper.maskForPrefix(cidr.prefixLength)
                            val maskedIp = VpnRouteHelper.longToIpv4(cidr.addressLong and mask)
                            builder.addRoute(maskedIp, cidr.prefixLength)
                        }.onFailure { err ->
                            AppLogger.warn(
                                TAG,
                                "addRoute($cidr) rechazado por el sistema: ${err.message}"
                            )
                        }.isSuccess
                        if (added) addedCount++
                    }
                    if (addedCount == 0) {
                        AppLogger.warn(TAG, "Ninguna ruta CIDR parcial aceptada; usando fallback 0.0.0.0/0")
                        builder.addRoute("0.0.0.0", 0)
                    } else {
                        AppLogger.info(
                            TAG,
                            "Bypass LAN/CGNAT activo ($addedCount rutas públicas CIDR sin LAN/CGNAT)"
                        )
                    }
                }
            } else {
                builder.addRoute("0.0.0.0", 0)
            }

            if (ipv6FailClosedActive) {
                builder.addAddress("fd89:1122:3344::2", 126)
                builder.addRoute("::", 0)
            }

            val splitPlan = VpnSplitTunnelHelper.computePlan(
                selfPackageName = packageName,
                mode = profile.splitTunnelMode,
                selectedPackages = profile.splitTunnelPackages
            )
            splitPlan.fallbackWarning?.let { AppLogger.warn(TAG, it) }
            splitPlan.disallowedPackages.forEach { pkg ->
                runCatching { builder.addDisallowedApplication(pkg) }.onFailure { err ->
                    AppLogger.warn(TAG, "addDisallowedApplication($pkg) falló: ${err.message}")
                }
            }
            splitPlan.allowedPackages.forEach { pkg ->
                runCatching { builder.addAllowedApplication(pkg) }.onFailure { err ->
                    AppLogger.warn(TAG, "addAllowedApplication($pkg) falló: ${err.message}")
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            builder.establish()
        }.onFailure { err ->
            AppLogger.error(TAG, "Error en VpnService.Builder.establish() (${err.message})", err)
        }.getOrNull()
    }

    private fun startNetworkMonitor(profileId: String, profileName: String) {
        networkMonitor?.stop()
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val coordinator = connMgr.reconnectCoordinator
        val monitor = NetworkMonitor(applicationContext) {
            serviceScope.launch {
                val settings = app.settingsRepository.settings.first()
                if (!settings.autoReconnectOnNetworkChange && !settings.keepTryingToConnect) return@launch
                coordinator.requestReconnect(
                    reason = ReconnectReason.NETWORK_CHANGED,
                    expectedEpoch = coordinator.currentEpoch,
                    profileId = profileId,
                    profileName = profileName
                )
            }
        }
        monitor.onAllNetworksLost = {
            coordinator.onAllNetworksLost()
        }
        monitor.onNetworkReadyForReconnect = {
            coordinator.onNetworkReadyForReconnect()
        }
        monitor.onPhysicalDnsChanged = { _ ->
            updateUnderlyingNetworksIfVpnActive()
        }
        monitor.start()
        networkMonitor = monitor
        connMgr.hasValidConnectivityProvider = { monitor.hasActiveNetworks }
    }

    private fun updateUnderlyingNetworksIfVpnActive() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return
        if (disconnectingFlag || tunInterface == null) return
        val networks = networkMonitor?.currentUnderlyingNetworks() ?: return
        runCatching { setUnderlyingNetworks(networks) }
    }

    private fun resolveCurrentPhysicalDnsList(): List<String> {
        networkMonitor?.currentPhysicalDns()?.let { return it }
        return runCatching {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return emptyList()
            val active = cm.activeNetwork ?: return emptyList()
            val caps = cm.getNetworkCapabilities(active) ?: return emptyList()
            val validNonVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            if (!validNonVpn) return emptyList()
            val lp = cm.getLinkProperties(active) ?: return emptyList()
            lp.dnsServers
                .asSequence()
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .mapNotNull { VpnRouteHelper.sanitizeIpv4Address(it) }
                .filter { VpnRouteHelper.isUsablePublicDnsIpv4(it) }
                .distinct()
                .toList()
        }.getOrDefault(emptyList())
    }

    private suspend fun disconnectInternal(userRequested: Boolean) {
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        connMgr.reconnectCoordinator.lifecycleMutex.withLock {
            disconnectLocked(
                userRequested = userRequested,
                stopNetworkMonitor = true,
                epoch = connMgr.reconnectCoordinator.currentEpoch
            )
        }
        app.applicationScope.launch(Dispatchers.IO) {
            app.catalogSyncRepository.reconcilePendingPrunes()
        }
    }

    private suspend fun disconnectLocked(
        userRequested: Boolean,
        stopNetworkMonitor: Boolean,
        epoch: Long
    ) {
        disconnectingFlag = true
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val currentState = connMgr.connectionState.value
        val profileLabel = when (currentState) {
            is ConnectionState.Connected -> currentState.profileName
            is ConnectionState.Connecting -> currentState.profileName
            is ConnectionState.Preparing -> currentState.profileName
            else -> "Túnel"
        }
        if (userRequested) {
            connMgr.setState(ConnectionState.Disconnecting(profileLabel))
        }
        trafficStallWatchdog?.stop()
        engineStatusWatcherJob?.cancel()
        engineStatusWatcherJob = null
        tuningObserverJob?.cancel()
        tuningObserverJob = null
        wifiShareObserverJob?.cancel()
        wifiShareObserverJob = null
        wifiProxyMutex.withLock {
            runCatching { wifiShareProxy?.close() }
            wifiShareProxy = null
            connMgr.setWifiProxyActivePort(null)
        }
        notificationUpdaterJob?.cancel()
        notificationUpdaterJob = null
        if (stopNetworkMonitor) {
            networkMonitor?.stop()
            networkMonitor = null
            connMgr.hasValidConnectivityProvider = { true }
        }
        runCatching { tunBackend?.stop() }
        tunBackend = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        runCatching { activeDnsManager?.close() }
        activeDnsManager = null
        activeDnsConfig = null
        val oldEngine = activeEngine
        activeEngine = null
        var releasedHolderEngine: TunnelEngine? = null
        connMgr.transportHolder.markStopped(epoch) { holderEngine ->
            releasedHolderEngine = holderEngine
            releaseEngineSafe(holderEngine)
        }
        if (oldEngine != null && oldEngine !== releasedHolderEngine) {
            releaseEngineSafe(oldEngine)
        }
        releaseVpnWakeLock()
        connMgr.clearActiveTunnel(epoch)
        app.statisticsManager.stopSession()
        app.vpnSessionCoordinator.transitionToDisconnected()
        if (userRequested) {
            connMgr.setState(ConnectionState.Disconnected)
        }
    }

    private fun releaseEngineSafe(engine: TunnelEngine) {
        if (engine is SshTunnelEngine) {
            engine.onTransportDead = null
            engine.setChannelTelemetryListener(null)
        }
        runCatching { engine.release() }
    }

    override fun onRevoke() {
        AppLogger.warn(TAG, "Permiso VPN revocado por el sistema operativo.")
        val connMgr = (application as AioTunnelApplication).connectionManager
        connMgr.reconnectCoordinator.onVpnRevoked()
        serviceScope.launch {
            disconnectInternal(userRequested = true)
            stopForegroundAndSelf()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        disconnectingFlag = true
        trafficStallWatchdog?.stop()
        val connMgr = (application as? AioTunnelApplication)?.connectionManager
        connMgr?.reconnectCoordinator?.registerExecutor(null)
        connMgr?.onStopWatchdogRequested = null
        connMgr?.hasValidConnectivityProvider = { true }
        engineStatusWatcherJob?.cancel()
        tuningObserverJob?.cancel()
        wifiShareObserverJob?.cancel()
        runCatching { wifiShareProxy?.close() }
        wifiShareProxy = null
        notificationUpdaterJob?.cancel()
        networkMonitor?.stop()
        networkMonitor = null
        val activeBackend = tunBackend
        tunBackend = null
        if (activeBackend != null) {
            runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(800L) { activeBackend.stop() }
                }
            }
        }
        runCatching { tunInterface?.close() }
        tunInterface = null
        runCatching { activeDnsManager?.close() }
        activeDnsManager = null
        val oldEngine = activeEngine
        activeEngine = null
        var releasedHolderEngine: TunnelEngine? = null
        if (connMgr != null) {
            connMgr.transportHolder.markStopped(connMgr.reconnectCoordinator.currentEpoch) { holderEngine ->
                releasedHolderEngine = holderEngine
                releaseEngineSafe(holderEngine)
            }
        }
        if (oldEngine != null && oldEngine !== releasedHolderEngine) {
            releaseEngineSafe(oldEngine)
        }
        releaseVpnWakeLock()
        connMgr?.clearActiveTunnel(connMgr.reconnectCoordinator.currentEpoch)
        val aioApp = application as? AioTunnelApplication
        aioApp?.vpnSessionCoordinator?.transitionToDisconnected()
        aioApp?.applicationScope?.launch(Dispatchers.IO) {
            aioApp.catalogSyncRepository.reconcilePendingPrunes()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireVpnWakeLock() {
        synchronized(wakeLockMutex) {
            val existing = wakeLock
            if (existing != null && existing.isHeld) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = existing ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
            }.also { wakeLock = it }
            if (!wl.isHeld) {
                @Suppress("WakelockTimeout")
                wl.acquire()
                AppLogger.info(TAG, "WakeLock acquire (CPU activa en segundo plano)")
            }
        }
    }

    private fun releaseVpnWakeLock() {
        synchronized(wakeLockMutex) {
            val wl = wakeLock ?: return
            if (wl.isHeld) {
                runCatching { wl.release() }
                AppLogger.info(TAG, "WakeLock release")
            }
            wakeLock = null
        }
    }

    private fun stopForegroundAndSelf() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun promoteToForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun startNotificationTicker(profileName: String) {
        notificationUpdaterJob?.cancel()
        notificationUpdaterJob = serviceScope.launch {
            val app = application as AioTunnelApplication
            while (isActive) {
                delay(2000L)
                val showSpeed = app.settingsRepository.settings.first().showSpeedInNotification
                val stats = app.statisticsManager.stats.value
                val text = if (showSpeed) {
                    "$profileName · ↓ ${formatSpeed(stats.downloadBytesPerSec)} · ↑ ${formatSpeed(stats.uploadBytesPerSec)}"
                } else {
                    "$profileName · Túnel cifrado activo"
                }
                updateNotification(text)
            }
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val launchPi = PendingIntent.getActivity(
            this, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val disconnectIntent = Intent(this, AioVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPi = PendingIntent.getService(
            this, 1, disconnectIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(launchPi)
            .addAction(0, getString(R.string.vpn_action_disconnect), disconnectPi)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.vpn_notification_channel_desc)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1_048_576 -> String.format("%.1f MB/s", bytesPerSec / 1_048_576.0)
        bytesPerSec >= 1024 -> String.format("%.1f KB/s", bytesPerSec / 1024.0)
        else -> "$bytesPerSec B/s"
    }

    fun getSystemVpnLockdownStatus(sdkInt: Int = Build.VERSION.SDK_INT): SystemVpnLockdownStatus =
        readSystemVpnLockdownStatus(this, sdkInt)

    enum class SystemVpnCapabilityState {
        ENABLED,
        DISABLED,
        UNKNOWN
    }

    data class SystemVpnLockdownStatus(
        val alwaysOn: SystemVpnCapabilityState,
        val lockdownEnabled: SystemVpnCapabilityState
    )

    companion object {
        private const val TAG = "AioVpnService"
        private const val WAKE_LOCK_TAG = "AioTunnelVpn::VpnWakeLock"
        private const val DEFAULT_TUN_IPV4 = "10.89.0.2"
        private const val DEFAULT_TUN_PREFIX = 30
        const val CHANNEL_ID = "aio_vpn_status_channel"
        const val NOTIFICATION_ID = 4107
        const val ACTION_CONNECT = "com.example.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.example.vpn.ACTION_DISCONNECT"
        const val EXTRA_PROFILE_ID = "extra_profile_id"
        const val EXTRA_EXPECTED_EPOCH = "extra_expected_epoch"
        const val EXTRA_SESSION_REQUEST_ID = "extra_session_request_id"

        fun readSystemVpnLockdownStatus(
            vpnService: VpnService,
            sdkInt: Int = Build.VERSION.SDK_INT
        ): SystemVpnLockdownStatus {
            if (sdkInt < Build.VERSION_CODES.Q) {
                return SystemVpnLockdownStatus(
                    alwaysOn = SystemVpnCapabilityState.UNKNOWN,
                    lockdownEnabled = SystemVpnCapabilityState.UNKNOWN
                )
            }
            val alwaysOnState = runCatching {
                if (vpnService.isAlwaysOn) SystemVpnCapabilityState.ENABLED else SystemVpnCapabilityState.DISABLED
            }.getOrElse { SystemVpnCapabilityState.UNKNOWN }
            val lockdownState = runCatching {
                if (vpnService.isLockdownEnabled) SystemVpnCapabilityState.ENABLED else SystemVpnCapabilityState.DISABLED
            }.getOrElse { SystemVpnCapabilityState.UNKNOWN }
            return SystemVpnLockdownStatus(
                alwaysOn = alwaysOnState,
                lockdownEnabled = lockdownState
            )
        }
    }
}
