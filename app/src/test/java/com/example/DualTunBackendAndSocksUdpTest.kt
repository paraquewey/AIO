package com.example

import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.example.core.connection.ReconnectOutcome
import com.example.core.connection.ReconnectReason
import com.example.core.connection.SessionPhase
import com.example.core.logger.AppLogger
import com.example.core.network.VpnSplitTunnelHelper
import com.example.core.stats.StatisticsManager
import com.example.data.preferences.SettingsDataStore
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.AppSettings
import com.example.domain.models.ConnectionState
import com.example.domain.models.DnsMode
import com.example.domain.models.EngineFamily
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.LogLevel
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SplitTunnelMode
import com.example.domain.models.TunEngineMode
import com.example.domain.models.TunReconnectPolicy
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.TunnelStatistics
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineFactory
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.LocalSocks5UpstreamEndpoint
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.UdpPacketResult
import com.example.engines.adapter.UdpRelayInboundPacket
import com.example.engines.adapter.UdpRelaySession
import com.example.engines.ssh.LocalSocks5Server
import com.example.engines.ssh.SocksUdpDnsBridge
import com.example.engines.ssh.SshTunnelEngine
import com.example.vpn.service.AioVpnService
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.HevNativeAvailability
import com.example.vpn.tun.HevReflectiveBridge
import com.example.vpn.tun.HevStartOutcome
import com.example.vpn.tun.HevTProxyBridge
import com.example.vpn.tun.HevTunBackend
import com.example.vpn.tun.KotlinTunBackend
import com.example.vpn.tun.TunBackendStartResult
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@Implements(VpnService.Builder::class)
class ShadowRecordingVpnBuilder {
    @RealObject
    lateinit var realBuilder: VpnService.Builder

    @Implementation
    protected fun setSession(session: String): VpnService.Builder {
        recordedSessions += session
        return realBuilder
    }

    @Implementation
    protected fun setMtu(mtu: Int): VpnService.Builder {
        recordedMtus += mtu
        return realBuilder
    }

    @Implementation
    protected fun addAddress(address: String, prefixLength: Int): VpnService.Builder {
        recordedAddresses += "$address/$prefixLength"
        if (address == failOnAddAddress) {
            throw IllegalArgumentException("Simulated rejected TUN address: $address/$prefixLength")
        }
        return realBuilder
    }

    @Implementation
    protected fun addDnsServer(address: String): VpnService.Builder {
        recordedDnsServers += address
        return realBuilder
    }

    @Implementation
    protected fun addRoute(address: String, prefixLength: Int): VpnService.Builder {
        val route = "$address/$prefixLength"
        recordedRoutes += route
        if (route == failOnAddRoute) {
            throw IllegalArgumentException("Simulated rejected TUN route: $route")
        }
        return realBuilder
    }

    @Implementation(minSdk = Build.VERSION_CODES.TIRAMISU)
    protected fun excludeRoute(prefix: IpPrefix): VpnService.Builder {
        recordedExcludedRoutes += prefix.toString()
        return realBuilder
    }

    @Implementation
    protected fun addDisallowedApplication(packageName: String): VpnService.Builder = realBuilder

    @Implementation
    protected fun addAllowedApplication(packageName: String): VpnService.Builder = realBuilder

    @Implementation(minSdk = Build.VERSION_CODES.Q)
    protected fun setMetered(isMetered: Boolean): VpnService.Builder = realBuilder

    @Implementation
    protected fun establish(): ParcelFileDescriptor? {
        establishCallCount.incrementAndGet()
        if (returnNullOnEstablish) return null
        return establishResultSupplier?.invoke()
    }

    companion object {
        val recordedSessions = CopyOnWriteArrayList<String>()
        val recordedMtus = CopyOnWriteArrayList<Int>()
        val recordedAddresses = CopyOnWriteArrayList<String>()
        val recordedDnsServers = CopyOnWriteArrayList<String>()
        val recordedRoutes = CopyOnWriteArrayList<String>()
        val recordedExcludedRoutes = CopyOnWriteArrayList<String>()
        val establishCallCount = AtomicInteger(0)

        @Volatile
        var failOnAddAddress: String? = null

        @Volatile
        var failOnAddRoute: String? = null

        @Volatile
        var returnNullOnEstablish: Boolean = false

        @Volatile
        var establishResultSupplier: (() -> ParcelFileDescriptor?)? = null

        fun reset() {
            recordedSessions.clear()
            recordedMtus.clear()
            recordedAddresses.clear()
            recordedDnsServers.clear()
            recordedRoutes.clear()
            recordedExcludedRoutes.clear()
            establishCallCount.set(0)
            failOnAddAddress = null
            failOnAddRoute = null
            returnNullOnEstablish = false
            establishResultSupplier = null
        }
    }
}

@Implements(EngineFactory::class)
class ShadowRecordingEngineFactory {
    @Implementation
    protected fun createForProtocol(protocol: TunnelProtocol): TunnelEngine {
        return engineSupplier?.invoke(protocol)
            ?: throw IllegalStateException("ShadowRecordingEngineFactory.engineSupplier no configurado")
    }

    companion object {
        @Volatile
        var engineSupplier: ((TunnelProtocol) -> TunnelEngine)? = null

        fun reset() {
            engineSupplier = null
        }
    }
}

@Implements(HevTunBackend::class)
class ShadowRecordingHevTunBackend {
    @Implementation
    protected fun start(tunFd: ParcelFileDescriptor, cont: Continuation<TunBackendStartResult>): Any? {
        startCalls.incrementAndGet()
        return TunBackendStartResult.Failed("ShadowHevTunBackend should never be called", originalTunFdIntact = true)
    }

