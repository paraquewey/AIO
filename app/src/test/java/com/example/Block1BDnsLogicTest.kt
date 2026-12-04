package com.example

import com.example.core.network.VpnRouteHelper
import com.example.domain.models.AppSettings
import com.example.domain.models.DnsMode
import com.example.domain.models.DnsSlotSource
import com.example.domain.models.EngineFamily
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelStatistics
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.adapter.UdpPacketResult
import com.example.engines.adapter.UdpRelaySession
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.Principal
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

class Block1BDnsLogicTest {

    @Test
    fun `vpn route helper accepts valid public ipv4 and rejects private cgnat loopback multicast reserved and special blocks`() {
        val validPublic = listOf(
            "1.1.1.1",
            "1.0.0.1",
            "8.8.8.8",
            "8.8.4.4",
            "9.9.9.9",
            "94.140.14.14",
            "94.140.15.15",
            "94.140.14.15",
            "94.140.15.16"
        )
        validPublic.forEach { ip ->
            assertTrue("Expected $ip to be usable public DNS", VpnRouteHelper.isUsablePublicDnsIpv4(ip))
        }

        val rejected = listOf(
            "",
            "invalid",
            "999.1.1.1",
            "0.0.0.0",
            "0.1.2.3",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.1.1",
            "100.64.0.1",
            "100.127.255.254",
            "127.0.0.1",
            "169.254.169.254",
            "192.0.0.1",
            "192.0.2.1",
            "192.88.99.1",
            "198.18.0.1",
            "198.19.255.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "240.0.0.1",
            "255.255.255.255"
        )
        rejected.forEach { ip ->
            assertFalse("Expected $ip to be rejected as public DNS", VpnRouteHelper.isUsablePublicDnsIpv4(ip))
        }
    }

    @Test
    fun `resolveActiveDnsConfig resolves positional slots, deduplicates, omits empty, and uses physical dns cleanly`() {
        // SYSTEM + SYSTEM with physical DNS available (sanitizing non-public entries)
        val systemSettings = AppSettings(
            defaultDnsMode = DnsMode.SYSTEM_DEFAULT,
            defaultDnsServer = "",
            defaultDnsServerSecondary = "",
            dns1Source = DnsSlotSource.SYSTEM,
            dns2Source = DnsSlotSource.SYSTEM
        )
        val resolvedPhysical = DnsManager.resolveActiveDnsConfig(
            profile = null,
            settings = systemSettings,
            physicalDns = listOf("192.168.1.1", "8.8.8.8", "10.0.0.1", "94.140.14.14")
        )
        assertEquals(DnsMode.SYSTEM_DEFAULT, resolvedPhysical.dnsMode)
        assertEquals("8.8.8.8", resolvedPhysical.primaryDns)
        assertEquals("94.140.14.14", resolvedPhysical.secondaryDns)

        // Positional slot independence: DNS1=SYSTEM, DNS2=Google(8.8.4.4)
        val mixedSettings = systemSettings.copy(
            defaultDnsMode = DnsMode.PLAIN_DNS,
            defaultDnsServer = "",
            defaultDnsServerSecondary = "8.8.4.4",
            dns1Source = DnsSlotSource.SYSTEM,
            dns2Source = DnsSlotSource.PRESET
        )
        val resolvedMixed = DnsManager.resolveActiveDnsConfig(
            profile = null,
            settings = mixedSettings,
            physicalDns = listOf("1.1.1.1", "9.9.9.9")
        )
        assertEquals(DnsMode.PLAIN_DNS, resolvedMixed.dnsMode)
        assertEquals("1.1.1.1", resolvedMixed.primaryDns)
        assertEquals("8.8.4.4", resolvedMixed.secondaryDns)

        // DNS1=AdGuard(94.140.14.14), DNS2=EMPTY -> only primary slot populated
        val singleSlot = mixedSettings.copy(
            defaultDnsServer = "94.140.14.14",
            defaultDnsServerSecondary = "",
            dns1Source = DnsSlotSource.PRESET,
            dns2Source = DnsSlotSource.EMPTY
        )
        val resolvedSingle = DnsManager.resolveActiveDnsConfig(null, singleSlot, listOf("8.8.8.8"))
        assertEquals("94.140.14.14", resolvedSingle.primaryDns)
        assertEquals("", resolvedSingle.secondaryDns)

        // Duplicate DNS1 & DNS2 collapses cleanly without duplicating
        val dupSlots = mixedSettings.copy(
            defaultDnsServer = "1.1.1.1",
            defaultDnsServerSecondary = "1.1.1.1",
            dns1Source = DnsSlotSource.PRESET,
            dns2Source = DnsSlotSource.PRESET
        )
        val resolvedDup = DnsManager.resolveActiveDnsConfig(null, dupSlots, emptyList())
        assertEquals("1.1.1.1", resolvedDup.primaryDns)
        assertEquals("", resolvedDup.secondaryDns)

        // Both SYSTEM with NO physical DNS falls back dynamically at resolution time without mutating AppSettings
        val resolvedFallback = DnsManager.resolveActiveDnsConfig(null, systemSettings, emptyList())
        assertEquals("1.1.1.1", resolvedFallback.primaryDns)
        assertEquals("8.8.8.8", resolvedFallback.secondaryDns)
        assertEquals("", systemSettings.defaultDnsServer)
        assertEquals("", systemSettings.defaultDnsServerSecondary)
    }

