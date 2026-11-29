package com.example.core.network

import com.example.core.logger.AppLogger
import com.example.core.stats.StatisticsManager
import com.example.domain.models.AppSettings
import com.example.domain.models.BotSupervisorMode
import com.example.domain.models.DnsMode
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.TunnelBotCallbacks
import com.example.engines.adapter.TunnelEngine
import com.example.vpn.tun.DnsManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Sanitizes any Bot diagnostic summary before copying to clipboard so that credentials
 * (username, password, key passphrases, PEM keys) and HTTP/WebSocket payloads never leak.
 */
object BotDiagnosticSanitizer {

    private val authHeaderRegex = Regex("(?im)^\\s*(?:authorization|proxy-authorization)\\s*:\\s*.*$")
    private val keyValueSecretRegex = Regex("(?i)(password|passphrase|pwd|secret|token|user|username)\\s*[:=]\\s*[^\\s,;\\]\\)]+")
    private val pemBlockRegex = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----")

    fun sanitizeSummary(
        rawSummary: String,
        activeProfile: TunnelProfile? = null,
        activeSecrets: ProfileSecrets? = null
    ): String {
        var sanitized = rawSummary

        val sensitiveTokens = buildList {
            activeProfile?.username?.takeIf { it.isNotBlank() }?.let { add(it to "<USER_REDACTED>") }
            activeProfile?.jumpUsername?.takeIf { it.isNotBlank() }?.let { add(it to "<JUMP_USER_REDACTED>") }
            activeProfile?.rawHttpPayload?.takeIf { it.isNotBlank() }?.let { payload ->
                add(payload to "<PAYLOAD_REDACTED>")
                payload.split('\r', '\n')
                    .map { it.trim() }
                    .filter { it.length >= 6 }
                    .forEach { line -> add(line to "<PAYLOAD_LINE_REDACTED>") }
            }
            activeSecrets?.password?.takeIf { it.isNotBlank() }?.let { add(it to "<PASS_REDACTED>") }
            activeSecrets?.jumpPassword?.takeIf { it.isNotBlank() }?.let { add(it to "<JUMP_PASS_REDACTED>") }
            activeSecrets?.keyPassphrase?.takeIf { it.isNotBlank() }?.let { add(it to "<PASSPHRASE_REDACTED>") }
            activeSecrets?.privateKeyPem?.takeIf { it.isNotBlank() }?.let { add(it to "<KEY_REDACTED>") }
            activeSecrets?.jumpPrivateKeyPem?.takeIf { it.isNotBlank() }?.let { add(it to "<JUMP_KEY_REDACTED>") }
        }.sortedByDescending { it.first.length }

        for ((secret, replacement) in sensitiveTokens) {
            sanitized = sanitized.replace(secret, replacement)
        }

        sanitized = pemBlockRegex.replace(sanitized, "<PRIVATE_KEY_REDACTED>")
        sanitized = authHeaderRegex.replace(sanitized, "<AUTH_HEADER_REDACTED>")
        sanitized = keyValueSecretRegex.replace(sanitized) { match ->
            val key = match.groupValues[1]
            "$key=<REDACTED>"
        }
        return sanitized
    }
}

/**
 * Passive "Black Box" observer that captures and deduplicates unexpected WARN/ERROR logs from
 * core transport components while excluding anomalies already handled by the 5 Bot rules.
 */
