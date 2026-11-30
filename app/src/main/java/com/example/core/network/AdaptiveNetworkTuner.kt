package com.example.core.network

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.TelephonyManager
import com.example.core.logger.AppLogger
import com.example.domain.models.AppSettings
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.NetworkPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

enum class SignalQualityTier(val label: String) {
    UNKNOWN("Normal"),
    WEAK("Débil"),
    MODERATE("Media"),
    STRONG("Fuerte")
}

data class HardwareProfile(
    val cpuCores: Int,
    val availableRamMb: Long,
    val totalRamMb: Long,
    val isLowMemory: Boolean,
    val ramLabel: String
)

data class SignalSnapshot(
    val transportLabel: String,
    val isWifi: Boolean,
    val isCellular: Boolean,
    val signalBars: Int,
    val tier: SignalQualityTier,
    val recentLatencyMs: Long? = null,
    val recentJitterMs: Long? = null
)

data class AdaptiveRuntimeMetrics(
    val recentDnsLatencyMs: Long? = null,
    val dnsTimeoutCount: Int = 0,
    val dnsFallbackActive: Boolean = false,
    val activeSshChannels: Int = 0,
    val pendingSshChannelQueue: Int = 0,
    val avgChannelAcquireWaitMs: Long = 0L,
    val sshChannelTimeouts: Int = 0,
    val sshErrors: Int = 0,
    val throughputBytesPerSec: Long = 0L,
    val udpgwAvailable: Boolean? = null
)

data class AdaptiveTuningResult(
    val effectiveConfig: EngineTuningConfig,
    val summaryText: String,
    val hardware: HardwareProfile,
    val signal: SignalSnapshot,
    val runtimeMetrics: AdaptiveRuntimeMetrics = AdaptiveRuntimeMetrics()
)