    @Test
    fun `adguard default vs adguard family DoH SAN host mapping stays distinct`() {
        assertTrue(
            DnsManager.verifyDohHostnameOrIpSan(
                "94.140.14.14",
                FakeSslSession(FakeX509Cert(listOf(listOf(2, "dns.adguard-dns.com"))))
            )
        )
        assertTrue(
            DnsManager.verifyDohHostnameOrIpSan(
                "94.140.15.15",
                FakeSslSession(FakeX509Cert(listOf(listOf(2, "dns.adguard-dns.com"))))
            )
        )
        assertFalse(
            DnsManager.verifyDohHostnameOrIpSan(
                "94.140.14.15",
                FakeSslSession(FakeX509Cert(listOf(listOf(2, "dns.adguard-dns.com"))))
            )
        )
        assertTrue(
            DnsManager.verifyDohHostnameOrIpSan(
                "94.140.14.15",
                FakeSslSession(FakeX509Cert(listOf(listOf(2, "family.adguard-dns.com"))))
            )
        )
        assertTrue(
            DnsManager.verifyDohHostnameOrIpSan(
                "94.140.15.16",
                FakeSslSession(FakeX509Cert(listOf(listOf(2, "family.adguard-dns.com"))))
            )
        )
    }

    @Test
    fun `rcodes noerror and nxdomain are terminal and do not query dns2 or public fallback`() = runTest {
        val dnsManager = DnsManager(initialSmartCacheEnabled = false)
        val query = dnsManager.buildSampleDnsQuery("example.com")

        for (rcode in listOf(0, 3)) { // NOERROR=0, NXDOMAIN=3
            val targets = CopyOnWriteArrayList<String>()
            val engine = ScriptedDnsEngine(targets) { targetHost, _ ->
                buildDnsWireReply(query, rcode = rcode, answerIp = if (rcode == 0) "93.184.216.34" else null)
            }
            val result = dnsManager.resolveViaTunnelTcpWithFallback(
                queryBytes = query,
                primaryDns = "9.9.9.9",
                secondaryDns = "149.112.112.112",
                engine = engine
            )
            assertNotNull(result.responseBytes)
            assertFalse(result.terminalRefused)
            assertFalse(result.usedFallback)
            assertEquals(rcode, result.responseBytes!![3].toInt() and 0x0F)
            assertEquals(listOf("9.9.9.9:53"), targets)
        }
        dnsManager.close()
    }

