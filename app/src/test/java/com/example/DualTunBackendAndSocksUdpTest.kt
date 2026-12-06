package com.example

import android.os.ParcelFileDescriptor
import com.example.core.network.VpnSplitTunnelHelper
import com.example.core.stats.StatisticsManager
import com.example.data.preferences.SettingsDataStore
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.AppSettings
import com.example.domain.models.DnsMode
import com.example.domain.models.EngineFamily
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SplitTunnelMode
import com.example.domain.models.TunEngineMode
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.TunnelStatistics
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.LocalSocks5UpstreamEndpoint
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.EngineFactory
import com.example.engines.adapter.UdpPacketResult
import com.example.engines.adapter.UdpRelayInboundPacket
import com.example.engines.adapter.UdpRelaySession
import com.example.engines.ssh.LocalSocks5Server
import com.example.engines.ssh.SocksUdpDnsBridge
import com.example.engines.ssh.SshTunnelEngine
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.HevNativeAvailability
import com.example.vpn.tun.HevReflectiveBridge
import com.example.vpn.tun.HevStartOutcome
import com.example.vpn.tun.HevTProxyBridge
import com.example.vpn.tun.HevTunBackend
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
}