class AdaptiveNetworkTuner(private val context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val metricsLock = Any()
    private val dataRttWindow = ArrayDeque<Long>(OBSERVATION_WINDOW_SIZE)
    private val dataJitterWindow = ArrayDeque<Long>(OBSERVATION_WINDOW_SIZE)
    private val dnsLatencyWindow = ArrayDeque<Long>(OBSERVATION_WINDOW_SIZE)
    private val channelWaitWindow = ArrayDeque<Long>(OBSERVATION_WINDOW_SIZE)

    @Volatile
    private var lastPreset: NetworkPreset = NetworkPreset.BALANCED

    @Volatile
    private var lastSettings: AppSettings = AppSettings()

    @Volatile
    private var lastLatencyMs: Long? = null

    @Volatile
    private var lastJitterMs: Long? = null

    @Volatile
    private var lastDnsLatencyMs: Long? = null

    @Volatile
    private var dnsTimeoutCount: Int = 0

    @Volatile
    private var dnsFallbackActive: Boolean = false

    @Volatile
    private var activeSshChannels: Int = 0

    @Volatile
    private var pendingSshChannelQueue: Int = 0

    @Volatile
    private var avgChannelAcquireWaitMs: Long = 0L

    @Volatile
    private var sshChannelTimeouts: Int = 0

    @Volatile
    private var sshErrors: Int = 0

    @Volatile
    private var throughputBytesPerSec: Long = 0L

    @Volatile
    private var udpgwAvailable: Boolean? = null

    @Volatile
    private var stabilizedTier: SignalQualityTier = SignalQualityTier.UNKNOWN

    @Volatile
    private var candidateTier: SignalQualityTier? = null

    @Volatile
    private var candidateTierSamples: Int = 0

    @Volatile
    private var lastTierTransitionMs: Long = 0L

    @Volatile
    private var lastRefreshPublishMs: Long = 0L

    @Volatile
    private var registered = false

    private val _state = MutableStateFlow(
        computeAdaptiveTuning(
            preset = NetworkPreset.BALANCED,
            baseSettings = AppSettings(),
            hardware = readHardwareProfile(),
            signal = readSignalSnapshot()
        )
    )
    val state: StateFlow<AdaptiveTuningResult> = _state.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshNow(force = true)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            refreshNow(force = false)
        }

        override fun onLost(network: Network) {
            refreshNow(force = true)
        }
    }

    fun startObserving() {
        if (registered) return
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, callback)
            registered = true
            refreshNow(force = true)
        }.onFailure { err ->
            AppLogger.warn(TAG, "No se pudo registrar NetworkCallback adaptativo: ${err.message}")
        }
    }

    fun stopObserving() {
        if (!registered) return
        runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
        registered = false
    }

    fun recordLatencySample(latencyMs: Long?, jitterMs: Long? = null) {
        recordDataMetrics(rttMs = latencyMs, jitterMs = jitterMs)
    }

    fun recordDnsMetrics(
        dnsLatencyMs: Long? = null,
        isTimeout: Boolean = false,
        fallbackActive: Boolean = false
    ) {
        synchronized(metricsLock) {
            if (dnsLatencyMs != null && dnsLatencyMs > 0L) {
                pushBounded(dnsLatencyWindow, dnsLatencyMs, OBSERVATION_WINDOW_SIZE)
                lastDnsLatencyMs = medianOf(dnsLatencyWindow)
            }
            if (isTimeout) {
                dnsTimeoutCount = (dnsTimeoutCount + 1).coerceAtMost(999)
            } else if (dnsLatencyMs != null && dnsTimeoutCount > 0) {
                dnsTimeoutCount = (dnsTimeoutCount - 1).coerceAtLeast(0)
            }
            dnsFallbackActive = fallbackActive
        }
        // DNS degradation does not trigger destructive TCP window oscillation; update snapshot throttled
        refreshNow(force = false)
    }

    fun recordDataMetrics(
        rttMs: Long? = null,
        jitterMs: Long? = null,
        activeChannels: Int? = null,
        pendingChannelQueue: Int? = null,
        channelAcquireWaitMs: Long? = null,
        channelTimeout: Boolean = false,
        sshError: Boolean = false,
        throughputBytesPerSec: Long? = null
    ) {
        var urgentPressure = false
        synchronized(metricsLock) {
            if (rttMs != null && rttMs > 0L) {
                pushBounded(dataRttWindow, rttMs, OBSERVATION_WINDOW_SIZE)
                lastLatencyMs = medianOf(dataRttWindow)
            }
            if (jitterMs != null && jitterMs >= 0L) {
                pushBounded(dataJitterWindow, jitterMs, OBSERVATION_WINDOW_SIZE)
                lastJitterMs = medianOf(dataJitterWindow)
            }
            if (activeChannels != null) {
                activeSshChannels = activeChannels.coerceAtLeast(0)
            }
            if (pendingChannelQueue != null) {
                pendingSshChannelQueue = pendingChannelQueue.coerceAtLeast(0)
            }
            if (channelAcquireWaitMs != null && channelAcquireWaitMs >= 0L) {
                pushBounded(channelWaitWindow, channelAcquireWaitMs, OBSERVATION_WINDOW_SIZE)
                avgChannelAcquireWaitMs = channelWaitWindow.sum() / channelWaitWindow.size.coerceAtLeast(1)
            }
            if (channelTimeout) {
                sshChannelTimeouts = (sshChannelTimeouts + 1).coerceAtMost(999)
                urgentPressure = true
            } else if (channelAcquireWaitMs != null && channelAcquireWaitMs < 150L && sshChannelTimeouts > 0) {
                sshChannelTimeouts = (sshChannelTimeouts - 1).coerceAtLeast(0)
            }
            if (sshError) {
                sshErrors = (sshErrors + 1).coerceAtMost(999)
                urgentPressure = true
            } else if (rttMs != null && rttMs < 400L && sshErrors > 0) {
                sshErrors = (sshErrors - 1).coerceAtLeast(0)
            }
            if (throughputBytesPerSec != null && throughputBytesPerSec >= 0L) {
                this.throughputBytesPerSec = throughputBytesPerSec
            }
        }
        refreshNow(force = urgentPressure)
    }

    fun recordUdpgwStatus(available: Boolean) {
        val changed = synchronized(metricsLock) {
            val prev = udpgwAvailable
            udpgwAvailable = available
            prev != available
        }
        if (changed) {
            refreshNow(force = true)
        }
    }

    fun computeForSettings(settings: AppSettings): AdaptiveTuningResult {
        lastSettings = settings
        lastPreset = settings.networkPreset
        val result = buildStabilizedResult(
            settings = settings,
            hardware = readHardwareProfile(),
            rawSignal = readSignalSnapshot(),
            forceTransition = true
        )
        _state.value = result
        lastRefreshPublishMs = System.currentTimeMillis()
        return result
    }

    fun refreshNow(settings: AppSettings? = null, force: Boolean = false) {
        if (settings != null) {
            lastSettings = settings
            lastPreset = settings.networkPreset
        }
        val now = System.currentTimeMillis()
        if (!force && (now - lastRefreshPublishMs) < MIN_REFRESH_INTERVAL_MS) {
            return
        }
        val currentSettings = lastSettings
        val next = buildStabilizedResult(
            settings = currentSettings,
            hardware = readHardwareProfile(),
            rawSignal = readSignalSnapshot(),
            forceTransition = force
        )
        val prev = _state.value
        val changed = prev.effectiveConfig != next.effectiveConfig ||
            prev.signal.tier != next.signal.tier ||
            prev.signal.transportLabel != next.signal.transportLabel ||
            prev.hardware.isLowMemory != next.hardware.isLowMemory ||
            prev.runtimeMetrics.udpgwAvailable != next.runtimeMetrics.udpgwAvailable ||
            prev.runtimeMetrics.dnsFallbackActive != next.runtimeMetrics.dnsFallbackActive
        if (changed || force) {
            _state.value = next
            lastRefreshPublishMs = now
        }
    }

    private fun buildStabilizedResult(
        settings: AppSettings,
        hardware: HardwareProfile,
        rawSignal: SignalSnapshot,
        forceTransition: Boolean
    ): AdaptiveTuningResult {
        val now = System.currentTimeMillis()
        val effectiveTier = stabilizeTierWithHysteresis(rawSignal.tier, now, forceTransition)
        val stabilizedSignal = rawSignal.copy(tier = effectiveTier)
        val baseResult = computeAdaptiveTuning(
            preset = settings.networkPreset,
            baseSettings = settings,
            hardware = hardware,
            signal = stabilizedSignal
        )
        val metrics = snapshotRuntimeMetrics()

        if (!settings.adaptiveAutoTuningEnabled) {
            return baseResult.copy(runtimeMetrics = metrics)
        }

        // Apply gradual concurrency & queue moderation from data-plane pressure (never touches saved AppSettings)
        var effectiveCfg = baseResult.effectiveConfig
        val highChannelPressure = metrics.sshChannelTimeouts > 0 ||
            metrics.avgChannelAcquireWaitMs >= 450L ||
            metrics.pendingSshChannelQueue >= (effectiveCfg.clampedConcurrency) ||
            metrics.sshErrors >= 2

        if (highChannelPressure) {
            val steppedConcurrency = (effectiveCfg.clampedConcurrency - 4).coerceAtLeast(8)
            val steppedQueue = (effectiveCfg.clampedTunQueueCapacity - 16).coerceAtLeast(32)
            effectiveCfg = effectiveCfg.copy(
                maxConcurrentSshChannels = steppedConcurrency,
                tunQueueCapacity = steppedQueue
            )
        } else if (effectiveTier == SignalQualityTier.STRONG &&
            metrics.avgChannelAcquireWaitMs in 0L..80L &&
            metrics.sshChannelTimeouts == 0 &&
            metrics.sshErrors == 0 &&
            metrics.throughputBytesPerSec >= 1_500_000L &&
            !hardware.isLowMemory
        ) {
            val boostedConcurrency = (effectiveCfg.clampedConcurrency + 4).coerceAtMost(36)
            effectiveCfg = effectiveCfg.copy(maxConcurrentSshChannels = boostedConcurrency)
        }

        return baseResult.copy(
            effectiveConfig = effectiveCfg,
            runtimeMetrics = metrics
        )
    }

    private fun stabilizeTierWithHysteresis(
        observedTier: SignalQualityTier,
        nowMs: Long,
        force: Boolean
    ): SignalQualityTier {
        synchronized(metricsLock) {
            if (stabilizedTier == SignalQualityTier.UNKNOWN || observedTier == stabilizedTier) {
                if (stabilizedTier == SignalQualityTier.UNKNOWN && observedTier != SignalQualityTier.UNKNOWN) {
                    stabilizedTier = observedTier
                    lastTierTransitionMs = nowMs
                }
                candidateTier = null
                candidateTierSamples = 0
                return stabilizedTier
            }

            if (candidateTier != observedTier) {
                candidateTier = observedTier
                candidateTierSamples = 1
            } else {
                candidateTierSamples++
            }

            val isDowngrade = tierRank(observedTier) < tierRank(stabilizedTier)
            val requiredSamples = if (isDowngrade) DOWNGRADE_HYSTERESIS_SAMPLES else UPGRADE_HYSTERESIS_SAMPLES
            val cooldownOk = force || isDowngrade || (nowMs - lastTierTransitionMs) >= TIER_UPGRADE_COOLDOWN_MS

            if (candidateTierSamples >= requiredSamples && cooldownOk) {
                stabilizedTier = observedTier
                candidateTier = null
                candidateTierSamples = 0
                lastTierTransitionMs = nowMs
            }
            return stabilizedTier
        }
    }

    private fun tierRank(tier: SignalQualityTier): Int = when (tier) {
        SignalQualityTier.WEAK -> 1
        SignalQualityTier.UNKNOWN -> 2
        SignalQualityTier.MODERATE -> 2
        SignalQualityTier.STRONG -> 3
    }

    private fun snapshotRuntimeMetrics(): AdaptiveRuntimeMetrics = synchronized(metricsLock) {
        AdaptiveRuntimeMetrics(
            recentDnsLatencyMs = lastDnsLatencyMs,
            dnsTimeoutCount = dnsTimeoutCount,
            dnsFallbackActive = dnsFallbackActive,
            activeSshChannels = activeSshChannels,
            pendingSshChannelQueue = pendingSshChannelQueue,
            avgChannelAcquireWaitMs = avgChannelAcquireWaitMs,
            sshChannelTimeouts = sshChannelTimeouts,
            sshErrors = sshErrors,
            throughputBytesPerSec = throughputBytesPerSec,
            udpgwAvailable = udpgwAvailable
        )
    }

    private fun pushBounded(deque: ArrayDeque<Long>, value: Long, maxSize: Int) {
        while (deque.size >= maxSize) {
            deque.removeFirst()
        }
        deque.addLast(value)
    }

    private fun medianOf(deque: ArrayDeque<Long>): Long? {
        if (deque.isEmpty()) return null
        val sorted = deque.sorted()
        return sorted[sorted.size / 2]
    }

    fun readHardwareProfile(): HardwareProfile {
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val hasMemInfo = runCatching {
            if (am != null) {
                am.getMemoryInfo(memInfo)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        val totalMb = if (hasMemInfo) (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(0L) else 4096L
        val availMb = if (hasMemInfo) (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L) else 2048L
        val lowMem = if (hasMemInfo) {
            memInfo.lowMemory || availMb < 512L || totalMb in 1L..2048L
        } else {
            false
        }
        val label = when {
            lowMem || cpuCores <= 4 -> "RAM Limitada (${availMb} MB)"
            else -> "RAM OK"
        }
        return HardwareProfile(
            cpuCores = cpuCores,
            availableRamMb = availMb,
            totalRamMb = totalMb,
            isLowMemory = lowMem,
            ramLabel = label
        )
    }

    fun readSignalSnapshot(): SignalSnapshot {
        val cm = connectivityManager
        val caps = runCatching {
            val active = cm?.activeNetwork
            if (active != null) cm.getNetworkCapabilities(active) else null
        }.getOrNull()

        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val isEthernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true

        val transportLabel = when {
            isEthernet -> "Ethernet"
            isWifi -> "Wi-Fi"
            isCellular -> detectCellularGenerationLabel()
            else -> "Red activa"
        }

        val signalBars = extractSignalBars(caps, isWifi, isCellular, isEthernet)
        val tier = when {
            isEthernet -> SignalQualityTier.STRONG
            signalBars <= 0 -> SignalQualityTier.UNKNOWN
            signalBars <= 2 -> SignalQualityTier.WEAK
            signalBars == 3 -> SignalQualityTier.MODERATE
            else -> SignalQualityTier.STRONG
        }

        return SignalSnapshot(
            transportLabel = transportLabel,
            isWifi = isWifi || isEthernet,
            isCellular = isCellular,
            signalBars = signalBars,
            tier = tier,
            recentLatencyMs = lastLatencyMs,
            recentJitterMs = lastJitterMs
        )
    }

    @Suppress("DEPRECATION")
    private fun detectCellularGenerationLabel(): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return "Móvil"
        val networkType = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                tm.dataNetworkType
            } else {
                tm.networkType
            }
        }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)

        return when (networkType) {
            TelephonyManager.NETWORK_TYPE_NR -> "5G"
            TelephonyManager.NETWORK_TYPE_LTE,
            TelephonyManager.NETWORK_TYPE_IWLAN -> "4G"
            TelephonyManager.NETWORK_TYPE_HSPAP,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_UMTS,
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B -> "3G"
            TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_GPRS,
            TelephonyManager.NETWORK_TYPE_1xRTT,
            TelephonyManager.NETWORK_TYPE_CDMA -> "2G"
            else -> "Móvil"
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSignalBars(
        caps: NetworkCapabilities?,
        isWifi: Boolean,
        isCellular: Boolean,
        isEthernet: Boolean
    ): Int {
        if (isEthernet) return 4

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && caps != null) {
            val dbm = runCatching { caps.signalStrength }.getOrNull()
            if (dbm != null && dbm != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED && dbm < 0) {
                return when {
                    dbm >= -67 -> 4
                    dbm >= -78 -> 3
                    dbm >= -89 -> 2
                    else -> 1
                }
            }
        }

        if (isWifi) {
            val rssi = runCatching {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wm?.connectionInfo?.rssi
            }.getOrNull()
            if (rssi != null && rssi in -127..-1) {
                return when {
                    rssi >= -60 -> 4
                    rssi >= -72 -> 3
                    rssi >= -83 -> 2
                    else -> 1
                }
            }
            val downKbps = caps?.linkDownstreamBandwidthKbps ?: 0
            if (downKbps > 0) {
                return when {
                    downKbps >= 50_000 -> 4
                    downKbps >= 15_000 -> 3
                    downKbps >= 3_000 -> 2
                    else -> 1
                }
            }
            return 3
        }

        if (isCellular) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val level = runCatching {
                    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                    tm?.signalStrength?.level
                }.getOrNull()
                if (level != null && level in 0..4) {
                    return level.coerceAtLeast(1)
                }
            }
            val downKbps = caps?.linkDownstreamBandwidthKbps ?: 0
            if (downKbps > 0) {
                return when {
                    downKbps >= 25_000 -> 4
                    downKbps >= 8_000 -> 3
                    downKbps >= 1_500 -> 2
                    else -> 1
                }
            }
            return 3
        }

        return 3
    }

    companion object {
        private const val TAG = "AdaptiveNetworkTuner"
        private const val OBSERVATION_WINDOW_SIZE = 5
        private const val DOWNGRADE_HYSTERESIS_SAMPLES = 2
        private const val UPGRADE_HYSTERESIS_SAMPLES = 3
        private const val TIER_UPGRADE_COOLDOWN_MS = 10_000L
        private const val MIN_REFRESH_INTERVAL_MS = 1_500L

        fun computeAdaptiveTuning(
            preset: NetworkPreset,
            baseSettings: AppSettings,
            hardware: HardwareProfile,
            signal: SignalSnapshot
        ): AdaptiveTuningResult {
            if (!baseSettings.adaptiveAutoTuningEnabled) {
                val manual = baseSettings.toEngineTuningConfig()
                return AdaptiveTuningResult(
                    effectiveConfig = manual,
                    summaryText = "Manual • ${signal.transportLabel} · Ventana ${manual.sshWindowKb} KB, Búfer ${manual.transferBufferKb} KB, Keep-Alive ${manual.sshKeepAliveSeconds}s",
                    hardware = hardware,
                    signal = signal
                )
            }

            val effectivePlan = if (preset == NetworkPreset.CUSTOM) NetworkPreset.BALANCED else preset
            val planDefaults = baseSettings.applyNetworkPreset(effectivePlan).toEngineTuningConfig()

            val highLatencyOrJitter = (signal.recentJitterMs ?: 0L) >= 60L ||
                (signal.recentLatencyMs ?: 0L) >= 350L
            val isWeakCondition = signal.tier == SignalQualityTier.WEAK || highLatencyOrJitter
            val isStrongCondition = !isWeakCondition && (
                signal.tier == SignalQualityTier.STRONG ||
                    (signal.isWifi && (signal.recentJitterMs ?: 0L) < 35L && (signal.recentLatencyMs ?: 0L) < 160L)
                )

            var windowKb = planDefaults.sshWindowKb
            var bufferKb = planDefaults.transferBufferKb
            var keepAliveSec = planDefaults.sshKeepAliveSeconds
            var queueCap = planDefaults.tunQueueCapacity
            var maxChannels = planDefaults.maxConcurrentSshChannels

            when {
                isWeakCondition -> {
                    windowKb = 128
                    bufferKb = 8
                    keepAliveSec = if ((signal.recentJitterMs ?: 0L) >= 85L || signal.signalBars == 1) 8 else 10
                    queueCap = 48
                    maxChannels = minOf(planDefaults.maxConcurrentSshChannels, 16)
                }
                isStrongCondition -> {
                    when (effectivePlan) {
                        NetworkPreset.MAX_STABILITY -> {
                            windowKb = 256
                            bufferKb = 16
                            keepAliveSec = 12
                            queueCap = 64
                            maxChannels = 20
                        }
                        NetworkPreset.MAX_SPEED -> {
                            windowKb = 512
                            bufferKb = 32
                            keepAliveSec = 20
                            queueCap = 192
                            maxChannels = 32
                        }
                        NetworkPreset.BALANCED,
                        NetworkPreset.MAX_SECURITY_PRIVACY,
                        NetworkPreset.CUSTOM -> {
                            windowKb = 512
                            bufferKb = if (signal.isWifi) 32 else 16
                            keepAliveSec = 15
                            queueCap = 128
                            maxChannels = 28
                        }
                    }
                }
                else -> {
                    // Moderate / Unknown condition
                    when (effectivePlan) {
                        NetworkPreset.MAX_STABILITY -> {
                            windowKb = 128
                            bufferKb = 8
                            keepAliveSec = 10
                            queueCap = 48
                            maxChannels = 16
                        }
                        NetworkPreset.MAX_SPEED -> {
                            windowKb = 256
                            bufferKb = 16
                            keepAliveSec = 15
                            queueCap = 128
                            maxChannels = 28
                        }
                        NetworkPreset.BALANCED,
                        NetworkPreset.MAX_SECURITY_PRIVACY,
                        NetworkPreset.CUSTOM -> {
                            windowKb = 256
                            bufferKb = 16
                            keepAliveSec = 12
                            queueCap = 64
                            maxChannels = 24
                        }
                    }
                }
            }

            // Hardware guardrails for low-RAM or constrained-CPU devices
            val constrainedHardware = hardware.isLowMemory ||
                hardware.availableRamMb < 512L ||
                (hardware.totalRamMb in 1L..2048L) ||
                hardware.cpuCores <= 4

            if (constrainedHardware) {
                bufferKb = minOf(bufferKb, 16)
                queueCap = minOf(queueCap, 64)
                maxChannels = minOf(maxChannels, 16)
                windowKb = minOf(windowKb, 256)
            }

            val config = EngineTuningConfig(
                transferBufferKb = bufferKb,
                immediateFlush = true,
                sshWindowKb = windowKb,
                sshKeepAliveSeconds = keepAliveSec,
                maxConcurrentSshChannels = maxChannels,
                tcpNoDelay = true,
                sshCompression = false,
                tunQueueCapacity = queueCap,
                smartDnsCacheEnabled = true
            )

            val signalLabel = when {
                highLatencyOrJitter -> "Jitter/Latencia alta"
                else -> "Señal ${signal.transportLabel} ${signal.tier.label}"
            }
            val summary = "Activo • $signalLabel • ${hardware.ramLabel} -> " +
                "Ventana ${config.sshWindowKb} KB, Búfer ${config.transferBufferKb} KB, Keep-Alive ${config.sshKeepAliveSeconds}s"

            return AdaptiveTuningResult(
                effectiveConfig = config,
                summaryText = summary,
                hardware = hardware,
                signal = signal
            )
        }
    }
}