    @Test
    fun `refused on dns1 falls back to dns2 and double refused stays terminal without hitting 1_1_1_1 or 8_8_8_8`() = runTest {
        val dnsManager = DnsManager(initialSmartCacheEnabled = false)
        val query = dnsManager.buildSampleDnsQuery("blocked.example")

        // Case 1: DNS1 REFUSED -> DNS2 NOERROR (must NOT hit 1.1.1.1 / 8.8.8.8)
        val targets1 = CopyOnWriteArrayList<String>()
        val engine1 = ScriptedDnsEngine(targets1) { targetHost, _ ->
            when (targetHost) {
                "94.140.14.15" -> buildDnsWireReply(query, rcode = 5) // REFUSED
                "94.140.15.16" -> buildDnsWireReply(query, rcode = 0, answerIp = "198.51.100.10")
                else -> error("Unexpected fallback host $targetHost")
            }
        }
        val res1 = dnsManager.resolveViaTunnelTcpWithFallback(
            queryBytes = query,
            primaryDns = "94.140.14.15",
            secondaryDns = "94.140.15.16",
            engine = engine1
        )
        assertNotNull(res1.responseBytes)
        assertTrue(res1.usedFallback)
        assertFalse(res1.terminalRefused)
        assertEquals("198.51.100.10", dnsManager.extractFirstARecordIp(res1.responseBytes!!))
        assertEquals(listOf("94.140.14.15:53", "94.140.15.16:53"), targets1)

        // Case 2: DNS1 REFUSED + DNS2 REFUSED -> terminal REFUSED packet, NO public fallback
        val targets2 = CopyOnWriteArrayList<String>()
        val engine2 = ScriptedDnsEngine(targets2) { targetHost, _ ->
            when (targetHost) {
                "94.140.14.15", "94.140.15.16" -> buildDnsWireReply(query, rcode = 5)
                else -> buildDnsWireReply(query, rcode = 0, answerIp = "1.2.3.4")
            }
        }
        val res2 = dnsManager.resolveViaTunnelTcpWithFallback(
            queryBytes = query,
            primaryDns = "94.140.14.15",
            secondaryDns = "94.140.15.16",
            engine = engine2
        )
        assertTrue(res2.terminalRefused)
        assertFalse(res2.usedFallback)
        assertNotNull(res2.responseBytes)
        assertEquals(5, res2.responseBytes!![3].toInt() and 0x0F)
        assertEquals(listOf("94.140.14.15:53", "94.140.15.16:53"), targets2)
        assertFalse("1.1.1.1:53" in targets2)
        assertFalse("8.8.8.8:53" in targets2)

        // Wire-level PLAIN_DNS query also stops on terminal REFUSED without trying UDPGW
        var udpgwCalled = false
        val fakeUdp = object : UdpRelaySession {
            override val isDnsCapable = true
            override suspend fun sendDatagram(destIp: String, destPort: Int, payload: ByteArray) = Unit
            override suspend fun receiveDatagram(buffer: ByteArray): UdpPacketResult? = null
            override suspend fun resolveDnsQuery(dnsServerIp: String, queryBytes: ByteArray, timeoutMs: Long): ByteArray? {
                udpgwCalled = true
                return buildDnsWireReply(query, rcode = 0, answerIp = "8.8.8.8")
            }
            override fun close() = Unit
        }
        val wireResp = dnsManager.resolveWireQueryThroughTunnel(
            queryBytes = query,
            dnsConfig = DnsManager.ResolvedDnsConfig(
                dnsMode = DnsMode.PLAIN_DNS,
                primaryDns = "94.140.14.15",
                secondaryDns = "94.140.15.16",
                dohUrl = DnsManager.DEFAULT_DOH_URL
            ),
            engine = engine2,
            udpRelay = fakeUdp,
            bypassCache = true
        )
        assertNotNull(wireResp)
        assertEquals(5, wireResp!![3].toInt() and 0x0F)
        assertFalse("Terminal REFUSED must not escalate to UDPGW fallback", udpgwCalled)
        dnsManager.close()
    }

