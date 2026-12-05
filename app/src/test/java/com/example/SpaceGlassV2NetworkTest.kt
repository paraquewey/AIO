package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.room.Room
import com.example.core.network.AdaptiveNetworkTuner
import com.example.core.network.HardwareProfile
import com.example.core.network.SignalQualityTier
import com.example.core.network.SignalSnapshot
import com.example.data.database.AioDatabase
import com.example.data.preferences.SettingsDataStore
import com.example.data.remote.CatalogSyncOutcome
import com.example.data.remote.CatalogSyncRepository
import com.example.data.remote.GitHubCatalogPublisher
import com.example.data.remote.PublishCatalogRequest
import com.example.data.security.CatalogAppUpdate
import com.example.data.security.CatalogCryptoEngine
import com.example.data.security.CloudAdminConfig
import com.example.data.security.CloudAdminConfigStore
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.SecretKeyProvider
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.AppSettings
import com.example.domain.models.DnsMode
import com.example.domain.models.EngineFamily
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.NetworkPreset
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.SshAuthMethod
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.TunnelStatistics
import com.example.domain.repositories.ProfileRepository
import com.example.domain.repositories.SettingsRepository
import com.example.engines.adapter.EngineContext
import com.example.engines.adapter.EngineStatus
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.proxy.WifiShareProxyServer
import com.example.engines.ssh.DynamicChannelLimiter
import com.example.engines.ssh.SshTunnelEngine
import com.example.ui.theme.computeBitmapAverageLuminance
import com.example.ui.theme.computeEffectiveBackgroundLuminance
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.DynamicBoundedPacketQueue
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpaceGlassV2NetworkTest {

    @Test
    fun `dynamic channel limiter bounds permits and updates limit live`() {
        val limiter = DynamicChannelLimiter(initialLimit = 8)
        assertEquals(8, limiter.getLimit())
        repeat(8) { limiter.acquire(1_000L) }
        assertEquals(8, limiter.getActiveCount())

        limiter.setLimit(32)
        assertEquals(32, limiter.getLimit())
        limiter.acquire(1_000L)
        assertEquals(9, limiter.getActiveCount())

        repeat(9) { limiter.release() }
        assertEquals(0, limiter.getActiveCount())
    }

    @Test
    fun `ssh engine applies live tuning concurrency limits`() {
        val store = SshHostKeyStore(RuntimeEnvironment.getApplication())
        val engine = SshTunnelEngine(store)
        assertEquals(24, engine.currentConcurrencyLimit())

        engine.updateTuning(EngineTuningConfig(maxConcurrentSshChannels = 48, sshWindowKb = 512))
        assertEquals(48, engine.currentConcurrencyLimit())

        engine.updateTuning(EngineTuningConfig(maxConcurrentSshChannels = 100))
        assertEquals(64, engine.currentConcurrencyLimit())
    }

    @Test
    fun `network presets configure engine tuning and security rules cleanly`() {
        val base = AppSettings()
        val speed = base.applyNetworkPreset(NetworkPreset.MAX_SPEED)
        assertEquals(32, speed.transferBufferKb)
        assertEquals(512, speed.sshWindowKb)
        assertEquals(32, speed.maxConcurrentSshChannels)
        assertEquals(20, speed.sshKeepAliveSeconds)

        val privacy = base.applyNetworkPreset(NetworkPreset.MAX_SECURITY_PRIVACY)
        assertEquals(DnsMode.DNS_OVER_HTTPS, privacy.defaultDnsMode)
        assertTrue(privacy.strictTlsVerification)
        assertTrue(privacy.strictKillSwitch)
        assertFalse(privacy.bypassLan)
        assertFalse(privacy.wifiProxyShareEnabled)

        val optimal = privacy.restoreOptimalEngineDefaults()
        assertEquals(NetworkPreset.BALANCED, optimal.networkPreset)
        assertEquals(16, optimal.transferBufferKb)
        assertEquals(256, optimal.sshWindowKb)
        assertEquals(24, optimal.maxConcurrentSshChannels)
        assertTrue(optimal.bypassLan)
        assertFalse(optimal.strictKillSwitch)
    }

    @Test
    fun `dns manager stale-while-revalidate returns stale entry immediately and refreshes asynchronously`() = runBlocking {
        val dnsManager = DnsManager()
        val query = dnsManager.buildSampleDnsQuery("example.com")
        // Patch txId in query to 0xCAFE so we also verify txId rewriting on SWR cache hit
        val queryWithTx = query.copyOf().apply {
            this[0] = 0xCA.toByte()
            this[1] = 0xFE.toByte()
        }
        val staleResp = buildValidDnsAResponse(query, "93.184.216.34", ttlSec = 120)
        val freshResp = buildValidDnsAResponse(query, "93.184.216.35", ttlSec = 300)

        val dnsConfig = DnsManager.ResolvedDnsConfig(
            dnsMode = DnsMode.PLAIN_DNS,
            primaryDns = "1.1.1.1",
            secondaryDns = "1.0.0.1",
            dohUrl = "https://cloudflare-dns.com/dns-query"
        )
        val scopeKey = "${dnsConfig.dnsMode.name}:${dnsConfig.primaryDns}:${dnsConfig.secondaryDns}:${dnsConfig.dohUrl}"
        // Seed entry expired 5 seconds ago (well inside 24h STALE_GRACE_MS)
        dnsManager.seedCacheEntryForTesting(
            queryBytes = query,
            responseBytes = staleResp,
            scopeKey = scopeKey,
            expiresAtMs = System.currentTimeMillis() - 5_000L
        )

        val upstreamCalls = AtomicInteger(0)
        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeSshEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override fun release() = Unit
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                upstreamCalls.incrementAndGet()
                val framed = ByteArrayOutputStream().apply {
                    write((freshResp.size ushr 8) and 0xFF)
                    write(freshResp.size and 0xFF)
                    write(freshResp)
                }.toByteArray()
                return object : TunnelStream {
                    override val inputStream: InputStream = ByteArrayInputStream(framed)
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() = Unit
                }
            }
            override fun getStatistics() = TunnelStatistics()
        }

        val immediate = dnsManager.resolveWireQueryThroughTunnel(
            queryBytes = queryWithTx,
            dnsConfig = dnsConfig,
            engine = fakeEngine,
            bypassCache = false
        )
        assertNotNull(immediate)
        assertEquals(0xCA.toByte(), immediate!![0])
        assertEquals(0xFE.toByte(), immediate[1])
        assertEquals("93.184.216.34", dnsManager.extractFirstARecordIp(immediate))

        // Wait briefly for SWR background refresh coroutine to update cache
        var refreshedIp: String? = null
        repeat(20) {
            delay(40L)
            val next = dnsManager.resolveWireQueryThroughTunnel(
                queryBytes = queryWithTx,
                dnsConfig = dnsConfig,
                engine = fakeEngine,
                bypassCache = false
            )
            val ip = next?.let { dnsManager.extractFirstARecordIp(it) }
            if (ip == "93.184.216.35") {
                refreshedIp = ip
                return@repeat
            }
        }
        assertEquals(1, upstreamCalls.get())
        assertEquals("93.184.216.35", refreshedIp)
        dnsManager.close()
    }

    @Test
    fun `dynamic bounded packet queue resizes capacity live within bounds`() {
        val queue = DynamicBoundedPacketQueue(initialCapacity = 64)
        assertEquals(64, queue.capacity())
        repeat(40) { idx -> queue.put(byteArrayOf(idx.toByte())) }
        assertEquals(40, queue.size())

        queue.setCapacity(192)
        assertEquals(192, queue.capacity())

        queue.setCapacity(10) // clamps to min 32
        assertEquals(32, queue.capacity())

        val first = queue.take()
        assertEquals(0.toByte(), first[0])
        assertEquals(39, queue.size())
    }

    @Test
    fun `dns manager respects smartDnsCacheEnabled false by always hitting upstream`() = runBlocking {
        val dnsManager = DnsManager(initialSmartCacheEnabled = false)
        assertFalse(dnsManager.isSmartCacheEnabled())

        val query = dnsManager.buildSampleDnsQuery("example.com")
        val freshResp = buildValidDnsAResponse(query, "203.0.113.9", ttlSec = 300)
        val dnsConfig = DnsManager.ResolvedDnsConfig(
            dnsMode = DnsMode.PLAIN_DNS,
            primaryDns = "1.1.1.1",
            secondaryDns = "1.0.0.1",
            dohUrl = "https://cloudflare-dns.com/dns-query"
        )
        val scopeKey = "${dnsConfig.dnsMode.name}:${dnsConfig.primaryDns}:${dnsConfig.secondaryDns}:${dnsConfig.dohUrl}"
        dnsManager.seedCacheEntryForTesting(
            queryBytes = query,
            responseBytes = buildValidDnsAResponse(query, "198.51.100.1", ttlSec = 300),
            scopeKey = scopeKey,
            expiresAtMs = System.currentTimeMillis() + 120_000L
        )

        val upstreamCalls = AtomicInteger(0)
        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeSshEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override fun release() = Unit
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                upstreamCalls.incrementAndGet()
                val framed = ByteArrayOutputStream().apply {
                    write((freshResp.size ushr 8) and 0xFF)
                    write(freshResp.size and 0xFF)
                    write(freshResp)
                }.toByteArray()
                return object : TunnelStream {
                    override val inputStream: InputStream = ByteArrayInputStream(framed)
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() = Unit
                }
            }
            override fun getStatistics() = TunnelStatistics()
        }

        val r1 = dnsManager.resolveWireQueryThroughTunnel(query, dnsConfig, fakeEngine, bypassCache = false)
        val r2 = dnsManager.resolveWireQueryThroughTunnel(query, dnsConfig, fakeEngine, bypassCache = false)
        assertEquals("203.0.113.9", dnsManager.extractFirstARecordIp(r1!!))
        assertEquals("203.0.113.9", dnsManager.extractFirstARecordIp(r2!!))
        assertEquals(2, upstreamCalls.get())

        dnsManager.updateTuning(EngineTuningConfig(smartDnsCacheEnabled = true))
        assertTrue(dnsManager.isSmartCacheEnabled())
        dnsManager.close()
    }

    @Test
    fun `background luminance computation accurately distinguishes dark and bright wallpapers with dimmer`() {
        val darkBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(12, 16, 28))
        }
        val brightBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(245, 248, 252))
        }

        val darkLum = computeBitmapAverageLuminance(darkBmp)
        val brightLum = computeBitmapAverageLuminance(brightBmp)
        assertTrue(darkLum < 0.2f)
        assertTrue(brightLum > 0.9f)

        val brightNoDim = computeEffectiveBackgroundLuminance(
            hasCustomBg = true,
            rawBgLuminance = brightLum,
            dimmerAlpha = 0f,
            useLightTheme = false
        )
        val brightHeavyDim = computeEffectiveBackgroundLuminance(
            hasCustomBg = true,
            rawBgLuminance = brightLum,
            dimmerAlpha = 0.70f,
            useLightTheme = false
        )
        assertTrue(brightNoDim >= 0.5f)
        assertTrue(brightHeavyDim < 0.5f)

        darkBmp.recycle()
        brightBmp.recycle()
    }

    @Test
    fun `adaptive network tuner optimizes parameters across wifi, weak cellular, low ram, and manual mode`() {
        val healthyHw = HardwareProfile(
            cpuCores = 8,
            availableRamMb = 3072L,
            totalRamMb = 8192L,
            isLowMemory = false,
            ramLabel = "RAM OK"
        )
        val lowRamHw = HardwareProfile(
            cpuCores = 4,
            availableRamMb = 380L,
            totalRamMb = 2048L,
            isLowMemory = true,
            ramLabel = "RAM Limitada (380 MB)"
        )
        val strongWifi = SignalSnapshot(
            transportLabel = "Wi-Fi",
            isWifi = true,
            isCellular = false,
            signalBars = 4,
            tier = SignalQualityTier.STRONG,
            recentLatencyMs = 28L,
            recentJitterMs = 6L
        )
        val weakCellular = SignalSnapshot(
            transportLabel = "4G",
            isWifi = false,
            isCellular = true,
            signalBars = 1,
            tier = SignalQualityTier.WEAK,
            recentLatencyMs = 410L,
            recentJitterMs = 95L
        )

        val baseSettings = AppSettings(adaptiveAutoTuningEnabled = true)

        // 1. Strong Wi-Fi + MAX_SPEED + healthy RAM
        val speedWifi = AdaptiveNetworkTuner.computeAdaptiveTuning(
            preset = NetworkPreset.MAX_SPEED,
            baseSettings = baseSettings,
            hardware = healthyHw,
            signal = strongWifi
        )
        assertEquals(512, speedWifi.effectiveConfig.sshWindowKb)
        assertEquals(32, speedWifi.effectiveConfig.transferBufferKb)
        assertEquals(192, speedWifi.effectiveConfig.tunQueueCapacity)
        assertEquals(20, speedWifi.effectiveConfig.sshKeepAliveSeconds)
        assertTrue(speedWifi.summaryText.startsWith("Activo •"))

        // 2. Weak Cellular + high jitter shrinks buffers/window/keepalive to avoid bufferbloat
        val weakMobile = AdaptiveNetworkTuner.computeAdaptiveTuning(
            preset = NetworkPreset.MAX_SPEED,
            baseSettings = baseSettings,
            hardware = healthyHw,
            signal = weakCellular
        )
        assertEquals(128, weakMobile.effectiveConfig.sshWindowKb)
        assertEquals(8, weakMobile.effectiveConfig.transferBufferKb)
        assertEquals(8, weakMobile.effectiveConfig.sshKeepAliveSeconds)
        assertEquals(48, weakMobile.effectiveConfig.tunQueueCapacity)

        // 3. Low RAM + Strong Wi-Fi caps buffer, queue, channels, and window safely
        val lowRamWifi = AdaptiveNetworkTuner.computeAdaptiveTuning(
            preset = NetworkPreset.MAX_SPEED,
            baseSettings = baseSettings,
            hardware = lowRamHw,
            signal = strongWifi
        )
        assertTrue(lowRamWifi.effectiveConfig.transferBufferKb <= 16)
        assertTrue(lowRamWifi.effectiveConfig.tunQueueCapacity <= 64)
        assertTrue(lowRamWifi.effectiveConfig.maxConcurrentSshChannels <= 16)
        assertTrue(lowRamWifi.effectiveConfig.sshWindowKb <= 256)

        // 4. Manual mode returns exact AppSettings values untouched
        val manualSettings = AppSettings(
            adaptiveAutoTuningEnabled = false,
            networkPreset = NetworkPreset.CUSTOM,
            transferBufferKb = 64,
            sshWindowKb = 1024,
            sshKeepAliveSeconds = 42,
            maxConcurrentSshChannels = 40,
            tunQueueCapacity = 220,
            smartDnsCacheEnabled = false
        )
        val manualRes = AdaptiveNetworkTuner.computeAdaptiveTuning(
            preset = NetworkPreset.CUSTOM,
            baseSettings = manualSettings,
            hardware = lowRamHw,
            signal = weakCellular
        )
        assertEquals(64, manualRes.effectiveConfig.transferBufferKb)
        assertEquals(1024, manualRes.effectiveConfig.sshWindowKb)
        assertEquals(42, manualRes.effectiveConfig.sshKeepAliveSeconds)
        assertEquals(40, manualRes.effectiveConfig.maxConcurrentSshChannels)
        assertEquals(220, manualRes.effectiveConfig.tunQueueCapacity)
        assertFalse(manualRes.effectiveConfig.smartDnsCacheEnabled)
        assertTrue(manualRes.summaryText.startsWith("Manual •"))
    }

    private fun buildValidDnsAResponse(query: ByteArray, ip: String, ttlSec: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(query[0].toInt() and 0xFF)
        out.write(query[1].toInt() and 0xFF)
        out.write(0x81)
        out.write(0x80) // Standard query response, NOERROR
        out.write(0x00)
        out.write(0x01) // QDCOUNT = 1
        out.write(0x00)
        out.write(0x01) // ANCOUNT = 1
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        // Question section copy
        out.write(query, 12, query.size - 12)
        // Answer section: compression pointer 0xC00C
        out.write(0xC0); out.write(0x0C)
        out.write(0x00); out.write(0x01) // TYPE A
        out.write(0x00); out.write(0x01) // CLASS IN
        out.write((ttlSec ushr 24) and 0xFF)
        out.write((ttlSec ushr 16) and 0xFF)
        out.write((ttlSec ushr 8) and 0xFF)
        out.write(ttlSec and 0xFF)
        out.write(0x00); out.write(0x04) // RDLENGTH = 4
        ip.split('.').forEach { out.write(it.toInt() and 0xFF) }
        return out.toByteArray()
    }

    @Test
    fun `catalog crypto engine round-trips servers and secrets using non-ascii unicode encoding`() {
        val profile = TunnelProfile(
            id = "srv-mx-1",
            name = "México Ultra SSH",
            protocol = TunnelProtocol.SSH_JUMP,
            host = "mx.example.net",
            port = 443,
            username = "aio_user",
            authMethod = SshAuthMethod.PRIVATE_KEY,
            passwordSecretId = "local-alias-1",
            privateKeySecretId = "local-alias-2",
            jumpHostEnabled = true,
            jumpHost = "jump.example.net",
            jumpPort = 2222,
            jumpUsername = "jumper",
            rawHttpPayload = "GET /ws HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf][crlf][split]",
            category = "México"
        )
        val secrets = ProfileSecrets(
            password = "pw-main-123",
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nTEST\n-----END PRIVATE KEY-----",
            keyPassphrase = "pass-phrase",
            jumpPassword = "jump-pw",
            jumpPrivateKeyPem = "-----BEGIN KEY-----\nJUMP\n-----END KEY-----"
        )

        val enc1 = CatalogCryptoEngine.encryptServers(listOf(profile to secrets))
        val enc2 = CatalogCryptoEngine.encryptServers(listOf(profile to secrets))
        assertTrue(enc1.isNotEmpty())
        assertNotEquals(enc1, enc2) // Random 16-byte IV per encryption
        assertTrue(enc1.all { it.code > 0x7F && !it.isWhitespace() })
        assertFalse(enc1.contains("México"))
        assertFalse(enc1.contains("pw-main-123"))

        val doc = CatalogCryptoEngine.buildCatalogDocument(
            catalogVersion = 7,
            updatedAtIsoUtc = "2026-11-28T20:00:00Z",
            announcement = "Nodos nuevos disponibles",
            appUpdate = CatalogAppUpdate(
                latestVersionCode = 99,
                latestVersionName = "3.0.0",
                apkUrl = "https://github.com/paraquewey/AIO/releases/download/v3.0/app.apk",
                mandatory = true
            ),
            servers = listOf(profile to secrets)
        )
        val rawJson = CatalogCryptoEngine.encodeDocumentToJson(doc)
        val decodedDoc = CatalogCryptoEngine.decodeDocumentFromJson(rawJson).getOrThrow()
        assertEquals(7, decodedDoc.catalogVersion)
        assertEquals("Nodos nuevos disponibles", decodedDoc.announcement)
        assertTrue(decodedDoc.appUpdate.mandatory)

        val decrypted = CatalogCryptoEngine.decryptServers(decodedDoc.encryptedPayload).getOrThrow()
        assertEquals(1, decrypted.size)
        val entry = decrypted.first()
        assertEquals("srv-mx-1", entry.profile.id)
        assertEquals("México Ultra SSH", entry.profile.name)
        assertEquals("", entry.profile.rawHttpPayload)
        assertEquals(profile.rawHttpPayload, entry.secrets.rawHttpPayload)
        assertEquals(null, entry.profile.passwordSecretId)
        assertEquals("pw-main-123", entry.secrets.password)
        assertEquals(secrets.privateKeyPem, entry.secrets.privateKeyPem)
        assertEquals("pass-phrase", entry.secrets.keyPassphrase)
        assertEquals("jump-pw", entry.secrets.jumpPassword)
        assertEquals(secrets.jumpPrivateKeyPem, entry.secrets.jumpPrivateKeyPem)

        // Tampered ciphertext / invalid symbol fails cleanly
        val tampered = "A" + enc1.drop(1)
        assertTrue(CatalogCryptoEngine.decryptServers(tampered).isFailure)

        // Verify initial repo template catalog/servers_catalog.json decrypts cleanly
        val templateFile = listOf(
            java.io.File("catalog/servers_catalog.json"),
            java.io.File("../catalog/servers_catalog.json")
        ).firstOrNull { it.exists() }
        assertNotNull("catalog/servers_catalog.json debe existir en la raíz", templateFile)
        val templateDoc = CatalogCryptoEngine.decodeDocumentFromJson(templateFile!!.readText()).getOrThrow()
        assertTrue(templateDoc.catalogVersion >= 1)
        val templateServers = CatalogCryptoEngine.decryptServers(templateDoc.encryptedPayload).getOrThrow()
        assertNotNull(templateServers)
    }

    @Test
    fun `github catalog publisher fetches existing sha, increments version, and uploads encrypted catalog`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val testKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val crypto = KeystoreCryptoManager(context, object : SecretKeyProvider {
            override fun getOrCreateSecretKey() = testKey
        })
        val store = CloudAdminConfigStore(context, crypto)
        store.save(
            CloudAdminConfig(
                githubPat = "ghp_mock_secret_token",
                repository = "paraquewey/AIO",
                branch = "main",
                catalogPath = "catalog/servers_catalog.json",
                lastPublishedVersion = 1
            )
        )

        val existingDocJson = CatalogCryptoEngine.encodeDocumentToJson(
            CatalogCryptoEngine.buildCatalogDocument(
                catalogVersion = 3,
                updatedAtIsoUtc = "2026-11-28T10:00:00Z",
                announcement = "Old",
                appUpdate = CatalogAppUpdate(),
                servers = emptyList()
            )
        )
        val existingBase64 = Base64.encodeToString(existingDocJson.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        val capturedPutBody = AtomicReference<String?>()
        val capturedAuth = AtomicReference<String?>()

        val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            repeat(2) {
                val client = runCatching { serverSocket.accept() }.getOrNull() ?: return@repeat
                client.use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val req = readHttpRequest(input)
                    val out = sock.getOutputStream()
                    if (req.method == "GET") {
                        val body = """{"sha":"sha_remote_v3","content":"$existingBase64","encoding":"base64"}"""
                        writeHttpResponse(out, 200, "OK", body, mapOf("Content-Type" to "application/json"))
                    } else if (req.method == "PUT") {
                        capturedAuth.set(req.headers["authorization"])
                        capturedPutBody.set(req.body)
                        val body = """{"commit":{"sha":"commit_v4_ok"}}"""
                        writeHttpResponse(out, 200, "OK", body, mapOf("Content-Type" to "application/json"))
                    }
                }
            }
        }

        try {
            val publisher = GitHubCatalogPublisher(
                configStore = store,
                apiBaseUrl = "http://127.0.0.1:${serverSocket.localPort}"
            )
            val srv = TunnelProfile(
                id = "node-us-1",
                name = "US Edge",
                protocol = TunnelProtocol.SSH,
                host = "us.example.com",
                port = 443,
                username = "aio"
            )
            val sec = ProfileSecrets(password = "top-secret-99")
            val result = publisher.publishCatalog(
                servers = listOf(srv to sec),
                request = PublishCatalogRequest(
                    announcement = "Catálogo v4 en línea",
                    appUpdate = CatalogAppUpdate(
                        latestVersionCode = 12,
                        latestVersionName = "2.5.0",
                        apkUrl = "https://github.com/paraquewey/AIO/releases/download/v2.5/app.apk",
                        mandatory = false
                    )
                )
            ).getOrThrow()

            assertEquals(4, result.catalogVersion)
            assertEquals(1, result.serverCount)
            assertEquals("commit_v4_ok", result.commitSha)
            assertEquals("Bearer ghp_mock_secret_token", capturedAuth.get())

            val uploadedJson = capturedPutBody.get()!!
            assertTrue(uploadedJson.contains("\"sha\":\"sha_remote_v3\""))
            val decodedDoc = CatalogCryptoEngine.decodeDocumentFromJson(result.documentJson).getOrThrow()
            val decrypted = CatalogCryptoEngine.decryptServers(decodedDoc.encryptedPayload).getOrThrow()
            assertEquals("US Edge", decrypted.single().profile.name)
            assertEquals("top-secret-99", decrypted.single().secrets.password)
        } finally {
            runCatching { serverSocket.close() }
            serverThread.join(1_000L)
        }
    }

    @Test
    fun `catalog sync repository handles 200 ETag, RAM decryption, update prompt, and 304 Not Modified`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val testKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val crypto = KeystoreCryptoManager(context, object : SecretKeyProvider {
            override fun getOrCreateSecretKey() = testKey
        })
        val profileRepo = ProfileRepository(db.tunnelProfileDao(), crypto)
        val settingsRepo = SettingsRepository(SettingsDataStore(context))
        settingsRepo.update { it.copy(catalogEtag = null, lastCatalogSyncMillis = 0L) }

        val remoteSrv = TunnelProfile(
            id = "cloud-br-1",
            name = "Brasil Pro",
            protocol = TunnelProtocol.SSH,
            host = "br.example.com",
            port = 22,
            username = "bruser"
        )
        val remoteDoc = CatalogCryptoEngine.buildCatalogDocument(
            catalogVersion = 5,
            updatedAtIsoUtc = "2026-11-28T20:15:00Z",
            announcement = "Mantenimiento completado",
            appUpdate = CatalogAppUpdate(
                latestVersionCode = BuildConfig.VERSION_CODE + 5,
                latestVersionName = "9.9.0",
                apkUrl = "https://github.com/paraquewey/AIO/releases/download/v9.9/aio.apk",
                mandatory = true
            ),
            servers = listOf(remoteSrv to ProfileSecrets(password = "br-pass-55"))
        )
        val remoteDocJson = CatalogCryptoEngine.encodeDocumentToJson(remoteDoc)
        val seenIfNoneMatch = AtomicReference<String?>()

        val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            repeat(2) { idx ->
                val client = runCatching { serverSocket.accept() }.getOrNull() ?: return@repeat
                client.use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val req = readHttpRequest(input)
                    val out = sock.getOutputStream()
                    if (idx == 0) {
                        writeHttpResponse(
                            out = out,
                            code = 200,
                            status = "OK",
                            body = remoteDocJson,
                            extraHeaders = mapOf(
                                "Content-Type" to "application/json",
                                "ETag" to "\"etag-v5\""
                            )
                        )
                    } else {
                        seenIfNoneMatch.set(req.headers["if-none-match"])
                        writeHttpResponse(out = out, code = 304, status = "Not Modified", body = "")
                    }
                }
            }
        }

        try {
            val syncRepo = CatalogSyncRepository(
                context = context,
                profileRepository = profileRepo,
                settingsRepository = settingsRepo
            )
            val url = "http://127.0.0.1:${serverSocket.localPort}/catalog/servers_catalog.json"

            // 1. Initial 200 OK sync
            val first = syncRepo.syncCatalog(forceNetworkCheck = true, overrideUrl = url).getOrThrow()
            assertTrue(first is CatalogSyncOutcome.Updated)
            val updated = first as CatalogSyncOutcome.Updated
            assertEquals(5, updated.catalogVersion)
            assertEquals(1, updated.importedCount)
            assertEquals("Mantenimiento completado", updated.announcement)
            assertNotNull(updated.pendingAppUpdate)
            assertEquals(BuildConfig.VERSION_CODE + 5, updated.pendingAppUpdate!!.latestVersionCode)
            assertEquals("Brasil Pro", profileRepo.getProfile("cloud-br-1")?.name)
            assertEquals("br-pass-55", profileRepo.loadSessionMaterialForVpn("cloud-br-1").getOrThrow().second.password)
            assertEquals("\"etag-v5\"", settingsRepo.settings.first().catalogEtag)

            // 2. Subsequent check sends If-None-Match and receives 304 Not Modified
            val second = syncRepo.syncCatalog(forceNetworkCheck = true, overrideUrl = url).getOrThrow()
            assertTrue(second is CatalogSyncOutcome.NotModified)
            val notMod = second as CatalogSyncOutcome.NotModified
            assertFalse(notMod.cooldownSkipped)
            assertEquals(5, notMod.catalogVersion)
            assertEquals("\"etag-v5\"", seenIfNoneMatch.get())
        } finally {
            runCatching { serverSocket.close() }
            serverThread.join(1_000L)
            db.close()
        }
    }

    @Test
    fun `immutable server numbering never reuses deleted numbers and preserves audit metadata on edit`() = runBlocking {
        org.junit.Assume.assumeTrue(com.example.core.config.AppBuildMode.isAdminMode)
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val testKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val crypto = KeystoreCryptoManager(context, object : SecretKeyProvider {
            override fun getOrCreateSecretKey() = testKey
        })
        val settingsRepo = SettingsRepository(SettingsDataStore(context))
        settingsRepo.update { it.copy(lastAssignedServerNumber = 0) }
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto, settingsRepo)

        val ids = mutableListOf<String>()
        val baseTime = 1_700_000_000_000L
        for (i in 1..5) {
            val p = TunnelProfile(
                id = "srv-$i",
                name = "Nodo $i",
                protocol = TunnelProtocol.SSH,
                host = "n$i.example.com",
                port = 22,
                createdAtMillis = baseTime + i * 1_000L,
                updatedAtMillis = baseTime + i * 1_000L
            )
            ids += p.id
            repo.saveUserProfileResult(p, ProfileSecrets(password = "pw-$i")).getOrThrow()
        }

        val initialNumbers = repo.getAllProfiles().associate { it.id to it.serverNumber }
        assertEquals(mapOf("srv-1" to 1, "srv-2" to 2, "srv-3" to 3, "srv-4" to 4, "srv-5" to 5), initialNumbers)
        assertEquals(5, settingsRepo.settings.first().lastAssignedServerNumber)

        // Delete #2 and #4 -> remaining keep #1, #3, #5 untouched
        repo.deleteUserProfile("srv-2").getOrThrow()
        repo.deleteUserProfile("srv-4").getOrThrow()
        val afterDelete = repo.getAllProfiles().associate { it.id to it.serverNumber }
        assertEquals(mapOf("srv-1" to 1, "srv-3" to 3, "srv-5" to 5), afterDelete)
        assertEquals(5, settingsRepo.settings.first().lastAssignedServerNumber)

        // New profile must receive #6, never reusing #2 or #4
        val srv6 = TunnelProfile(
            id = "srv-6",
            name = "Nodo 6",
            protocol = TunnelProtocol.SSH,
            host = "n6.example.com",
            port = 22,
            createdAtMillis = baseTime + 10_000L,
            updatedAtMillis = baseTime + 10_000L
        )
        repo.saveUserProfileResult(srv6, ProfileSecrets(password = "pw-6")).getOrThrow()
        assertEquals(6, repo.getProfile("srv-6")?.serverNumber)
        assertEquals(6, settingsRepo.settings.first().lastAssignedServerNumber)

        // Editing srv-3 preserves #3 and original createdAtMillis while updating editCount
        val existing3 = repo.getProfile("srv-3")!!
        repo.saveUserProfileResult(
            existing3.copy(
                name = "Nodo 3 Editado",
                updatedAtMillis = baseTime + 99_000L,
                editCount = existing3.editCount + 1
            ),
            null
        ).getOrThrow()
        val edited3 = repo.getProfile("srv-3")!!
        assertEquals(3, edited3.serverNumber)
        assertEquals(existing3.createdAtMillis, edited3.createdAtMillis)
        assertEquals(baseTime + 99_000L, edited3.updatedAtMillis)
        assertEquals(1, edited3.editCount)

        db.close()
    }

    @Test
    fun `catalog crypto engine preserves serverNumber, audit timestamps, editCount, and expiration health`() {
        val now = 1_800_000_000_000L
        val workingProfile = TunnelProfile(
            id = "srv-18",
            serverNumber = 18,
            name = "Gaming 18",
            protocol = TunnelProtocol.SSH,
            host = "gaming.example.com",
            port = 443,
            category = "Gaming",
            createdAtMillis = now - 3600_000L,
            updatedAtMillis = now - 600_000L,
            editCount = 4,
            expiresAtMillis = now + 7 * 86_400_000L,
            healthStatus = ServerHealthStatus.WORKING,
            lastLatencyMs = 84L
        )
        val expiredProfile = TunnelProfile(
            id = "srv-19",
            serverNumber = 19,
            name = "Expired 19",
            protocol = TunnelProtocol.SSH,
            host = "expired.example.com",
            port = 443,
            expiresAtMillis = now - 10_000L,
            healthStatus = ServerHealthStatus.WORKING,
            lastLatencyMs = 55L
        )

        assertEquals(ServerHealthStatus.FAILED, expiredProfile.effectiveHealthStatus(now))
        assertEquals("Vencido", expiredProfile.effectiveHealthReason(now))
        assertEquals("#18", workingProfile.formattedServerNumber())

        val encrypted = CatalogCryptoEngine.encryptServers(
            listOf(workingProfile to ProfileSecrets(password = "secret-18"))
        )
        val decrypted = CatalogCryptoEngine.decryptServers(encrypted).getOrThrow()
        assertEquals(1, decrypted.size)
        val restored = decrypted.first().profile
        assertEquals(18, restored.serverNumber)
        assertEquals(now - 3600_000L, restored.createdAtMillis)
        assertEquals(now - 600_000L, restored.updatedAtMillis)
        assertEquals(4, restored.editCount)
        assertEquals(now + 7 * 86_400_000L, restored.expiresAtMillis)
        assertEquals(ServerHealthStatus.WORKING, restored.healthStatus)
        assertEquals(84L, restored.lastLatencyMs)
    }

    private data class StubHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun readHttpRequest(input: BufferedInputStream): StubHttpRequest {
        val headerBuf = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        val headerText = String(headerBuf.toByteArray(), StandardCharsets.UTF_8)
        val lines = headerText.split("\r\n").filter { it.isNotBlank() }
        val requestLine = lines.firstOrNull().orEmpty().split(' ')
        val method = requestLine.getOrNull(0).orEmpty()
        val path = requestLine.getOrNull(1).orEmpty()
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        return StubHttpRequest(
            method = method,
            path = path,
            headers = headers,
            body = String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8)
        )
    }

    private fun writeHttpResponse(
        out: OutputStream,
        code: Int,
        status: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $status\r\n")
        sb.append("Content-Length: ${bodyBytes.size}\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        if (bodyBytes.isNotEmpty()) {
            out.write(bodyBytes)
        }
        out.flush()
    }

    @Test
    fun `catalog sync and publisher route traffic through active local SOCKS5 proxy when VPN is connected`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val testKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val crypto = KeystoreCryptoManager(context, object : SecretKeyProvider {
            override fun getOrCreateSecretKey() = testKey
        })
        val profileRepo = ProfileRepository(db.tunnelProfileDao(), crypto)
        val settingsRepo = SettingsRepository(SettingsDataStore(context))
        settingsRepo.update { it.copy(catalogEtag = null, lastCatalogSyncMillis = 0L) }
        val store = CloudAdminConfigStore(context, crypto)
        store.save(
            CloudAdminConfig(
                githubPat = "ghp_socks_test_token",
                repository = "paraquewey/AIO",
                branch = "main",
                catalogPath = "catalog/servers_catalog.json",
                lastPublishedVersion = 4
            )
        )

        val remoteSrv = TunnelProfile(
            id = "socks-node-1",
            name = "SOCKS5 Edge",
            protocol = TunnelProtocol.SSH,
            host = "socks.example.net",
            port = 443,
            username = "aio"
        )
        val doc = CatalogCryptoEngine.buildCatalogDocument(
            catalogVersion = 8,
            updatedAtIsoUtc = "2026-11-29T04:00:00Z",
            announcement = "Publicado vía SOCKS5",
            appUpdate = CatalogAppUpdate(),
            servers = listOf(remoteSrv to ProfileSecrets(password = "socks-pw-8"))
        )
        val docJson = CatalogCryptoEngine.encodeDocumentToJson(doc)
        val existingBase64 = Base64.encodeToString(docJson.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)

        val targetServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val targetThread = thread(isDaemon = true) {
            while (!targetServer.isClosed) {
                val client = runCatching { targetServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val req = readHttpRequest(input)
                        val out = sock.getOutputStream()
                        when {
                            req.method == "GET" && req.path.contains("/raw/") -> {
                                writeHttpResponse(out, 200, "OK", docJson, mapOf("Content-Type" to "application/json"))
                            }
                            req.method == "GET" -> {
                                val body = """{"sha":"sha_v8","content":"$existingBase64","encoding":"base64"}"""
                                writeHttpResponse(out, 200, "OK", body, mapOf("Content-Type" to "application/json"))
                            }
                            req.method == "PUT" -> {
                                val body = """{"commit":{"sha":"commit_socks_v9"}}"""
                                writeHttpResponse(out, 200, "OK", body, mapOf("Content-Type" to "application/json"))
                            }
                        }
                    }
                }
            }
        }

        val socksTunnelCount = AtomicInteger(0)
        val socksProxy = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val socksThread = thread(isDaemon = true) {
            while (!socksProxy.isClosed) {
                val client = runCatching { socksProxy.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { cSock ->
                        val dis = java.io.DataInputStream(cSock.getInputStream())
                        val out = cSock.getOutputStream()
                        val ver = dis.readUnsignedByte()
                        val nMethods = dis.readUnsignedByte()
                        val methods = ByteArray(nMethods)
                        dis.readFully(methods)
                        if (ver != 0x05) return@use
                        out.write(byteArrayOf(0x05, 0x00))
                        out.flush()

                        val reqVer = dis.readUnsignedByte()
                        val cmd = dis.readUnsignedByte()
                        dis.readUnsignedByte() // RSV
                        val atyp = dis.readUnsignedByte()
                        if (reqVer != 0x05 || cmd != 0x01) return@use
                        val destHost = when (atyp) {
                            0x01 -> {
                                val b = ByteArray(4)
                                dis.readFully(b)
                                InetAddress.getByAddress(b).hostAddress
                            }
                            0x03 -> {
                                val l = dis.readUnsignedByte()
                                val b = ByteArray(l)
                                dis.readFully(b)
                                String(b, StandardCharsets.UTF_8)
                            }
                            else -> return@use
                        }
                        val destPort = (dis.readUnsignedByte() shl 8) or dis.readUnsignedByte()
                        socksTunnelCount.incrementAndGet()
                        val upstream = Socket(destHost, destPort)
                        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                        out.flush()

                        val tUp = thread(isDaemon = true) {
                            runCatching { cSock.getInputStream().copyTo(upstream.getOutputStream()) }
                            runCatching { upstream.shutdownOutput() }
                        }
                        runCatching { upstream.getInputStream().copyTo(out) }
                        runCatching { cSock.shutdownOutput() }
                        tUp.join(1_000L)
                        runCatching { upstream.close() }
                    }
                }
            }
        }

        try {
            val activeSocksPort = socksProxy.localPort
            val syncRepo = CatalogSyncRepository(
                context = context,
                profileRepository = profileRepo,
                settingsRepository = settingsRepo,
                socksPortProvider = { activeSocksPort }
            )
            val syncOutcome = syncRepo.syncCatalog(
                forceNetworkCheck = true,
                overrideUrl = "http://127.0.0.1:${targetServer.localPort}/raw/servers_catalog.json"
            ).getOrThrow()
            assertTrue(syncOutcome is CatalogSyncOutcome.Updated)
            assertEquals(8, (syncOutcome as CatalogSyncOutcome.Updated).catalogVersion)
            assertTrue("El Sync debe haber usado el proxy SOCKS5 local", socksTunnelCount.get() >= 1)

            val beforePubCount = socksTunnelCount.get()
            val publisher = GitHubCatalogPublisher(
                configStore = store,
                apiBaseUrl = "http://127.0.0.1:${targetServer.localPort}",
                socksPortProvider = { activeSocksPort }
            )
            val pubResult = publisher.publishCatalog(
                servers = listOf(remoteSrv to ProfileSecrets(password = "socks-pw-8")),
                request = PublishCatalogRequest(
                    announcement = "Catálogo v9 vía SOCKS5",
                    appUpdate = CatalogAppUpdate()
                )
            ).getOrThrow()
            assertEquals(9, pubResult.catalogVersion)
            assertEquals("commit_socks_v9", pubResult.commitSha)
            assertTrue("El Publisher debe haber usado el proxy SOCKS5 local", socksTunnelCount.get() > beforePubCount)
        } finally {
            runCatching { socksProxy.close() }
            runCatching { targetServer.close() }
            socksThread.join(1_000L)
            targetThread.join(1_000L)
            db.close()
        }
    }

    @Test
    fun `catalog sync in direct NO_PROXY mode retries once after 400ms on socket reset and succeeds`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val testKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val crypto = KeystoreCryptoManager(context, object : SecretKeyProvider {
            override fun getOrCreateSecretKey() = testKey
        })
        val profileRepo = ProfileRepository(db.tunnelProfileDao(), crypto)
        val settingsRepo = SettingsRepository(SettingsDataStore(context))
        settingsRepo.update { it.copy(catalogEtag = null, lastCatalogSyncMillis = 0L) }

        val remoteSrv = TunnelProfile(
            id = "retry-node-1",
            name = "Retry OK",
            protocol = TunnelProtocol.HTTP_PROXY,
            host = "http.example.net",
            port = 80
        )
        val docJson = CatalogCryptoEngine.encodeDocumentToJson(
            CatalogCryptoEngine.buildCatalogDocument(
                catalogVersion = 3,
                updatedAtIsoUtc = "2026-11-29T04:05:00Z",
                announcement = "Reintento exitoso",
                appUpdate = CatalogAppUpdate(),
                servers = listOf(remoteSrv to ProfileSecrets())
            )
        )

        val attempts = AtomicInteger(0)
        val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            repeat(2) {
                val client = runCatching { serverSocket.accept() }.getOrNull() ?: return@repeat
                val attempt = attempts.incrementAndGet()
                if (attempt == 1) {
                    // Simulate abrupt socket close / reset on first attempt
                    runCatching { client.setSoLinger(true, 0) }
                    runCatching { client.close() }
                } else {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        readHttpRequest(input)
                        writeHttpResponse(sock.getOutputStream(), 200, "OK", docJson)
                    }
                }
            }
        }

        try {
            val syncRepo = CatalogSyncRepository(
                context = context,
                profileRepository = profileRepo,
                settingsRepository = settingsRepo,
                socksPortProvider = { null }
            )
            val outcome = syncRepo.syncCatalog(
                forceNetworkCheck = true,
                overrideUrl = "http://127.0.0.1:${serverSocket.localPort}/catalog.json"
            ).getOrThrow()
            assertEquals(2, attempts.get())
            assertTrue(outcome is CatalogSyncOutcome.Updated)
            assertEquals(3, (outcome as CatalogSyncOutcome.Updated).catalogVersion)
        } finally {
            runCatching { serverSocket.close() }
            serverThread.join(1_000L)
            db.close()
        }
    }

    @Test
    fun `dynamic bounded packet queue prioritizes urgent control packets ahead of bulk payload`() {
        val queue = DynamicBoundedPacketQueue(initialCapacity = 32)
        val bulk1 = byteArrayOf(1, 2, 3)
        val bulk2 = byteArrayOf(4, 5, 6)
        val synAckControl = byteArrayOf(99, 100)

        queue.put(bulk1)
        queue.put(bulk2)
        queue.putUrgent(synAckControl)

        assertTrue(queue.take().contentEquals(synAckControl))
        assertTrue(queue.take().contentEquals(bulk1))
        assertTrue(queue.take().contentEquals(bulk2))
    }

    @Test
    fun `persistent tcp dns pipelines out-of-order responses and treats clean idle eof without tripping circuit breaker`() = runBlocking {
        val dnsManager = DnsManager(initialSmartCacheEnabled = false)
        val q1 = dnsManager.buildSampleDnsQuery("alpha.example.com").apply {
            this[0] = 0x11.toByte(); this[1] = 0x11.toByte()
        }
        val q2 = dnsManager.buildSampleDnsQuery("beta.example.com").apply {
            this[0] = 0x22.toByte(); this[1] = 0x22.toByte()
        }
        val q3 = dnsManager.buildSampleDnsQuery("gamma.example.com").apply {
            this[0] = 0x33.toByte(); this[1] = 0x33.toByte()
        }

        val openCount = AtomicInteger(0)
        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "PipelinedDnsFakeEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override fun release() = Unit
            override fun getStatistics() = TunnelStatistics()

            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                val idx = openCount.incrementAndGet()
                val clientToServerIn = PipedInputStream(4096)
                val clientOut = PipedOutputStream(clientToServerIn)
                val serverToClientIn = PipedInputStream(4096)
                val serverOut = PipedOutputStream(serverToClientIn)

                thread(isDaemon = true) {
                    runCatching {
                        val dis = java.io.DataInputStream(clientToServerIn)
                        if (idx == 1) {
                            // Read 2 pipelined queries over 1 persistent stream
                            val len1 = dis.readUnsignedShort()
                            val body1 = ByteArray(len1).also { dis.readFully(it) }
                            val len2 = dis.readUnsignedShort()
                            val body2 = ByteArray(len2).also { dis.readFully(it) }

                            // Respond OUT OF ORDER (second-arriving query first, then first-arriving query),
                            // mapping IP deterministically by transaction ID (0x11 -> 10.0.0.1, 0x22 -> 10.0.0.2).
                            val ipForBody2 = if ((body2[0].toInt() and 0xFF) == 0x11) "10.0.0.1" else "10.0.0.2"
                            val ipForBody1 = if ((body1[0].toInt() and 0xFF) == 0x11) "10.0.0.1" else "10.0.0.2"
                            val resp2 = buildValidDnsAResponse(body2, ipForBody2, ttlSec = 120)
                            val resp1 = buildValidDnsAResponse(body1, ipForBody1, ttlSec = 120)
                            serverOut.write((resp2.size ushr 8) and 0xFF)
                            serverOut.write(resp2.size and 0xFF)
                            serverOut.write(resp2)
                            serverOut.flush()

                            serverOut.write((resp1.size ushr 8) and 0xFF)
                            serverOut.write(resp1.size and 0xFF)
                            serverOut.write(resp1)
                            serverOut.flush()

                            // Clean idle server close after all pending responses were sent
                            delayThreadSafe(40L)
                            serverOut.close()
                        } else {
                            val len3 = dis.readUnsignedShort()
                            val body3 = ByteArray(len3).also { dis.readFully(it) }
                            val resp3 = buildValidDnsAResponse(body3, "10.0.0.3", ttlSec = 120)
                            serverOut.write((resp3.size ushr 8) and 0xFF)
                            serverOut.write(resp3.size and 0xFF)
                            serverOut.write(resp3)
                            serverOut.flush()
                            serverOut.close()
                        }
                    }
                }

                return object : TunnelStream {
                    override val inputStream: InputStream = serverToClientIn
                    override val outputStream: OutputStream = clientOut
                    override fun close() {
                        runCatching { clientOut.close() }
                        runCatching { serverToClientIn.close() }
                    }
                }
            }
        }

        val d1 = async { dnsManager.resolveViaTunnelTcp(q1, "1.1.1.1", fakeEngine, timeoutMs = 2_000L) }
        val d2 = async { dnsManager.resolveViaTunnelTcp(q2, "1.1.1.1", fakeEngine, timeoutMs = 2_000L) }
        val r1 = d1.await()
        val r2 = d2.await()

        assertNotNull(r1)
        assertNotNull(r2)
        assertEquals("10.0.0.1", dnsManager.extractFirstARecordIp(r1!!))
        assertEquals("10.0.0.2", dnsManager.extractFirstARecordIp(r2!!))
        assertEquals(0x11, r1[0].toInt() and 0xFF)
        assertEquals(0x22, r2[0].toInt() and 0xFF)
        // Both queries reused a single persistent stream!
        assertEquals(1, openCount.get())

        // Wait for clean EOF after server closes idle stream -> circuit breaker must NOT trip
        delay(100L)
        assertFalse(dnsManager.isPrimaryCircuitOpen("1.1.1.1"))

        val r3 = dnsManager.resolveViaTunnelTcp(q3, "1.1.1.1", fakeEngine, timeoutMs = 2_000L)
        assertNotNull(r3)
        assertEquals("10.0.0.3", dnsManager.extractFirstARecordIp(r3!!))
        assertEquals(2, openCount.get())
        dnsManager.close()
    }

    @Test
    fun `dns circuit breaker opens after 3 failures and routes via fallback without mutating config`() = runBlocking {
        val dnsManager = DnsManager(initialSmartCacheEnabled = false)
        val primaryAttempts = AtomicInteger(0)
        val secondaryAttempts = AtomicInteger(0)
        val query = dnsManager.buildSampleDnsQuery("cb.example.com")
        val fallbackReply = buildValidDnsAResponse(query, "198.51.100.42", ttlSec = 120)

        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "CircuitBreakerFakeEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override fun release() = Unit
            override fun getStatistics() = TunnelStatistics()

            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                if (targetHost == "94.140.14.15") {
                    primaryAttempts.incrementAndGet()
                    throw IOException("Primary DNS rejected")
                }
                secondaryAttempts.incrementAndGet()
                val framed = ByteArrayOutputStream().apply {
                    write((fallbackReply.size ushr 8) and 0xFF)
                    write(fallbackReply.size and 0xFF)
                    write(fallbackReply)
                }.toByteArray()
                return object : TunnelStream {
                    override val inputStream: InputStream = ByteArrayInputStream(framed)
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() = Unit
                }
            }
        }

        // 3 primary failures trip the circuit breaker
        repeat(3) {
            val res = dnsManager.resolveViaTunnelTcpWithFallback(
                queryBytes = query,
                primaryDns = "94.140.14.15",
                secondaryDns = "94.140.15.15",
                engine = fakeEngine,
                bypassCache = true
            )
            assertTrue(res.usedFallback)
            assertEquals("198.51.100.42", dnsManager.extractFirstARecordIp(res.responseBytes!!))
        }
        assertEquals(3, primaryAttempts.get())
        assertTrue(dnsManager.isPrimaryCircuitOpen("94.140.14.15"))

        // 4th call must skip primary completely and route directly to fallback
        val fourth = dnsManager.resolveViaTunnelTcpWithFallback(
            queryBytes = query,
            primaryDns = "94.140.14.15",
            secondaryDns = "94.140.15.15",
            engine = fakeEngine,
            bypassCache = true
        )
        assertEquals(3, primaryAttempts.get())
        assertEquals(4, secondaryAttempts.get())
        assertTrue(fourth.usedFallback)
        dnsManager.close()
    }

    @Test
    fun `dynamic channel limiter suspendible queue handles cancellation and bounded saturation safely`() = runBlocking {
        val limiter = DynamicChannelLimiter(initialLimit = 8)
        repeat(8) { limiter.acquireSuspend(500L) }
        assertEquals(8, limiter.getActiveCount())

        // Cancelled waiter does not leak permits or queue slots
        val waitingJob = launch {
            limiter.acquireSuspend(5_000L)
        }
        delay(30L)
        assertEquals(1, limiter.getPendingQueueCount())
        waitingJob.cancel()
        waitingJob.join()
        assertEquals(0, limiter.getPendingQueueCount())
        assertEquals(8, limiter.getActiveCount())

        // Releasing 1 permit allows a queued waiter to succeed cleanly
        val waiterResult = async {
            limiter.acquireSuspend(1_000L)
        }
        delay(20L)
        assertEquals(1, limiter.getPendingQueueCount())
        limiter.release()
        val waited = waiterResult.await()
        assertTrue(waited >= 0L)
        assertEquals(8, limiter.getActiveCount())

        repeat(8) { limiter.release() }
        assertEquals(0, limiter.getActiveCount())
    }

    @Test
    fun `wifi share proxy server start is idempotent and handles bind failure cleanly`() {
        val server = WifiShareProxyServer(
            listenPort = 0,
            openTunnel = { _, _ -> throw IOException("unused") }
        )
        assertEquals(WifiShareProxyServer.ProxyState.STOPPED, server.currentState())

        val port1 = server.start()
        assertTrue(port1 > 0)
        assertEquals(WifiShareProxyServer.ProxyState.RUNNING, server.currentState())

        // Second start() while already running returns existing bound port without rebinding
        val port2 = server.start()
        assertEquals(port1, port2)
        assertEquals(WifiShareProxyServer.ProxyState.RUNNING, server.currentState())

        server.close()
        assertEquals(WifiShareProxyServer.ProxyState.STOPPED, server.currentState())

        // Bind failure on occupied port transitions to FAILED and resets to STOPPED on close()
        val occupier = ServerSocket(0, 1, InetAddress.getByName("0.0.0.0"))
        try {
            val failingServer = WifiShareProxyServer(
                listenPort = occupier.localPort,
                openTunnel = { _, _ -> throw IOException("unused") }
            )
            var threw = false
            try {
                failingServer.start()
            } catch (_: IOException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(WifiShareProxyServer.ProxyState.FAILED, failingServer.currentState())
            failingServer.close()
            assertEquals(WifiShareProxyServer.ProxyState.STOPPED, failingServer.currentState())
        } finally {
            runCatching { occupier.close() }
        }
    }

    @Test
    fun `adaptive network tuner separates dns metrics from data metrics and moderates on channel pressure`() {
        val tuner = AdaptiveNetworkTuner(RuntimeEnvironment.getApplication())
        val baseSettings = AppSettings(
            adaptiveAutoTuningEnabled = true,
            networkPreset = NetworkPreset.MAX_SPEED
        )
        val initial = tuner.computeForSettings(baseSettings)

        // High DNS latency / timeout updates DNS runtimeMetrics without triggering channel pressure downgrade
        tuner.recordDnsMetrics(dnsLatencyMs = 950L, isTimeout = true, fallbackActive = true)
        tuner.refreshNow(force = true)
        val afterDns = tuner.state.value
        assertEquals(950L, afterDns.runtimeMetrics.recentDnsLatencyMs)
        assertEquals(1, afterDns.runtimeMetrics.dnsTimeoutCount)
        assertTrue(afterDns.runtimeMetrics.dnsFallbackActive)
        assertEquals(initial.effectiveConfig.maxConcurrentSshChannels, afterDns.effectiveConfig.maxConcurrentSshChannels)

        // Data-plane channel timeouts moderate concurrency & queue safely
        tuner.recordDataMetrics(
            activeChannels = initial.effectiveConfig.maxConcurrentSshChannels,
            pendingChannelQueue = 20,
            channelAcquireWaitMs = 600L,
            channelTimeout = true
        )
        val afterDataPressure = tuner.state.value
        assertTrue(afterDataPressure.runtimeMetrics.sshChannelTimeouts >= 1)
        assertTrue(afterDataPressure.effectiveConfig.maxConcurrentSshChannels <= initial.effectiveConfig.maxConcurrentSshChannels)
        assertTrue(afterDataPressure.effectiveConfig.tunQueueCapacity <= initial.effectiveConfig.tunQueueCapacity)
    }

    private fun delayThreadSafe(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