class BotBlackBoxRecorder(
    private val snapshotProvider: () -> String
) : AppLogger.LogObserver {

    data class AnomalySummary(
        val signature: String,
        val count: Int,
        val lastSnapshot: String
    )

    private val lock = Any()
    private val records = LinkedHashMap<String, AnomalySummary>()

    override fun onLogEmitted(entry: LogEntry) {
        if (entry.level != LogLevel.WARN && entry.level != LogLevel.ERROR) return
        if (entry.tag !in MONITORED_TAGS) return
        if (isAlreadyHandledByBotRules(entry.message)) return

        val normalized = normalizeErrorSignature(entry.message)
        val signature = "[${entry.tag}] $normalized"
        val snapshot = snapshotProvider()

        synchronized(lock) {
            val prev = records[signature]
            records[signature] = AnomalySummary(
                signature = signature,
                count = (prev?.count ?: 0) + 1,
                lastSnapshot = snapshot
            )
        }
    }

    fun getCapturedAnomalies(): List<AnomalySummary> = synchronized(lock) {
        records.values.sortedByDescending { it.count }
    }

    fun formatForSessionSummary(): List<String> {
        val list = getCapturedAnomalies()
        if (list.isEmpty()) return listOf("Ninguna (100% controlado)")
        return list.map { "${it.signature} (x${it.count}) · [${it.lastSnapshot}]" }
    }

    companion object {
        private val MONITORED_TAGS = setOf(
            "SshTunnelEngine",
            "TunPacketRouter",
            "DnsManager",
            "RawTcpPayloadExecutor",
            "AioVpnService"
        )

        private val repeatSuffixRegex = Regex("""\s*\(\+\d+\s+repetidos\)$""")
        private val ipv4Regex = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")
        private val portRegex = Regex(""":\d{2,5}\b""")
        private val msRegex = Regex("""\b\d+\s*ms\b""")

        internal fun isAlreadyHandledByBotRules(message: String): Boolean {
            if (message.contains("[BOT IA]")) return true
            val lower = message.lowercase()
            return lower.contains("cola de canales ssh saturada") ||
                lower.contains("canal ssh rechazado") ||
                lower.contains("no se pudo abrir canal ssh") ||
                lower.contains("channelopenexception") ||
                lower.contains("udpgw") ||
                lower.contains("unknownhostexception") ||
                lower.contains("fallo dns al resolver") ||
                lower.contains("falló consulta dns") ||
                lower.contains("timeout dns") ||
                lower.contains("dns tcp") ||
                lower.contains("reintento automático")
        }

        internal fun normalizeErrorSignature(message: String): String {
            var clean = message.trim()
            clean = repeatSuffixRegex.replace(clean, "")
            clean = ipv4Regex.replace(clean, "<IP>")
            clean = portRegex.replace(clean, ":<PORT>")
            clean = msRegex.replace(clean, "<MS>ms")
            if (clean.length > 96) {
                clean = clean.take(96).trimEnd() + "…"
            }
            return clean
        }
    }
}

/**
 * Deterministic closed-loop telemetry supervisor ("IA Local") that optimizes transport parameters
 * every 1.5s while the VPN is connected without ever modifying profile credentials or payload.
 */