    @Test
    fun `refused plus timeout or servfail triggers internal public dns fallback`() = runTest {
        val dnsManager = DnsManager(initialSmartCacheEnabled = false)
        val query = dnsManager.buildSampleDnsQuery("recover.example")

        // Case 1: DNS1 REFUSED + DNS2 transport IOException -> falls back to 1.1.1.1
        val targets1 = CopyOnWriteArrayList<String>()
        val engine1 = ScriptedDnsEngine(targets1) { targetHost, _ ->
            when (targetHost) {
                "9.9.9.9" -> buildDnsWireReply(query, rcode = 5)
                "149.112.112.112" -> throw IOException("Timed out")
                "1.1.1.1" -> buildDnsWireReply(query, rcode = 0, answerIp = "203.0.113.50")
                else -> null
            }
        }
        val res1 = dnsManager.resolveViaTunnelTcpWithFallback(
            queryBytes = query,
            primaryDns = "9.9.9.9",
            secondaryDns = "149.112.112.112",
            engine = engine1
        )
        assertFalse(res1.terminalRefused)
        assertTrue(res1.usedFallback)
        assertEquals("203.0.113.50", dnsManager.extractFirstARecordIp(res1.responseBytes!!))
        assertEquals(listOf("9.9.9.9:53", "149.112.112.112:53", "1.1.1.1:53"), targets1)

        // Case 2: DNS1 SERVFAIL + DNS2 REFUSED -> NOT pure REFUSED, so falls back to 1.1.1.1
        val targets2 = CopyOnWriteArrayList<String>()
        val engine2 = ScriptedDnsEngine(targets2) { targetHost, _ ->
            when (targetHost) {
                "9.9.9.9" -> buildDnsWireReply(query, rcode = 2) // SERVFAIL
                "149.112.112.112" -> buildDnsWireReply(query, rcode = 5) // REFUSED
                "1.1.1.1" -> buildDnsWireReply(query, rcode = 0, answerIp = "203.0.113.51")
                else -> null
            }
        }
        val res2 = dnsManager.resolveViaTunnelTcpWithFallback(
            queryBytes = query,
            primaryDns = "9.9.9.9",
            secondaryDns = "149.112.112.112",
            engine = engine2
        )
        assertFalse(res2.terminalRefused)
        assertTrue(res2.usedFallback)
        assertEquals("203.0.113.51", dnsManager.extractFirstARecordIp(res2.responseBytes!!))
        assertEquals(listOf("9.9.9.9:53", "149.112.112.112:53", "1.1.1.1:53"), targets2)
        dnsManager.close()
    }

    @Test
    fun `cache scope isolates entries when secondaryDns changes`() = runTest {
        val dnsManager = DnsManager(initialSmartCacheEnabled = true)
        val query = dnsManager.buildSampleDnsQuery("cache-scope.example")

        val configA = DnsManager.ResolvedDnsConfig(
            dnsMode = DnsMode.PLAIN_DNS,
            primaryDns = "94.140.14.14",
            secondaryDns = "94.140.15.15",
            dohUrl = DnsManager.DEFAULT_DOH_URL
        )
        val configB = configA.copy(secondaryDns = "8.8.4.4")

        val hits = CopyOnWriteArrayList<String>()
        val engine = ScriptedDnsEngine(hits) { host, _ ->
            if (host == "94.140.14.14") {
                val ip = if (hits.count { it == "94.140.14.14:53" } == 1) "93.184.216.10" else "93.184.216.20"
                buildDnsWireReply(query, rcode = 0, answerIp = ip)
            } else {
                null
            }
        }

        val r1 = dnsManager.resolveWireQueryThroughTunnel(query, configA, engine)
        val r2 = dnsManager.resolveWireQueryThroughTunnel(query, configB, engine)
        assertEquals("93.184.216.10", dnsManager.extractFirstARecordIp(r1!!))
        assertEquals("93.184.216.20", dnsManager.extractFirstARecordIp(r2!!))
        assertEquals(2, hits.size)
        dnsManager.close()
    }

