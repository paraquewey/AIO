package com.example

import android.os.Build
import android.os.ParcelFileDescriptor
import com.example.core.network.AdaptiveNetworkTuner
import com.example.core.stats.StatisticsManager
import com.example.data.preferences.SettingsDataStore
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.DnsMode
import com.example.domain.models.EngineFamily
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunEngineMode
import com.example.domain.models.TunReconnectPolicy
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.TunnelStatistics
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.TransportDropCause
import com.example.engines.adapter.TransportHealthState
import com.example.engines.adapter.TransportReconnectingException
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.TunnelTransportHolder
import com.example.engines.adapter.UdpPacketResult
import com.example.engines.adapter.UdpRelayInboundPacket
import com.example.engines.adapter.UdpRelaySession
import com.example.engines.proxy.WifiShareProxyServer
import com.example.engines.ssh.BadVpnUdpgwClient
import com.example.engines.ssh.SshTunnelEngine
import com.example.engines.ssh.UdpgwProbeResult
import com.example.engines.ssh.UdpgwState
import com.example.vpn.service.AioVpnService
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.IpPacketParser
import com.example.vpn.tun.KotlinTunBackend
import com.example.vpn.tun.TunBackendStartResult
import com.example.vpn.tun.TunPacketRouter
import com.example.vpn.tun.TunnelSocketBridge
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhaseABTransportAndPolicyTest {

    private fun fakeEngine(name: String = "FakeEngine"): TunnelEngine = object : TunnelEngine {
        override val engineFamily = EngineFamily.SSH
        override val engineName = name
        override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
        override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
        override suspend fun initialize(context: EngineContext) = Unit
        override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
        override suspend fun stop() = Unit
        override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream = object : TunnelStream {
            override val inputStream: InputStream = ByteArrayInputStream(ByteArray(0))
            override val outputStream: OutputStream = ByteArrayOutputStream()
            override fun close() = Unit
        }
        override fun getStatistics() = TunnelStatistics()
        override fun release() = Unit
    }

    private fun fakeDnsConfig() = DnsManager.ResolvedDnsConfig(
        dnsMode = DnsMode.PLAIN_DNS,
        primaryDns = "1.1.1.1",
        secondaryDns = "1.0.0.1",
        dohUrl = DnsManager.DEFAULT_DOH_URL
    )

    // 1. Adquisición atómica de leases + 2. Rechazo durante RECONNECTING
    @Test
    fun `holder acquires leases atomically when ACTIVE and rejects during RECONNECTING or STOPPED`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        assertNull(holder.tryAcquireLease())

        holder.activate(fakeEngine("E1"), 1L, fakeDnsConfig())
        val lease1 = holder.tryAcquireLease()
        assertNotNull(lease1)
        assertEquals(1, holder.activeLeaseCount)
        assertEquals(1L, lease1!!.generation.epoch)
        lease1.close()
        assertEquals(0, holder.activeLeaseCount)

        val l2 = holder.tryAcquireLease()!!
        val job = async(Dispatchers.IO) { holder.markReconnecting(2L, timeoutMs = 300L) }
        var waitSpin = 0
        while (holder.currentState != TransportHealthState.RECONNECTING && waitSpin++ < 40) {
            delay(10L)
        }
        assertEquals(TransportHealthState.RECONNECTING, holder.currentState)
        assertNull(holder.tryAcquireLease())
        l2.close()
        assertEquals(0, job.await())
    }

    // 3. Lease permanece activa mientras el stream continúa utilizando el motor + 4. Liberación al cerrar recurso
    @Test
    fun `leased tunnel stream holds lease until closed and releases it on close`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        val streamClosed = AtomicBoolean(false)
        val engine = object : TunnelEngine by fakeEngine("StreamEngine") {
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream = object : TunnelStream {
                override val inputStream: InputStream = ByteArrayInputStream(byteArrayOf(1, 2, 3))
                override val outputStream: OutputStream = ByteArrayOutputStream()
                override fun close() {
                    streamClosed.set(true)
                }
            }
        }
        holder.activate(engine, 1L, fakeDnsConfig())

        val leasedStream = holder.openTcpTunnel("93.184.216.34", 443)
        assertEquals(1, holder.activeLeaseCount)
        assertFalse(streamClosed.get())

        leasedStream.close()
        assertTrue(streamClosed.get())
        assertEquals(0, holder.activeLeaseCount)
    }

    // 5. Drenaje natural dentro de 300ms
    @Test
    fun `markReconnecting completes cleanly when active lease releases within 300ms`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        holder.activate(fakeEngine(), 1L, fakeDnsConfig())
        val lease = holder.tryAcquireLease()!!

        val releaser = launch(Dispatchers.IO) {
            delay(80L)
            lease.close()
        }
        val forced = holder.markReconnecting(2L, timeoutMs = 300L)
        releaser.join()
        assertEquals(0, forced)
        assertEquals(0, holder.activeLeaseCount)
    }

    // 6. Cancelación forzada después del límite + 7. Cierres concurrentes idempotentes
    @Test
    fun `markReconnecting forcibly closes stuck resource after 300ms timeout and concurrent closes are idempotent`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        holder.activate(fakeEngine(), 1L, fakeDnsConfig())
        val lease = holder.tryAcquireLease()!!
        val closeCount = AtomicInteger(0)
        lease.attachResource(Closeable { closeCount.incrementAndGet() })

        val forced = holder.markReconnecting(2L, timeoutMs = 100L)
        assertEquals(1, forced)
        assertEquals(1, closeCount.get())
        assertTrue(lease.isClosed)
        assertEquals(0, holder.activeLeaseCount)

        // Concurrent/duplicate closes must remain idempotent
        val t1 = launch(Dispatchers.IO) { lease.close() }
        val t2 = launch(Dispatchers.IO) { lease.close() }
        t1.join()
        t2.join()
        lease.close()
        assertEquals(1, closeCount.get())
        assertEquals(0, holder.activeLeaseCount)
    }

    // 8. Callback antiguo después de activar una generación nueva
    @Test
    fun `stale epoch check rejects mutation after new generation activates`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        holder.activate(fakeEngine("E1"), 1L, fakeDnsConfig())
        assertTrue(holder.isEpochActive(1L))
        holder.activate(fakeEngine("E2"), 2L, fakeDnsConfig())
        assertFalse(holder.isEpochActive(1L))
        assertTrue(holder.isEpochActive(2L))
    }

    // 9. EOF explícito en primarySession + 10. Caída de jumpSession + 11. Blackhole JSch timeout
    @Test
    fun `ssh engine detects explicit EOF on primarySession, jumpSession drop, and keepalive timeout idempotently`() {
        val ctx = RuntimeEnvironment.getApplication()
        val engine = SshTunnelEngine(SshHostKeyStore(ctx))
        val events = mutableListOf<Pair<TransportDropCause, Long>>()
        engine.currentSessionEpoch = 7L
        engine.onTransportDead = { cause, epoch -> events.add(cause to epoch) }

        assertEquals(
            TransportDropCause.EXPLICIT_EOF,
            engine.classifyFailureCause(EOFException("EOF"), primaryDisconnected = true, jumpDisconnected = false)
        )
        assertEquals(
            TransportDropCause.JUMP_SESSION_CLOSED,
            engine.classifyFailureCause(IOException("closed"), primaryDisconnected = false, jumpDisconnected = true)
        )
        assertEquals(
            TransportDropCause.KEEPALIVE_TIMEOUT,
            engine.classifyFailureCause(SocketTimeoutException("Read timed out"), primaryDisconnected = true, jumpDisconnected = false)
        )

        engine.notifyTransportDead(TransportDropCause.PRIMARY_SESSION_CLOSED)
        engine.notifyTransportDead(TransportDropCause.EXPLICIT_EOF) // duplicate ignored
        assertEquals(1, events.size)
        assertEquals(TransportDropCause.PRIMARY_SESSION_CLOSED to 7L, events.first())
        assertEquals(EngineStatus.ERROR, engine.status.value)
    }

    // 14. EOF del canal UDPGW + 15. Callback tardío UDPGW + 17. Error UDPGW sin incremento de sshErrors
    @Test
    fun `udpgw disconnect on EOF completes pending DNS, clears own generation, emits onDisconnected, and never increments sshErrors`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val tuner = AdaptiveNetworkTuner(ctx)
        val initialSshErrors = tuner.state.value.runtimeMetrics.sshErrors

        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut, 1024)
        val writeSink = ByteArrayOutputStream()
        val disconnectedEvents = mutableListOf<Pair<String, Long>>()

        val client = BadVpnUdpgwClient(
            generationId = 10L,
            openChannel = { throw IOException("not used") },
            onDisconnected = { reason, genId ->
                disconnectedEvents.add(reason to genId)
                // Must NEVER increment tuner.sshErrors on UDPGW disconnect
                tuner.recordUdpgwStatus(false)
            }
        )
        val fakeStream = object : TunnelStream {
            override val inputStream: InputStream = pipeIn
            override val outputStream: OutputStream = writeSink
            override fun close() {
                runCatching { pipeIn.close() }
                runCatching { pipeOut.close() }
            }
        }
        assertTrue(client.connectInitial(fakeStream))

        // Start a pending DNS query then abruptly close upstream (EOF)
        val dnsDeferred = async(Dispatchers.IO) {
            client.resolveDnsQuery("1.1.1.1", DnsManager().buildSampleDnsQuery("example.com"), 2_000L)
        }
        delay(40L)
        pipeOut.close()

        val dnsRes = dnsDeferred.await()
        assertNull(dnsRes)
        delay(50L)
        assertTrue(client.isClosed())
        assertEquals(1, disconnectedEvents.size)
        assertEquals(10L, disconnectedEvents.first().second)
        assertEquals(initialSshErrors, tuner.state.value.runtimeMetrics.sshErrors)
    }

    // 12, 13, 15, 16, 18. UDPGW state machine, progressive backoff 5s->15s->30s, recovery, stale callback ignore, TCP stays working
    @Test
    fun `router udpgw state machine isolates unavailable state, applies progressive backoff, ignores stale callbacks, recovers, and keeps TCP working`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val tempFile = File.createTempFile("tun_router_", ".tmp", ctx.cacheDir)
        val tunPfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val dnsManager = DnsManager()
            val stats = StatisticsManager()
            val holder = TunnelTransportHolder(0L)
            val tcpOpenCalls = AtomicInteger(0)
            var nowMs = 10_000L
            val engine = object : TunnelEngine by fakeEngine("SshLike") {
                override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                    tcpOpenCalls.incrementAndGet()
                    return object : TunnelStream {
                        override val inputStream: InputStream = ByteArrayInputStream(ByteArray(0))
                        override val outputStream: OutputStream = ByteArrayOutputStream()
                        override fun close() = Unit
                    }
                }
            }
            holder.activate(engine, 1L, fakeDnsConfig())
            val profile = TunnelProfile(name = "Test", protocol = TunnelProtocol.SSH, host = "1.2.3.4", port = 22, username = "u")
            val router = TunPacketRouter(
                tunFd = tunPfd,
                profile = profile,
                dnsConfig = fakeDnsConfig(),
                engine = engine,
                dnsManager = dnsManager,
                statisticsManager = stats,
                transportHolder = holder,
                clockMs = { nowMs }
            )

            // Test #13: progressive timeout backoff 5s -> 15s -> 30s
            router.udpgwProberOverride = { _, _, _ -> UdpgwProbeResult.Timeout("timeout") }
            router.runUdpgwProbeForTest(epoch = 1L, engine = engine)
            assertEquals(UdpgwState.TEMPORARILY_UNAVAILABLE, router.currentUdpgwState())
            assertEquals(nowMs + 5_000L, router.nextUdpgwProbeAtMsForTest())

            nowMs += 5_000L
            router.runUdpgwProbeForTest(epoch = 1L, engine = engine)
            assertEquals(nowMs + 15_000L, router.nextUdpgwProbeAtMsForTest())

            nowMs += 15_000L
            router.runUdpgwProbeForTest(epoch = 1L, engine = engine)
            assertEquals(nowMs + 30_000L, router.nextUdpgwProbeAtMsForTest())

            // Test #12: VPS without UDPGW: 1st ServerRefused stays TEMPORARILY_UNAVAILABLE, 2nd confirms UNAVAILABLE
            router.resetUdpgwStateOnEnvironmentChange("clean_test", triggerProbe = false)
            router.udpgwProberOverride = { _, _, _ -> UdpgwProbeResult.ServerRefused("SSH_OPEN_CONNECT_FAILED") }
            router.runUdpgwProbeForTest(epoch = 1L, engine = engine)
            assertEquals(UdpgwState.TEMPORARILY_UNAVAILABLE, router.currentUdpgwState())
            router.runUdpgwProbeForTest(epoch = 1L, engine = engine)
            assertEquals(UdpgwState.UNAVAILABLE, router.currentUdpgwState())

            // Test #18: Even with UDPGW == UNAVAILABLE, TCP streams through holder work seamlessly
            val tcpStream = holder.openTcpTunnel("1.1.1.1", 443)
            assertEquals(1, tcpOpenCalls.get())
            tcpStream.close()

            // Test #15 & #16: Recover on epoch change + ignore stale disconnect callback from gen=1 on epoch=2
            var capturedStaleCb: ((String, Long) -> Unit)? = null
            val fakeRelayGen1 = object : UdpRelaySession {
                override suspend fun sendDatagram(destIp: String, destPort: Int, payload: ByteArray) = Unit
                override suspend fun receiveDatagram(buffer: ByteArray): UdpPacketResult? = null
                override fun close() = Unit
            }
            val fakeRelayGen2 = object : UdpRelaySession {
                override suspend fun sendDatagram(destIp: String, destPort: Int, payload: ByteArray) = Unit
                override suspend fun receiveDatagram(buffer: ByteArray): UdpPacketResult? = null
                override fun close() = Unit
            }
            router.udpgwProberOverride = { ep, _, cb ->
                if (ep == 1L) {
                    capturedStaleCb = cb
                    UdpgwProbeResult.Success(fakeRelayGen1)
                } else {
                    UdpgwProbeResult.Success(fakeRelayGen2)
                }
            }
            router.resetUdpgwStateOnEnvironmentChange("network_change", triggerProbe = false)
            assertEquals(UdpgwState.UNKNOWN, router.currentUdpgwState())
            router.runUdpgwProbeForTest(epoch = 1L, engine = engine)
            assertEquals(UdpgwState.AVAILABLE, router.currentUdpgwState())

            // Advance to epoch 2, activate relay gen 2, then invoke gen 1's disconnect callback
            holder.markReconnecting(2L)
            holder.activate(engine, 2L, fakeDnsConfig())
            router.onTransportRestored(2L, engine)
            router.runUdpgwProbeForTest(epoch = 2L, engine = engine)
            assertEquals(UdpgwState.AVAILABLE, router.currentUdpgwState())

            capturedStaleCb?.invoke("stale EOF", 1L)
            assertEquals(UdpgwState.AVAILABLE, router.currentUdpgwState())

            router.stop()
        } finally {
            runCatching { tunPfd.close() }
            tempFile.delete()
        }
    }

    // 19, 20, 21, 22. TunReconnectPolicy persistence & HEV_NATIVE forcing RELEASE_VPN
    @Test
    fun `settings datastore persists TunReconnectPolicy defaulting to RELEASE_VPN and HEV_NATIVE forces RELEASE_VPN`() = runBlocking {
        val store = SettingsDataStore(RuntimeEnvironment.getApplication())
        assertEquals(TunReconnectPolicy.RELEASE_VPN, store.settingsFlow.first().tunReconnectPolicy)

        store.updateSettings { it.copy(tunReconnectPolicy = TunReconnectPolicy.KEEP_VPN, tunEngineMode = TunEngineMode.KOTLIN_TUN) }
        val keepSettings = store.settingsFlow.first()
        assertEquals(TunReconnectPolicy.KEEP_VPN, keepSettings.tunReconnectPolicy)
        assertEquals(TunReconnectPolicy.KEEP_VPN, keepSettings.effectiveTunReconnectPolicy())

        store.updateSettings { it.copy(tunEngineMode = TunEngineMode.HEV_NATIVE) }
        val hevSettings = store.settingsFlow.first()
        assertEquals(TunReconnectPolicy.KEEP_VPN, hevSettings.tunReconnectPolicy)
        assertEquals(TunReconnectPolicy.RELEASE_VPN, hevSettings.effectiveTunReconnectPolicy())

        store.updateSettings { it.restoreOptimalEngineDefaults() }
        assertEquals(TunReconnectPolicy.RELEASE_VPN, store.settingsFlow.first().tunReconnectPolicy)
    }

    // 23. Invalidación de sesiones DNS antiguas + 24. Cierre de TunnelSocketBridge
    @Test
    fun `dns manager and tunnel socket bridge invalidate streams and release transport leases on reconnect`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        val dnsQueryRelease = CountDownLatch(1)
        val streamCloseCount = AtomicInteger(0)

        val engine = object : TunnelEngine by fakeEngine("DnsLeaseEngine") {
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                val pipeOut = PipedOutputStream()
                val pipeIn = PipedInputStream(pipeOut, 1024)
                return object : TunnelStream {
                    override val inputStream: InputStream = pipeIn
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() {
                        streamCloseCount.incrementAndGet()
                        dnsQueryRelease.countDown()
                        runCatching { pipeIn.close() }
                        runCatching { pipeOut.close() }
                    }
                }
            }
        }
        holder.activate(engine, 1L, fakeDnsConfig())

        val dnsManager = DnsManager(transportHolder = holder)
        val queryJob = async(Dispatchers.IO) {
            dnsManager.resolveViaTunnelTcp(
                queryBytes = dnsManager.buildSampleDnsQuery("example.com"),
                dnsIp = "1.1.1.1",
                engine = engine,
                timeoutMs = 5_000L
            )
        }
        // Wait until persistent DNS stream holds a lease
        var waitTicks = 0
        while (holder.activeLeaseCount == 0 && waitTicks++ < 40) {
            delay(20L)
        }
        assertEquals(1, holder.activeLeaseCount)

        // Trigger KEEP_VPN reconnecting invalidation
        dnsManager.onTransportReconnecting(2L)
        val forced = holder.markReconnecting(2L, timeoutMs = 200L)
        assertEquals(0, forced)
        assertEquals(0, holder.activeLeaseCount)
        assertTrue(dnsQueryRelease.await(1, TimeUnit.SECONDS))
        assertNull(queryJob.await())
        dnsManager.close()

        // Test TunnelSocketBridge with holder
        holder.activate(engine, 3L, fakeDnsConfig())
        val bridge = TunnelSocketBridge(engine, holder)
        val sf = bridge.createSocketFactory()
        val s = sf.createSocket("93.184.216.34", 443)
        assertEquals(1, holder.activeLeaseCount)
        bridge.close()
        s.close()
        delay(60L)
        assertEquals(0, holder.activeLeaseCount)
    }

    // 25. WifiShareProxyServer con transporte nuevo
    @Test
    fun `wifi share proxy server uses active generation from TunnelTransportHolder dynamically`() = runBlocking {
        val holder = TunnelTransportHolder(0L)
        val engine1Calls = AtomicInteger(0)
        val engine2Calls = AtomicInteger(0)

        fun httpEngine(counter: AtomicInteger, label: String): TunnelEngine = object : TunnelEngine by fakeEngine(label) {
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                counter.incrementAndGet()
                val body = "$label-OK".toByteArray(StandardCharsets.US_ASCII)
                return object : TunnelStream {
                    override val inputStream: InputStream = ByteArrayInputStream(body)
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() = Unit
                }
            }
        }

        holder.activate(httpEngine(engine1Calls, "E1"), 1L, fakeDnsConfig())
        val proxy = WifiShareProxyServer(
            listenPort = 0,
            openTunnel = { host, port -> holder.openTcpTunnel(host, port) }
        )
        val port = proxy.start()
        try {
            // Request 1 hits E1
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray())
                out.flush()
                val text = sock.getInputStream().readBytes().toString(StandardCharsets.US_ASCII)
                assertTrue(text.contains("E1-OK"))
            }
            assertEquals(1, engine1Calls.get())

            // Hot-swap holder to E2
            holder.markReconnecting(2L)
            holder.activate(httpEngine(engine2Calls, "E2"), 2L, fakeDnsConfig())

            // Request 2 hits E2 without restarting WifiShareProxyServer
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray())
                out.flush()
                val text = sock.getInputStream().readBytes().toString(StandardCharsets.US_ASCII)
                assertTrue(text.contains("E2-OK"))
            }
            assertEquals(1, engine2Calls.get())
        } finally {
            proxy.close()
        }
    }

    // 26, 27, 28. RFC 9293 TCP RST generation & API 29+ Always-On guard
    @Test
    fun `rfc9293 rst rules cover ACK, non-ACK SYN, and API 29 guard returns UNKNOWN pre-Q`() = runBlocking {
        val srcIp = IpPacketParser.ipStringToBytes("10.89.0.2")
        val dstIp = IpPacketParser.ipStringToBytes("93.184.216.34")

        // Incoming segment WITH ACK -> RST only, SEQ = incoming.ACK, ACK = 0
        val rstWithAck = TunPacketRouter.buildRfc9293RstForIncoming(
            srcIpBytes = srcIp,
            dstIpBytes = dstIp,
            srcPort = 51000,
            dstPort = 443,
            incomingSeq = 1000L,
            incomingAck = 7777L,
            incomingFlags = IpPacketParser.TCP_ACK,
            incomingPayloadLen = 20
        )
        val ip1 = IpPacketParser.parseIpv4(rstWithAck, rstWithAck.size)!!
        val tcp1 = IpPacketParser.parseTcp(rstWithAck, ip1)!!
        assertEquals(IpPacketParser.TCP_RST, tcp1.flags)
        assertEquals(7777L, tcp1.seqNum)
        assertEquals(0L, tcp1.ackNum)
        assertEquals(443, tcp1.srcPort)
        assertEquals(51000, tcp1.dstPort)

        // Incoming SYN WITHOUT ACK -> RST|ACK, SEQ = 0, ACK = incoming.SEQ + 1
        val rstSyn = TunPacketRouter.buildRfc9293RstForIncoming(
            srcIpBytes = srcIp,
            dstIpBytes = dstIp,
            srcPort = 51001,
            dstPort = 443,
            incomingSeq = 4000L,
            incomingAck = 0L,
            incomingFlags = IpPacketParser.TCP_SYN,
            incomingPayloadLen = 0
        )
        val ip2 = IpPacketParser.parseIpv4(rstSyn, rstSyn.size)!!
        val tcp2 = IpPacketParser.parseTcp(rstSyn, ip2)!!
        assertEquals(IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK, tcp2.flags)
        assertEquals(0L, tcp2.seqNum)
        assertEquals(4001L, tcp2.ackNum)

        // Test #26, #27, #28 with live TunPacketRouter: active TCP flows closed with valid RFC 9293 RST and new SYN during RECONNECTING rejected
        val ctx = RuntimeEnvironment.getApplication()
        val tempFile = File.createTempFile("tun_rst_", ".tmp", ctx.cacheDir)
        val tunPfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val holder = TunnelTransportHolder(0L)
            val engine = fakeEngine("RstEngine")
            holder.activate(engine, 1L, fakeDnsConfig())
            val router = TunPacketRouter(
                tunFd = tunPfd,
                profile = TunnelProfile(name = "Rst", protocol = TunnelProtocol.SSH, host = "1.2.3.4", port = 22, username = "u"),
                dnsConfig = fakeDnsConfig(),
                engine = engine,
                dnsManager = DnsManager(),
                statisticsManager = StatisticsManager(),
                transportHolder = holder
            ).apply { allowQueueWhenStoppedForTest = true }

            val synPkt = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = srcIp,
                dstIpBytes = dstIp,
                srcPort = 52010,
                dstPort = 443,
                seqNum = 9000L,
                ackNum = 0L,
                flags = IpPacketParser.TCP_SYN
            )
            router.injectTcpPacketForTest(synPkt)
            assertEquals(1, router.activeTcpSessionCountForTest())

            // Reconnecting in KEEP_VPN: closes old TCP flows and emits RFC 9293 RST
            router.onTransportReconnecting(2L)
            assertEquals(0, router.activeTcpSessionCountForTest())
            val emittedRst1 = router.pollTunControlPacketForTest()
            assertNotNull(emittedRst1)
            val parsedIp1 = IpPacketParser.parseIpv4(emittedRst1!!, emittedRst1.size)!!
            val parsedTcp1 = IpPacketParser.parseTcp(emittedRst1, parsedIp1)!!
            assertEquals(IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK, parsedTcp1.flags)
            assertEquals(9001L, parsedTcp1.ackNum)

            // Transition holder to RECONNECTING and send a new SYN -> must be rejected safely with RST|ACK
            holder.markReconnecting(2L)
            val synDuringReconnect = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = srcIp,
                dstIpBytes = dstIp,
                srcPort = 52011,
                dstPort = 443,
                seqNum = 12345L,
                ackNum = 0L,
                flags = IpPacketParser.TCP_SYN
            )
            router.injectTcpPacketForTest(synDuringReconnect)
            assertEquals(0, router.activeTcpSessionCountForTest())
            val emittedRst2 = router.pollTunControlPacketForTest()
            assertNotNull(emittedRst2)
            val parsedIp2 = IpPacketParser.parseIpv4(emittedRst2!!, emittedRst2.size)!!
            val parsedTcp2 = IpPacketParser.parseTcp(emittedRst2, parsedIp2)!!
            assertEquals(IpPacketParser.TCP_RST or IpPacketParser.TCP_ACK, parsedTcp2.flags)
            assertEquals(0L, parsedTcp2.seqNum)
            assertEquals(12346L, parsedTcp2.ackNum)
            router.stop()
        } finally {
            runCatching { tunPfd.close() }
            tempFile.delete()
        }

        // API < 29 Always-on / Lockdown guard returns UNKNOWN (not false disabled)
        val service = Robolectric.buildService(AioVpnService::class.java).get()
        val preQStatus = AioVpnService.readSystemVpnLockdownStatus(service, sdkInt = Build.VERSION_CODES.P)
        assertEquals(AioVpnService.SystemVpnCapabilityState.UNKNOWN, preQStatus.alwaysOn)
        assertEquals(AioVpnService.SystemVpnCapabilityState.UNKNOWN, preQStatus.lockdownEnabled)
    }
}
