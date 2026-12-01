package com.example.vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.AioTunnelApplication
import com.example.MainActivity
import com.example.R
import com.example.core.logger.AppLogger
import com.example.core.network.VpnRouteHelper
import com.example.core.network.VpnSplitTunnelHelper
import com.example.domain.models.AppSettings
import com.example.domain.models.ConnectionState
import com.example.domain.models.ServerMessageMode
import com.example.domain.models.TunEngineMode
import com.example.domain.models.TunReconnectPolicy
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.TransportDropCause
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelTransportHolder
import com.example.engines.proxy.WifiShareProxyServer
import com.example.engines.ssh.SshTunnelEngine
import com.example.vpn.monitor.NetworkMonitor
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.HevTunBackend
import com.example.vpn.tun.KotlinTunBackend
import com.example.vpn.tun.TunBackendStartResult
import com.example.vpn.tun.TunPacketBackend
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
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

class AioVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val vpnLifecycleMutex = Mutex()
    private val wifiProxyMutex = Mutex()
    private var tunInterface: ParcelFileDescriptor? = null
    private var tunBackend: TunPacketBackend? = null
    private var activeEngine: TunnelEngine? = null
    private var networkMonitor: NetworkMonitor? = null
    private var wifiShareProxy: WifiShareProxyServer? = null
    private var wifiShareObserverJob: Job? = null
    private var tuningObserverJob: Job? = null
    private var engineStatusWatcherJob: Job? = null
    private var notificationUpdaterJob: Job? = null
    private var activeProfileId: String? = null
    private var reconnectAttempt = 0
    private var disconnectingFlag = false
    private val wakeLockMutex = Any()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                serviceScope.launch {
                    (application as AioTunnelApplication).connectionManager.markUserStopped()
                    disconnectInternal(userRequested = true)
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_CONNECT, null -> {
                val requestedProfileId = intent?.getStringExtra(EXTRA_PROFILE_ID)
                promoteToForeground("Preparando túnel VPN...")
                serviceScope.launch {
                    val app = application as AioTunnelApplication
                    val profileId = requestedProfileId
                        ?: app.settingsRepository.settings.first().selectedProfileId
                    if (profileId == null) {
                        app.connectionManager.reportError("No hay ningún perfil seleccionado para Always-on o conexión rápida.")
                        stopForegroundAndSelf()
                        return@launch
                    }
                    connectProfile(profileId)
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun connectProfile(profileId: String) = vpnLifecycleMutex.withLock {
        val app = application as AioTunnelApplication
        val connMgr = app.connectionManager
        val statsMgr = app.statisticsManager
        if (connMgr.userRequestedStop) {
            stopForegroundAndSelf()
            return@withLock
        }

        val profile = app.profileRepository.getProfile(profileId)
        if (profile == null) {
            connMgr.reportError("El perfil seleccionado ya no existe.")
            stopForegroundAndSelf()
            return@withLock
        }
        val secrets = app.profileRepository.getSecrets(profile.id)
        val appSettings = app.settingsRepository.settings.first()
        val timeoutMs = appSettings.connectionTimeoutSeconds.coerceIn(1, 999) * 1_000

        disconnectLocked(userRequested = false)
        activeProfileId = profile.id
        disconnectingFlag = false

        connMgr.setState(ConnectionState.Preparing(profile.name))
        updateNotification("Preparando ${profile.name} (${profile.protocol.badgeCode})...")

        val engine = app.engineFactory.createForProtocol(profile.protocol)
        if (engine is SshTunnelEngine) {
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
            }
        )
        val dnsConfig = DnsManager.resolveActiveDnsConfig(profile, appSettings)

        val adaptiveResult = if (appSettings.adaptiveAutoTuningEnabled) {
            app.adaptiveNetworkTuner.computeForSettings(appSettings)
        } else {
            null
        }
        val tuningConfig = adaptiveResult?.effectiveConfig ?: appSettings.toEngineTuningConfig()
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
        AppLogger.info(
            TAG,
            adaptiveResult?.summaryText ?: "Ajuste manual · Ventana ${tuningConfig.sshWindowKb} KB, Búfer ${tuningConfig.transferBufferKb} KB"
        )

        connMgr.setState(ConnectionState.Connecting(profile.name, "Autenticando ${profile.host}:${profile.port}"))
        updateNotification("Conectando a ${profile.host}:${profile.port}...")

        val startResult = engine.start(profile, secrets)
        if (startResult.isFailure) {
            val errMsg = startResult.exceptionOrNull()?.message ?: "No se pudo iniciar el motor de túnel."
            AppLogger.error(TAG, "Conexión fallida para ${profile.name}: $errMsg")
            (engine as? SshTunnelEngine)?.setChannelTelemetryListener(null)
            engine.release()
            dnsManager.close()
            connMgr.clearActiveTunnel()
            connMgr.handleUnexpectedDisconnectOrFailure(profile.id, profile.name, errMsg)
            stopForegroundAndSelf()
            return@withLock
        }

        // Establish Android TUN interface AFTER engine authentication succeeds
        val effectiveBypassLan = !appSettings.strictKillSwitch && appSettings.bypassLan && profile.bypassLan
        val useHevCandidate = appSettings.tunEngineMode == TunEngineMode.HEV_NATIVE &&
            engine.supportsLocalSocks5Upstream &&
            engine.getLocalSocks5Upstream() != null
        if (appSettings.tunEngineMode == TunEngineMode.HEV_NATIVE && !useHevCandidate) {
            AppLogger.info(
                TAG,
                "Motor Hev omitido para ${engine.engineName} (sin soporte SOCKS5 local); usando KotlinTunBackend."
            )
        }
        // Strict IPv6 policy: keep IPv6 disabled when Hev is selected until full IPv6 upstream + DNSv6 + routes are verified.
        val effectiveEnableIpv6 = profile.enableIpv6 && !useHevCandidate
        val tunFd = establishTunInterface(profile, dnsConfig, effectiveBypassLan, effectiveEnableIpv6)
        if (tunFd == null) {
            (engine as? SshTunnelEngine)?.setChannelTelemetryListener(null)
            engine.stop()
            engine.release()
            dnsManager.close()
            connMgr.clearActiveTunnel()
            val errMsg = "Android rechazó la creación de la interfaz TUN (verifica permisos VPN)."
            connMgr.handleUnexpectedDisconnectOrFailure(profile.id, profile.name, errMsg)
            stopForegroundAndSelf()
            return@withLock
        }

        tunInterface = tunFd
        activeEngine = engine
        reconnectAttempt = 0
        statsMgr.startSession()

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
                }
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
                is TunBackendStartResult.Started -> {
                    selectedBackend = hevBackend
                }
                is TunBackendStartResult.Failed -> {
                    if (!res.originalTunFdIntact) {
                        val errMsg = "Error crítico al iniciar HevTunBackend (${res.reason}); abortando para proteger el TUN."
                        AppLogger.error(TAG, errMsg, res.cause)
                        disconnectLocked(userRequested = false)
                        connMgr.handleUnexpectedDisconnectOrFailure(profile.id, profile.name, errMsg)
                        stopForegroundAndSelf()
                        return@withLock
                    }
                    AppLogger.warn(TAG, "HevTunBackend no disponible (${res.reason}); activando respaldo KotlinTunBackend.")
                }
            }
        }

        if (selectedBackend == null) {
            val kotlinBackend = kotlinBackendFactory()
            when (val res = kotlinBackend.start(tunFd)) {
                is TunBackendStartResult.Started -> {
                    selectedBackend = kotlinBackend
                }
                is TunBackendStartResult.Failed -> {
                    val errMsg = res.reason
                    AppLogger.error(TAG, "No se pudo iniciar KotlinTunBackend: $errMsg", res.cause)
                    disconnectLocked(userRequested = false)
                    connMgr.handleUnexpectedDisconnectOrFailure(profile.id, profile.name, errMsg)
                    stopForegroundAndSelf()
                    return@withLock
                }
            }
        }

        tunBackend = selectedBackend
        AppLogger.info(TAG, "Plano de datos TUN activo: ${selectedBackend.backendName}")
        connMgr.setActiveTunnel(engine, dnsConfig)
        connMgr.setLocalSocksPort(engine.getLocalSocksPort())
        connMgr.resetRetryCounter()

        startNetworkMonitor(profile.id)
        startWifiProxyObserver(engine, dnsManager, statsMgr, connMgr, profile.bypassLan)
        startEngineDropWatcher(engine, profile.id, profile.name, connMgr)

        val originalBanner = if (profile.serverMessageMode == ServerMessageMode.ORIGINAL) {
            engine.getServerBanner()
        } else {
            null
        }
        connMgr.setState(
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
            "Túnel activo (DNS1=${dnsConfig.primaryDns}, DNS2=${dnsConfig.secondaryDns}, modo=${dnsConfig.dnsMode.name}, timeout=${appSettings.connectionTimeoutSeconds}s)"
        )
        if (appSettings.wakeLockEnabled) {
            acquireVpnWakeLock()
        }
        updateNotification("Conectado · ${profile.name} (${profile.protocol.badgeCode})")
        startNotificationTicker(profile.name)

        // Probe real exit IP + geolocation + latency asynchronously without blocking tunnel
        serviceScope.launch(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            val exitInfo = dnsManager.fetchExitIpInfoThroughTunnel(engine)
            val measuredLatency = if (exitInfo != null) System.currentTimeMillis() - t0 else profile.lastLatencyMs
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
                if (measuredLatency != null) {
                    app.profileRepository.updateLatency(profile.id, measuredLatency)
                    app.adaptiveNetworkTuner.recordDataMetrics(rttMs = measuredLatency)
                }
            }
        }
    }

    private fun startWifiProxyObserver(
        engine: TunnelEngine,
        dnsManager: DnsManager,
        statsMgr: com.example.core.stats.StatisticsManager,
        connMgr: com.example.core.connection.ConnectionManager,
        profileBypassLan: Boolean
    ) {
        tuningObserverJob?.cancel()
        wifiShareObserverJob?.cancel()
        val app = application as AioTunnelApplication
        val bypassFlag = AtomicBoolean(profileBypassLan)
        val currentTuningRef = AtomicReference(com.example.domain.models.EngineTuningConfig())

        // 1. Live engine/router/DNS tuning observer (decoupled from Wi-Fi Proxy socket lifecycle)
        tuningObserverJob = serviceScope.launch(Dispatchers.IO) {
            var lastSeenSettings: com.example.domain.models.AppSettings? = null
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
                    if (!disconnectingFlag && activeEngine === engine) {
                        engine.updateTuning(tuning)
                        tunBackend?.updateTuning(tuning)
                        dnsManager.updateTuning(tuning)
                        if (settings.wakeLockEnabled) {
                            acquireVpnWakeLock()
                        } else {
                            releaseVpnWakeLock()
                        }
                    }
                }
        }

        // 2. Dedicated Wi-Fi Share Proxy lifecycle observer (only reacts to proxy config changes, never tuner refreshes)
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
                        if (disconnectingFlag || activeEngine !== engine) return@withLock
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
                            openTunnel = { host, port -> engine.openTcpTunnel(host, port) },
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
        profileId: String,
        profileName: String,
        connMgr: com.example.core.connection.ConnectionManager
    ) {
        engineStatusWatcherJob?.cancel()
        engineStatusWatcherJob = serviceScope.launch {
            engine.status.collect { st ->
                if (!disconnectingFlag &&
                    !connMgr.userRequestedStop &&
                    activeEngine === engine &&
                    (st == EngineStatus.ERROR || st == EngineStatus.IDLE)
                ) {
                    AppLogger.warn(TAG, "El motor del túnel se detuvo inesperadamente ($st).")
                    disconnectInternal(userRequested = false)
                    connMgr.handleUnexpectedDisconnectOrFailure(
                        profileId = profileId,
                        profileName = profileName,
                        reason = "Conexión interrumpida"
                    )
                    stopForegroundAndSelf()
                }
            }
        }
    }

    private fun establishTunInterface(
        profile: TunnelProfile,
        dnsConfig: DnsManager.ResolvedDnsConfig,
        bypassLan: Boolean,
        enableIpv6: Boolean
    ): ParcelFileDescriptor? {
        return runCatching {
            val tunLocalIp = VpnRouteHelper.sanitizeIpv4Address(DEFAULT_TUN_IPV4) ?: DEFAULT_TUN_IPV4
            val primaryDnsIp = VpnRouteHelper.sanitizeIpv4Address(dnsConfig.primaryDns)
                ?: DnsManager.DEFAULT_PRIMARY_DNS
            val secondaryDnsIp = VpnRouteHelper.sanitizeIpv4Address(dnsConfig.secondaryDns)
                ?.takeIf { it != primaryDnsIp }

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

            if (enableIpv6) {
                runCatching {
                    builder.addAddress("fd89:1122:3344::2", 126)
                    builder.addRoute("::", 0)
                }.onFailure { err ->
                    AppLogger.warn(TAG, "No se pudo añadir ruta IPv6 al TUN: ${err.message}")
                }
            }

            // Per-app Split Tunneling (mutually exclusive: never mix addAllowedApplication & addDisallowedApplication)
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

    private fun startNetworkMonitor(profileId: String) {
        networkMonitor?.stop()
        val monitor = NetworkMonitor(applicationContext) {
            serviceScope.launch {
                val app = application as AioTunnelApplication
                val settings = app.settingsRepository.settings.first()
                if (!settings.autoReconnectOnNetworkChange && !settings.keepTryingToConnect) return@launch
                if (app.connectionManager.userRequestedStop) return@launch
                if (reconnectAttempt >= 5) {
                    AppLogger.warn(TAG, "Límite de reconexión por cambio de red alcanzado.")
                    return@launch
                }
                reconnectAttempt++
                val profileName = app.profileRepository.getProfile(profileId)?.name ?: "Túnel"
                app.connectionManager.setState(
                    ConnectionState.Reconnecting(profileName, reconnectAttempt, "Cambio de red")
                )
                disconnectInternal(userRequested = false)
                delay(1200L)
                connectProfile(profileId)
            }
        }
        monitor.start()
        networkMonitor = monitor
    }

    private suspend fun disconnectInternal(userRequested: Boolean) = vpnLifecycleMutex.withLock {
        disconnectLocked(userRequested)
    }

    private suspend fun disconnectLocked(userRequested: Boolean) {
        disconnectingFlag = true
        val app = application as AioTunnelApplication
        val currentState = app.connectionManager.connectionState.value
        val profileLabel = when (currentState) {
            is ConnectionState.Connected -> currentState.profileName
            is ConnectionState.Connecting -> currentState.profileName
            is ConnectionState.Preparing -> currentState.profileName
            else -> "Túnel"
        }
        if (userRequested) {
            app.connectionManager.setState(ConnectionState.Disconnecting(profileLabel))
        }
        engineStatusWatcherJob?.cancel()
        engineStatusWatcherJob = null
        tuningObserverJob?.cancel()
        tuningObserverJob = null
        wifiShareObserverJob?.cancel()
        wifiShareObserverJob = null
        wifiProxyMutex.withLock {
            runCatching { wifiShareProxy?.close() }
            wifiShareProxy = null
            app.connectionManager.setWifiProxyActivePort(null)
        }
        notificationUpdaterJob?.cancel()
        notificationUpdaterJob = null
        networkMonitor?.stop()
        networkMonitor = null
        runCatching { tunBackend?.stop() }
        tunBackend = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        (activeEngine as? SshTunnelEngine)?.setChannelTelemetryListener(null)
        runCatching {
            activeEngine?.stop()
            activeEngine?.release()
        }
        activeEngine = null
        releaseVpnWakeLock()
        app.connectionManager.clearActiveTunnel()
        app.statisticsManager.stopSession()
        if (userRequested) {
            app.connectionManager.setState(ConnectionState.Disconnected)
        }
    }

    override fun onRevoke() {
        AppLogger.warn(TAG, "Permiso VPN revocado por el sistema operativo.")
        serviceScope.launch {
            (application as AioTunnelApplication).connectionManager.markUserStopped()
            disconnectInternal(userRequested = true)
            stopForegroundAndSelf()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        disconnectingFlag = true
        engineStatusWatcherJob?.cancel()
        tuningObserverJob?.cancel()
        wifiShareObserverJob?.cancel()
        runCatching { wifiShareProxy?.close() }
        wifiShareProxy = null
        notificationUpdaterJob?.cancel()
        networkMonitor?.stop()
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
        (activeEngine as? SshTunnelEngine)?.setChannelTelemetryListener(null)
        runCatching { activeEngine?.release() }
        activeEngine = null
        releaseVpnWakeLock()
        (application as? AioTunnelApplication)?.connectionManager?.clearActiveTunnel()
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
    }
}
