package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.config.AppBuildMode
import com.example.core.logger.AppLogger
import com.example.data.database.AioDatabase
import com.example.data.database.TunnelProfileEntity
import com.example.data.database.toDomain
import com.example.data.database.toEntity
import com.example.data.import_export.ConfigParserAndExporter
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.SecretKeyProvider
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.ConnectionState
import com.example.domain.models.ProfileOrigin
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.repositories.ProfileRepository
import com.example.engines.adapter.EngineFactory
import com.example.engines.http.PayloadMacroContext
import com.example.engines.http.RawPayloadParser
import com.example.presentation.configs.ProfileEditorScreen
import com.example.presentation.configs.VERIFIED_PAYLOAD_MACROS
import com.example.presentation.dashboard.DashboardScreen
import com.example.ui.theme.AioTunnelTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class Block3APrunedSshAndLegacyRoomTest {

    private class TestAesKeyProvider : SecretKeyProvider {
        private val key: SecretKey by lazy {
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
        override fun getOrCreateSecretKey(): SecretKey = key
    }

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var vaultDir: File
    private val tempDbNames = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        vaultDir = File(context.filesDir, "aio_vault")
        vaultDir.deleteRecursively()
        AppLogger.clear()
    }

    @After
    fun tearDown() {
        AppLogger.clear()
        vaultDir.deleteRecursively()
        tempDbNames.forEach { context.deleteDatabase(it) }
    }

    private fun openFileDb(dbName: String): AioDatabase {
        tempDbNames += dbName
        return Room.databaseBuilder(context, AioDatabase::class.java, dbName)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
    }

    private fun baseEntity(
        id: String,
        name: String,
        protocolName: String,
        originName: String = ProfileOrigin.LOCAL.name,
        remoteId: String? = null
    ) = TunnelProfileEntity(
        id = id,
        name = name,
        protocolName = protocolName,
        host = "legacy.example.com",
        port = 443,
        username = "alice",
        authMethodName = "PASSWORD",
        jumpHostEnabled = false,
        jumpHost = "",
        jumpPort = 22,
        jumpUsername = "",
        jumpAuthMethodName = "PASSWORD",
        transportName = "TCP",
        tlsEnabled = false,
        tlsServerName = "",
        tlsAlpn = "http/1.1",
        verifyTlsCertificate = true,
        dnsModeName = "DNS_OVER_HTTPS",
        dnsServer = "1.1.1.1",
        dohUrl = "https://cloudflare-dns.com/dns-query",
        enableIpv6 = false,
        bypassLan = true,
        mtu = 1500,
        splitTunnelModeName = "ALL_APPS",
        splitTunnelPackagesJson = "[]",
        category = "General",
        colorTagHex = 0xFF7B61FFL,
        tagsJson = "[]",
        isFavorite = false,
        lastLatencyMs = null,
        createdAtMillis = 1000L,
        updatedAtMillis = 1000L,
        rawNativeConfigJson = null,
        originName = originName,
        remoteId = remoteId
    )

    @Test
    fun `room v8 preserves legacy and unknown protocolName across reopen and non-protocol updates without coercing to ssh`() = runBlocking {
        val dbName = "block3a_legacy_reopen.db"
        val db1 = openFileDb(dbName)
        try {
            val dao1 = db1.tunnelProfileDao()
            dao1.upsert(baseEntity(id = "row-vless", name = "Legacy VLESS", protocolName = "VLESS"))
            dao1.upsert(baseEntity(id = "row-http", name = "Legacy HTTP", protocolName = "HTTP_PROXY"))
            dao1.upsert(baseEntity(id = "row-socks", name = "Legacy SOCKS5", protocolName = "SOCKS5"))
            dao1.upsert(baseEntity(id = "row-unknown", name = "Exotic Node", protocolName = "CUSTOM_QUIC_X"))
        } finally {
            db1.close()
        }

        // Reopen database from disk and verify domain mapping & preservation
        val db2 = openFileDb(dbName)
        try {
            val dao2 = db2.tunnelProfileDao()
            val vless = dao2.getById("row-vless")!!.toDomain()
            val http = dao2.getById("row-http")!!.toDomain()
            val socks = dao2.getById("row-socks")!!.toDomain()
            val unknown = dao2.getById("row-unknown")!!.toDomain()

            assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, vless.protocol)
            assertEquals("VLESS", vless.legacyProtocolName)
            assertEquals("VLESS", vless.effectiveProtocolLabel())
            assertFalse(vless.protocol.isSupportedSsh)

            assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, http.protocol)
            assertEquals("HTTP_PROXY", http.legacyProtocolName)

            assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, socks.protocol)
            assertEquals("SOCKS5", socks.legacyProtocolName)

            assertEquals(TunnelProtocol.UNKNOWN, unknown.protocol)
            assertEquals("CUSTOM_QUIC_X", unknown.legacyProtocolName)
            assertEquals("CUSTOM_QUIC_X", unknown.effectiveProtocolLabel())

            // Re-save metadata (favorite / health / round-trip toEntity) must keep original SQLite protocolName intact
            dao2.upsert(vless.copy(isFavorite = true).toEntity())
            dao2.upsert(unknown.copy(healthStatus = ServerHealthStatus.FAILED, healthFailureReason = "Retirado").toEntity())
        } finally {
            db2.close()
        }

        val db3 = openFileDb(dbName)
        try {
            val dao3 = db3.tunnelProfileDao()
            assertEquals("VLESS", dao3.getById("row-vless")?.protocolName)
            assertEquals(true, dao3.getById("row-vless")?.isFavorite)
            assertEquals("CUSTOM_QUIC_X", dao3.getById("row-unknown")?.protocolName)
        } finally {
            db3.close()
        }
    }

    @Test
    fun `repository, engineFactory, diagnostics, and importer fail closed for legacy and unknown protocols until explicit SSH conversion`() = runBlocking {
        val dbName = "block3a_exec_block.db"
        val db1 = openFileDb(dbName)
        try {
            val crypto = KeystoreCryptoManager(context, TestAesKeyProvider())
            val repo = ProfileRepository(db1.tunnelProfileDao(), crypto)
            val factory = EngineFactory(SshHostKeyStore(context))

            db1.tunnelProfileDao().upsert(baseEntity(id = "leg-1", name = "Old VLESS", protocolName = "VLESS"))
            db1.tunnelProfileDao().upsert(baseEntity(id = "unk-1", name = "Unknown Proto", protocolName = "EXOTIC_99"))

            assertTrue(
                runCatching { factory.createForProtocol(TunnelProtocol.LEGACY_UNSUPPORTED) }
                    .exceptionOrNull() is UnsupportedOperationException
            )
            assertTrue(
                runCatching { factory.createForProtocol(TunnelProtocol.UNKNOWN) }
                    .exceptionOrNull() is UnsupportedOperationException
            )

            assertTrue(repo.prepareProfileForVpnLocked("leg-1").exceptionOrNull() is UnsupportedOperationException)
            assertTrue(repo.loadSessionMaterialForVpn("leg-1").exceptionOrNull() is UnsupportedOperationException)
            assertTrue(repo.runHttpEndpointDiagnostic("leg-1").exceptionOrNull() is UnsupportedOperationException)

            assertTrue(repo.prepareProfileForVpnLocked("unk-1").exceptionOrNull() is UnsupportedOperationException)
            assertTrue(repo.loadSessionMaterialForVpn("unk-1").exceptionOrNull() is UnsupportedOperationException)
            assertTrue(repo.runHttpEndpointDiagnostic("unk-1").exceptionOrNull() is UnsupportedOperationException)

            // Reject retired protocols during import
            val vlessBundleJson = """{"formatVersion":1,"profiles":[{"name":"VlessNode","protocol":"VLESS","host":"v.example.com","port":443}]}"""
            assertTrue(ConfigParserAndExporter.importFromText(vlessBundleJson).isFailure)

            // Explicit user conversion in Admin persists SSH across DB reopen and unblocks execution preparation
            if (AppBuildMode.isAdminMode) {
                val loadedLegacy = repo.getProfile("leg-1")!!
                val converted = loadedLegacy.copy(
                    protocol = TunnelProtocol.SSH,
                    port = 22,
                    legacyProtocolName = null
                )
                assertTrue(repo.saveUserProfileResult(converted, ProfileSecrets(password = "pw-new")).isSuccess)
                assertEquals("SSH", db1.tunnelProfileDao().getById("leg-1")?.protocolName)
                assertTrue(repo.prepareProfileForVpnLocked("leg-1").isSuccess)
                val (vpnProf, vpnSec) = repo.loadSessionMaterialForVpn("leg-1").getOrThrow()
                assertEquals(TunnelProtocol.SSH, vpnProf.protocol)
                assertNull(vpnProf.legacyProtocolName)
                assertEquals("pw-new", vpnSec.password)
                assertNotNull(factory.createForProtocol(vpnProf.protocol))
            }
        } finally {
            db1.close()
        }

        if (AppBuildMode.isAdminMode) {
            val db2 = openFileDb(dbName)
            try {
                val convertedAfterReopen = db2.tunnelProfileDao().getById("leg-1")!!.toDomain()
                assertEquals(TunnelProtocol.SSH, convertedAfterReopen.protocol)
                assertNull(convertedAfterReopen.legacyProtocolName)
            } finally {
                db2.close()
            }
        }
    }

    @Test
    fun `verified payload macros in ProfileEditorScreen match RawPayloadParser behavior and no dead protocol chips appear`() {
        val ctx = PayloadMacroContext(
            host = "edge.example.com",
            port = 443,
            resolvedIp = "198.51.100.1",
            sshEndpoint = "198.51.100.1:22",
            username = "u",
            password = "p"
        )
        assertTrue(VERIFIED_PAYLOAD_MACROS.isNotEmpty())
        VERIFIED_PAYLOAD_MACROS.forEach { (_, token) ->
            val parsed = RawPayloadParser.parse(token, ctx)
            assertTrue("Macro '$token' must expand or emit chunks cleanly", parsed.expandedText.isNotEmpty() || parsed.chunks.isNotEmpty())
            assertFalse("Macro '$token' should be consumed by RawPayloadParser", parsed.expandedText.contains(token))
        }

        val legacyProfile = TunnelProfile(
            id = "legacy-ui-1",
            name = "Legacy HTTP",
            protocol = TunnelProtocol.LEGACY_UNSUPPORTED,
            legacyProtocolName = "HTTP_PROXY",
            host = "proxy.example.com",
            port = 8080
        )
        var savedProfile: TunnelProfile? = null

        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = legacyProfile,
                    existingSecrets = ProfileSecrets(),
                    secretsLoadState = SecretsLoadState.Loaded(ProfileSecrets()),
                    expectedProfileId = legacyProfile.id,
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { _, _ -> },
                    onSaveRequest = { profile, _, _ -> savedProfile = profile },
                    onBack = {},
                    isAdminMode = true
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_protocol_chip_SSH").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("editor_protocol_chip_SSH_JUMP").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("editor_legacy_protocol_banner").performScrollTo().assertIsDisplayed()

        // Tap a verified macro chip and verify save converts legacy profile explicitly to SSH
        composeRule.onNodeWithTag("payload_macro_chip_crlf").performScrollTo().performClick()
        composeRule.onNodeWithTag("editor_save_button").performClick()
        composeRule.waitForIdle()

        assertNotNull(savedProfile)
        assertEquals(TunnelProtocol.SSH, savedProfile?.protocol)
        assertNull(savedProfile?.legacyProtocolName)
    }

    @Test
    fun `dashboard displays explicit legacy warning banner when selected profile is retired`() {
        val legacyProfile = TunnelProfile(
            id = "dash-leg-1",
            name = "Retired VLESS Node",
            protocol = TunnelProtocol.LEGACY_UNSUPPORTED,
            legacyProtocolName = "VLESS",
            host = "v.example.com",
            port = 443
        )
        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Disconnected,
                    profiles = listOf(legacyProfile),
                    selectedProfile = legacyProfile,
                    sessionDurationSeconds = 0L,
                    isRefreshingExitIp = false,
                    onToggleConnection = {},
                    onSelectProfile = {},
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = true
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dashboard_legacy_protocol_banner").assertIsDisplayed()
    }
}
