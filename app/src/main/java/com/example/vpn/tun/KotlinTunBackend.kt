package com.example.vpn.tun

import android.os.ParcelFileDescriptor
import com.example.core.connection.TrafficStallWatchdog
import com.example.core.stats.StatisticsManager
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.TunEngineMode
import com.example.domain.models.TunnelProfile
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelTransportHolder
import com.example.engines.ssh.UdpgwState

class KotlinTunBackend(
    private val profile: TunnelProfile,
    private val dnsConfig: DnsManager.ResolvedDnsConfig,
    private val engine: TunnelEngine,
    private val dnsManager: DnsManager,
    private val statisticsManager: StatisticsManager,
    private val initialTuning: EngineTuningConfig,
    private val onUdpgwStatusChanged: ((Boolean) -> Unit)? = null,
    private val onThroughputSample: ((Long) -> Unit)? = null,
    private val transportHolder: TunnelTransportHolder? = null,
    private var watchdog: TrafficStallWatchdog? = null
) : TunPacketBackend {

    override val backendName: String = "Kotlin TUN (TunPacketRouter)"
    override val mode: TunEngineMode = TunEngineMode.KOTLIN_TUN

    @Volatile
    private var router: TunPacketRouter? = null

    override suspend fun start(tunFd: ParcelFileDescriptor): TunBackendStartResult {
        return try {
            val instance = TunPacketRouter(
                tunFd = tunFd,
                profile = profile,
                dnsConfig = dnsConfig,
                engine = engine,
                dnsManager = dnsManager,
                statisticsManager = statisticsManager,
                initialTuning = initialTuning,
                onUdpgwStatusChanged = onUdpgwStatusChanged,
                onThroughputSample = onThroughputSample,
                transportHolder = transportHolder,
                trafficStallWatchdog = watchdog
            )
            router = instance
            instance.start()
            TunBackendStartResult.Started
        } catch (t: Throwable) {
            runCatching { router?.stop() }
            router = null
            TunBackendStartResult.Failed(
                reason = t.message ?: "Error iniciando TunPacketRouter",
                originalTunFdIntact = true,
                cause = t
            )
        }
    }

    override fun attachWatchdog(watchdog: TrafficStallWatchdog?) {
        this.watchdog = watchdog
        router?.attachWatchdog(watchdog)
    }

    override fun currentUdpgwState(): UdpgwState = router?.currentUdpgwState() ?: UdpgwState.UNKNOWN

    override fun updateTuning(config: EngineTuningConfig) {
        router?.updateTuning(config)
    }

    override fun onTransportReconnecting(newEpoch: Long) {
        router?.onTransportReconnecting(newEpoch)
    }

    override fun onTransportRestored(newEpoch: Long, newEngine: TunnelEngine) {
        router?.onTransportRestored(newEpoch, newEngine)
    }

    override suspend fun stop() {
        val active = router ?: return
        router = null
        runCatching { active.stop() }
    }
}
