package com.example.core.connection

import com.example.core.logger.AppLogger
import com.example.domain.models.TunReconnectPolicy
import com.example.engines.adapter.MonotonicClock
import com.example.engines.adapter.TransportHealthState
import com.example.engines.adapter.TransportReconnectingException
import com.example.engines.adapter.TunnelTransportHolder
import com.example.engines.ssh.UdpgwState
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random

enum class DataPlaneHealthState {
    SSH_ALIVE,
    DATA_PLANE_HEALTHY,
    DATA_PLANE_DEGRADED,
    DATA_PLANE_STALLED
}

enum class StallDetectorState {
    HEALTHY,
    SUSPECT_STALL,
    CONFIRMED_STALL,
    RECOVERED
}

enum class OutboundDemandKind {
    TCP_PAYLOAD_TX,
    UDP_PAYLOAD_TX,
    QUIC_PAYLOAD_TX,
    DNS_QUERY_TX
}

enum class DataPlaneProgressKind {
    TCP_UPSTREAM_RX,
    TCP_ACK_ADVANCE,
    UDP_INBOUND,
    QUIC_INBOUND,
    DNS_RESPONSE,
    STREAM_PROGRESS
}

sealed interface StallProbeOutcome {
    data class Success(val rttMs: Long, val detail: String = "OK") : StallProbeOutcome
    data class TargetFailure(val reason: String) : StallProbeOutcome
    data class TransportFailure(val reason: String) : StallProbeOutcome
    data class Inconclusive(val reason: String) : StallProbeOutcome
}

data class TrafficStallSnapshot(
    val sessionEpoch: Long,
    val detectorState: StallDetectorState,
    val healthState: DataPlaneHealthState,
    val lastSshControlActivityMs: Long,
    val lastDataPlaneProgressMs: Long,
    val lastUpstreamPayloadRxMs: Long,
    val lastTcpAckProgressMs: Long,
    val lastUdpDataProgressMs: Long,
    val lastOutboundDemandMs: Long,
    val suspectStartedAtMs: Long,
    val lastProbeOutcome: StallProbeOutcome?,
    val probeCountInEpoch: Int
)

/**
 * Global event-driven data-plane stall watchdog.
 *
 * Energy & timer notes:
 * - Uses an event-driven single-shot coroutine timer only while active outbound demand exists
 *   or while a 30s post-reconnect stability check is pending; zero periodic polling in idle.
 * - Android power management (Doze/App Standby) may still defer coroutine timers when the screen
 *   is off unless a WakeLock is held, and timers can wake the CPU when armed.
 */
