package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.room.Room
import com.example.core.logger.AppLogger
import com.example.core.network.AdaptiveNetworkTuner
import com.example.core.network.BotBlackBoxRecorder
import com.example.core.network.BotDiagnosticSanitizer
import com.example.core.network.BotSupervisorSession
import com.example.core.network.HardwareProfile
import com.example.core.network.SignalQualityTier
import com.example.core.network.SignalSnapshot
import com.example.core.stats.StatisticsManager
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
import com.example.domain.models.BotSupervisorMode
import com.example.domain.models.DnsMode
import com.example.domain.models.EngineFamily
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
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
import com.example.engines.adapter.TunnelBotCallbacks
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelStream
import com.example.engines.http.RawTcpPayloadExecutor
import com.example.engines.ssh.DynamicChannelLimiter
import com.example.engines.ssh.SshTunnelEngine
import com.example.ui.theme.computeBitmapAverageLuminance
import com.example.ui.theme.computeEffectiveBackgroundLuminance
import com.example.ui.theme.decodeSampledBackgroundBitmap
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.DynamicBoundedPacketQueue
import com.example.vpn.tun.IpPacketParser
import com.example.vpn.tun.NativePacketBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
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
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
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
        val scopeKey = "${dnsConfig.dnsMode.name}:${dnsConfig.primaryDns}:${dnsConfig.dohUrl}"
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
        val scopeKey = "${dnsConfig.dnsMode.name}:${dnsConfig.primaryDns}:${dnsConfig.dohUrl}"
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
        assertEquals(profile.rawHttpPayload, entry.profile.rawHttpPayload)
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
            assertEquals("br-pass-55", profileRepo.getSecrets("cloud-br-1").password)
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
            repo.saveProfile(p, ProfileSecrets(password = "pw-$i"))
        }

        val initialNumbers = repo.getAllProfiles().associate { it.id to it.serverNumber }
        assertEquals(mapOf("srv-1" to 1, "srv-2" to 2, "srv-3" to 3, "srv-4" to 4, "srv-5" to 5), initialNumbers)
        assertEquals(5, settingsRepo.settings.first().lastAssignedServerNumber)

        // Delete #2 and #4 -> remaining keep #1, #3, #5 untouched
        repo.deleteProfile("srv-2")
        repo.deleteProfile("srv-4")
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
        repo.saveProfile(srv6, ProfileSecrets(password = "pw-6"))
        assertEquals(6, repo.getProfile("srv-6")?.serverNumber)
        assertEquals(6, settingsRepo.settings.first().lastAssignedServerNumber)

        // Editing srv-3 preserves #3 and original createdAtMillis while updating editCount
        val existing3 = repo.getProfile("srv-3")!!
        repo.saveProfile(
            existing3.copy(
                name = "Nodo 3 Editado",
                updatedAtMillis = baseTime + 99_000L,
                editCount = existing3.editCount + 1
            ),
            null
        )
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
    fun `bot rule 1 resolves UnknownHostException via protected fallback tcp dns without penalizing tuning`() {
        val dnsStub = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val dnsThread = thread(isDaemon = true) {
            val client = runCatching { dnsStub.accept() }.getOrNull() ?: return@thread
            client.use { sock ->
                val dis = java.io.DataInputStream(sock.getInputStream())
                val len = dis.readUnsignedShort()
                val query = ByteArray(len)
                dis.readFully(query)
                val resp = buildValidDnsAResponse(query, "198.51.100.77", ttlSec = 60)
                val out = sock.getOutputStream()
                out.write((resp.size ushr 8) and 0xFF)
                out.write(resp.size and 0xFF)
                out.write(resp)
                out.flush()
            }
        }

        try {
            val notices = mutableListOf<String>()
            val resolution = RawTcpPayloadExecutor.resolveHostWithBotFallback(
                host = "bug.operator.example",
                waitMs = 20L,
                systemLookup = { throw java.net.UnknownHostException("Temporary name resolution failure") },
                fallbackDnsEndpoints = listOf("127.0.0.1" to dnsStub.localPort),
                onBotNotice = { notices.add(it) }
            )
            assertTrue(resolution.waitedForInterface)
            assertEquals("198.51.100.77", resolution.address.hostAddress)
            assertEquals("127.0.0.1", resolution.fallbackResolver)
            assertTrue(notices.any { it.contains("[BOT IA]") })
        } finally {
            runCatching { dnsStub.close() }
            dnsThread.join(1_000L)
        }
    }

    @Test
    fun `bot rule 2 evicts idle channels, learns ceiling keeping peak window and buffer, and scales up after 25s`(): Unit = runBlocking {
        val limiter = DynamicChannelLimiter(initialLimit = 10, reservedDnsSlots = 2)
        // Normal traffic only takes 8 permits (reserving 2 for DNS priority)
        repeat(8) { limiter.acquire(200L, isDnsPriority = false) }
        var normalBlocked = false
        try {
            limiter.acquire(50L, isDnsPriority = false)
        } catch (_: java.io.IOException) {
            normalBlocked = true
        }
        assertTrue("2 slots must remain exclusively reserved for DNS priority", normalBlocked)
        limiter.acquire(200L, isDnsPriority = true)
        limiter.acquire(200L, isDnsPriority = true)
        assertEquals(10, limiter.getActiveCount())

        var nowMs = 1_000_000L
        var evictedCalledMinIdle = -1L
        val appliedConfigs = mutableListOf<EngineTuningConfig>()
        val statsMgr = StatisticsManager()

        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeBotEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int) = error("unused")
            override fun evictIdleChannels(minIdleMs: Long): Int {
                evictedCalledMinIdle = minIdleMs
                return 4
            }
            override fun getStatistics() = TunnelStatistics()
            override fun release() = Unit
        }

        val session = BotSupervisorSession(
            engine = fakeEngine,
            dnsManager = DnsManager(),
            statisticsManager = statsMgr,
            originalDnsConfig = DnsManager.ResolvedDnsConfig(DnsMode.PLAIN_DNS, "94.140.14.15", "94.140.15.15", "https://dns.adguard-dns.com/dns-query"),
            settingsProvider = { AppSettings(adaptiveAutoTuningEnabled = true, botSupervisorMode = BotSupervisorMode.SPEED_AND_STABILITY) },
            hardwareProvider = { HardwareProfile(8, 2048L, 4096L, false, "RAM OK") },
            signalProvider = { SignalSnapshot("Wi-Fi", isWifi = true, isCellular = false, signalBars = 4, tier = SignalQualityTier.STRONG) },
            initialConfig = EngineTuningConfig(),
            onUpdateEngineTuning = { appliedConfigs.add(it) },
            onUpdateDnsConfig = {},
            onDisableUdpgw = {},
            onLiveConfigChanged = { _, _ -> },
            onRestartTunnelSession = {},
            onSessionSummaryFinalized = {},
            timeProviderMs = { nowMs }
        )
        session.start(startLoop = false)

        // Simulate VPS channel rejection at 18 active channels -> should evict idle & cap at 16 while keeping 512KB/32KB
        session.onChannelSaturation(activeChannels = 18, maxChannels = 28, reason = "open failed")
        assertEquals(1_000L, evictedCalledMinIdle)
        val afterRejection = appliedConfigs.last()
        assertEquals(16, afterRejection.maxConcurrentSshChannels)
        assertEquals(512, afterRejection.sshWindowKb)
        assertEquals(32, afterRejection.transferBufferKb)
        assertTrue(afterRejection.tcpNoDelay)

        // After 25s with no rejection, channels scale up by +2 -> 18
        nowMs += 25_001L
        session.evaluateTick()
        assertEquals(18, appliedConfigs.last().maxConcurrentSshChannels)

        session.stopAndFinalize()
    }

    @Test
    fun `bot rule 3 switches dns live to 8_8_8_8 on 2 failures in 8s and restores original on probe recovery`(): Unit = runBlocking {
        var nowMs = 2_000_000L
        val dnsUpdates = mutableListOf<DnsManager.ResolvedDnsConfig>()
        val dnsMgr = DnsManager()
        val query = dnsMgr.buildSampleDnsQuery("cloudflare.com")
        val validResp = buildValidDnsAResponse(query, "1.1.1.1", 60)

        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeDnsProbeEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
                val framed = ByteArrayOutputStream().apply {
                    write((validResp.size ushr 8) and 0xFF)
                    write(validResp.size and 0xFF)
                    write(validResp)
                }.toByteArray()
                return object : TunnelStream {
                    override val inputStream: InputStream = ByteArrayInputStream(framed)
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() = Unit
                }
            }
            override fun getStatistics() = TunnelStatistics()
            override fun release() = Unit
        }

        val origDns = DnsManager.ResolvedDnsConfig(
            dnsMode = DnsMode.DNS_OVER_HTTPS,
            primaryDns = "94.140.14.15",
            secondaryDns = "94.140.15.15",
            dohUrl = "https://dns.adguard-dns.com/dns-query"
        )
        val session = BotSupervisorSession(
            engine = fakeEngine,
            dnsManager = dnsMgr,
            statisticsManager = StatisticsManager(),
            originalDnsConfig = origDns,
            settingsProvider = { AppSettings(adaptiveAutoTuningEnabled = true, botAutoDnsFallbackEnabled = true) },
            hardwareProvider = { HardwareProfile(8, 2048L, 4096L, false, "RAM OK") },
            signalProvider = { SignalSnapshot("4G", isWifi = false, isCellular = true, signalBars = 4, tier = SignalQualityTier.STRONG) },
            initialConfig = EngineTuningConfig(),
            onUpdateEngineTuning = {},
            onUpdateDnsConfig = { dnsUpdates.add(it) },
            onDisableUdpgw = {},
            onLiveConfigChanged = { _, _ -> },
            onRestartTunnelSession = {},
            onSessionSummaryFinalized = {},
            timeProviderMs = { nowMs }
        )
        session.start(startLoop = false)

        session.onDnsServerFailure("94.140.14.15", "timeout")
        assertTrue(dnsUpdates.isEmpty())
        nowMs += 2_000L
        session.onDnsServerFailure("94.140.14.15", "EOF")
        assertEquals(1, dnsUpdates.size)
        assertEquals("8.8.8.8", dnsUpdates.last().primaryDns)
        assertEquals("8.8.4.4", dnsUpdates.last().secondaryDns)
        assertEquals("https://dns.google/dns-query", dnsUpdates.last().dohUrl)

        // Advance 15s -> probe succeeds -> live restoration to 94.140.14.15
        nowMs += 15_001L
        session.evaluateTick()
        assertEquals(2, dnsUpdates.size)
        assertEquals("94.140.14.15", dnsUpdates.last().primaryDns)
        assertEquals("https://dns.adguard-dns.com/dns-query", dnsUpdates.last().dohUrl)

        session.stopAndFinalize()
        dnsMgr.close()
    }

    @Test
    fun `bot rule 4 and 5 handle udpgw disable, anti-bufferbloat queue bounds, zombie keepalive, and clean restart`(): Unit = runBlocking {
        var nowMs = 3_000_000L
        var udpgwDisabledCount = 0
        var keepAliveSentCount = 0
        val restartReasons = mutableListOf<String>()
        val appliedConfigs = mutableListOf<EngineTuningConfig>()
        val statsMgr = StatisticsManager()

        val fakeEngine = object : TunnelEngine {
            override val engineFamily = EngineFamily.SSH
            override val engineName = "FakeZombieEngine"
            override val status: StateFlow<EngineStatus> = MutableStateFlow(EngineStatus.RUNNING)
            override suspend fun validateConfiguration(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun initialize(context: EngineContext) = Unit
            override suspend fun start(profile: TunnelProfile, secrets: ProfileSecrets) = Result.success(Unit)
            override suspend fun stop() = Unit
            override suspend fun openTcpTunnel(targetHost: String, targetPort: Int) = error("unused")
            override suspend fun sendKeepAliveNow(): Boolean {
                keepAliveSentCount++
                return true
            }
            override fun getStatistics() = TunnelStatistics()
            override fun release() = Unit
        }

        val session = BotSupervisorSession(
            engine = fakeEngine,
            dnsManager = DnsManager(),
            statisticsManager = statsMgr,
            originalDnsConfig = DnsManager.ResolvedDnsConfig(DnsMode.PLAIN_DNS, "1.1.1.1", "1.0.0.1", "https://cloudflare-dns.com/dns-query"),
            settingsProvider = { AppSettings(adaptiveAutoTuningEnabled = true) },
            hardwareProvider = { HardwareProfile(8, 2048L, 4096L, false, "RAM OK") },
            signalProvider = { SignalSnapshot("Wi-Fi", isWifi = true, isCellular = false, signalBars = 4, tier = SignalQualityTier.STRONG) },
            initialConfig = EngineTuningConfig(),
            onUpdateEngineTuning = { appliedConfigs.add(it) },
            onUpdateDnsConfig = {},
            onDisableUdpgw = { udpgwDisabledCount++ },
            onLiveConfigChanged = { _, _ -> },
            onRestartTunnelSession = { reason -> restartReasons.add(reason) },
            onSessionSummaryFinalized = {},
            timeProviderMs = { nowMs }
        )
        session.start(startLoop = false)

        // Rule 4: UDPGW disable callback is invoked exactly once even if signaled repeatedly
        session.onUdpgwUnavailable(7300)
        session.onUdpgwUnavailable(7300)
        assertEquals(1, udpgwDisabledCount)

        // Rule 5a: Simultaneous heavy download + interactive burst shrinks queue to 48 (within 48..96)
        statsMgr.recordBytesReceived(250_000L)
        statsMgr.recordBytesSent(24_000L)
        statsMgr.setActiveTcpConnections(8)
        statsMgr.publishSnapshotForTesting()
        session.evaluateTick()
        assertEquals(48, appliedConfigs.last().tunQueueCapacity)

        // Rule 5b: Start TX-without-RX window -> >6s TX rising with 0 RX sends Keep-Alive -> +2.5s still 0 RX triggers clean restart
        statsMgr.recordBytesSent(1_024L)
        statsMgr.publishSnapshotForTesting()
        session.evaluateTick()
        assertEquals(0, keepAliveSentCount)

        nowMs += 6_500L
        statsMgr.recordBytesSent(1_024L)
        statsMgr.publishSnapshotForTesting()
        session.evaluateTick()
        assertEquals(1, keepAliveSentCount)
        assertTrue(restartReasons.isEmpty())

        nowMs += 2_600L
        statsMgr.recordBytesSent(512L)
        statsMgr.publishSnapshotForTesting()
        session.evaluateTick()
        assertEquals(1, restartReasons.size)

        val summary = session.stopAndFinalize()
        assertTrue(summary.contains("[BOT IA • RESUMEN DE SESIÓN]"))
    }

    @Test
    fun `bot black box deduplicates unknown errors and sanitizer scrubs credentials and payloads`() {
        val recorder = BotBlackBoxRecorder { "canales=12/28, win=512KB, buf=32KB, cola=64, dns=8.8.8.8" }
        // Repeat unknown errors with varying IPs, ports, and (+N repetidos) suffixes
        recorder.onLogEmitted(LogEntry(1L, 1000L, LogLevel.ERROR, "SshTunnelEngine", "Fallo inesperado en socket 10.20.30.40:443 (+5 repetidos)"))
        recorder.onLogEmitted(LogEntry(2L, 2000L, LogLevel.ERROR, "SshTunnelEngine", "Fallo inesperado en socket 192.168.1.9:8443"))
        // Known Bot-handled message must be ignored by Black Box
        recorder.onLogEmitted(LogEntry(3L, 3000L, LogLevel.WARN, "SshTunnelEngine", "Cola de canales SSH saturada (28/28 activos)"))

        val captured = recorder.getCapturedAnomalies()
        assertEquals(1, captured.size)
        assertEquals(2, captured.first().count)
        assertTrue(captured.first().signature.contains("<IP>:<PORT>"))

        val profile = TunnelProfile(
            id = "p-sec",
            name = "Nodo Secreto",
            protocol = TunnelProtocol.SSH,
            host = "vpn.example.com",
            port = 443,
            username = "secret_user_abc",
            rawHttpPayload = "GET /ws-secret-path HTTP/1.1[crlf]Host: [host][crlf]X-Auth: secret-hdr[crlf][crlf]"
        )
        val secrets = ProfileSecrets(password = "SuperPass#999")
        val rawSummary = """
            [BOT IA • RESUMEN DE SESIÓN]
            Usuario: secret_user_abc · Clave: SuperPass#999
            Payload: GET /ws-secret-path HTTP/1.1[crlf]Host: [host][crlf]X-Auth: secret-hdr[crlf][crlf]
            Salidas desconocidas detectadas:
              • ${recorder.formatForSessionSummary().first()}
        """.trimIndent()

        val sanitized = BotDiagnosticSanitizer.sanitizeSummary(rawSummary, profile, secrets)
        assertFalse(sanitized.contains("secret_user_abc"))
        assertFalse(sanitized.contains("SuperPass#999"))
        assertFalse(sanitized.contains("/ws-secret-path"))
        assertTrue(sanitized.contains("(x2)"))
    }

    @Test
    fun `native packet bridge direct byte buffer parsing, checksums, and tcp-udp building match ip packet parser`() {
        val directOut = ByteBuffer.allocateDirect(65_535)
        val directIn = ByteBuffer.allocateDirect(65_535)
        val meta = IntArray(NativePacketBridge.META_ARRAY_SIZE)
        val seqAck = LongArray(NativePacketBridge.SEQ_ACK_ARRAY_SIZE)

        val srcIpBits = NativePacketBridge.ipStringToBits("10.8.0.2")
        val dstIpBits = NativePacketBridge.ipStringToBits("93.184.216.34")
        val payload = "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n".toByteArray(StandardCharsets.UTF_8)

        // 1. Build TCP SYN+ACK with MSS option via NativePacketBridge
        val synLen = NativePacketBridge.buildTcpPacket(
            outDirectBuffer = directOut,
            srcIpBits = dstIpBits,
            dstIpBits = srcIpBits,
            srcPort = 443,
            dstPort = 51512,
            seqNum = 1_234_567L,
            ackNum = 890_123L,
            flags = IpPacketParser.TCP_SYN or IpPacketParser.TCP_ACK,
            windowSize = 65535,
            mssOption = 1400
        )
        assertEquals(44, synLen) // 20 IP + 24 TCP (with MSS)
        val synBytes = ByteArray(synLen).also {
            directOut.position(0)
            directOut.get(it, 0, synLen)
        }
        // Verify IPv4 & TCP checksums independently
        directIn.clear()
        directIn.put(synBytes)
        assertEquals(0, NativePacketBridge.computeIpv4Checksum(directIn, 0, 20))
        assertEquals(0, NativePacketBridge.computeTcpChecksum(dstIpBits, srcIpBits, directIn, 20, synLen - 20))

        // Parse back via NativePacketBridge and verify metadata parity with IpPacketParser
        assertEquals(1, NativePacketBridge.parsePacket(directIn, synLen, meta, seqAck))
        assertEquals(IpPacketParser.PROTO_TCP, meta[NativePacketBridge.META_PROTOCOL])
        assertEquals(20, meta[NativePacketBridge.META_IHL_BYTES])
        assertEquals(24, meta[NativePacketBridge.META_TRANSPORT_HEADER_LEN])
        assertEquals(443, meta[NativePacketBridge.META_SRC_PORT])
        assertEquals(51512, meta[NativePacketBridge.META_DST_PORT])
        assertEquals(IpPacketParser.TCP_SYN or IpPacketParser.TCP_ACK, meta[NativePacketBridge.META_FLAGS])
        assertEquals(1_234_567L, seqAck[NativePacketBridge.SEQ_INDEX])
        assertEquals(890_123L, seqAck[NativePacketBridge.ACK_INDEX])
        assertEquals(0, meta[NativePacketBridge.META_PAYLOAD_LENGTH])

        // 2. Build TCP PSH+ACK packet with sliced payload
        val padded = ByteArray(payload.size + 10)
        System.arraycopy(payload, 0, padded, 4, payload.size)
        val dataLen = NativePacketBridge.buildTcpPacket(
            outDirectBuffer = directOut,
            srcIpBits = srcIpBits,
            dstIpBits = dstIpBits,
            srcPort = 51512,
            dstPort = 443,
            seqNum = 890_123L,
            ackNum = 1_234_568L,
            flags = IpPacketParser.TCP_PSH or IpPacketParser.TCP_ACK,
            payload = padded,
            payloadOffset = 4,
            payloadLength = payload.size
        )
        assertEquals(40 + payload.size, dataLen)
        val dataBytes = ByteArray(dataLen).also {
            directOut.position(0)
            directOut.get(it, 0, dataLen)
        }
        directIn.clear()
        directIn.put(dataBytes)
        assertEquals(1, NativePacketBridge.parsePacket(directIn, dataLen, meta, seqAck))
        assertEquals(40, meta[NativePacketBridge.META_PAYLOAD_OFFSET])
        assertEquals(payload.size, meta[NativePacketBridge.META_PAYLOAD_LENGTH])
        val parsedIp = IpPacketParser.parseIpv4(dataBytes, dataLen)!!
        val parsedTcp = IpPacketParser.parseTcp(dataBytes, parsedIp)!!
        assertEquals(parsedTcp.seqNum, seqAck[NativePacketBridge.SEQ_INDEX])
        assertEquals(parsedTcp.ackNum, seqAck[NativePacketBridge.ACK_INDEX])
        assertEquals(0, NativePacketBridge.computeTcpChecksum(srcIpBits, dstIpBits, directIn, 20, dataLen - 20))

        // 3. Build UDP DNS packet and verify checksum + parse
        val dnsPayload = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01)
        val udpLen = NativePacketBridge.buildUdpPacket(
            outDirectBuffer = directOut,
            srcIpBits = dstIpBits,
            dstIpBits = srcIpBits,
            srcPort = 53,
            dstPort = 40001,
            payload = dnsPayload
        )
        assertEquals(28 + dnsPayload.size, udpLen)
        directOut.position(0)
        val udpBytes = ByteArray(udpLen).also { directOut.get(it, 0, udpLen) }
        directIn.clear()
        directIn.put(udpBytes)
        assertEquals(0, NativePacketBridge.computeUdpChecksum(dstIpBits, srcIpBits, directIn, 20, udpLen - 20))
        assertEquals(1, NativePacketBridge.parsePacket(directIn, udpLen, meta, seqAck))
        assertEquals(IpPacketParser.PROTO_UDP, meta[NativePacketBridge.META_PROTOCOL])
        assertEquals(53, meta[NativePacketBridge.META_SRC_PORT])
        assertEquals(40001, meta[NativePacketBridge.META_DST_PORT])
        assertEquals(dnsPayload.size, meta[NativePacketBridge.META_PAYLOAD_LENGTH])
    }

    @Test
    fun `app logger enforces 250 entry circular buffer cap`() {
        AppLogger.clear()
        repeat(320) { idx ->
            AppLogger.info("PerfTest", "line-$idx")
        }
        val entries = AppLogger.logs.value
        assertEquals(250, entries.size)
        assertEquals("line-70", entries.first().message)
        assertEquals("line-319", entries.last().message)
        AppLogger.clear()
    }

    @Test
    fun `low ram mode decodes textures at half max dimension using RGB_565`() {
        val context = RuntimeEnvironment.getApplication()
        val tempImg = java.io.File(context.cacheDir, "low_ram_test_bg.png")
        val srcBmp = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(20, 40, 80))
        }
        java.io.FileOutputStream(tempImg).use { fos ->
            srcBmp.compress(Bitmap.CompressFormat.PNG, 90, fos)
        }
        srcBmp.recycle()

        try {
            val lowRamBmp = decodeSampledBackgroundBitmap(
                path = tempImg.absolutePath,
                maxDimensionPx = 1024,
                lowRamMode = true
            )
            assertNotNull(lowRamBmp)
            assertEquals(Bitmap.Config.RGB_565, lowRamBmp!!.config)
            assertTrue("Expected <= 512px width, got ${lowRamBmp.width}", lowRamBmp.width <= 512)
            assertTrue("Expected <= 512px height, got ${lowRamBmp.height}", lowRamBmp.height <= 512)
            lowRamBmp.recycle()

            val normalBmp = decodeSampledBackgroundBitmap(
                path = tempImg.absolutePath,
                maxDimensionPx = 1024,
                lowRamMode = false
            )
            assertNotNull(normalBmp)
            assertEquals(Bitmap.Config.ARGB_8888, normalBmp!!.config)
            normalBmp.recycle()
        } finally {
            tempImg.delete()
        }
    }
}
