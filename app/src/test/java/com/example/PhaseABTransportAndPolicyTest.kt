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
import org.junit.Assert.assertSame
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
import java.io.FileInputStream
import java.io.FileOutputStream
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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

    // Etapa A (3B-1A.3): Descarte determinista de IPv6 en TunPacketRouter sin alterar IPv4 ni emitir respuestas al TUN
    @Test
    fun `router drops valid and truncated ipv6 and unknown ip versions without touching ipv4 stats upstream or tun output`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val tempFile = File.createTempFile("tun_ipv6_stage_a_", ".tmp", ctx.cacheDir)
        val routerFd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_WRITE)
        val streamBackingFd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_WRITE)

        // Canal bidireccional compatible con Robolectric 4.16.1 (ShadowParcelFileDescriptor no implementa createSocketPair)
        // y con semántica de datagrama TUN (1 escritura = 1 paquete leído, sin coalescencia ni cierres prematuros de pipe):
        //  - Entrada TUN -> Router: feedTunPacket(...) -> tunInboundQueue -> tunInStream (subclase FileInputStream)
        //  - Salida Router -> TUN: tunOutStream (subclase FileOutputStream) -> tunOutboundQueue -> tunReaderThread
        val tunInboundQueue = LinkedBlockingQueue<ByteArray>()
        val tunOutboundQueue = LinkedBlockingQueue<ByteArray>()
        val inboundSentinel = ByteArray(0)
        val outboundSentinel = ByteArray(0)
        val inClosed = AtomicBoolean(false)
        val outClosed = AtomicBoolean(false)

        fun feedTunPacket(packet: ByteArray) {
            check(!inClosed.get()) { "Test TUN inbound ya estaba cerrado" }
            tunInboundQueue.put(packet.copyOf())
        }

        val tunInStream = object : FileInputStream(streamBackingFd.fileDescriptor) {
            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray): Int = read(b, 0, b.size)

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (inClosed.get()) throw IOException("Test TUN input closed")
                val packet = try {
                    tunInboundQueue.take()
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Test TUN input interrupted", ie)
                }
                if (inClosed.get() || packet.isEmpty()) {
                    throw IOException("Test TUN input closed")
                }
                val copyLen = minOf(len, packet.size)
                System.arraycopy(packet, 0, b, off, copyLen)
                return copyLen
            }

            override fun available(): Int = tunInboundQueue.peek()?.size ?: 0

            override fun close() {
                if (inClosed.compareAndSet(false, true)) {
                    tunInboundQueue.offer(inboundSentinel)
                }
            }
        }
        val tunOutStream = object : FileOutputStream(streamBackingFd.fileDescriptor) {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray) {
                write(b, 0, b.size)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (outClosed.get()) throw IOException("Test TUN output closed")
                tunOutboundQueue.put(b.copyOfRange(off, off + len))
            }

            override fun flush() = Unit

            override fun close() {
                if (outClosed.compareAndSet(false, true)) {
                    tunOutboundQueue.offer(outboundSentinel)
                }
            }
        }

        val tcpOpenCalls = AtomicInteger(0)
        val udpgwProbeCalls = AtomicInteger(0)
        val udpgwSendCalls = AtomicInteger(0)
        val udpgwDnsCalls = AtomicInteger(0)
        val probeCompleted = CountDownLatch(1)
        val closeRelayLatch = CountDownLatch(1)
        val closeStreamLatch = CountDownLatch(1)

        val recordingRelay = object : UdpRelaySession {
            override val isDnsCapable: Boolean = true
            override suspend fun sendDatagram(destIp: String, destPort: Int, payload: ByteArray) {
                udpgwSendCalls.incrementAndGet()
            }
            override suspend fun sendUdpPacket(
                srcClientIp: String,
                srcClientPort: Int,
                destIp: String,
                destPort: Int,
                payload: ByteArray,
                isDns: Boolean
            ) {
                udpgwSendCalls.incrementAndGet()
            }
            override suspend fun resolveDnsQuery(dnsServerIp: String, queryBytes: ByteArray, timeoutMs: Long): ByteArray? {
                udpgwDnsCalls.incrementAndGet()
                return null
            }
            override suspend fun receiveDatagram(buffer: ByteArray): UdpPacketResult? = null
            override suspend fun receiveUdpPacket(buffer: ByteArray): UdpRelayInboundPacket? {
                closeRelayLatch.await(5, TimeUnit.SECONDS)
                return null
            }
            override fun close() {
                closeRelayLatch.countDown()
            }
        }

        val statsMgr = StatisticsManager()
        val publishMethod = StatisticsManager::class.java.getDeclaredMethod("publishSnapshot", Boolean::class.javaPrimitiveType)
        publishMethod.isAccessible = true
        fun snapshot(): TunnelStatistics {
            publishMethod.invoke(statsMgr, false)
            return statsMgr.stats.value
        }

        val holder = TunnelTransportHolder(0L)
        val engine = object : TunnelEngine by fakeEngine("Ipv6StageAEngine") {
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                tcpOpenCalls.incrementAndGet()
                val upstreamData = "HELLO".toByteArray(StandardCharsets.US_ASCII)
                return object : TunnelStream {
                    private var emitted = false
                    override val inputStream: InputStream = object : InputStream() {
                        override fun read(): Int {
                            val single = ByteArray(1)
                            val n = read(single, 0, 1)
                            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (!emitted) {
                                emitted = true
                                val copyLen = minOf(len, upstreamData.size)
                                System.arraycopy(upstreamData, 0, b, off, copyLen)
                                return copyLen
                            }
                            closeStreamLatch.await(5, TimeUnit.SECONDS)
                            return -1
                        }
                    }
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() {
                        closeStreamLatch.countDown()
                    }
                }
            }
        }
        holder.activate(engine, 1L, fakeDnsConfig())

        val router = TunPacketRouter(
            tunFd = routerFd,
            profile = TunnelProfile(name = "Ipv6StageA", protocol = TunnelProtocol.SSH, host = "1.2.3.4", port = 22, username = "u"),
            dnsConfig = fakeDnsConfig(),
            engine = engine,
            dnsManager = DnsManager(),
            statisticsManager = statsMgr,
            transportHolder = holder
        ).apply {
            udpgwProberOverride = { _, _, _ ->
                udpgwProbeCalls.incrementAndGet()
                probeCompleted.countDown()
                UdpgwProbeResult.Success(recordingRelay)
            }
        }

        // Conectar ambos sentidos de TUN del router sobre los canales bidireccionales de prueba antes de start()
        val inField = TunPacketRouter::class.java.getDeclaredField("inputStream").apply { isAccessible = true }
        val outField = TunPacketRouter::class.java.getDeclaredField("outputStream").apply { isAccessible = true }
        runCatching { (inField.get(router) as? InputStream)?.close() }
        runCatching { (outField.get(router) as? OutputStream)?.close() }
        inField.set(router, tunInStream)
        outField.set(router, tunOutStream)
        assertSame(tunInStream, inField.get(router))
        assertSame(tunOutStream, outField.get(router))

        val tunCaptured = ByteArrayOutputStream()
        val tunBytesTotal = AtomicInteger(0)
        val tunCaptureDone = CountDownLatch(1)
        val tunReaderThread = Thread({
            try {
                while (true) {
                    val pkt = tunOutboundQueue.take()
                    if (pkt.isEmpty()) break
                    synchronized(tunCaptured) {
                        tunCaptured.write(pkt, 0, pkt.size)
                    }
                    tunBytesTotal.addAndGet(pkt.size)
                }
            } catch (_: InterruptedException) {
            } finally {
                tunCaptureDone.countDown()
            }
        }, "TestTunPeerReader").apply {
            isDaemon = true
            start()
        }

        suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!predicate() && System.currentTimeMillis() < deadline) {
                delay(15L)
            }
            assertTrue("Timeout esperando condición en prueba TunPacketRouter", predicate())
        }

        try {
            router.start()
            assertTrue("UDPGW inicial no completó", probeCompleted.await(3, TimeUnit.SECONDS))
            waitUntil { router.isUdpgwAvailable() }

            // 1) Baseline IPv4: TCP SYN -> SYN|ACK (44B) + upstream HELLO (45B), y UDP -> UDPGW (4B)
            val ipv4Syn = IpPacketParser.buildIpv4TcpPacket(
                srcIpBytes = IpPacketParser.ipStringToBytes("10.89.0.2"),
                dstIpBytes = IpPacketParser.ipStringToBytes("93.184.216.34"),
                srcPort = 51001,
                dstPort = 443,
                seqNum = 1000L,
                ackNum = 0L,
                flags = IpPacketParser.TCP_SYN
            )
            feedTunPacket(ipv4Syn)

            // Expect 44B SYN|ACK + 45B PSH|ACK("HELLO") = 89 bytes back on TUN output
            waitUntil {
                val snap = snapshot()
                snap.bytesReceived >= 5L && tunBytesTotal.get() >= 89 && tcpOpenCalls.get() == 1
            }

            val ipv4Udp = IpPacketParser.buildIpv4UdpPacket(
                srcIpBytes = IpPacketParser.ipStringToBytes("10.89.0.2"),
                dstIpBytes = IpPacketParser.ipStringToBytes("8.8.8.8"),
                srcPort = 51002,
                dstPort = 8080,
                payload = "ping".toByteArray(StandardCharsets.US_ASCII)
            )
            feedTunPacket(ipv4Udp)
            waitUntil { udpgwSendCalls.get() == 1 }

            // Let any queued TUN write settle briefly, then capture exact post-IPv4 baseline
            delay(50L)
            val baseline = snapshot()
            val baselineForwarded = baseline.totalPacketsForwarded
            val baselineBytesSent = baseline.bytesSent
            val baselineBytesReceived = baseline.bytesReceived
            val baselineDnsQueries = baseline.dnsQueriesResolved
            val baselineActiveTcp = baseline.activeTcpConnections
            val baselineIpv6Dropped = baseline.ipv6PacketsDropped
            val baselineTcpOpens = tcpOpenCalls.get()
            val baselineUdpgwSends = udpgwSendCalls.get()
            val baselineUdpgwDns = udpgwDnsCalls.get()
            val baselineTunBytesOut = tunBytesTotal.get()

            assertEquals(0L, baselineIpv6Dropped)
            assertTrue(baselineForwarded >= 2L)
            assertTrue(baselineBytesSent >= 4L)
            assertTrue(baselineBytesReceived >= 5L)

            // Helper to build minimal IPv6 header + transport payload
            fun buildIpv6Packet(nextHeader: Int, payload: ByteArray): ByteArray {
                val pkt = ByteArray(40 + payload.size)
                pkt[0] = 0x60.toByte()
                pkt[4] = ((payload.size ushr 8) and 0xFF).toByte()
                pkt[5] = (payload.size and 0xFF).toByte()
                pkt[6] = nextHeader.toByte()
                pkt[7] = 64.toByte()
                // src fd89:1122:3344::2 -> dst 2001:db8::1
                pkt[8] = 0xfd.toByte(); pkt[9] = 0x89.toByte(); pkt[23] = 0x02
                pkt[24] = 0x20; pkt[25] = 0x01; pkt[26] = 0x0d; pkt[27] = 0xb8.toByte(); pkt[39] = 0x01
                System.arraycopy(payload, 0, pkt, 40, payload.size)
                return pkt
            }

            // 2) Valid IPv6 TCP SYN (>= 40B) -> ipv6PacketsDropped == 1
            val tcpSynPayload = ByteArray(20).apply {
                this[0] = 0xC3.toByte(); this[1] = 0x50 // src port 50000
                this[2] = 0x01; this[3] = 0xBB.toByte() // dst port 443
                this[12] = 0x50 // data offset 20B
                this[13] = IpPacketParser.TCP_SYN.toByte()
            }
            feedTunPacket(buildIpv6Packet(IpPacketParser.PROTO_TCP, tcpSynPayload))
            waitUntil { snapshot().ipv6PacketsDropped == 1L }

            // 3) Valid IPv6 UDP DNS port 53 (>= 40B) -> ipv6PacketsDropped == 2
            val dnsQueryPayload = ByteArray(12).apply {
                this[0] = 0x12; this[1] = 0x34 // TX ID
                this[2] = 0x01 // RD=1
                this[5] = 0x01 // QDCOUNT=1
            }
            val udpDns53Payload = ByteArray(8 + dnsQueryPayload.size).apply {
                this[0] = 0xD0.toByte(); this[1] = 0x01 // src port
                this[2] = 0x00; this[3] = 53.toByte() // dst port 53
                val uLen = 8 + dnsQueryPayload.size
                this[4] = (uLen ushr 8).toByte(); this[5] = (uLen and 0xFF).toByte()
                System.arraycopy(dnsQueryPayload, 0, this, 8, dnsQueryPayload.size)
            }
            feedTunPacket(buildIpv6Packet(IpPacketParser.PROTO_UDP, udpDns53Payload))
            waitUntil { snapshot().ipv6PacketsDropped == 2L }

            // 4) Valid IPv6 UDP port 443 (QUIC) (>= 40B) -> ipv6PacketsDropped == 3
            val udp443Payload = ByteArray(16).apply {
                this[0] = 0xD0.toByte(); this[1] = 0x02
                this[2] = 0x01; this[3] = 0xBB.toByte() // dst port 443
                this[4] = 0x00; this[5] = 16
            }
            feedTunPacket(buildIpv6Packet(IpPacketParser.PROTO_UDP, udp443Payload))
            waitUntil { snapshot().ipv6PacketsDropped == 3L }

            // 5) Truncated IPv6 packet (10 bytes, first byte 0x60) -> ipv6PacketsDropped == 4
            val truncatedIpv6 = ByteArray(10).apply { this[0] = 0x60.toByte() }
            feedTunPacket(truncatedIpv6)
            waitUntil { snapshot().ipv6PacketsDropped == 4L }

            // 6) Unknown IP versions (0x50 and 0x00) followed by sentinel IPv6 packet (total 5)
            //    to ensure sequential readLoop has processed 0x50 and 0x00 completely.
            val unknownVer5 = ByteArray(20).apply { this[0] = 0x50.toByte() }
            feedTunPacket(unknownVer5)

            val unknownVer0 = ByteArray(20).apply { this[0] = 0x00.toByte() }
            feedTunPacket(unknownVer0)

            val sentinelIpv6 = ByteArray(40).apply { this[0] = 0x60.toByte() }
            feedTunPacket(sentinelIpv6)
            waitUntil { snapshot().ipv6PacketsDropped == 5L }

            delay(50L)
            val afterIpv6 = snapshot()
            assertEquals(5L, afterIpv6.ipv6PacketsDropped)
            assertEquals(baselineForwarded, afterIpv6.totalPacketsForwarded)
            assertEquals(baselineBytesSent, afterIpv6.bytesSent)
            assertEquals(baselineBytesReceived, afterIpv6.bytesReceived)
            assertEquals(baselineDnsQueries, afterIpv6.dnsQueriesResolved)
            assertEquals(baselineActiveTcp, afterIpv6.activeTcpConnections)
            assertEquals(baselineTcpOpens, tcpOpenCalls.get())
            assertEquals(baselineUdpgwSends, udpgwSendCalls.get())
            assertEquals(baselineUdpgwDns, udpgwDnsCalls.get())
            assertEquals(1, udpgwProbeCalls.get())
            assertNull(router.pollTunControlPacketForTest())
            assertEquals(baselineTunBytesOut, tunBytesTotal.get())

            // Stop router so tunOutStream closes and sends EOF sentinel to tunReaderThread, proving zero pending outbound bytes
            router.stop()
            assertTrue("El lector bidireccional no recibió EOF tras router.stop()", tunCaptureDone.await(3, TimeUnit.SECONDS))
            assertEquals(baselineTunBytesOut, tunBytesTotal.get())
        } finally {
            closeStreamLatch.countDown()
            closeRelayLatch.countDown()
            runCatching { router.stop() }
            runCatching { tunInStream.close() }
            runCatching { tunOutStream.close() }
            runCatching { routerFd.close() }
            runCatching { streamBackingFd.close() }
            tunReaderThread.interrupt()
            tempFile.delete()
        }
    }
}