class TrafficStallWatchdog(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clockMs: () -> Long = { MonotonicClock.elapsedRealtimeMs() },
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val sshControlActivityProvider: () -> Long = { 0L },
    private val activeFlowsCountProvider: () -> Int = { 0 },
    private val udpgwStateProvider: () -> UdpgwState = { UdpgwState.UNKNOWN },
    private val transportStateProvider: () -> TransportHealthState = { TransportHealthState.ACTIVE },
    private val tunPolicyProvider: () -> TunReconnectPolicy = { TunReconnectPolicy.RELEASE_VPN },
    private val networkTypeProvider: () -> String = { "UNKNOWN" },
    private val hasPendingBackoffProvider: () -> Boolean = { false },
    private val probeRunner: suspend (expectedEpoch: Long, timeoutMs: Long) -> StallProbeOutcome,
    private val onStableDataPlaneProgress: (epoch: Long, continuousHealthyMs: Long) -> Unit = { _, _ -> },
    private val onTrafficStallConfirmed: (expectedEpoch: Long, stallDurationMs: Long, detail: String) -> Unit
) {
    private val lock = Any()

    private var activeEpoch: Long = -1L
    private var running: Boolean = false
    private var connectedAtMs: Long = 0L

    private var detectorState: StallDetectorState = StallDetectorState.HEALTHY
    private var healthState: DataPlaneHealthState = DataPlaneHealthState.SSH_ALIVE

    private var lastDataPlaneProgressMs: Long = 0L
    private var lastUpstreamPayloadRxMs: Long = 0L
    private var lastTcpAckProgressMs: Long = 0L
    private var lastUdpDataProgressMs: Long = 0L
    private var lastOutboundDemandMs: Long = -1L
    private var demandWithoutProgressSinceMs: Long = -1L

    private var firstProgressAfterConnectMs: Long = -1L
    private var stableProgressReported: Boolean = false

    private var suspectStartedAtMs: Long = 0L
    private var probeStartedAtMs: Long = 0L
    private var probeCooldownUntilMs: Long = -1L
    private var lastProbeOutcome: StallProbeOutcome? = null
    private var probeCountInEpoch: Int = 0
    private var probeInFlight: Boolean = false

    private var txBytesSinceDemandWindow: Long = 0L
    private var rxBytesSinceDemandWindow: Long = 0L

    private var scheduledTimerJob: Job? = null
    private var probeJob: Job? = null
    private var stableProgressJob: Job? = null

    fun startSession(epoch: Long) {
        val now = clockMs()
        synchronized(lock) {
            cancelTimersLocked()
            activeEpoch = epoch
            running = true
            connectedAtMs = now
            detectorState = StallDetectorState.HEALTHY
            healthState = DataPlaneHealthState.SSH_ALIVE
            lastDataPlaneProgressMs = now
            lastUpstreamPayloadRxMs = 0L
            lastTcpAckProgressMs = 0L
            lastUdpDataProgressMs = 0L
            lastOutboundDemandMs = -1L
            demandWithoutProgressSinceMs = -1L
            firstProgressAfterConnectMs = -1L
            stableProgressReported = false
            suspectStartedAtMs = 0L
            probeStartedAtMs = 0L
            probeCooldownUntilMs = -1L
            lastProbeOutcome = null
            probeCountInEpoch = 0
            probeInFlight = false
            txBytesSinceDemandWindow = 0L
            rxBytesSinceDemandWindow = 0L
        }
        AppLogger.info(TAG, "Watchdog iniciado en reposo (event-driven) para epoch=$epoch")
    }

    fun pauseForReconnect(newEpoch: Long) {
        synchronized(lock) {
            running = false
            activeEpoch = newEpoch
            detectorState = StallDetectorState.HEALTHY
            healthState = DataPlaneHealthState.SSH_ALIVE
            demandWithoutProgressSinceMs = -1L
            probeInFlight = false
            cancelTimersLocked()
        }
        AppLogger.debug(TAG, "Watchdog pausado durante reconexión (newEpoch=$newEpoch)")
    }

    fun stop() {
        synchronized(lock) {
            running = false
            demandWithoutProgressSinceMs = -1L
            probeInFlight = false
            cancelTimersLocked()
        }
    }

    fun snapshot(): TrafficStallSnapshot = synchronized(lock) {
        TrafficStallSnapshot(
            sessionEpoch = activeEpoch,
            detectorState = detectorState,
            healthState = healthState,
            lastSshControlActivityMs = sshControlActivityProvider(),
            lastDataPlaneProgressMs = lastDataPlaneProgressMs,
            lastUpstreamPayloadRxMs = lastUpstreamPayloadRxMs,
            lastTcpAckProgressMs = lastTcpAckProgressMs,
            lastUdpDataProgressMs = lastUdpDataProgressMs,
            lastOutboundDemandMs = lastOutboundDemandMs,
            suspectStartedAtMs = suspectStartedAtMs,
            lastProbeOutcome = lastProbeOutcome,
            probeCountInEpoch = probeCountInEpoch
        )
    }

    fun recordOutboundDemand(
        epoch: Long,
        kind: OutboundDemandKind,
        bytes: Long = 0L
    ) {
        val now = clockMs()
        var scheduleDelay: Long? = null
        synchronized(lock) {
            if (!running || epoch != activeEpoch) return
            if (detectorState == StallDetectorState.CONFIRMED_STALL) return
            lastOutboundDemandMs = now
            if (bytes > 0L) {
                txBytesSinceDemandWindow += bytes
            }
            if (probeCooldownUntilMs >= 0L && now < probeCooldownUntilMs) {
                return
            }
            if (demandWithoutProgressSinceMs < 0L) {
                demandWithoutProgressSinceMs = now
            }
            if (scheduledTimerJob == null || scheduledTimerJob?.isActive != true) {
                scheduleDelay = computeNextDelayLocked(now)
            }
        }
        scheduleDelay?.let { scheduleTimer(it, epoch) }
    }

    fun recordDataPlaneProgress(
        epoch: Long,
        kind: DataPlaneProgressKind,
        bytes: Long = 0L
    ) {
        val now = clockMs()
        var recoveredFromSuspect = false
        var scheduleStableDelay: Long? = null
        var immediateStableDuration: Long? = null
        synchronized(lock) {
            if (!running || epoch != activeEpoch) return
            lastDataPlaneProgressMs = now
            if (bytes > 0L) {
                rxBytesSinceDemandWindow += bytes
            }
            when (kind) {
                DataPlaneProgressKind.TCP_UPSTREAM_RX -> lastUpstreamPayloadRxMs = now
                DataPlaneProgressKind.TCP_ACK_ADVANCE -> lastTcpAckProgressMs = now
                DataPlaneProgressKind.UDP_INBOUND,
                DataPlaneProgressKind.QUIC_INBOUND -> lastUdpDataProgressMs = now
                DataPlaneProgressKind.DNS_RESPONSE,
                DataPlaneProgressKind.STREAM_PROGRESS -> Unit
            }

            healthState = DataPlaneHealthState.DATA_PLANE_HEALTHY
            txBytesSinceDemandWindow = 0L
            rxBytesSinceDemandWindow = 0L
            demandWithoutProgressSinceMs = -1L

            if (firstProgressAfterConnectMs < 0L) {
                firstProgressAfterConnectMs = now
            }

            if (detectorState == StallDetectorState.SUSPECT_STALL) {
                recoveredFromSuspect = true
                detectorState = StallDetectorState.RECOVERED
                probeInFlight = false
                probeJob?.cancel()
                probeJob = null
                scheduledTimerJob?.cancel()
                scheduledTimerJob = null
                detectorState = StallDetectorState.HEALTHY
            } else {
                scheduledTimerJob?.cancel()
                scheduledTimerJob = null
            }

            if (!stableProgressReported && firstProgressAfterConnectMs >= 0L) {
                val healthyElapsed = now - firstProgressAfterConnectMs
                if (healthyElapsed >= STABLE_DATA_PLANE_RESET_MS) {
                    stableProgressReported = true
                    immediateStableDuration = healthyElapsed
                } else if (hasPendingBackoffProvider() &&
                    (stableProgressJob == null || stableProgressJob?.isActive != true)
                ) {
                    scheduleStableDelay = (STABLE_DATA_PLANE_RESET_MS - healthyElapsed).coerceAtLeast(1L)
                }
            }
        }
        if (recoveredFromSuspect) {
            AppLogger.info(
                TAG,
                "DATA_PLANE_RECOVERED epoch=$epoch kind=$kind flows=${activeFlowsCountProvider()}"
            )
        }
        if (immediateStableDuration != null) {
            onStableDataPlaneProgress(epoch, immediateStableDuration)
        } else if (scheduleStableDelay != null) {
            scheduleStableProgressCheck(scheduleStableDelay, epoch)
        }
    }

    /**
     * Evaluates stall transitions at current [clockMs] and returns the next wake delay in ms
     * (or null when idle / no demand / confirmed stall). Exposed internally for deterministic JVM tests.
     */
    internal fun evaluateStepForTest(): Long? {
        val now = clockMs()
        return evaluateAt(now)
    }

    private fun evaluateAt(now: Long): Long? {
        var triggerEpoch: Long? = null
        var triggerStallDuration = 0L
        var triggerDetail = ""
        var startProbeForEpoch: Long? = null
        var nextDelay: Long? = null
        var stableProgressToReport: Pair<Long, Long>? = null

        synchronized(lock) {
            if (!running) return null
            val epoch = activeEpoch

            if (!stableProgressReported &&
                firstProgressAfterConnectMs >= 0L &&
                detectorState == StallDetectorState.HEALTHY &&
                (now - firstProgressAfterConnectMs) >= STABLE_DATA_PLANE_RESET_MS
            ) {
                stableProgressReported = true
                stableProgressToReport = epoch to (now - firstProgressAfterConnectMs)
            }

            when (detectorState) {
                StallDetectorState.HEALTHY,
                StallDetectorState.RECOVERED -> {
                    detectorState = StallDetectorState.HEALTHY
                    if (demandWithoutProgressSinceMs < 0L) {
                        nextDelay = null
                    } else if ((now - lastOutboundDemandMs) > DEMAND_ACTIVE_WINDOW_MS) {
                        demandWithoutProgressSinceMs = -1L
                        nextDelay = null
                    } else if (probeCooldownUntilMs >= 0L && now < probeCooldownUntilMs) {
                        demandWithoutProgressSinceMs = -1L
                        nextDelay = null
                    } else {
                        val baseline = maxOf(demandWithoutProgressSinceMs, lastDataPlaneProgressMs)
                        val stalledMs = now - baseline
                        if (stalledMs >= SUSPECT_STALL_THRESHOLD_MS) {
                            detectorState = StallDetectorState.SUSPECT_STALL
                            healthState = DataPlaneHealthState.DATA_PLANE_DEGRADED
                            suspectStartedAtMs = now
                            probeStartedAtMs = now
                            lastProbeOutcome = null
                            probeInFlight = true
                            probeCountInEpoch++
                            startProbeForEpoch = epoch
                            nextDelay = CONFIRMED_STALL_TOTAL_MS
                        } else {
                            val suspectDue = (SUSPECT_STALL_THRESHOLD_MS - stalledMs).coerceAtLeast(1L)
                            val demandExpiryDue = ((lastOutboundDemandMs + DEMAND_ACTIVE_WINDOW_MS + 1L) - now)
                                .coerceAtLeast(1L)
                            nextDelay = minOf(suspectDue, demandExpiryDue)
                        }
                    }
                }
                StallDetectorState.SUSPECT_STALL -> {
                    val outcome = lastProbeOutcome
                    if (lastDataPlaneProgressMs > suspectStartedAtMs) {
                        detectorState = StallDetectorState.HEALTHY
                        healthState = DataPlaneHealthState.DATA_PLANE_HEALTHY
                        demandWithoutProgressSinceMs = -1L
                        probeInFlight = false
                        probeJob?.cancel()
                        probeJob = null
                        nextDelay = null
                    } else if ((now - lastOutboundDemandMs) > DEMAND_ACTIVE_WINDOW_MS) {
                        detectorState = StallDetectorState.HEALTHY
                        healthState = DataPlaneHealthState.DATA_PLANE_HEALTHY
                        demandWithoutProgressSinceMs = -1L
                        probeInFlight = false
                        probeJob?.cancel()
                        probeJob = null
                        nextDelay = null
                    } else if (outcome is StallProbeOutcome.Success || outcome is StallProbeOutcome.TargetFailure) {
                        detectorState = StallDetectorState.HEALTHY
                        healthState = DataPlaneHealthState.DATA_PLANE_HEALTHY
                        demandWithoutProgressSinceMs = -1L
                        probeCooldownUntilMs = now + SUCCESSFUL_PROBE_GRACE_MS
                        probeInFlight = false
                        nextDelay = null
                    } else if (outcome is StallProbeOutcome.Inconclusive) {
                        detectorState = StallDetectorState.HEALTHY
                        healthState = DataPlaneHealthState.DATA_PLANE_DEGRADED
                        demandWithoutProgressSinceMs = -1L
                        probeCooldownUntilMs = now + INCONCLUSIVE_RETRY_COOLDOWN_MS
                        probeInFlight = false
                        nextDelay = null
                    } else if (outcome is StallProbeOutcome.TransportFailure) {
                        val totalStall = now - suspectStartedAtMs
                        if (totalStall >= CONFIRMED_STALL_TOTAL_MS) {
                            detectorState = StallDetectorState.CONFIRMED_STALL
                            healthState = DataPlaneHealthState.DATA_PLANE_STALLED
                            firstProgressAfterConnectMs = -1L
                            stableProgressReported = false
                            probeInFlight = false
                            triggerEpoch = epoch
                            triggerStallDuration = totalStall
                            triggerDetail = outcome.reason
                            nextDelay = null
                        } else {
                            val remainConfirm = (CONFIRMED_STALL_TOTAL_MS - totalStall).coerceAtLeast(1L)
                            val remainDemand = ((lastOutboundDemandMs + DEMAND_ACTIVE_WINDOW_MS + 1L) - now)
                                .coerceAtLeast(1L)
                            nextDelay = minOf(remainConfirm, remainDemand)
                        }
                    } else {
                        val elapsedProbe = now - probeStartedAtMs
                        if (elapsedProbe >= PROBE_TIMEOUT_MS + 100L && probeInFlight) {
                            lastProbeOutcome = StallProbeOutcome.Inconclusive("Timeout interno de sonda")
                            probeInFlight = false
                            detectorState = StallDetectorState.HEALTHY
                            demandWithoutProgressSinceMs = -1L
                            probeCooldownUntilMs = now + INCONCLUSIVE_RETRY_COOLDOWN_MS
                            nextDelay = null
                        } else {
                            val remainProbe = ((PROBE_TIMEOUT_MS + 100L) - elapsedProbe).coerceAtLeast(1L)
                            val remainConfirm = (CONFIRMED_STALL_TOTAL_MS - (now - suspectStartedAtMs)).coerceAtLeast(1L)
                            nextDelay = minOf(remainProbe, remainConfirm)
                        }
                    }
                }
                StallDetectorState.CONFIRMED_STALL -> {
                    nextDelay = null
                }
            }
        }

        stableProgressToReport?.let { (ep, dur) ->
            onStableDataPlaneProgress(ep, dur)
        }

        startProbeForEpoch?.let { ep ->
            AppLogger.warn(
                TAG,
                "SUSPECT_STALL epoch=$ep network=${networkTypeProvider()} flows=${activeFlowsCountProvider()} txDelta=$txBytesSinceDemandWindow rxDelta=$rxBytesSinceDemandWindow udpgw=${udpgwStateProvider()} holder=${transportStateProvider()}"
            )
            launchProbe(ep)
        }

        triggerEpoch?.let { ep ->
            val snap = snapshot()
            AppLogger.warn(
                TAG,
                "CONFIRMED_STALL epoch=$ep stallDurationMs=$triggerStallDuration " +
                    "network=${networkTypeProvider()} policy=${tunPolicyProvider()} holder=${transportStateProvider()} " +
                    "udpgw=${udpgwStateProvider()} flows=${activeFlowsCountProvider()} " +
                    "txDelta=$txBytesSinceDemandWindow rxDelta=$rxBytesSinceDemandWindow " +
                    "lastAck=${snap.lastTcpAckProgressMs} lastUdp=${snap.lastUdpDataProgressMs} sshCtrl=${snap.lastSshControlActivityMs} " +
                    "outcome=$triggerDetail"
            )
            onTrafficStallConfirmed(ep, triggerStallDuration, triggerDetail)
        }

        return nextDelay
    }

    private fun computeNextDelayLocked(now: Long): Long? {
        if (!running) return null
        return when (detectorState) {
            StallDetectorState.HEALTHY,
            StallDetectorState.RECOVERED -> {
                if (demandWithoutProgressSinceMs < 0L) return null
                val baseline = maxOf(demandWithoutProgressSinceMs, lastDataPlaneProgressMs)
                val suspectDue = (SUSPECT_STALL_THRESHOLD_MS - (now - baseline)).coerceAtLeast(1L)
                val demandExpiryDue = ((lastOutboundDemandMs + DEMAND_ACTIVE_WINDOW_MS + 1L) - now).coerceAtLeast(1L)
                minOf(suspectDue, demandExpiryDue)
            }
            StallDetectorState.SUSPECT_STALL -> {
                val confirmDue = (CONFIRMED_STALL_TOTAL_MS - (now - suspectStartedAtMs)).coerceAtLeast(1L)
                val demandExpiryDue = ((lastOutboundDemandMs + DEMAND_ACTIVE_WINDOW_MS + 1L) - now).coerceAtLeast(1L)
                minOf(confirmDue, demandExpiryDue)
            }
            StallDetectorState.CONFIRMED_STALL -> null
        }
    }

    private fun scheduleTimer(initialDelayMs: Long, expectedEpoch: Long) {
        synchronized(lock) {
            if (!running || activeEpoch != expectedEpoch) return
            scheduledTimerJob?.cancel()
            scheduledTimerJob = scope.launch {
                var nextWait: Long? = initialDelayMs.coerceAtLeast(1L)
                while (isActive && nextWait != null) {
                    try {
                        delayFn(nextWait)
                    } catch (ce: CancellationException) {
                        throw ce
                    }
                    val currentEpochMatches = synchronized(lock) { running && activeEpoch == expectedEpoch }
                    if (!currentEpochMatches) break
                    nextWait = evaluateAt(clockMs())
                }
            }
        }
    }

    private fun scheduleStableProgressCheck(delayMs: Long, expectedEpoch: Long) {
        synchronized(lock) {
            if (!running || activeEpoch != expectedEpoch) return
            stableProgressJob?.cancel()
            stableProgressJob = scope.launch {
                delayFn(delayMs.coerceAtLeast(1L))
                val report: Pair<Long, Long>? = synchronized(lock) {
                    if (!running || activeEpoch != expectedEpoch || stableProgressReported || firstProgressAfterConnectMs < 0L) {
                        null
                    } else if (detectorState == StallDetectorState.HEALTHY) {
                        val elapsed = clockMs() - firstProgressAfterConnectMs
                        if (elapsed >= STABLE_DATA_PLANE_RESET_MS) {
                            stableProgressReported = true
                            expectedEpoch to elapsed
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
                if (report != null) {
                    onStableDataPlaneProgress(report.first, report.second)
                }
            }
        }
    }

    private fun launchProbe(probeEpoch: Long) {
        probeJob?.cancel()
        probeJob = scope.launch {
            val t0 = clockMs()
            val outcome = try {
                withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                    probeRunner(probeEpoch, PROBE_TIMEOUT_MS)
                } ?: StallProbeOutcome.TransportFailure("Timeout de sonda (${PROBE_TIMEOUT_MS} ms)")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                StallProbeOutcome.Inconclusive(t.message ?: t.javaClass.simpleName)
            }

            val rtt = (clockMs() - t0).coerceAtLeast(0L)
            var nextDelay: Long? = null
            var shouldEvaluateNow = false
            synchronized(lock) {
                if (!running || activeEpoch != probeEpoch || detectorState != StallDetectorState.SUSPECT_STALL) {
                    AppLogger.debug(TAG, "Resultado de sonda descartado por época/estado (probeEpoch=$probeEpoch, current=$activeEpoch, state=$detectorState)")
                    return@launch
                }
                probeInFlight = false
                lastProbeOutcome = outcome
                shouldEvaluateNow = true
            }
            AppLogger.info(TAG, "PROBE_RESULT epoch=$probeEpoch rttMs=$rtt outcome=$outcome")
            if (shouldEvaluateNow) {
                evaluateAt(clockMs())?.let { delayMs ->
                    scheduleTimer(delayMs, probeEpoch)
                }
            }
        }
    }

    private fun cancelTimersLocked() {
        scheduledTimerJob?.cancel()
        scheduledTimerJob = null
        probeJob?.cancel()
        probeJob = null
        stableProgressJob?.cancel()
        stableProgressJob = null
    }

    companion object {
        private const val TAG = "TrafficStallWatchdog"
        internal const val SUSPECT_STALL_THRESHOLD_MS = 4_500L
        internal const val PROBE_TIMEOUT_MS = 3_500L
        internal const val CONFIRMED_STALL_TOTAL_MS = 10_000L
        internal const val DEMAND_ACTIVE_WINDOW_MS = 8_000L
        internal const val SUCCESSFUL_PROBE_GRACE_MS = 20_000L
        internal const val INCONCLUSIVE_RETRY_COOLDOWN_MS = 5_000L
        internal const val STABLE_DATA_PLANE_RESET_MS = 30_000L

        /**
         * Performs a real, zero-cache wire-format DNS-over-TCP probe using managed leases on
         * [transportHolder] against configured primary and secondary DNS endpoints so single-target
         * failures can be distinguished from global transport blackholes without circular DnsManager calls.
         */
        suspend fun probeThroughTransportHolder(
            transportHolder: TunnelTransportHolder,
            expectedEpoch: Long,
            dnsConfig: DnsManager.ResolvedDnsConfig?,
            timeoutMs: Long = PROBE_TIMEOUT_MS,
            clockMs: () -> Long = { MonotonicClock.elapsedRealtimeMs() }
        ): StallProbeOutcome = withContext(Dispatchers.IO) {
            if (!transportHolder.isEpochActive(expectedEpoch)) {
                return@withContext StallProbeOutcome.Inconclusive("Época $expectedEpoch inactiva antes de sonda")
            }
            val cfg = dnsConfig ?: return@withContext StallProbeOutcome.Inconclusive("Sin configuración DNS para sonda")
            val primary = cfg.primaryDns.trim().takeIf { DnsManager.isValidIpv4(it) }
                ?: return@withContext StallProbeOutcome.Inconclusive("DNS primario inválido")
            val secondary = cfg.secondaryDns.trim().takeIf { DnsManager.isValidIpv4(it) && it != primary }

            val startedAt = clockMs()
            val primaryResult = probeSingleDnsTcpEndpoint(
                transportHolder = transportHolder,
                expectedEpoch = expectedEpoch,
                dnsIp = primary,
                timeoutMs = if (secondary != null) minOf(timeoutMs, 2_000L) else timeoutMs
            )
            when (primaryResult) {
                is SingleProbeResult.Ok -> {
                    return@withContext StallProbeOutcome.Success(
                        rttMs = (clockMs() - startedAt).coerceAtLeast(0L),
                        detail = "$primary:53"
                    )
                }
                is SingleProbeResult.Aborted -> {
                    return@withContext StallProbeOutcome.Inconclusive(primaryResult.reason)
                }
                is SingleProbeResult.Failed -> {
                    if (secondary == null) {
                        return@withContext StallProbeOutcome.Inconclusive(
                            "Destino único ($primary:53) falló sin evidencia independiente: ${primaryResult.reason}"
                        )
                    }
                    val elapsed = (clockMs() - startedAt).coerceAtLeast(0L)
                    val remaining = (timeoutMs - elapsed).coerceAtLeast(750L)
                    val secondaryResult = probeSingleDnsTcpEndpoint(
                        transportHolder = transportHolder,
                        expectedEpoch = expectedEpoch,
                        dnsIp = secondary,
                        timeoutMs = remaining
                    )
                    return@withContext when (secondaryResult) {
                        is SingleProbeResult.Ok -> StallProbeOutcome.TargetFailure(
                            "$primary falló (${primaryResult.reason}), pero $secondary respondió"
                        )
                        is SingleProbeResult.Aborted -> StallProbeOutcome.Inconclusive(secondaryResult.reason)
                        is SingleProbeResult.Failed -> StallProbeOutcome.TransportFailure(
                            "$primary (${primaryResult.reason}) y $secondary (${secondaryResult.reason}) fallaron sobre el túnel"
                        )
                    }
                }
            }
        }

        private sealed interface SingleProbeResult {
            data object Ok : SingleProbeResult
            data class Aborted(val reason: String) : SingleProbeResult
            data class Failed(val reason: String) : SingleProbeResult
        }

        private suspend fun probeSingleDnsTcpEndpoint(
            transportHolder: TunnelTransportHolder,
            expectedEpoch: Long,
            dnsIp: String,
            timeoutMs: Long
        ): SingleProbeResult {
            if (!transportHolder.isEpochActive(expectedEpoch)) {
                return SingleProbeResult.Aborted("Cambio de época durante sonda")
            }
            val result = withTimeoutOrNull(timeoutMs) {
                val stream = try {
                    transportHolder.openControlTcpTunnel(dnsIp, 53, timeoutMs.toInt())
                } catch (e: TransportReconnectingException) {
                    return@withTimeoutOrNull SingleProbeResult.Aborted(e.message ?: "Transporte reconectando")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    return@withTimeoutOrNull SingleProbeResult.Failed(t.message ?: t.javaClass.simpleName)
                }

                stream.use { s ->
                    if (!transportHolder.isEpochActive(expectedEpoch)) {
                        return@withTimeoutOrNull SingleProbeResult.Aborted("Época $expectedEpoch invalidada")
                    }
                    try {
                        val txId = Random.nextInt(1, 0xFFFF)
                        val query = buildProbeDnsQuery(txId)
                        val frame = ByteArray(2 + query.size)
                        frame[0] = ((query.size ushr 8) and 0xFF).toByte()
                        frame[1] = (query.size and 0xFF).toByte()
                        System.arraycopy(query, 0, frame, 2, query.size)
                        s.outputStream.write(frame)
                        s.outputStream.flush()

                        val resp = readTcpDnsFrame(s.inputStream)
                        if (resp.size >= 12) {
                            val respTx = ((resp[0].toInt() and 0xFF) shl 8) or (resp[1].toInt() and 0xFF)
                            val isResponse = (resp[2].toInt() and 0x80) != 0
                            if (respTx == txId && isResponse) {
                                SingleProbeResult.Ok
                            } else {
                                SingleProbeResult.Failed("Respuesta DNS incoherente (tx=$respTx expected=$txId)")
                            }
                        } else {
                            SingleProbeResult.Failed("Respuesta DNS truncada (${resp.size}B)")
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        SingleProbeResult.Failed(t.message ?: t.javaClass.simpleName)
                    }
                }
            }
            return result ?: SingleProbeResult.Failed("Timeout ${timeoutMs}ms")
        }

        private fun readTcpDnsFrame(input: InputStream): ByteArray {
            val lenBuf = ByteArray(2)
            readExact(input, lenBuf, 2)
            val frameLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
            if (frameLen !in 12..65535) {
                throw IOException("Longitud de trama DNS inválida: $frameLen")
            }
            val body = ByteArray(frameLen)
            readExact(input, body, frameLen)
            return body
        }

        private fun readExact(input: InputStream, dest: ByteArray, targetLen: Int) {
            var offset = 0
            while (offset < targetLen) {
                val n = input.read(dest, offset, targetLen - offset)
                if (n < 0) throw EOFException("EOF leyendo sonda DNS")
                offset += n
            }
        }

        private fun buildProbeDnsQuery(txId: Int): ByteArray {
            // Minimal A-record wire query for "cloudflare-dns.com" / root-like health check
            val packet = ByteArray(33)
            packet[0] = ((txId ushr 8) and 0xFF).toByte()
            packet[1] = (txId and 0xFF).toByte()
            packet[2] = 0x01 // RD=1
            packet[5] = 0x01 // QDCOUNT=1
            var pos = 12
            val labels = listOf("example", "com")
            labels.forEach { label ->
                packet[pos++] = label.length.toByte()
                for (ch in label) {
                    packet[pos++] = ch.code.toByte()
                }
            }
            packet[pos++] = 0x00 // terminator
            packet[pos++] = 0x00
            packet[pos++] = 0x01 // QTYPE A
            packet[pos++] = 0x00
            packet[pos] = 0x01 // QCLASS IN
            return packet.copyOf(pos + 1)
        }
    }
}