    @Test
    fun `doh strictly separates HTTP non-200 transport errors from HTTP 200 wire RCODE REFUSED`() = runTest {
        val query = DnsManager().buildSampleDnsQuery("doh-status.example")
        val fakeTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val fakeSslFactory = object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
            override fun getSupportedCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
            override fun createSocket(): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean): Socket {
                val targetHost = host ?: "94.140.14.15"
                return PassThroughSslSocket(
                    delegate = s,
                    session = FakeSslSession(
                        FakeX509Cert(
                            listOf(
                                listOf(2, "dns.google"),
                                listOf(2, "family.adguard-dns.com"),
                                listOf(7, targetHost)
                            )
                        )
                    )
                )
            }
        }

        val dohManager = DnsManager(
            dohSslSocketFactoryOverride = fakeSslFactory,
            dohTrustManagerOverride = fakeTrustManager,
            initialSmartCacheEnabled = false
        )

        // Scenario A: Primary returns HTTP 500 with DNS wire REFUSED body, Secondary returns HTTP 200 NOERROR.
        // HTTP 500 MUST be classified as TransportFailure and NOT return REFUSED early!
        val httpAttempts = CopyOnWriteArrayList<String>()
        val httpErrorEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeDohTunnel"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override fun release() = Unit
            override fun getStatistics() = TunnelStatistics()
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                httpAttempts.add("$targetHost:$targetPort")
                val body = if (targetHost == "94.140.14.15") {
                    buildDnsWireReply(query, rcode = 5)
                } else {
                    buildDnsWireReply(query, rcode = 0, answerIp = "198.51.100.77")
                }
                val statusLine = if (targetHost == "94.140.14.15") "HTTP/1.1 500 Internal Server Error" else "HTTP/1.1 200 OK"
                return httpStream(statusLine, body)
            }
        }
        val config = DnsManager.ResolvedDnsConfig(
            dnsMode = DnsMode.DNS_OVER_HTTPS,
            primaryDns = "94.140.14.15",
            secondaryDns = "8.8.8.8",
            dohUrl = DnsManager.DEFAULT_DOH_URL
        )
        val resHttp500Fallback = dohManager.resolveViaTunnelDohWithDetails(query, config, httpErrorEngine, bypassCache = true)
        assertFalse(resHttp500Fallback.terminalRefused)
        assertTrue(resHttp500Fallback.usedFallback)
        assertEquals("198.51.100.77", dohManager.extractFirstARecordIp(resHttp500Fallback.responseBytes!!))
        assertEquals(listOf("94.140.14.15:443", "8.8.8.8:443"), httpAttempts)

        // Scenario B: Both DoH endpoints return HTTP 200 with DNS wire RCODE=REFUSED -> terminalRefused=true, NO TCP/UDPGW fallback
        val refusedAttempts = CopyOnWriteArrayList<String>()
        val doubleRefusedDohEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeDohRefusedTunnel"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override fun release() = Unit
            override fun getStatistics() = TunnelStatistics()
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                refusedAttempts.add("$targetHost:$targetPort")
                return httpStream("HTTP/1.1 200 OK", buildDnsWireReply(query, rcode = 5))
            }
        }
        val wireRefused = dohManager.resolveWireQueryThroughTunnel(query, config, doubleRefusedDohEngine, bypassCache = true)
        assertNotNull(wireRefused)
        assertEquals(5, wireRefused!![3].toInt() and 0x0F)
        assertEquals(listOf("94.140.14.15:443", "8.8.8.8:443"), refusedAttempts)
        assertFalse(refusedAttempts.any { it.endsWith(":53") })

        // Scenario C: HTTP 500 across BOTH DoH targets falls back to TCP/53 (not treated as terminal REFUSED)
        val http500ToTcpAttempts = CopyOnWriteArrayList<String>()
        val doh500TcpFallbackEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeDoh500TcpFallback"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override fun release() = Unit
            override fun getStatistics() = TunnelStatistics()
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                http500ToTcpAttempts.add("$targetHost:$targetPort")
                if (targetPort == 443) {
                    return httpStream("HTTP/1.1 500 Internal Server Error", buildDnsWireReply(query, rcode = 5))
                }
                val body = buildDnsWireReply(query, rcode = 0, answerIp = "203.0.113.88")
                val framed = ByteArray(2 + body.size).apply {
                    this[0] = ((body.size ushr 8) and 0xFF).toByte()
                    this[1] = (body.size and 0xFF).toByte()
                    System.arraycopy(body, 0, this, 2, body.size)
                }
                return object : TunnelStream {
                    override val inputStream: InputStream = ByteArrayInputStream(framed)
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() = Unit
                }
            }
        }
        val wireTcpFallback = dohManager.resolveWireQueryThroughTunnel(query, config, doh500TcpFallbackEngine, bypassCache = true)
        assertNotNull(wireTcpFallback)
        assertEquals("203.0.113.88", dohManager.extractFirstARecordIp(wireTcpFallback!!))
        assertTrue(http500ToTcpAttempts.contains("94.140.14.15:53"))

        dohManager.close()
    }

    private fun httpStream(statusLine: String, body: ByteArray): TunnelStream {
        val header = "$statusLine\r\nContent-Type: application/dns-message\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            .toByteArray(StandardCharsets.ISO_8859_1)
        val combined = header + body
        val inStream = ByteArrayInputStream(combined)
        val outStream = ByteArrayOutputStream()
        return object : TunnelStream {
            override val inputStream: InputStream = inStream
            override val outputStream: OutputStream = outStream
            override fun close() = Unit
        }
    }

    private class ScriptedDnsEngine(
        private val targets: MutableList<String>,
        private val handler: (String, Int) -> ByteArray?
    ) : TunnelEngine {
        override val engineFamily = EngineFamily.SSH
        override val engineName = "ScriptedDnsEngine"
        override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
        override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
        override suspend fun initialize(context: EngineContext) = Unit
        override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
        override suspend fun stop() = Unit
        override fun release() = Unit
        override fun getStatistics() = TunnelStatistics()

        override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
            targets.add("$targetHost:$targetPort")
            val reply = handler(targetHost, targetPort) ?: throw IOException("Unreachable $targetHost:$targetPort")
            val framed = ByteArray(2 + reply.size).apply {
                this[0] = ((reply.size ushr 8) and 0xFF).toByte()
                this[1] = (reply.size and 0xFF).toByte()
                System.arraycopy(reply, 0, this, 2, reply.size)
            }
            return object : TunnelStream {
                override val inputStream: InputStream = ByteArrayInputStream(framed)
                override val outputStream: OutputStream = ByteArrayOutputStream()
                override fun close() = Unit
            }
        }
    }

    private fun buildDnsWireReply(
        query: ByteArray,
        rcode: Int,
        answerIp: String? = null
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(query[0].toInt() and 0xFF)
        out.write(query[1].toInt() and 0xFF)
        out.write(0x81)
        out.write(0x80 or (rcode and 0x0F))
        out.write(0x00)
        out.write(0x01) // QDCOUNT = 1
        out.write(0x00)
        out.write(if (answerIp != null) 0x01 else 0x00) // ANCOUNT
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        var qEnd = 12
        while (qEnd < query.size && query[qEnd].toInt() != 0) {
            qEnd += 1 + (query[qEnd].toInt() and 0xFF)
        }
        qEnd = (qEnd + 5).coerceAtMost(query.size)
        out.write(query, 12, qEnd - 12)
        if (answerIp != null) {
            out.write(0xC0)
            out.write(0x0C)
            out.write(0x00); out.write(0x01) // TYPE A
            out.write(0x00); out.write(0x01) // CLASS IN
            out.write(0x00); out.write(0x00); out.write(0x01); out.write(0x2C) // TTL 300s
            out.write(0x00); out.write(0x04) // RDLENGTH 4
            answerIp.split('.').forEach { out.write(it.toInt() and 0xFF) }
        }
        return out.toByteArray()
    }

    private class FakeX509Cert(
        private val sans: List<List<Any>>
    ) : X509Certificate() {
        override fun getSubjectAlternativeNames(): MutableCollection<MutableList<*>> =
            sans.map { it.toMutableList() }.toMutableList()
        override fun checkValidity() = Unit
        override fun checkValidity(date: java.util.Date?) = Unit
        override fun getVersion() = 3
        override fun getSerialNumber() = java.math.BigInteger.ONE
        override fun getIssuerDN(): Principal = Principal { "CN=Test" }
        override fun getSubjectDN(): Principal = Principal { "CN=Test" }
        override fun getNotBefore() = java.util.Date(0)
        override fun getNotAfter() = java.util.Date(Long.MAX_VALUE)
        override fun getTBSCertificate() = ByteArray(0)
        override fun getSignature() = ByteArray(0)
        override fun getSigAlgName() = "SHA256withRSA"
        override fun getSigAlgOID() = "1.2.840.113549.1.1.11"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getBasicConstraints() = -1
        override fun getEncoded() = ByteArray(0)
        override fun verify(key: java.security.PublicKey?) = Unit
        override fun verify(key: java.security.PublicKey?, sigProvider: String?) = Unit
        override fun toString() = "FakeX509Cert"
        override fun getPublicKey(): java.security.PublicKey = throw UnsupportedOperationException()
        override fun hasUnsupportedCriticalExtension() = false
        override fun getCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getNonCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getExtensionValue(oid: String?): ByteArray? = null
    }

    private class FakeSslSession(private val cert: Certificate) : SSLSession {
        override fun getId() = ByteArray(0)
        override fun getSessionContext(): SSLSessionContext? = null
        override fun getCreationTime() = 0L
        override fun getLastAccessedTime() = 0L
        override fun invalidate() = Unit
        override fun isValid() = true
        override fun putValue(name: String?, value: Any?) = Unit
        override fun getValue(name: String?): Any? = null
        override fun removeValue(name: String?) = Unit
        override fun getValueNames() = emptyArray<String>()
        override fun getPeerCertificates(): Array<Certificate> = arrayOf(cert)
        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate> = emptyArray()
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getPeerPrincipal(): Principal = Principal { "CN=Test" }
        override fun getLocalPrincipal(): Principal? = null
        override fun getCipherSuite() = "TLS_AES_128_GCM_SHA256"
        override fun getProtocol() = "TLSv1.3"
        override fun getPeerHost() = "127.0.0.1"
        override fun getPeerPort() = 443
        override fun getPacketBufferSize() = 16384
        override fun getApplicationBufferSize() = 16384
    }

    private class PassThroughSslSocket(
        private val delegate: Socket,
        private val session: SSLSession
    ) : SSLSocket() {
        override fun getInputStream(): InputStream = delegate.getInputStream()
        override fun getOutputStream(): OutputStream = delegate.getOutputStream()
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun isConnected(): Boolean = delegate.isConnected
        override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun getSupportedCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
        override fun getEnabledCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
        override fun setEnabledCipherSuites(suites: Array<out String>?) = Unit
        override fun getSupportedProtocols(): Array<String> = arrayOf("TLSv1.3")
        override fun getEnabledProtocols(): Array<String> = arrayOf("TLSv1.3")
        override fun setEnabledProtocols(protocols: Array<out String>?) = Unit
        override fun getSession(): SSLSession = session
        override fun getHandshakeSession(): SSLSession = session
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun startHandshake() = Unit
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getUseClientMode(): Boolean = true
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) = Unit
        override fun getEnableSessionCreation(): Boolean = true
    }
}