class BotSupervisorSession(
    private val engine: TunnelEngine,
    private val dnsManager: DnsManager,
    private val statisticsManager: StatisticsManager,
    private val originalDnsConfig: DnsManager.ResolvedDnsConfig,
    private val settingsProvider: () -> AppSettings,
    private val hardwareProvider: () -> HardwareProfile,
    private val signalProvider: () -> SignalSnapshot,
    initialConfig: EngineTuningConfig,
    private val onUpdateEngineTuning: (EngineTuningConfig) -> Unit,
    private val onUpdateDnsConfig: (DnsManager.ResolvedDnsConfig) -> Unit,
    private val onDisableUdpgw: () -> Unit,
    private val onLiveConfigChanged: (EngineTuningConfig, String) -> Unit,
    private val onRestartTunnelSession: suspend (String) -> Unit,
    private val onSessionSummaryFinalized: (String) -> Unit,
    private val timeProviderMs: () -> Long = { System.currentTimeMillis() }
) : TunnelBotCallbacks, DnsManager.DnsTelemetryListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loopLock = Any()
    private val stopped = AtomicBoolean(false)
    private val udpgwDisableEmitted = AtomicBoolean(false)
    private val restartDispatched = AtomicBoolean(false)

    private var loopJob: Job? = null

    @Volatile
    private var activeDnsConfig: DnsManager.ResolvedDnsConfig = originalDnsConfig

    @Volatile
    private var activeConfig: EngineTuningConfig = initialConfig

    @Volatile
    private var currentChannelCap: Int = initialConfig.clampedConcurrency

    @Volatile
    private var currentTunQueueCap: Int = initialConfig.clampedTunQueueCapacity.coerceIn(48, 96)

    @Volatile
    private var detectedVpsCeiling: Int? = null

    @Volatile
    private var isUsingFallbackDns: Boolean = false

    @Volatile
    private var udpgwDisabledForSession: Boolean = false

    private var lastRejectionMs: Long = 0L
    private var lastPrimaryProbeMs: Long = 0L
    private var adjustmentsCount: Int = 0
    private var dnsSwitchesCount: Int = 0

    // Zombie detector tracking (Rule 5)
    private var lastTxBytes: Long = 0L
    private var lastRxBytes: Long = 0L
    private var zombieStartMs: Long = 0L
    private var keepAliveSentAtMs: Long = 0L

    // Rule 3 sliding window of primary DNS failures (within 8 seconds)
    private val dnsFailureTimestamps = ArrayDeque<Long>()

    private val blackBox = BotBlackBoxRecorder {
        val activeCh = runCatching { engine.activeChannelCountSnapshot() }.getOrDefault(0)
        "canales=$activeCh/$currentChannelCap, win=${activeConfig.sshWindowKb}KB, buf=${activeConfig.transferBufferKb}KB, cola=$currentTunQueueCap, dns=${activeDnsConfig.primaryDns}"
    }

    fun start(startLoop: Boolean = true) {
        val settings = settingsProvider()
        activeConfig = buildModeConfig(
            mode = settings.botSupervisorMode,
            channelCap = initialChannelsForMode(settings.botSupervisorMode, settings),
            queueCap = initialQueueForMode(settings.botSupervisorMode),
            hardware = hardwareProvider(),
            signal = signalProvider()
        )
        currentChannelCap = activeConfig.clampedConcurrency
        currentTunQueueCap = activeConfig.clampedTunQueueCapacity.coerceIn(48, 96)

        val stats = statisticsManager.stats.value
        lastTxBytes = stats.bytesSent
        lastRxBytes = stats.bytesReceived

        AppLogger.addObserver(blackBox)
        engine.setBotCallbacks(this)
        dnsManager.telemetryListener = this

        pushConfigUpdate("Calibración inicial (${settings.botSupervisorMode.label})")
        logBot(
            "Bot Supervisor activo (${settings.botSupervisorMode.label}): " +
                "canales=$currentChannelCap, win=${activeConfig.sshWindowKb}KB, " +
                "buf=${activeConfig.transferBufferKb}KB, cola=$currentTunQueueCap, DNS=${activeDnsConfig.primaryDns}."
        )

        if (!engine.isUdpgwAvailable()) {
            onUdpgwUnavailable(7300)
        }

        if (startLoop) {
            loopJob = scope.launch {
                while (isActive && !stopped.get()) {
                    delay(BOT_TICK_INTERVAL_MS)
                    if (!stopped.get()) {
                        evaluateTick()
                    }
                }
            }
        }
    }

    override fun onInitialDnsFallback(host: String, resolvedIp: String, resolverUsed: String) {
        if (stopped.get()) return
        adjustmentsCount++
        logBot("DNS inicial del sistema demoró; $host resuelto vía $resolverUsed ($resolvedIp) sin penalizar velocidad.")
    }

    override fun onChannelSaturation(activeChannels: Int, maxChannels: Int, reason: String) {
        if (stopped.get()) return
        val settings = settingsProvider()
        if (!settings.adaptiveAutoTuningEnabled) return

        val evicted = runCatching { engine.evictIdleChannels(minIdleMs = 1_000L) }.getOrDefault(0)
        val now = timeProviderMs()

        synchronized(loopLock) {
            val observedCeiling = when {
                activeChannels >= 8 -> activeChannels
                maxChannels >= 8 -> maxChannels
                else -> currentChannelCap
            }
            val prevCeiling = detectedVpsCeiling
            detectedVpsCeiling = if (prevCeiling == null) observedCeiling else minOf(prevCeiling, observedCeiling)

            val newCap = (observedCeiling - 2).coerceIn(MIN_BOT_CHANNELS, MAX_BOT_CHANNELS)
            currentChannelCap = newCap
            lastRejectionMs = now
            adjustmentsCount++

            // Rule 2: Keep sshWindowKb = 512, transferBufferKb = 32, tcpNoDelay = true for peak speed!
            activeConfig = activeConfig.copy(
                maxConcurrentSshChannels = newCap,
                sshWindowKb = 512,
                transferBufferKb = 32,
                tcpNoDelay = true,
                immediateFlush = true,
                sshCompression = false
            )
            pushConfigUpdate("Tope VPS aprendido=$newCap")
        }

        logBot(
            "Saturación de canales SSH ($reason). Evictados $evicted inactivo(s); " +
                "tope fijado en $currentChannelCap (win=512KB, buf=32KB, TCP_NODELAY=ON)."
        )
    }

    override fun onUdpgwUnavailable(udpgwPort: Int) {
        if (stopped.get()) return
        if (!udpgwDisableEmitted.compareAndSet(false, true)) return
        udpgwDisabledForSession = true
        adjustmentsCount++
        onDisableUdpgw()
        logBot("UDPGW :$udpgwPort no disponible; deshabilitado por toda la sesión (fallback TCP silencioso para QUIC/UDP).")
    }

    override fun onDnsServerFailure(serverIp: String, reason: String) {
        if (stopped.get()) return
        val settings = settingsProvider()
        if (!settings.adaptiveAutoTuningEnabled || !settings.botAutoDnsFallbackEnabled) return

        val cleanIp = serverIp.trim()
        val now = timeProviderMs()
        var switchToGoogle = false
        var failCount = 0

        synchronized(loopLock) {
            if (isUsingFallbackDns) return
            if (cleanIp == GOOGLE_PRIMARY_DNS || cleanIp == GOOGLE_SECONDARY_DNS) return
            if (cleanIp != activeDnsConfig.primaryDns && cleanIp != originalDnsConfig.primaryDns) return

            dnsFailureTimestamps.addLast(now)
            while (dnsFailureTimestamps.isNotEmpty() && (now - dnsFailureTimestamps.first()) > DNS_FAILURE_WINDOW_MS) {
                dnsFailureTimestamps.removeFirst()
            }
            failCount = dnsFailureTimestamps.size
            if (failCount >= 2) {
                switchToGoogle = true
                isUsingFallbackDns = true
                lastPrimaryProbeMs = now
                dnsSwitchesCount++
                adjustmentsCount++
                activeDnsConfig = buildGoogleFallbackConfig(originalDnsConfig)
            }
        }

        if (switchToGoogle) {
            val newCfg = activeDnsConfig
            onUpdateDnsConfig(newCfg)
            logBot(
                "DNS primario ${originalDnsConfig.primaryDns} registró $failCount fallos en <8s ($reason). " +
                    "Fallback en vivo a ${newCfg.primaryDns}/${newCfg.secondaryDns} sin reiniciar SSH."
            )
        }
    }

    override fun onDnsServerSuccess(serverIp: String) {
        if (stopped.get()) return
        synchronized(loopLock) {
            if (!isUsingFallbackDns && serverIp.trim() == originalDnsConfig.primaryDns) {
                dnsFailureTimestamps.clear()
            }
        }
    }

    /**
     * Executes a single closed-loop telemetry evaluation tick (called every 1.5s while connected,
     * and directly invokable from deterministic unit tests).
     */
    suspend fun evaluateTick() {
        if (stopped.get()) return
        val settings = settingsProvider()
        if (!settings.adaptiveAutoTuningEnabled) return

        val now = timeProviderMs()
        val stats = statisticsManager.stats.value

        // 1) Shared-VPS gradual recovery (+2 channels after 25s without rejections)
        var recoveredChannelsTo: Int? = null
        synchronized(loopLock) {
            val targetMax = maxChannelsForMode(settings.botSupervisorMode)
            if (detectedVpsCeiling != null &&
                currentChannelCap < targetMax &&
                lastRejectionMs > 0L &&
                (now - lastRejectionMs) >= CHANNEL_RECOVERY_INTERVAL_MS
            ) {
                currentChannelCap = (currentChannelCap + 2).coerceAtMost(targetMax)
                lastRejectionMs = now
                adjustmentsCount++
                activeConfig = activeConfig.copy(
                    maxConcurrentSshChannels = currentChannelCap,
                    sshWindowKb = 512,
                    transferBufferKb = 32,
                    tcpNoDelay = true
                )
                recoveredChannelsTo = currentChannelCap
            }
        }
        if (recoveredChannelsTo != null) {
            pushConfigUpdate("Escalado progresivo canales=$recoveredChannelsTo")
            logBot("25s sin rechazos SSH; escalando concurrencia gradualmente a $recoveredChannelsTo canales.")
        }

        // 2) Proactive idle-channel cleanup in SHARED_VPS mode if saturation is near
        if (settings.botSupervisorMode == BotSupervisorMode.SHARED_VPS) {
            val activeNow = runCatching { engine.activeChannelCountSnapshot() }.getOrDefault(0)
            if (activeNow >= (currentChannelCap * 85) / 100) {
                val cleaned = runCatching { engine.evictIdleChannels(minIdleMs = 1_500L) }.getOrDefault(0)
                if (cleaned > 0) {
                    adjustmentsCount++
                    logBot("Modo VPS Compartido: depurados $cleaned canales inactivos antes del límite ($activeNow/$currentChannelCap).")
                }
            }
        }

        // 3) Rule 3: Probe original primary DNS every 15s while on fallback DNS
        val shouldProbeOriginalDns = synchronized(loopLock) {
            isUsingFallbackDns &&
                settings.botAutoDnsFallbackEnabled &&
                (now - lastPrimaryProbeMs) >= DNS_RECOVERY_PROBE_INTERVAL_MS
        }
        if (shouldProbeOriginalDns) {
            synchronized(loopLock) { lastPrimaryProbeMs = now }
            val recovered = runCatching {
                dnsManager.probeDnsServerThroughTunnel(originalDnsConfig.primaryDns, engine, timeoutMs = 2_000L)
            }.getOrDefault(false)
            if (recovered && !stopped.get()) {
                synchronized(loopLock) {
                    isUsingFallbackDns = false
                    dnsFailureTimestamps.clear()
                    activeDnsConfig = originalDnsConfig
                    dnsSwitchesCount++
                    adjustmentsCount++
                }
                onUpdateDnsConfig(originalDnsConfig)
                logBot("DNS original ${originalDnsConfig.primaryDns} vuelve a responder en el túnel; restaurado en vivo.")
            }
        }

        // 4) Rule 5a: Anti-Bufferbloat (tunQueueCapacity dynamically within 48..96)
        val heavyDown = stats.downloadBytesPerSec >= 64_000L
        val interactiveBurst = stats.uploadBytesPerSec >= 8_000L || stats.activeTcpConnections >= 6
        val desiredQueueCap = when {
            heavyDown && interactiveBurst -> 48
            heavyDown -> 96
            else -> 64
        }.coerceIn(48, 96)

        var queueAdjustedTo: Int? = null
        synchronized(loopLock) {
            if (desiredQueueCap != currentTunQueueCap) {
                currentTunQueueCap = desiredQueueCap
                adjustmentsCount++
                activeConfig = activeConfig.copy(tunQueueCapacity = desiredQueueCap)
                queueAdjustedTo = desiredQueueCap
            }
        }
        if (queueAdjustedTo != null) {
            pushConfigUpdate("Anti-bufferbloat cola=$queueAdjustedTo")
            logBot(
                "Anti-bufferbloat: cola TUN ajustada a $queueAdjustedTo paq. " +
                    "(↓${stats.downloadBytesPerSec / 1024} KB/s, ↑${stats.uploadBytesPerSec / 1024} KB/s, " +
                    "flujos=${stats.activeTcpConnections})."
            )
        }

        // 5) Rule 5b: Zombie Tunnel Detector (>6s TX without RX -> KeepAlive -> +2.5s RX 0 -> clean restart)
        var actionToTake = ZombieAction.NONE
        synchronized(loopLock) {
            if (stats.bytesReceived > lastRxBytes) {
                zombieStartMs = 0L
                keepAliveSentAtMs = 0L
            } else if (stats.bytesSent > lastTxBytes) {
                if (zombieStartMs == 0L) {
                    zombieStartMs = now
                } else if (keepAliveSentAtMs == 0L && (now - zombieStartMs) > ZOMBIE_TX_STALL_MS) {
                    keepAliveSentAtMs = now
                    adjustmentsCount++
                    actionToTake = ZombieAction.SEND_KEEPALIVE
                } else if (keepAliveSentAtMs > 0L && (now - keepAliveSentAtMs) >= ZOMBIE_POST_KEEPALIVE_WAIT_MS) {
                    if (restartDispatched.compareAndSet(false, true)) {
                        adjustmentsCount++
                        actionToTake = ZombieAction.RESTART_SESSION
                    }
                }
            }
            lastTxBytes = stats.bytesSent
            lastRxBytes = stats.bytesReceived
        }

        when (actionToTake) {
            ZombieAction.SEND_KEEPALIVE -> {
                val sent = runCatching { engine.sendKeepAliveNow() }.getOrDefault(false)
                logBot("Túnel zombi detectado (>6s TX sin RX). Keep-Alive SSH enviado de inmediato (enviado=$sent).")
            }
            ZombieAction.RESTART_SESSION -> {
                logBot("Sin tráfico RX 2.5s después de Keep-Alive; ejecutando reinicio limpio de la sesión SSH.")
                onRestartTunnelSession("Túnel zombi sin respuesta RX")
            }
            ZombieAction.NONE -> Unit
        }
    }

    fun currentEffectiveConfig(): EngineTuningConfig = activeConfig

    fun currentSummaryText(): String {
        val mode = settingsProvider().botSupervisorMode
        val dnsText = if (isUsingFallbackDns) "${activeDnsConfig.primaryDns} (Fallback)" else activeDnsConfig.primaryDns
        return "Bot IA (${mode.label}) • Canales ${activeConfig.maxConcurrentSshChannels} · " +
            "Win ${activeConfig.sshWindowKb} KB · Buf ${activeConfig.transferBufferKb} KB · " +
            "Cola ${activeConfig.tunQueueCapacity} · DNS $dnsText"
    }

    fun buildSessionSummary(includeHeader: Boolean = true): String {
        val mode = settingsProvider().botSupervisorMode
        val anomalies = blackBox.formatForSessionSummary()
        return buildString {
            if (includeHeader) {
                appendLine("[BOT IA • RESUMEN DE SESIÓN]")
            }
            appendLine("Modo: ${mode.label} · Ajustes realizados: $adjustmentsCount")
            appendLine(
                "Tope canales VPS: " +
                    (detectedVpsCeiling?.let { "$it detectados (límite activo $currentChannelCap)" }
                        ?: "Sin saturación (límite activo $currentChannelCap)")
            )
            appendLine(
                "Motor: Win=${activeConfig.sshWindowKb}KB · Buf=${activeConfig.transferBufferKb}KB · " +
                    "Cola TUN=${activeConfig.tunQueueCapacity} paq. · TCP_NODELAY=${activeConfig.tcpNoDelay}"
            )
            appendLine(
                "Cambios DNS aplicados: $dnsSwitchesCount " +
                    "(DNS activo: ${activeDnsConfig.primaryDns}/${activeDnsConfig.secondaryDns})"
            )
            appendLine("UDPGW: ${if (udpgwDisabledForSession) "Desactivado (fallback TCP)" else "Operativo"}")
            append("Salidas desconocidas detectadas:")
            if (anomalies.size == 1 && anomalies.first().startsWith("Ninguna")) {
                append(" ${anomalies.first()}")
            } else {
                appendLine()
                anomalies.forEach { item -> appendLine("  • $item") }
            }
        }.trimEnd()
    }

    fun stopAndFinalize(): String {
        if (!stopped.compareAndSet(false, true)) {
            return buildSessionSummary()
        }
        loopJob?.cancel()
        loopJob = null
        AppLogger.removeObserver(blackBox)
        engine.setBotCallbacks(null)
        dnsManager.telemetryListener = null
        scope.cancel()

        val summary = buildSessionSummary(includeHeader = true)
        if (settingsProvider().botConsoleLogsEnabled) {
            AppLogger.info(BOT_LOG_TAG, summary)
        }
        onSessionSummaryFinalized(summary)
        return summary
    }

    private fun pushConfigUpdate(reason: String) {
        val cfg = activeConfig
        onUpdateEngineTuning(cfg)
        onLiveConfigChanged(cfg, currentSummaryText())
    }

    private fun logBot(message: String) {
        if (!settingsProvider().botConsoleLogsEnabled) return
        AppLogger.info(BOT_LOG_TAG, "[BOT IA] $message")
    }

    private enum class ZombieAction { NONE, SEND_KEEPALIVE, RESTART_SESSION }

    companion object {
        const val BOT_LOG_TAG = "BotIA"
        const val BOT_TICK_INTERVAL_MS = 1_500L
        const val DNS_FAILURE_WINDOW_MS = 8_000L
        const val DNS_RECOVERY_PROBE_INTERVAL_MS = 15_000L
        const val CHANNEL_RECOVERY_INTERVAL_MS = 25_000L
        const val ZOMBIE_TX_STALL_MS = 6_000L
        const val ZOMBIE_POST_KEEPALIVE_WAIT_MS = 2_500L
        const val MIN_BOT_CHANNELS = 8
        const val MAX_BOT_CHANNELS = 64
        const val GOOGLE_PRIMARY_DNS = "8.8.8.8"
        const val GOOGLE_SECONDARY_DNS = "8.8.4.4"
        const val GOOGLE_DOH_URL = "https://dns.google/dns-query"

        fun buildGoogleFallbackConfig(base: DnsManager.ResolvedDnsConfig): DnsManager.ResolvedDnsConfig =
            DnsManager.ResolvedDnsConfig(
                dnsMode = base.dnsMode,
                primaryDns = GOOGLE_PRIMARY_DNS,
                secondaryDns = GOOGLE_SECONDARY_DNS,
                dohUrl = if (base.dnsMode == DnsMode.DNS_OVER_HTTPS) GOOGLE_DOH_URL else base.dohUrl
            )

        private fun initialChannelsForMode(mode: BotSupervisorMode, settings: AppSettings): Int =
            when (mode) {
                BotSupervisorMode.SPEED_AND_STABILITY -> 28
                BotSupervisorMode.MAX_SPEED -> 36
                BotSupervisorMode.SHARED_VPS -> 16
            }.coerceIn(MIN_BOT_CHANNELS, MAX_BOT_CHANNELS)

        private fun initialQueueForMode(mode: BotSupervisorMode): Int =
            when (mode) {
                BotSupervisorMode.MAX_SPEED -> 96
                BotSupervisorMode.SPEED_AND_STABILITY,
                BotSupervisorMode.SHARED_VPS -> 64
            }

        private fun maxChannelsForMode(mode: BotSupervisorMode): Int =
            when (mode) {
                BotSupervisorMode.MAX_SPEED -> 64
                BotSupervisorMode.SPEED_AND_STABILITY -> 48
                BotSupervisorMode.SHARED_VPS -> 32
            }

        private fun buildModeConfig(
            mode: BotSupervisorMode,
            channelCap: Int,
            queueCap: Int,
            hardware: HardwareProfile,
            signal: SignalSnapshot
        ): EngineTuningConfig {
            val keepAlive = when {
                signal.tier == SignalQualityTier.WEAK -> 10
                mode == BotSupervisorMode.SHARED_VPS -> 10
                mode == BotSupervisorMode.MAX_SPEED -> 15
                else -> 12
            }
            val safeChannels = if (hardware.isLowMemory && mode != BotSupervisorMode.MAX_SPEED) {
                minOf(channelCap, 24)
            } else {
                channelCap
            }
            return EngineTuningConfig(
                transferBufferKb = 32,
                immediateFlush = true,
                sshWindowKb = 512,
                sshKeepAliveSeconds = keepAlive,
                maxConcurrentSshChannels = safeChannels.coerceIn(MIN_BOT_CHANNELS, MAX_BOT_CHANNELS),
                tcpNoDelay = true,
                sshCompression = false,
                tunQueueCapacity = queueCap.coerceIn(48, 96),
                smartDnsCacheEnabled = true
            )
        }
    }
}
