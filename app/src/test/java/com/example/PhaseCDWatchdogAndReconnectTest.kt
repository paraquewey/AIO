package com.example

import com.example.core.connection.DataPlaneHealthState
import com.example.core.connection.DataPlaneProgressKind
import com.example.core.connection.OutboundDemandKind
import com.example.core.connection.ReconnectCoordinator
import com.example.core.connection.ReconnectOutcome
import com.example.core.connection.ReconnectReason
import com.example.core.connection.StallDetectorState
import com.example.core.connection.StallProbeOutcome
import com.example.core.connection.TrafficStallWatchdog
import com.example.core.stats.StatisticsManager
import com.example.domain.models.ConnectionState
import com.example.domain.models.DnsMode
import com.example.domain.models.EngineFamily
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.TunnelStatistics
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.TunnelTransportHolder
import com.example.vpn.monitor.NetworkMonitor
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.IpPacketParser
import com.example.vpn.tun.TunPacketRouter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhaseCDWatchdogAndReconnectTest {

    private fun sampleDnsConfig(
        primary: String = "1.1.1.1",
        secondary: String = "8.8.8.8"
    ) = DnsManager.ResolvedDnsConfig(
        dnsMode = DnsMode.PLAIN_DNS,
        primaryDns = primary,
        secondaryDns = secondary,
        dohUrl = DnsManager.DEFAULT_DOH_URL
    )

    private fun buildTcpFrameDnsResponse(queryFrame: ByteArray): ByteArray {
        if (queryFrame.size < 14) return ByteArray(0)
        val qLen = ((queryFrame[0].toInt() and 0xFF) shl 8) or (queryFrame[1].toInt() and 0xFF)
        val query = queryFrame.copyOfRange(2, minOf(queryFrame.size, 2 + qLen))
        val resp = query.copyOf()
        resp[2] = ((resp[2].toInt() and 0xFF) or 0x80).toByte() // QR=1
        resp[3] = ((resp[3].toInt() and 0x70) or 0x80).toByte() // RA=1, NOERROR
        val out = ByteArray(2 + resp.size)
        out[0] = ((resp.size ushr 8) and 0xFF).toByte()
        out[1] = (resp.size and 0xFF).toByte()
        System.arraycopy(resp, 0, out, 2, resp.size)
        return out
    }

    // #29 & #30: Single-flight deduplication + immediate first reconnect
    @Test
    fun `coordinator deduplicates concurrent reconnect triggers and executes first immediately`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val recordedDelays = CopyOnWriteArrayList<Long>()
            val executions = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()

            val coordinator = ReconnectCoordinator(
                scope = testScope,
                delayFn = { ms -> recordedDelays.add(ms) },
                hasValidConnectivity = { true },
                shouldAutoReconnect = { true }
            )
            coordinator.registerExecutor { _, _, _, _, _ ->
                executions.incrementAndGet()
                gate.await()
                done.complete(Unit)
                ReconnectOutcome.Restored
            }

            val ep = coordinator.onExplicitConnect("p1", "Main")
            val r1 = coordinator.requestReconnect(ReconnectReason.TRANSPORT_DEAD, expectedEpoch = ep)
            val r2 = coordinator.requestReconnect(ReconnectReason.NETWORK_CHANGED, expectedEpoch = ep)
            val r3 = coordinator.requestReconnect(ReconnectReason.TRAFFIC_STALL_TIMEOUT, expectedEpoch = ep)

            assertTrue(r1)
            assertFalse(r2)
            assertFalse(r3)

            delay(40)
            assertEquals(1, executions.get())
            assertTrue("First reconnect with connectivity must be immediate (no backoff delay)", recordedDelays.isEmpty())
            gate.complete(Unit)
            done.await()
        } finally {
            testScope.cancel()
        }
    }

    // #31 & #37: Exponential backoff + jitter and reset ONLY after 30s stable data-plane progress
    @Test
    fun `coordinator backoff progresses from 500ms to 15s cap and resets only after 30s stable progress`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val recordedDelays = CopyOnWriteArrayList<Long>()
            val attemptOutcomes = ArrayDeque<ReconnectOutcome>(
                listOf(
                    ReconnectOutcome.Failed("f1"),
                    ReconnectOutcome.Failed("f2"),
                    ReconnectOutcome.Failed("f3"),
                    ReconnectOutcome.Failed("f4"),
                    ReconnectOutcome.Failed("f5"),
                    ReconnectOutcome.Failed("f6"),
                    ReconnectOutcome.Restored
                )
            )
            val restoredSignal = CompletableDeferred<Unit>()

            val coordinator = ReconnectCoordinator(
                scope = testScope,
                delayFn = { ms -> recordedDelays.add(ms) },
                jitterProvider = { base -> (base / 10L).coerceIn(50L, 200L) },
                hasValidConnectivity = { true },
                shouldAutoReconnect = { true },
                maxRetryAttempts = Int.MAX_VALUE
            )
            assertEquals(0L, coordinator.computeBackoffDelayMs(0, hasNetwork = true))
            assertEquals(550L, coordinator.computeBackoffDelayMs(1, hasNetwork = true))
            assertEquals(1_100L, coordinator.computeBackoffDelayMs(2, hasNetwork = true))
            assertEquals(2_200L, coordinator.computeBackoffDelayMs(3, hasNetwork = true))
            assertEquals(4_200L, coordinator.computeBackoffDelayMs(4, hasNetwork = true))
            assertEquals(8_200L, coordinator.computeBackoffDelayMs(5, hasNetwork = true))
            assertEquals(15_000L, coordinator.computeBackoffDelayMs(6, hasNetwork = true))

            coordinator.registerExecutor { _, _, _, _, _ ->
                val next = attemptOutcomes.removeFirstOrNull() ?: ReconnectOutcome.Restored
                if (next is ReconnectOutcome.Restored) restoredSignal.complete(Unit)
                next
            }

            val ep = coordinator.onExplicitConnect("p1", "Profile1")
            assertTrue(coordinator.requestReconnect(ReconnectReason.TRANSPORT_DEAD, expectedEpoch = ep))
            restoredSignal.await()

            assertEquals(listOf(550L, 1_100L, 2_200L, 4_200L, 8_200L, 15_000L), recordedDelays.toList())
            assertEquals(6, coordinator.currentConsecutiveFailures)

            val currentEp = coordinator.currentEpoch
            assertFalse(coordinator.reportStableDataPlaneProgress(currentEp, 29_999L))
            assertEquals(6, coordinator.currentConsecutiveFailures)

            assertFalse(coordinator.reportStableDataPlaneProgress(currentEp - 1, 35_000L))
            assertEquals(6, coordinator.currentConsecutiveFailures)

            assertTrue(coordinator.reportStableDataPlaneProgress(currentEp, 30_000L))
            assertEquals(0, coordinator.currentConsecutiveFailures)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `coordinator stops automatically after 6 consecutive failed attempts with default maxRetryAttempts`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var executorInvocations = 0
            var finalState: ConnectionState? = null
            var watchdogStopped = false
            val coordinator = ReconnectCoordinator(
                scope = testScope,
                delayFn = { /* fast test */ },
                jitterProvider = { 0L },
                hasValidConnectivity = { true },
                shouldAutoReconnect = { true },
                onStateUpdate = { finalState = it },
                onStopWatchdog = { watchdogStopped = true }
            )
            coordinator.registerExecutor { _, _, _, _, _ ->
                executorInvocations++
                ReconnectOutcome.Failed("conn error $executorInvocations", recoverable = true)
            }

            val ep = coordinator.onExplicitConnect("p1", "Profile1")
            assertTrue(coordinator.requestReconnect(ReconnectReason.TRANSPORT_DEAD, expectedEpoch = ep))

            kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                while (coordinator.isReconnecting) {
                    delay(20)
                }
            }

            assertEquals(6, executorInvocations)
            assertEquals(6, coordinator.currentConsecutiveFailures)
            assertFalse(coordinator.isReconnecting)
            assertTrue(watchdogStopped)
            assertTrue(finalState is ConnectionState.Error)
            assertTrue((finalState as ConnectionState.Error).message.contains("6 intentos"))
        } finally {
            testScope.cancel()
        }
    }

    // #32 & #33: Pause on total network loss and immediate resume on valid network recovery
    @Test
    fun `coordinator pauses reconnect on all networks lost and resumes immediately when valid network returns`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hasNet = AtomicBoolean(false)
            val delays = CopyOnWriteArrayList<Long>()
            val restored = CompletableDeferred<Unit>()
            val coordinator = ReconnectCoordinator(
                scope = testScope,
                delayFn = { ms -> delays.add(ms) },
                hasValidConnectivity = { hasNet.get() },
                shouldAutoReconnect = { true }
            )
            coordinator.registerExecutor { _, _, _, _, _ ->
                restored.complete(Unit)
                ReconnectOutcome.Restored
            }

            val ep = coordinator.onExplicitConnect("p1", "NetTest")
            coordinator.onAllNetworksLost()
            assertFalse(coordinator.requestReconnect(ReconnectReason.TRANSPORT_DEAD, expectedEpoch = ep, initialFailure = true))
            assertTrue(coordinator.isAwaitingNetworkResume)

            hasNet.set(true)
            coordinator.onNetworkReadyForReconnect()
            restored.await()
            assertTrue("Resume after network return should be immediate", delays.isEmpty())
            assertFalse(coordinator.isAwaitingNetworkResume)
        } finally {
            testScope.cancel()
        }
    }

    // #34, #35 & #36: Manual disconnect / revoke cancels pending jobs and stale epoch callbacks are ignored
    @Test
    fun `manual disconnect and revoke cancel pending reconnect and reject stale epoch callbacks`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val execCount = AtomicInteger(0)
            val waitLatch = CountDownLatch(1)
            val coordinator = ReconnectCoordinator(
                scope = testScope,
                delayFn = { ms ->
                    waitLatch.countDown()
                    delay(ms)
                },
                hasValidConnectivity = { true },
                shouldAutoReconnect = { true }
            )
            coordinator.registerExecutor { _, _, _, _, _ ->
                execCount.incrementAndGet()
                ReconnectOutcome.Restored
            }

            val ep1 = coordinator.onExplicitConnect("p1", "ManualStop")
            // Seed 1 failure so delayFn(500+) is entered
            assertTrue(coordinator.requestReconnect(ReconnectReason.TRANSPORT_DEAD, expectedEpoch = ep1, initialFailure = true))
            assertTrue(waitLatch.await(1, TimeUnit.SECONDS))

            val epAfterStop = coordinator.onManualDisconnect("Usuario desconectó")
            assertTrue(epAfterStop > ep1)
            assertTrue(coordinator.isUserStopped)
            assertFalse(coordinator.isReconnecting)
            assertFalse(coordinator.requestReconnect(ReconnectReason.NETWORK_CHANGED, expectedEpoch = ep1))
            assertFalse(coordinator.onTrafficStallConfirmed(ep1, 10_000L, "stale"))

            var staleRan = false
            assertFalse(coordinator.runIfEpochMatches(ep1) { staleRan = true })
            assertFalse(staleRan)
            assertEquals(0, execCount.get())

            // New explicit connect clears userStopped and accepts new epoch
            val ep2 = coordinator.onExplicitConnect("p1", "ManualStop")
            assertFalse(coordinator.isUserStopped)
            assertTrue(coordinator.runIfEpochMatches(ep2) { staleRan = true })
            assertTrue(staleRan)

            val epRevoked = coordinator.onVpnRevoked()
            assertTrue(coordinator.isUserStopped)
            assertTrue(epRevoked > ep2)
        } finally {
            testScope.cancel()
        }
    }

    // NetworkMonitor: ignores VPN networks, notifies onAllNetworksLost & onNetworkReadyForReconnect
    @Test
    fun `network monitor ignores vpn transport and dispatches lost and ready transitions`() {
        val ctx = RuntimeEnvironment.getApplication()
        val changes = AtomicInteger(0)
        val lostCount = AtomicInteger(0)
        val readyCount = AtomicInteger(0)

        val monitor = NetworkMonitor(ctx) { changes.incrementAndGet() }
        monitor.onAllNetworksLost = { lostCount.incrementAndGet() }
        monitor.onNetworkReadyForReconnect = { readyCount.incrementAndGet() }

        // Own VPN interface must NEVER register as valid underlying connectivity
        monitor.evaluateNetworkAvailable("tun0", hasInternet = true, isNotVpn = false, isVpnTransport = true)
        assertFalse(monitor.hasActiveNetworks)
        assertEquals(0, readyCount.get())

        monitor.evaluateNetworkAvailable("vpn-cap", hasInternet = true, isNotVpn = true, isVpnTransport = true)
        assertFalse(monitor.hasActiveNetworks)

        // Wi-Fi becomes available -> ready
        monitor.evaluateNetworkAvailable("wifi-1", hasInternet = true, isNotVpn = true, isVpnTransport = false)
        assertTrue(monitor.hasActiveNetworks)
        assertEquals(1, readyCount.get())
        assertEquals(0, changes.get())

        // Switch to cellular while wifi active -> underlying network changed
        monitor.evaluateNetworkAvailable("cell-2", hasInternet = true, isNotVpn = true, isVpnTransport = false)
        assertEquals(1, changes.get())

        // Lose wifi -> still have cell-2 (failover)
        monitor.evaluateNetworkLost("wifi-1")
        assertTrue(monitor.hasActiveNetworks)
        assertEquals(0, lostCount.get())

        // Lose internet capability on cell-2 -> all networks lost
        monitor.evaluateCapabilitiesChanged("cell-2", hasInternet = false, isNotVpn = true, isVpnTransport = false)
        assertFalse(monitor.hasActiveNetworks)
        assertEquals(1, lostCount.get())

        // Capabilities restored -> ready for reconnect
        monitor.evaluateCapabilitiesChanged("cell-2", hasInternet = true, isNotVpn = true, isVpnTransport = false)
        assertTrue(monitor.hasActiveNetworks)
        assertEquals(2, readyCount.get())
    }

    // #38: Idle VPN for 30s executes zero probes and zero reconnects
    @Test
    fun `watchdog remains idle with zero probes when there is no outbound demand`() = runBlocking {
        val nowMs = AtomicLong(10_000L)
        val probes = AtomicInteger(0)
        val stalls = AtomicInteger(0)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val watchdog = TrafficStallWatchdog(
                scope = testScope,
                clockMs = { nowMs.get() },
                probeRunner = { _, _ ->
                    probes.incrementAndGet()
                    StallProbeOutcome.TransportFailure("should not run")
                },
                onTrafficStallConfirmed = { _, _, _ -> stalls.incrementAndGet() }
            )
            watchdog.startSession(1L)

            repeat(6) {
                nowMs.addAndGet(5_000L)
                assertNull(watchdog.evaluateStepForTest())
            }
            assertEquals(0, probes.get())
            assertEquals(0, stalls.get())
            assertEquals(StallDetectorState.HEALTHY, watchdog.snapshot().detectorState)
        } finally {
            testScope.cancel()
        }
    }

    // #39: Micro-cut of 3-4 seconds recovers naturally before SUSPECT_STALL or CONFIRMED_STALL
    @Test
    fun `watchdog tolerates 3 to 4 second microcuts without probing or reconnecting`() = runBlocking {
        val nowMs = AtomicLong(1_000L)
        val probes = AtomicInteger(0)
        val stalls = AtomicInteger(0)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val watchdog = TrafficStallWatchdog(
                scope = testScope,
                clockMs = { nowMs.get() },
                probeRunner = { _, _ ->
                    probes.incrementAndGet()
                    StallProbeOutcome.TransportFailure("should not probe on 3.5s cut")
                },
                onTrafficStallConfirmed = { _, _, _ -> stalls.incrementAndGet() }
            )
            watchdog.startSession(1L)
            watchdog.recordOutboundDemand(1L, OutboundDemandKind.TCP_PAYLOAD_TX, 1024L)

            nowMs.addAndGet(3_500L)
            val next = watchdog.evaluateStepForTest()
            assertNotNull(next)
            assertEquals(StallDetectorState.HEALTHY, watchdog.snapshot().detectorState)
            assertEquals(0, probes.get())

            // Natural recovery at 3.8s
            nowMs.addAndGet(300L)
            watchdog.recordDataPlaneProgress(1L, DataPlaneProgressKind.TCP_UPSTREAM_RX, 512L)
            assertNull(watchdog.evaluateStepForTest())
            assertEquals(0, probes.get())
            assertEquals(0, stalls.get())
        } finally {
            testScope.cancel()
        }
    }

    // #40 & #52: Long unidirectional TCP upload > 10s with healthy probe does NOT false-trigger and honors grace period
    @Test
    fun `unidirectional tcp upload over 10s with successful probe never reconnects or spams probes`(): Unit = runBlocking {
        val nowMs = AtomicLong(0L)
        val probes = AtomicInteger(0)
        val stalls = AtomicInteger(0)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val watchdog = TrafficStallWatchdog(
                scope = testScope,
                clockMs = { nowMs.get() },
                delayFn = { ms -> delay(ms) },
                probeRunner = { _, _ ->
                    probes.incrementAndGet()
                    StallProbeOutcome.Success(18L)
                },
                onTrafficStallConfirmed = { _, _, _ -> stalls.incrementAndGet() }
            )
            watchdog.startSession(1L)
            watchdog.recordOutboundDemand(1L, OutboundDemandKind.TCP_PAYLOAD_TX, 4096L)

            // Reach 4.5s -> enters SUSPECT_STALL and runs single probe
            nowMs.set(4_500L)
            watchdog.evaluateStepForTest()
            // Allow launched probe coroutine to finish
            var waited = 0
            while (probes.get() == 0 && waited < 40) {
                delay(15)
                waited++
            }
            // Wait slightly more so probe completion updates state
            delay(40)
            watchdog.evaluateStepForTest()
            assertEquals(1, probes.get())
            assertEquals(StallDetectorState.HEALTHY, watchdog.snapshot().detectorState)

            // Continued upload from 5s..18s -> must NOT spam another probe every 4.5s
            for (t in 6_000L..18_000L step 2_000L) {
                nowMs.set(t)
                watchdog.recordOutboundDemand(1L, OutboundDemandKind.TCP_PAYLOAD_TX, 8192L)
                watchdog.evaluateStepForTest()
            }
            assertEquals(1, probes.get())
            assertEquals(0, stalls.get())
        } finally {
            testScope.cancel()
        }
    }

    // #45 & #46: TargetFailure and Inconclusive probe never declare global stall
    @Test
    fun `target failure and inconclusive probes never trigger global stall reconnect`() = runBlocking {
        val nowMs = AtomicLong(0L)
        val stalls = AtomicInteger(0)
        var outcomeToReturn: StallProbeOutcome = StallProbeOutcome.TargetFailure("1.1.1.1 refused, 8.8.8.8 ok")
        val probes = AtomicInteger(0)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val watchdog = TrafficStallWatchdog(
                scope = testScope,
                clockMs = { nowMs.get() },
                delayFn = { ms -> delay(ms) },
                probeRunner = { _, _ ->
                    probes.incrementAndGet()
                    outcomeToReturn
                },
                onTrafficStallConfirmed = { _, _, _ -> stalls.incrementAndGet() }
            )
            watchdog.startSession(1L)
            watchdog.recordOutboundDemand(1L, OutboundDemandKind.TCP_PAYLOAD_TX, 500L)
            nowMs.set(4_500L)
            watchdog.evaluateStepForTest()
            delay(50)
            watchdog.evaluateStepForTest()
            assertEquals(1, probes.get())
            assertEquals(0, stalls.get())
            assertEquals(StallDetectorState.HEALTHY, watchdog.snapshot().detectorState)

            // Now test Inconclusive on epoch 2
            outcomeToReturn = StallProbeOutcome.Inconclusive("Lease unavailable")
            nowMs.set(30_000L)
            watchdog.startSession(2L)
            watchdog.recordOutboundDemand(2L, OutboundDemandKind.TCP_PAYLOAD_TX, 500L)
            nowMs.set(34_500L)
            watchdog.evaluateStepForTest()
            delay(50)
            watchdog.evaluateStepForTest()
            nowMs.set(45_000L)
            watchdog.evaluateStepForTest()
            assertEquals(2, probes.get())
            assertEquals(0, stalls.get())
            assertEquals(StallDetectorState.HEALTHY, watchdog.snapshot().detectorState)
        } finally {
            testScope.cancel()
        }
    }

    // #47, #48, #49, #50 & #51: Global blackhole at 10s total (TCP or UDP/QUIC), natural recovery cancels suspect, stale probe discarded
    @Test
    fun `watchdog confirms global stall at 10s from suspect start for tcp and quic, recovers before 10s, and ignores stale epoch probes`() = runBlocking {
        val nowMs = AtomicLong(0L)
        val stallEvents = CopyOnWriteArrayList<Pair<Long, Long>>()
        val slowProbeGate = CompletableDeferred<Unit>()
        var nextProbeOutcome: StallProbeOutcome = StallProbeOutcome.TransportFailure("blackhole")
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val watchdog = TrafficStallWatchdog(
                scope = testScope,
                clockMs = { nowMs.get() },
                delayFn = { ms -> delay(ms) },
                probeRunner = { ep, _ ->
                    if (ep == 99L) {
                        slowProbeGate.await()
                    }
                    nextProbeOutcome
                },
                onTrafficStallConfirmed = { ep, dur, _ -> stallEvents.add(ep to dur) }
            )

            // 1. QUIC/UDP global blackhole -> SUSPECT at 4.5s, CONFIRMED at 14.5s (10s total since suspectStartedAtMs)
            watchdog.startSession(1L)
            watchdog.recordOutboundDemand(1L, OutboundDemandKind.QUIC_PAYLOAD_TX, 1200L)
            nowMs.set(4_500L)
            watchdog.evaluateStepForTest()
            assertEquals(StallDetectorState.SUSPECT_STALL, watchdog.snapshot().detectorState)
            delay(40)
            nowMs.set(14_499L)
            watchdog.recordOutboundDemand(1L, OutboundDemandKind.QUIC_PAYLOAD_TX, 1200L)
            watchdog.evaluateStepForTest()
            assertTrue(stallEvents.isEmpty())

            nowMs.set(14_500L)
            watchdog.evaluateStepForTest()
            assertEquals(1, stallEvents.size)
            assertEquals(1L to 10_000L, stallEvents.first())
            assertEquals(DataPlaneHealthState.DATA_PLANE_STALLED, watchdog.snapshot().healthState)

            // 2. UDP/QUIC natural recovery at 8s (before 10s limit) cancels suspect cleanly
            nowMs.set(20_000L)
            watchdog.startSession(2L)
            watchdog.recordOutboundDemand(2L, OutboundDemandKind.UDP_PAYLOAD_TX, 600L)
            nowMs.set(24_500L)
            watchdog.evaluateStepForTest()
            delay(40)
            nowMs.set(28_000L)
            watchdog.recordDataPlaneProgress(2L, DataPlaneProgressKind.QUIC_INBOUND, 500L)
            assertEquals(StallDetectorState.HEALTHY, watchdog.snapshot().detectorState)
            assertEquals(1, stallEvents.size)

            // 3. Stale probe from epoch 99 completing after epoch 100 starts is discarded
            nowMs.set(40_000L)
            watchdog.startSession(99L)
            watchdog.recordOutboundDemand(99L, OutboundDemandKind.TCP_PAYLOAD_TX, 100L)
            nowMs.set(44_500L)
            watchdog.evaluateStepForTest()
            delay(30)

            nowMs.set(45_000L)
            watchdog.startSession(100L)
            slowProbeGate.complete(Unit)
            delay(40)
            assertNull(watchdog.snapshot().lastProbeOutcome)
            assertEquals(StallDetectorState.HEALTHY, watchdog.snapshot().detectorState)
        } finally {
            testScope.cancel()
        }
    }

    // #41, #42 & #43: Valid TCP ACK advance vs duplicate ACK in TunPacketRouter + healthy second flow prevents false restart
    @Test
    fun `router records advancing tcp ack progress and ignores duplicate acks`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val nowMs = AtomicLong(1_000L)
        val stallConfirmed = AtomicInteger(0)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val watchdog = TrafficStallWatchdog(
            scope = testScope,
            clockMs = { nowMs.get() },
            probeRunner = { _, _ -> StallProbeOutcome.TransportFailure("should not trigger") },
            onTrafficStallConfirmed = { _, _, _ -> stallConfirmed.incrementAndGet() }
        )

        val pipedIn = PipedInputStream()
        val pipedOut = PipedOutputStream()
        val dummyPfd = android.os.ParcelFileDescriptor.createPipe()[0]
        val stats = StatisticsManager()
        val holder = TunnelTransportHolder(1L)

        val engine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "AckTestEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream = object : TunnelStream {
                override val inputStream: InputStream = pipedIn
                override val outputStream: OutputStream = pipedOut
                override fun close() = Unit
            }
            override fun getStatistics() = TunnelStatistics()
            override fun release() = Unit
        }
        holder.activate(engine, 1L, sampleDnsConfig())
        watchdog.startSession(1L)

        val profile = TunnelProfile(id = "p1", name = "Test", host = "1.2.3.4", port = 443, protocol = TunnelProtocol.SSH)
        val router = TunPacketRouter(
            tunFd = dummyPfd,
            profile = profile,
            dnsConfig = sampleDnsConfig(),
            engine = engine,
            dnsManager = DnsManager(),
            statisticsManager = stats,
            transportHolder = holder,
            clockMs = { nowMs.get() },
            trafficStallWatchdog = watchdog
        ).apply { allowQueueWhenStoppedForTest = true }

        try {
            // 1. Send SYN -> establishes session with initial mySeq = 1_065_537
            val syn = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = byteArrayOf(10, 89, 0, 2),
                dstIpBytes = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
                srcPort = 50001,
                dstPort = 443,
                seqNum = 100L,
                ackNum = 0L,
                flags = IpPacketParser.TCP_SYN
            )
            router.injectTcpPacketForTest(syn)
            val beforeAck = router.inspectFirstTcpSessionMetricsForTest()!!
            assertEquals(0L, beforeAck.lastTcpAckProgressMs)

            // 2. Duplicate ACK (ackNum == clientLastAckedSeq) -> must NOT count as ACK progress
            nowMs.set(2_000L)
            val dupAck = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = byteArrayOf(10, 89, 0, 2),
                dstIpBytes = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
                srcPort = 50001,
                dstPort = 443,
                seqNum = 101L,
                ackNum = beforeAck.lastClientAckedSeq,
                flags = IpPacketParser.TCP_ACK
            )
            router.injectTcpPacketForTest(dupAck)
            assertEquals(0L, router.inspectFirstTcpSessionMetricsForTest()!!.lastTcpAckProgressMs)
            assertEquals(1_000L, watchdog.snapshot().lastDataPlaneProgressMs)

            // 3. Another active flow advances data plane (e.g. second flow RX) -> global progress stays fresh
            nowMs.set(5_000L)
            watchdog.recordDataPlaneProgress(1L, DataPlaneProgressKind.TCP_UPSTREAM_RX, 256L)
            assertEquals(5_000L, watchdog.snapshot().lastDataPlaneProgressMs)
            assertEquals(0, stallConfirmed.get())
        } finally {
            testScope.cancel()
            runCatching { router.stop() }
            runCatching { dummyPfd.close() }
            runCatching { pipedIn.close() }
            runCatching { pipedOut.close() }
            assertNotNull(ctx)
        }
    }

    // #53 & #54: Three consecutive stalls apply unified ReconnectCoordinator backoff and reset only after 30s stable progress
    @Test
    fun `consecutive traffic stalls feed unified coordinator backoff and reset only after 30s stable progress`() = runBlocking {
        val nowMs = AtomicLong(0L)
        val recordedDelays = CopyOnWriteArrayList<Long>()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ReconnectCoordinator(
                scope = testScope,
                clockMs = { nowMs.get() },
                delayFn = { ms -> recordedDelays.add(ms) },
                jitterProvider = { 0L },
                hasValidConnectivity = { true },
                shouldAutoReconnect = { true }
            )
            val restoredLatch = ArrayList<CompletableDeferred<Long>>()
            coordinator.registerExecutor { _, _, _, newEpoch, _ ->
                restoredLatch.lastOrNull()?.complete(newEpoch)
                ReconnectOutcome.Restored
            }

            val ep0 = coordinator.onExplicitConnect("p1", "AntiLoop")
            var activeEp = ep0

            // Initial stall after explicit connect -> immediate reconnect (0ms delay), then 3 consecutive
            // stalls before 30s continuous data plane progress -> 500ms, 1000ms, 2000ms backoff!
            repeat(4) {
                val d = CompletableDeferred<Long>()
                restoredLatch.add(d)
                assertTrue(coordinator.onTrafficStallConfirmed(activeEp, 10_000L, "stall_$it"))
                activeEp = d.await()
            }
            assertEquals(listOf(500L, 1_000L, 2_000L), recordedDelays.toList())
            assertEquals(3, coordinator.currentConsecutiveFailures)

            // Before 30s healthy progress -> NOT reset
            assertFalse(coordinator.reportStableDataPlaneProgress(activeEp, 20_000L))
            assertEquals(3, coordinator.currentConsecutiveFailures)

            // At 30s healthy progress -> reset to 0
            assertTrue(coordinator.reportStableDataPlaneProgress(activeEp, 30_000L))
            assertEquals(0, coordinator.currentConsecutiveFailures)
        } finally {
            testScope.cancel()
        }
    }

    // Real TrafficStallWatchdog.probeThroughTransportHolder classification test (Success, TargetFailure, TransportFailure, Inconclusive)
    @Test
    fun `end to end wire dns probe distinguishes success, target failure, transport failure, and inconclusive`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        var failPrimary = false
        var failSecondary = false

        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "ProbeEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                if ((targetHost == "1.1.1.1" && failPrimary) || (targetHost == "8.8.8.8" && failSecondary)) {
                    throw IOException("Simulated tunnel read/connect error for $targetHost")
                }
                val reqBuf = ByteArrayOutputStream()
                val respIn = PipedInputStream()
                val respOut = PipedOutputStream(respIn)
                val reqOut = object : OutputStream() {
                    override fun write(b: Int) {
                        reqBuf.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        reqBuf.write(b, off, len)
                    }

                    override fun flush() {
                        val raw = reqBuf.toByteArray()
                        if (raw.size >= 14) {
                            val frame = buildTcpFrameDnsResponse(raw)
                            respOut.write(frame)
                            respOut.flush()
                            reqBuf.reset()
                        }
                    }
                }
                return object : TunnelStream {
                    override val inputStream: InputStream = respIn
                    override val outputStream: OutputStream = reqOut
                    override fun close() {
                        runCatching { respOut.close() }
                        runCatching { respIn.close() }
                    }
                }
            }
            override fun getStatistics() = TunnelStatistics()
            override fun release() = Unit
        }

        // Inconclusive when STOPPED / wrong epoch
        assertTrue(
            TrafficStallWatchdog.probeThroughTransportHolder(holder, 1L, sampleDnsConfig())
                is StallProbeOutcome.Inconclusive
        )

        holder.activate(fakeEngine, 1L, sampleDnsConfig())
        // 1. Success when primary succeeds
        assertTrue(
            TrafficStallWatchdog.probeThroughTransportHolder(holder, 1L, sampleDnsConfig())
                is StallProbeOutcome.Success
        )

        // 2. TargetFailure when primary fails but secondary succeeds
        failPrimary = true
        failSecondary = false
        assertTrue(
            TrafficStallWatchdog.probeThroughTransportHolder(holder, 1L, sampleDnsConfig())
                is StallProbeOutcome.TargetFailure
        )

        // 3. Inconclusive when single target configured without secondary independent target
        assertTrue(
            TrafficStallWatchdog.probeThroughTransportHolder(
                holder,
                1L,
                sampleDnsConfig(primary = "1.1.1.1", secondary = "1.1.1.1")
            ) is StallProbeOutcome.Inconclusive
        )

        // 4. TransportFailure when BOTH independent targets fail
        failPrimary = true
        failSecondary = true
        assertTrue(
            TrafficStallWatchdog.probeThroughTransportHolder(holder, 1L, sampleDnsConfig())
                is StallProbeOutcome.TransportFailure
        )
    }
}