    companion object {
        val startCalls = AtomicInteger(0)

        fun reset() {
            startCalls.set(0)
        }
    }
}

@Implements(DnsManager::class)
class ShadowRecordingDnsManager {
    @RealObject
    lateinit var realDnsManager: DnsManager

    @Implementation
    protected fun close() {
        closeCalls.incrementAndGet()
        Shadow.directlyOn<Any?, DnsManager>(realDnsManager, DnsManager::class.java, "close")
    }

    companion object {
        val closeCalls = AtomicInteger(0)

        fun reset() {
            closeCalls.set(0)
        }
    }
}

@Implements(KotlinTunBackend::class)
class ShadowFailingKotlinTunBackend {
    @Implementation
    protected fun start(tunFd: ParcelFileDescriptor, cont: Continuation<TunBackendStartResult>): Any? {
        startCalls.incrementAndGet()
        return TunBackendStartResult.Failed("Simulated KotlinTunBackend start failure", originalTunFdIntact = true)
    }

    companion object {
        val startCalls = AtomicInteger(0)

        fun reset() {
            startCalls.set(0)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DualTunBackendAndSocksUdpTest {

    @Test
    fun `split tunnel planner enforces mutual exclusivity and never routes self into tun`() {
        val selfPkg = "com.aistudio.aiotunnelvpn.qvxrmp.admin"

        val allApps = VpnSplitTunnelHelper.computePlan(
            selfPackageName = selfPkg,
            mode = SplitTunnelMode.ALL_APPS,
            selectedPackages = listOf("com.android.chrome")
        )
        assertEquals(listOf(selfPkg), allApps.disallowedPackages)
        assertTrue(allApps.allowedPackages.isEmpty())

        val excludePlan = VpnSplitTunnelHelper.computePlan(
            selfPackageName = selfPkg,
            mode = SplitTunnelMode.EXCLUDE_SELECTED,
            selectedPackages = listOf("com.whatsapp", selfPkg, "com.whatsapp")
        )
        assertEquals(listOf(selfPkg, "com.whatsapp"), excludePlan.disallowedPackages)
        assertTrue(excludePlan.allowedPackages.isEmpty())

        val includePlan = VpnSplitTunnelHelper.computePlan(
            selfPackageName = selfPkg,
            mode = SplitTunnelMode.INCLUDE_SELECTED,
            selectedPackages = listOf(selfPkg, "com.android.chrome", "org.mozilla.firefox")
        )
        assertEquals(listOf("com.android.chrome", "org.mozilla.firefox"), includePlan.allowedPackages)
        assertTrue(includePlan.disallowedPackages.isEmpty())
        assertNull(includePlan.fallbackWarning)

        val emptyIncludeFallback = VpnSplitTunnelHelper.computePlan(
            selfPackageName = selfPkg,
            mode = SplitTunnelMode.INCLUDE_SELECTED,
            selectedPackages = listOf(selfPkg, "  ")
        )
        assertTrue(emptyIncludeFallback.allowedPackages.isEmpty())
        assertEquals(listOf(selfPkg), emptyIncludeFallback.disallowedPackages)
        assertNotNull(emptyIncludeFallback.fallbackWarning)
    }

    @Test
    fun `only ssh engine declares local socks5 upstream capability and unsupported protocols fail closed`() {
        val ctx = RuntimeEnvironment.getApplication()
        val keyStore = SshHostKeyStore(ctx)
        val factory = EngineFactory(keyStore)
        val sshEngine = factory.createForProtocol(TunnelProtocol.SSH)
        assertTrue(sshEngine is SshTunnelEngine)
        assertTrue(sshEngine.supportsLocalSocks5Upstream)

        assertTrue(
            runCatching { factory.createForProtocol(TunnelProtocol.LEGACY_UNSUPPORTED) }
                .exceptionOrNull() is UnsupportedOperationException
        )
        assertTrue(
            runCatching { factory.createForProtocol(TunnelProtocol.UNKNOWN) }
                .exceptionOrNull() is UnsupportedOperationException
        )
    }

    @Test
    fun `reflective hev bridge traps missing aar safely without throwing`() {
        val availability = HevReflectiveBridge.probeAvailability()
        assertTrue(availability is HevNativeAvailability.Unavailable)
    }

    @Test
    fun `hev tun backend preserves original fd and reports intact on UnsatisfiedLinkError`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val tempFile = File.createTempFile("tun_orig_", ".tmp", ctx.cacheDir)
        val originalPfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val dupCalled = AtomicBoolean(false)
            val bridge = object : HevTProxyBridge {
                override fun probeAvailability() = HevNativeAvailability.Unavailable(
                    reason = "Simulated UnsatisfiedLinkError",
                    cause = UnsatisfiedLinkError("libhev-socks5-tunnel.so not found")
                )
                override fun hasRunningProbe() = true
                override fun isRunning() = false
                override fun startService(configPath: String, fd: Int) = HevStartOutcome.CompletedCleanly
                override fun stopService() = true
            }
            val backend = HevTunBackend(
                configDir = ctx.cacheDir,
                profile = sampleSshProfile(),
                dnsConfig = sampleDnsConfig(),
                engine = fakeSshLikeEngine(localPort = 10808),
                dnsManager = DnsManager(),
                statisticsManager = StatisticsManager(),
                bridge = bridge,
                dupAndDetachFd = { pfd ->
                    dupCalled.set(true)
                    pfd.dup().fd
                }
            )

            val result = backend.start(originalPfd)
            assertTrue(result is TunBackendStartResult.Failed)
            val failed = result as TunBackendStartResult.Failed
            assertTrue(failed.originalTunFdIntact)
            assertFalse(dupCalled.get())
            // Original FD remains valid and open for KotlinTunBackend fallback
            assertTrue(originalPfd.fd >= 0)
        } finally {
            runCatching { originalPfd.close() }
            tempFile.delete()
        }
    }

    @Test
    fun `hev tun backend refuses fallback when native thread refuses to stop releasing dup fd`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val tempFile = File.createTempFile("tun_stuck_", ".tmp", ctx.cacheDir)
        val originalPfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
        var dupPfd: ParcelFileDescriptor? = null
        try {
            val stuckAfterStart = AtomicBoolean(false)
            val stuckBridge = object : HevTProxyBridge {
                override fun probeAvailability() = HevNativeAvailability.Available
                override fun hasRunningProbe() = true
                override fun isRunning() = stuckAfterStart.get()
                override fun startService(configPath: String, fd: Int): HevStartOutcome {
                    stuckAfterStart.set(true)
                    return HevStartOutcome.Failed("Start failed", enteredNativeLoop = true)
                }
                override fun stopService() = false
            }
            val backend = HevTunBackend(
                configDir = ctx.cacheDir,
                profile = sampleSshProfile(),
                dnsConfig = sampleDnsConfig(),
                engine = fakeSshLikeEngine(localPort = 10809),
                dnsManager = DnsManager(),
                statisticsManager = StatisticsManager(),
                bridge = stuckBridge,
                dupAndDetachFd = { pfd ->
                    val d = pfd.dup()
                    dupPfd = d
                    d.fd
                }
            )

            val result = backend.start(originalPfd)
            assertTrue(result is TunBackendStartResult.Failed)
            assertFalse((result as TunBackendStartResult.Failed).originalTunFdIntact)
        } finally {
            runCatching { dupPfd?.close() }
            runCatching { originalPfd.close() }
            tempFile.delete()
        }
    }

    @Test
    fun `hev tun backend duplicates fd, writes ipv4-only yaml, and stops cleanly`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val tempFile = File.createTempFile("tun_ok_", ".tmp", ctx.cacheDir)
        val originalPfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
        var duplicatedPfd: ParcelFileDescriptor? = null
        try {
            var passedFdToHev = -1
            var capturedYaml = ""
            val stopLatch = CountDownLatch(1)
            val runningFlag = AtomicBoolean(false)

            val bridge = object : HevTProxyBridge {
                override fun probeAvailability() = HevNativeAvailability.Available
                override fun hasRunningProbe() = true
                override fun isRunning() = runningFlag.get()
                override fun startService(configPath: String, fd: Int): HevStartOutcome {
                    passedFdToHev = fd
                    capturedYaml = File(configPath).readText()
                    runningFlag.set(true)
                    stopLatch.await(3, TimeUnit.SECONDS)
                    runningFlag.set(false)
                    return HevStartOutcome.CompletedCleanly
                }
                override fun stopService(): Boolean {
                    stopLatch.countDown()
                    return true
                }
            }

            val backend = HevTunBackend(
                configDir = ctx.cacheDir,
                profile = sampleSshProfile(enableIpv6 = true, mtu = 1480),
                dnsConfig = sampleDnsConfig(),
                engine = fakeSshLikeEngine(localPort = 22080),
                dnsManager = DnsManager(),
                statisticsManager = StatisticsManager(),
                bridge = bridge,
                dupAndDetachFd = { pfd ->
                    val d = pfd.dup()
                    duplicatedPfd = d
                    d.fd
                }
            )

            val result = backend.start(originalPfd)
            assertTrue(
                "Expected Started but got: ${(result as? TunBackendStartResult.Failed)?.reason}",
                result is TunBackendStartResult.Started
            )
            assertNotNull(duplicatedPfd)
            assertTrue(duplicatedPfd !== originalPfd)
            assertTrue(passedFdToHev >= 0)
            assertTrue(capturedYaml.contains("mtu: 1480"))
            assertTrue(capturedYaml.contains("port: 22080"))
            assertTrue(capturedYaml.contains("udp: 'udp'"))
            assertFalse(capturedYaml.contains("ipv6"))

            backend.stop()
            assertFalse(runningFlag.get())
            assertFalse(File(ctx.cacheDir, "hev_tunnel.yml").exists())
            assertTrue(originalPfd.fd >= 0)
        } finally {
            runCatching { duplicatedPfd?.close() }
            runCatching { originalPfd.close() }
            tempFile.delete()
        }
    }

    @Test
    fun `local socks5 server supports udp associate, dns port 53 interception, frag rejection, and udpgw`() = runBlocking {
        val dnsCalls = AtomicInteger(0)
        val udpgwSent = AtomicInteger(0)
        val inboundQueue = Channel<UdpRelayInboundPacket>(capacity = 4)

        val fakeRelay = object : UdpRelaySession {
            override suspend fun sendDatagram(destIp: String, destPort: Int, payload: ByteArray) = Unit
            override suspend fun sendUdpPacket(
                srcClientIp: String,
                srcClientPort: Int,
                destIp: String,
                destPort: Int,
                payload: ByteArray,
                isDns: Boolean
            ) {
                udpgwSent.incrementAndGet()
                val echo = "echo:${String(payload, StandardCharsets.UTF_8)}".toByteArray(StandardCharsets.UTF_8)
                inboundQueue.send(
                    UdpRelayInboundPacket(
                        clientIp = srcClientIp,
                        clientPort = srcClientPort,
                        remoteIp = destIp,
                        remotePort = destPort,
                        length = echo.size
                    )
                )
                lastEchoPayload = echo
            }
            var lastEchoPayload: ByteArray = ByteArray(0)
            override suspend fun receiveDatagram(buffer: ByteArray): UdpPacketResult? = null
            override suspend fun receiveUdpPacket(buffer: ByteArray): UdpRelayInboundPacket? {
                val pkt = inboundQueue.receiveCatching().getOrNull() ?: return null
                System.arraycopy(lastEchoPayload, 0, buffer, 0, pkt.length)
                return pkt
            }
            override fun close() {
                inboundQueue.close()
            }
        }

        val socksServer = LocalSocks5Server { _, _ ->
            object : TunnelStream {
                override val inputStream: InputStream = ByteArrayInputStream(ByteArray(0))
                override val outputStream: OutputStream = ByteArrayOutputStream()
                override fun close() = Unit
            }
        }
        socksServer.setUdpDnsBridge(
            object : SocksUdpDnsBridge {
                override suspend fun resolveDnsQuery(queryBytes: ByteArray): ByteArray {
                    dnsCalls.incrementAndGet()
                    return byteArrayOf(
                        queryBytes[0], queryBytes[1],
                        0x81.toByte(), 0x80.toByte(),
                        0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00
                    )
                }
                override suspend fun openUdpRelay(): UdpRelaySession = fakeRelay
            }
        )

        val socksPort = socksServer.start()
        try {
            Socket(InetAddress.getByName("127.0.0.1"), socksPort).use { ctrl ->
                ctrl.soTimeout = 3_000
                val out = ctrl.getOutputStream()
                val inp = java.io.DataInputStream(ctrl.getInputStream())

                // Greeting
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertEquals(0x05, inp.readUnsignedByte())
                assertEquals(0x00, inp.readUnsignedByte())

                // CMD = 0x03 UDP ASSOCIATE (0.0.0.0:0)
                out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
                assertEquals(0x05, inp.readUnsignedByte())
                assertEquals(0x00, inp.readUnsignedByte())
                inp.readUnsignedByte() // RSV
                assertEquals(0x01, inp.readUnsignedByte()) // IPv4
                val bndAddr = ByteArray(4)
                inp.readFully(bndAddr)
                val udpPort = inp.readUnsignedShort()
                assertTrue(udpPort > 0)

                DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udpClient ->
                    udpClient.soTimeout = 3_000
                    val target = InetAddress.getByName("127.0.0.1")

                    // 1. Fragmented packet (FRAG = 0x01) must be rejected without calling DNS
                    val fragPacket = byteArrayOf(0, 0, 0x01, 0x01, 1, 1, 1, 1, 0, 53, 0x11, 0x22)
                    udpClient.send(DatagramPacket(fragPacket, fragPacket.size, target, udpPort))

                    // 2. Domain ATYP=0x03 DNS query (dstPort = 53)
                    val domain = "dns.google".toByteArray(StandardCharsets.UTF_8)
                    val dnsQuery = byteArrayOf(0x44, 0x55, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0)
                    val domainHeader = ByteArray(4 + 1 + domain.size + 2).apply {
                        this[0] = 0
                        this[1] = 0
                        this[2] = 0
                        this[3] = 0x03
                        this[4] = domain.size.toByte()
                        System.arraycopy(domain, 0, this, 5, domain.size)
                        this[5 + domain.size] = 0x00
                        this[6 + domain.size] = 53
                    }
                    val domainReq = domainHeader + dnsQuery
                    udpClient.send(DatagramPacket(domainReq, domainReq.size, target, udpPort))

                    val recvBuf = ByteArray(1024)
                    val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
                    udpClient.receive(recvPkt)

                    assertEquals(1, dnsCalls.get())
                    assertEquals(0x03, recvBuf[3].toInt() and 0xFF) // Preserved ATYP=DOMAIN
                    assertEquals(domain.size, recvBuf[4].toInt() and 0xFF)
                    assertEquals(0x44, recvBuf[domainHeader.size].toInt() and 0xFF)
                    assertEquals(0x55, recvBuf[domainHeader.size + 1].toInt() and 0xFF)

                    // 3. General UDP packet (dstPort = 443) forwarded to UdpRelaySession
                    val generalReq = byteArrayOf(
                        0, 0, 0, 0x01,
                        93, 184.toByte(), 216.toByte(), 34,
                        0x01, 0xBB.toByte()
                    ) + "ping".toByteArray(StandardCharsets.UTF_8)
                    udpClient.send(DatagramPacket(generalReq, generalReq.size, target, udpPort))

                    val relayResp = DatagramPacket(recvBuf, recvBuf.size)
                    udpClient.receive(relayResp)
                    assertEquals(1, udpgwSent.get())
                    assertEquals(0x01, recvBuf[3].toInt() and 0xFF)
                    val respText = String(recvBuf, 10, relayResp.length - 10, StandardCharsets.UTF_8)
                    assertEquals("echo:ping", respText)
                }
            }
        } finally {
            socksServer.close()
        }
    }

    @Test
    fun `settings datastore persists tun engine mode defaulting to kotlin tun`() = runBlocking {
        val store = SettingsDataStore(RuntimeEnvironment.getApplication())
        assertEquals(TunEngineMode.KOTLIN_TUN, store.settingsFlow.first().tunEngineMode)
        store.updateSettings { it.copy(tunEngineMode = TunEngineMode.HEV_NATIVE) }
        assertEquals(TunEngineMode.HEV_NATIVE, store.settingsFlow.first().tunEngineMode)
        store.updateSettings { it.restoreOptimalEngineDefaults() }
        assertEquals(TunEngineMode.KOTLIN_TUN, store.settingsFlow.first().tunEngineMode)
    }

    private fun sampleSshProfile(enableIpv6: Boolean = false, mtu: Int = 1500) = TunnelProfile(
        name = "Test SSH",
        protocol = TunnelProtocol.SSH,
        host = "1.2.3.4",
        port = 22,
        username = "user",
        enableIpv6 = enableIpv6,
        mtu = mtu
    )

    private fun sampleDnsConfig() = DnsManager.ResolvedDnsConfig(
        dnsMode = DnsMode.DNS_OVER_HTTPS,
        primaryDns = "1.1.1.1",
        secondaryDns = "1.0.0.1",
        dohUrl = DnsManager.DEFAULT_DOH_URL
    )

    private fun fakeSshLikeEngine(localPort: Int): TunnelEngine = object : TunnelEngine {
        override val engineFamily = EngineFamily.SSH
        override val engineName = "FakeSSH"
        override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
        override val supportsLocalSocks5Upstream = true
        override fun getLocalSocks5Upstream() = LocalSocks5UpstreamEndpoint("127.0.0.1", localPort)
        override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
        override suspend fun initialize(context: EngineContext) = Unit
        override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
        override suspend fun stop() = Unit
        override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
            throw UnsupportedOperationException()
        }
        override fun getStatistics() = TunnelStatistics()
        override fun release() = Unit
    }

    private class RecordingServiceEngine(
        private val localPort: Int = 10808
    ) : TunnelEngine {
        override val engineFamily = EngineFamily.SSH
        override val engineName = "RecordingSshEngine"
        private val _status = MutableStateFlow(EngineStatus.IDLE)
        override val status: StateFlow<EngineStatus> = _status
        override val supportsLocalSocks5Upstream = true
        val startCalls = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)

        override fun getLocalSocks5Upstream() = LocalSocks5UpstreamEndpoint("127.0.0.1", localPort)
        override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
        override suspend fun initialize(context: EngineContext) = Unit
        override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets): Result<Unit> {
            startCalls.incrementAndGet()
            _status.value = EngineStatus.RUNNING
            return Result.success(Unit)
        }
        override suspend fun stop() {
            _status.value = EngineStatus.IDLE
        }
        override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream = object : TunnelStream {
            override val inputStream: InputStream = ByteArrayInputStream(ByteArray(0))
            override val outputStream: OutputStream = ByteArrayOutputStream()
            override fun close() = Unit
        }
        override fun getStatistics() = TunnelStatistics()
        override fun release() {
            releaseCalls.incrementAndGet()
            _status.value = EngineStatus.IDLE
        }
    }

    private suspend fun invokeConnectProfileLocked(
        service: AioVpnService,
        profile: TunnelProfile,
        secrets: ProfileSecrets,
        appSettings: AppSettings,
        epoch: Long,
        isReconnect: Boolean = false
    ): ReconnectOutcome {
        val method = AioVpnService::class.java.getDeclaredMethod(
            "connectProfileLocked",
            TunnelProfile::class.java,
            ProfileSecrets::class.java,
            AppSettings::class.java,
            Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            Continuation::class.java
        ).apply { isAccessible = true }
        return suspendCoroutine { cont ->
            val raw = method.invoke(service, profile, secrets, appSettings, epoch, isReconnect, null, cont)
            if (raw !== COROUTINE_SUSPENDED) {
                @Suppress("UNCHECKED_CAST")
                cont.resume(raw as ReconnectOutcome)
            }
        }
    }

    private suspend fun invokeExecuteReconnect(
        service: AioVpnService,
        profileId: String,
        profileName: String,
        attempt: Int,
        newEpoch: Long,
        reason: ReconnectReason
    ): ReconnectOutcome {
        val method = AioVpnService::class.java.getDeclaredMethod(
            "executeReconnect",
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            ReconnectReason::class.java,
            Continuation::class.java
        ).apply { isAccessible = true }
        return suspendCoroutine { cont ->
            val raw = method.invoke(service, profileId, profileName, attempt, newEpoch, reason, cont)
            if (raw !== COROUTINE_SUSPENDED) {
                @Suppress("UNCHECKED_CAST")
                cont.resume(raw as ReconnectOutcome)
            }
        }
    }

    private fun readServiceField(service: AioVpnService, fieldName: String): Any? =
        AioVpnService::class.java.getDeclaredField(fieldName).apply { isAccessible = true }.get(service)

    private fun resetStageAShadows() {
        ShadowRecordingVpnBuilder.reset()
        ShadowRecordingEngineFactory.reset()
        ShadowRecordingHevTunBackend.reset()
        ShadowRecordingDnsManager.reset()
        ShadowFailingKotlinTunBackend.reset()
        AppLogger.clear()
    }

    private suspend fun withConfiguredVpnService(
        engineFactoryFn: (TunnelProtocol) -> TunnelEngine,
        block: suspend (
            service: AioVpnService,
            app: AioTunnelApplication,
            createdTunFds: CopyOnWriteArrayList<ParcelFileDescriptor>
        ) -> Unit
    ) {
        resetStageAShadows()
        val createdTunFds = CopyOnWriteArrayList<ParcelFileDescriptor>()
        val tempFiles = CopyOnWriteArrayList<File>()
        ShadowRecordingEngineFactory.engineSupplier = engineFactoryFn
        val ctx = RuntimeEnvironment.getApplication()
        ShadowRecordingVpnBuilder.establishResultSupplier = {
            val tmp = File.createTempFile("stage_a_tun_", ".tmp", ctx.cacheDir)
            tempFiles += tmp
            val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_WRITE)
            createdTunFds += pfd
            pfd
        }
        val controller = Robolectric.buildService(AioVpnService::class.java).create()
        val service = controller.get()
        val app = service.application as AioTunnelApplication
        try {
            block(service, app, createdTunFds)
        } finally {
            runCatching { controller.destroy() }
            createdTunFds.forEach { runCatching { it.close() } }
            tempFiles.forEach { runCatching { it.delete() } }
            resetStageAShadows()
        }
    }

    // Escenario 1 (3B-1A.4): profile.enableIpv6 = false captura igualmente IPv6 fail-closed
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class
        ]
    )
    fun `stage a 3b1a4 enables mandatory ipv6 capture regardless of profile enableIpv6 false`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, _ ->
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = false)
            val settings = AppSettings(
                tunEngineMode = TunEngineMode.KOTLIN_TUN,
                ipv6Enabled = false,
                bypassLan = false
            )
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue("Esperaba Restored pero fue $outcome", outcome is ReconnectOutcome.Restored)
            assertEquals(1, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertTrue(ShadowRecordingVpnBuilder.recordedAddresses.contains("fd89:1122:3344::2/126"))
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("::/0"))
            assertTrue(readServiceField(service, "tunBackend") is KotlinTunBackend)
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertTrue(app.connectionManager.connectionState.value is ConnectionState.Connected)
        }
    }

    // Escenario 2 (3B-1A.4): profile.enableIpv6 = true mantiene captura IPv6 fail-closed
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class
        ]
    )
    fun `stage a 3b1a4 enables mandatory ipv6 capture when profile enableIpv6 is true`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, _ ->
            val profile = sampleSshProfile(enableIpv6 = true).copy(bypassLan = false)
            val settings = AppSettings(
                tunEngineMode = TunEngineMode.KOTLIN_TUN,
                ipv6Enabled = true,
                bypassLan = false
            )
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue(outcome is ReconnectOutcome.Restored)
            assertEquals(1, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertTrue(ShadowRecordingVpnBuilder.recordedAddresses.contains("fd89:1122:3344::2/126"))
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("::/0"))
            assertTrue(readServiceField(service, "tunBackend") is KotlinTunBackend)
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
        }
    }

    // Escenario 3 (3B-1A.4): HEV_NATIVE se omite con log y selecciona exclusivamente KotlinTunBackend
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class
        ]
    )
    fun `stage a 3b1a4 overrides HEV_NATIVE preference to KotlinTunBackend with log and zero Hev start calls`() = runBlocking {
        val engine = RecordingServiceEngine(localPort = 10808)
        withConfiguredVpnService({ engine }) { service, app, _ ->
            app.settingsRepository.update { it.copy(tunEngineMode = TunEngineMode.HEV_NATIVE) }
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = false)
            val settings = AppSettings(
                tunEngineMode = TunEngineMode.HEV_NATIVE,
                bypassLan = false
            )
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue(outcome is ReconnectOutcome.Restored)
            assertTrue(readServiceField(service, "tunBackend") is KotlinTunBackend)
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertFalse(File(service.cacheDir, "hev_tunnel.yml").exists())
            assertTrue(ShadowRecordingVpnBuilder.recordedAddresses.contains("fd89:1122:3344::2/126"))
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("::/0"))
            assertTrue(
                "Debe registrar en AppLogger por qué se omite HevTunBackend",
                AppLogger.logs.value.any {
                    it.level == LogLevel.INFO &&
                        it.tag == "AioVpnService" &&
                        it.message.contains("HevTunBackend omitido") &&
                        it.message.contains("IPv6 fail-closed")
                }
            )
            // No altera ni borra la preferencia guardada del usuario
            assertEquals(TunEngineMode.HEV_NATIVE, app.settingsRepository.settings.first().tunEngineMode)
        }
    }

    // Escenario 4 (3B-1A.4): Modo KOTLIN_TUN selecciona KotlinTunBackend sin intentar Hev
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class
        ]
    )
    fun `stage a 3b1a4 selects KotlinTunBackend cleanly in KOTLIN_TUN mode`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, _ ->
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = false)
            val settings = AppSettings(tunEngineMode = TunEngineMode.KOTLIN_TUN, bypassLan = false)
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue(outcome is ReconnectOutcome.Restored)
            assertTrue(readServiceField(service, "tunBackend") is KotlinTunBackend)
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertTrue(ShadowRecordingVpnBuilder.recordedAddresses.contains("fd89:1122:3344::2/126"))
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("::/0"))
        }
    }

    // Escenario 5 (3B-1A.4): Fallo en addAddress("fd89:1122:3344::2", 126) aborta fail-closed antes de establish()
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class,
            ShadowRecordingDnsManager::class
        ]
    )
    fun `stage a 3b1a4 fails closed before establish when builder addAddress ipv6 throws`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, createdTunFds ->
            ShadowRecordingVpnBuilder.failOnAddAddress = "fd89:1122:3344::2"
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = false)
            val settings = AppSettings(tunEngineMode = TunEngineMode.HEV_NATIVE, bypassLan = false)
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue("Se esperaba fallo fail-closed, fue $outcome", outcome is ReconnectOutcome.Failed)
            assertEquals(0, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertEquals(0, createdTunFds.size)
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertNull(readServiceField(service, "tunBackend"))
            assertNull(readServiceField(service, "tunInterface"))
            assertNull(readServiceField(service, "activeEngine"))
            assertNull(readServiceField(service, "activeDnsManager"))
            assertEquals(1, engine.releaseCalls.get())
            assertEquals(1, ShadowRecordingDnsManager.closeCalls.get())
            assertFalse(app.connectionManager.connectionState.value is ConnectionState.Connected)
            assertEquals(SessionPhase.Disconnected, app.vpnSessionCoordinator.currentPhase())
            assertTrue(
                AppLogger.logs.value.any { it.level == LogLevel.ERROR && it.tag == "AioVpnService" }
            )
        }
    }

    // Escenario 6 (3B-1A.4): Fallo en addRoute("::", 0) aborta fail-closed antes de establish()
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class,
            ShadowRecordingDnsManager::class
        ]
    )
    fun `stage a 3b1a4 fails closed before establish when builder addRoute ipv6 default throws`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, createdTunFds ->
            ShadowRecordingVpnBuilder.failOnAddRoute = "::/0"
            val profile = sampleSshProfile(enableIpv6 = true).copy(bypassLan = false)
            val settings = AppSettings(tunEngineMode = TunEngineMode.KOTLIN_TUN, bypassLan = false)
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue("Se esperaba fallo fail-closed, fue $outcome", outcome is ReconnectOutcome.Failed)
            assertEquals(0, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertEquals(0, createdTunFds.size)
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertNull(readServiceField(service, "tunBackend"))
            assertNull(readServiceField(service, "tunInterface"))
            assertNull(readServiceField(service, "activeEngine"))
            assertNull(readServiceField(service, "activeDnsManager"))
            assertEquals(1, engine.releaseCalls.get())
            assertEquals(1, ShadowRecordingDnsManager.closeCalls.get())
            assertFalse(app.connectionManager.connectionState.value is ConnectionState.Connected)
            assertEquals(SessionPhase.Disconnected, app.vpnSessionCoordinator.currentPhase())
        }
    }

    // Escenario 7a (3B-1A.4): Builder.establish() devuelve null -> aborta y limpia todos los recursos
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class,
            ShadowRecordingDnsManager::class
        ]
    )
    fun `stage a 3b1a4 cleans up engine dns and session when establish returns null`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, createdTunFds ->
            ShadowRecordingVpnBuilder.returnNullOnEstablish = true
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = false)
            val settings = AppSettings(tunEngineMode = TunEngineMode.KOTLIN_TUN, bypassLan = false)
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue(outcome is ReconnectOutcome.Failed)
            assertEquals(1, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertEquals(0, createdTunFds.size)
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertNull(readServiceField(service, "tunBackend"))
            assertNull(readServiceField(service, "tunInterface"))
            assertNull(readServiceField(service, "activeEngine"))
            assertNull(readServiceField(service, "activeDnsManager"))
            assertEquals(1, engine.releaseCalls.get())
            assertEquals(1, ShadowRecordingDnsManager.closeCalls.get())
            assertFalse(app.connectionManager.connectionState.value is ConnectionState.Connected)
            assertEquals(SessionPhase.Disconnected, app.vpnSessionCoordinator.currentPhase())
        }
    }

    // Escenario 7b (Regla 3.C caso 3): fallo de KotlinTunBackend.start(tunFd) tras establish() cierra el TUN sin doble liberación
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class,
            ShadowRecordingDnsManager::class,
            ShadowFailingKotlinTunBackend::class
        ]
    )
    fun `stage a 3b1a4 closes established tun fd and releases resources once when KotlinTunBackend start fails`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, createdTunFds ->
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = false)
            val settings = AppSettings(tunEngineMode = TunEngineMode.HEV_NATIVE, bypassLan = false)
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue(outcome is ReconnectOutcome.Failed)
            assertEquals(1, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertEquals(1, ShadowFailingKotlinTunBackend.startCalls.get())
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertEquals(1, createdTunFds.size)
            assertFalse("tunFd debió cerrarse al fallar KotlinTunBackend", createdTunFds.single().fileDescriptor.valid())
            assertNull(readServiceField(service, "tunBackend"))
            assertNull(readServiceField(service, "tunInterface"))
            assertNull(readServiceField(service, "activeEngine"))
            assertNull(readServiceField(service, "activeDnsManager"))
            assertEquals(1, engine.releaseCalls.get())
            assertEquals(1, ShadowRecordingDnsManager.closeCalls.get())
            assertFalse(app.connectionManager.connectionState.value is ConnectionState.Connected)
            assertEquals(SessionPhase.Disconnected, app.vpnSessionCoordinator.currentPhase())
        }
    }

    // Escenario 8a (3B-1A.4): bypassLan = true en API 33+ (36) mantiene excludeRoute IPv4 sin excluir ::/0
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class
        ]
    )
    fun `stage a 3b1a4 preserves ipv4 lan exclusions on api 36 without excluding ipv6 default route`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, _ ->
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = true)
            val settings = AppSettings(
                tunEngineMode = TunEngineMode.KOTLIN_TUN,
                bypassLan = true,
                strictKillSwitch = false
            )
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val outcome = invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)

            assertTrue(outcome is ReconnectOutcome.Restored)
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("0.0.0.0/0"))
            assertTrue(ShadowRecordingVpnBuilder.recordedExcludedRoutes.contains("10.0.0.0/8"))
            assertTrue(ShadowRecordingVpnBuilder.recordedExcludedRoutes.contains("192.168.0.0/16"))
            assertTrue(ShadowRecordingVpnBuilder.recordedExcludedRoutes.none { it.contains(":") })
            assertTrue(ShadowRecordingVpnBuilder.recordedAddresses.contains("fd89:1122:3344::2/126"))
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("::/0"))
        }
    }

    // Escenario 8b (3B-1A.4): bypassLan = true en API <= 32 (31) mantiene rutas públicas inversas IPv4 y captura ::/0
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class
        ]
    )
    fun `stage a 3b1a4 preserves ipv4 public inverse routes on api 31 without excluding ipv6 default route`() = runBlocking {
        val engine = RecordingServiceEngine()
        withConfiguredVpnService({ engine }) { service, app, _ ->
            val profile = sampleSshProfile(enableIpv6 = false).copy(bypassLan = true)
            val settings = AppSettings(
                tunEngineMode = TunEngineMode.KOTLIN_TUN,
                bypassLan = true,
                strictKillSwitch = false
            )
            val epoch = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val originalSdkInt = Build.VERSION.SDK_INT
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.S)
            val outcome = try {
                invokeConnectProfileLocked(service, profile, ProfileSecrets(password = "p"), settings, epoch)
            } finally {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdkInt)
            }

            assertTrue(outcome is ReconnectOutcome.Restored)
            assertTrue(ShadowRecordingVpnBuilder.recordedExcludedRoutes.isEmpty())
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("1.0.0.0/8"))
            assertFalse(ShadowRecordingVpnBuilder.recordedRoutes.contains("192.168.0.0/16"))
            assertFalse(ShadowRecordingVpnBuilder.recordedRoutes.contains("10.0.0.0/8"))
            assertTrue(ShadowRecordingVpnBuilder.recordedAddresses.contains("fd89:1122:3344::2/126"))
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("::/0"))
        }
    }

    // Escenario 9 (3B-1A.4): Reconexión KEEP_VPN conserva KotlinTunBackend y descriptor TUN IPv6 fail-closed
    @Test
    @Config(
        sdk = [36],
        application = TestAioTunnelApplication::class,
        instrumentedPackages = ["com.example.engines.adapter", "com.example.vpn.tun"],
        shadows = [
            ShadowRecordingVpnBuilder::class,
            ShadowRecordingEngineFactory::class,
            ShadowRecordingHevTunBackend::class
        ]
    )
    fun `stage a 3b1a4 KEEP_VPN reconnect preserves KotlinTunBackend and existing ipv6 fail closed tun`() = runBlocking {
        val engine1 = RecordingServiceEngine(localPort = 10808)
        val engine2 = RecordingServiceEngine(localPort = 10809)
        val creationCount = AtomicInteger(0)

        withConfiguredVpnService({
            if (creationCount.getAndIncrement() == 0) engine1 else engine2
        }) { service, app, _ ->
            val profile = sampleSshProfile(enableIpv6 = false).copy(id = "keep-vpn-p1", bypassLan = false)
            val secrets = ProfileSecrets(password = "p")
            app.startupInitJob.join()
            assertTrue(
                app.profileRepository.upsertCatalogBatch(
                    syncedEntries = listOf(profile to secrets),
                    catalogVersion = 1L,
                    pruneRemovedRemoteProfiles = false
                ).isSuccess
            )
            val settings = AppSettings(
                selectedProfileId = profile.id,
                tunEngineMode = TunEngineMode.KOTLIN_TUN,
                tunReconnectPolicy = TunReconnectPolicy.KEEP_VPN,
                ipv6Enabled = false,
                bypassLan = false
            )
            app.settingsRepository.update { settings }

            val epoch1 = app.connectionManager.reconnectCoordinator.onExplicitConnect(profile.id, profile.name)
            val firstOutcome = invokeConnectProfileLocked(service, profile, secrets, settings, epoch1)
            assertTrue(firstOutcome is ReconnectOutcome.Restored)

            val initialBackend = readServiceField(service, "tunBackend")
            val initialTun = readServiceField(service, "tunInterface") as? ParcelFileDescriptor
            assertTrue(initialBackend is KotlinTunBackend)
            assertNotNull(initialTun)
            assertTrue(initialTun!!.fileDescriptor.valid())
            assertEquals(1, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertTrue(ShadowRecordingVpnBuilder.recordedAddresses.contains("fd89:1122:3344::2/126"))
            assertTrue(ShadowRecordingVpnBuilder.recordedRoutes.contains("::/0"))

            val epoch2 = epoch1 + 1L
            val currentEpField = app.connectionManager.reconnectCoordinator.javaClass
                .getDeclaredField("epochCounter")
                .apply { isAccessible = true }
            (currentEpField.get(app.connectionManager.reconnectCoordinator) as java.util.concurrent.atomic.AtomicLong).set(epoch2)
            app.connectionManager.hasValidConnectivityProvider = { true }

            val reconnectOutcome = invokeExecuteReconnect(
                service = service,
                profileId = profile.id,
                profileName = profile.name,
                attempt = 1,
                newEpoch = epoch2,
                reason = ReconnectReason.TRANSPORT_DEAD
            )

            assertTrue("Esperaba Restored en KEEP_VPN pero fue $reconnectOutcome", reconnectOutcome is ReconnectOutcome.Restored)
            assertEquals(1, ShadowRecordingVpnBuilder.establishCallCount.get())
            assertEquals(0, ShadowRecordingHevTunBackend.startCalls.get())
            assertSame(initialBackend, readServiceField(service, "tunBackend"))
            assertSame(initialTun, readServiceField(service, "tunInterface"))
            assertTrue(initialTun.fileDescriptor.valid())
            assertSame(engine2, readServiceField(service, "activeEngine"))
            assertNotSame(engine1, engine2)
            assertEquals(1, engine1.releaseCalls.get())
            assertEquals(0, engine2.releaseCalls.get())
            assertTrue(app.connectionManager.connectionState.value is ConnectionState.Connected)
        }
    }
}
