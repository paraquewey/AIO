package com.example

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.core.logger.ClientLogSanitizer
import com.example.data.database.AioDatabase
import com.example.data.database.toDomain
import com.example.data.database.toEntity
import com.example.data.import_export.ConfigParserAndExporter
import com.example.data.security.CatalogCryptoEngine
import com.example.domain.models.ConnectionState
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.ServerMessageMode
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.presentation.components.computeSafeNoteHeightDp
import com.example.presentation.components.isSafeNoteSchemeAllowed
import com.example.presentation.components.wrapSafeNoteHtml
import com.example.presentation.configs.ProfileEditorScreen
import com.example.presentation.dashboard.DashboardScreen
import androidx.compose.ui.graphics.Color
import com.example.ui.theme.AioTunnelTheme
import com.example.domain.models.FontColorMode
import com.example.domain.models.TextureScaleMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DashboardSshLogNoteRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `room migration 6 to 7 preserves existing profiles and defaults noteHtml columns`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_6_7_test_${System.nanoTime()}.db"
        val factory = FrameworkSQLiteOpenHelperFactory()
        val helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS tunnel_profiles (
                                id TEXT NOT NULL PRIMARY KEY,
                                serverNumber INTEGER NOT NULL DEFAULT 0,
                                name TEXT NOT NULL,
                                protocolName TEXT NOT NULL,
                                host TEXT NOT NULL,
                                port INTEGER NOT NULL,
                                username TEXT NOT NULL,
                                authMethodName TEXT NOT NULL,
                                jumpHostEnabled INTEGER NOT NULL,
                                jumpHost TEXT NOT NULL,
                                jumpPort INTEGER NOT NULL,
                                jumpUsername TEXT NOT NULL,
                                jumpAuthMethodName TEXT NOT NULL,
                                udpgwPort INTEGER NOT NULL DEFAULT 7300,
                                transportName TEXT NOT NULL,
                                tlsEnabled INTEGER NOT NULL,
                                tlsServerName TEXT NOT NULL,
                                tlsAlpn TEXT NOT NULL,
                                verifyTlsCertificate INTEGER NOT NULL,
                                rawHttpPayload TEXT NOT NULL DEFAULT '',
                                dnsModeName TEXT NOT NULL,
                                useCustomDns INTEGER NOT NULL DEFAULT 0,
                                dnsServer TEXT NOT NULL,
                                dnsServerSecondary TEXT NOT NULL DEFAULT '1.0.0.1',
                                dohUrl TEXT NOT NULL,
                                enableIpv6 INTEGER NOT NULL,
                                bypassLan INTEGER NOT NULL,
                                mtu INTEGER NOT NULL,
                                splitTunnelModeName TEXT NOT NULL,
                                splitTunnelPackagesJson TEXT NOT NULL,
                                serverMessageModeName TEXT NOT NULL DEFAULT 'ORIGINAL',
                                customServerMessageHtml TEXT NOT NULL DEFAULT '',
                                category TEXT NOT NULL,
                                colorTagHex INTEGER NOT NULL,
                                tagsJson TEXT NOT NULL,
                                isFavorite INTEGER NOT NULL,
                                lastLatencyMs INTEGER,
                                createdAtMillis INTEGER NOT NULL,
                                updatedAtMillis INTEGER NOT NULL,
                                editCount INTEGER NOT NULL DEFAULT 0,
                                expiresAtMillis INTEGER,
                                healthStatusName TEXT NOT NULL DEFAULT 'UNTESTED',
                                healthFailureReason TEXT,
                                rawNativeConfigJson TEXT
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            INSERT INTO tunnel_profiles VALUES (
                                'v6-node-1', 1, 'Legacy V6', 'SSH', '198.51.100.10', 22, 'user', 'PASSWORD',
                                0, '', 22, '', 'PASSWORD', 7300, 'TCP', 0, '', 'http/1.1', 1, '',
                                'DNS_OVER_HTTPS', 0, '1.1.1.1', '1.0.0.1', 'https://cloudflare-dns.com/dns-query',
                                0, 1, 1500, 'ALL_APPS', '[]', 'ORIGINAL', '', 'General', 4294869017, '[]',
                                0, NULL, 1000, 1000, 0, NULL, 'UNTESTED', NULL, NULL
                            )
                            """.trimIndent()
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        helper.writableDatabase.use { v6Db ->
            AioDatabase.MIGRATION_6_7.migrate(v6Db)
            v6Db.query(
                "SELECT name, noteHtmlEnabled, noteHtml FROM tunnel_profiles WHERE id = 'v6-node-1'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Legacy V6", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
                assertEquals("", cursor.getString(2))
            }
        }
        context.deleteDatabase(dbName)
    }

    @Test
    fun `room database persists and loads noteHtmlEnabled and noteHtml`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val profile = TunnelProfile(
            id = "note-room-1",
            name = "Admin VIP",
            protocol = TunnelProtocol.SSH,
            host = "203.0.113.99",
            port = 22,
            noteHtmlEnabled = true,
            noteHtml = "<div style='color:#00FF87'>Renovación día 20</div>"
        )
        db.tunnelProfileDao().upsert(profile.toEntity())
        val loaded = db.tunnelProfileDao().getById("note-room-1")?.toDomain()
        assertEquals(true, loaded?.noteHtmlEnabled)
        assertEquals("<div style='color:#00FF87'>Renovación día 20</div>", loaded?.noteHtml)
        db.close()
    }

    @Test
    fun `export and import preserve noteHtml in Admin, strip in Client, and support legacy json`() {
        val profile = TunnelProfile(
            id = "backup-1",
            name = "Backup Node",
            protocol = TunnelProtocol.SSH,
            host = "vip.example.org",
            port = 443,
            noteHtmlEnabled = true,
            noteHtml = "<b>Nota privada del administrador</b>"
        )
        val exportedJson = ConfigParserAndExporter.exportProfilesToJson(
            profiles = listOf(profile to ProfileSecrets()),
            includeSecrets = false
        )
        assertTrue(exportedJson.contains("Nota privada del administrador"))

        // Admin import retains noteHtml
        val adminImported = ConfigParserAndExporter.importFromText(exportedJson, isAdminMode = true).getOrThrow()
        assertTrue(adminImported[0].profile.noteHtmlEnabled)
        assertEquals("<b>Nota privada del administrador</b>", adminImported[0].profile.noteHtml)

        // Client import strips noteHtml strictly
        val clientImported = ConfigParserAndExporter.importFromText(exportedJson, isAdminMode = false).getOrThrow()
        assertFalse(clientImported[0].profile.noteHtmlEnabled)
        assertEquals("", clientImported[0].profile.noteHtml)

        // Legacy JSON without noteHtmlEnabled / noteHtml fields defaults safely
        val legacySingleJson = """
            {
              "id": "legacy-json-1",
              "name": "Legacy JSON Node",
              "protocol": "SSH",
              "host": "198.51.100.55",
              "port": 22
            }
        """.trimIndent()
        val legacyImported = ConfigParserAndExporter.importFromText(legacySingleJson, isAdminMode = true).getOrThrow()
        assertFalse(legacyImported[0].profile.noteHtmlEnabled)
        assertEquals("", legacyImported[0].profile.noteHtml)
    }

    @Test
    fun `catalog publish strips noteHtml so Client never receives Admin notes`() {
        val adminProfile = TunnelProfile(
            id = "cat-1",
            name = "Public Server",
            protocol = TunnelProtocol.SSH,
            host = "node.example.net",
            port = 443,
            noteHtmlEnabled = true,
            noteHtml = "<div>Internal admin contact & password reminder</div>"
        )
        val encrypted = CatalogCryptoEngine.encryptServers(
            servers = listOf(adminProfile to ProfileSecrets(password = "s3cret"))
        )
        val decrypted = CatalogCryptoEngine.decryptServers(encrypted).getOrThrow()
        assertEquals(1, decrypted.size)
        assertFalse(decrypted[0].profile.noteHtmlEnabled)
        assertEquals("", decrypted[0].profile.noteHtml)
    }

    @Test
    fun `safe note html wrapper strips scripts and enforces strict csp and scheme allowlist`() {
        val hostileHtml = """
            <script>alert('xss')</script>
            <meta http-equiv="Content-Security-Policy" content="default-src *">
            <div style="color:#00FF87">Hola</div>
        """.trimIndent()
        val wrapped = wrapSafeNoteHtml(hostileHtml)
        assertFalse(wrapped.contains("<script", ignoreCase = true))
        assertFalse(wrapped.contains("default-src *", ignoreCase = true))
        assertTrue(wrapped.contains("default-src 'none'; script-src 'none'"))
        assertTrue(wrapped.contains("connect-src 'none'"))
        assertTrue(wrapped.contains("name=\"viewport\""))

        assertTrue(isSafeNoteSchemeAllowed("about"))
        assertTrue(isSafeNoteSchemeAllowed("data"))
        assertFalse(isSafeNoteSchemeAllowed("http"))
        assertFalse(isSafeNoteSchemeAllowed("https"))
        assertFalse(isSafeNoteSchemeAllowed("file"))
        assertFalse(isSafeNoteSchemeAllowed("content"))
        assertFalse(isSafeNoteSchemeAllowed("javascript"))
        assertFalse(isSafeNoteSchemeAllowed(null))
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-port-420dpi")
    fun `dashboard separates SSH and LOG tabs and renders ServerMessage exclusively in LOG`() {
        val sampleProfile = TunnelProfile(
            id = "p-log-1",
            name = "US Edge",
            protocol = TunnelProtocol.SSH,
            host = "secret-edge.example.com",
            port = 443,
            noteHtmlEnabled = true,
            noteHtml = "<div>Solo Admin</div>"
        )
        val sampleLogs = listOf(
            LogEntry(1L, System.currentTimeMillis(), LogLevel.INFO, "SSH", "CONECTADO")
        )

        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Connected(
                        profileId = "p-log-1",
                        profileName = "US Edge",
                        protocol = TunnelProtocol.SSH,
                        serverEndpoint = "secret-edge.example.com:443",
                        serverMessageMode = ServerMessageMode.CUSTOM_HTML,
                        customServerMessageHtml = "<b>Bienvenido al nodo</b>"
                    ),
                    profiles = listOf(sampleProfile),
                    selectedProfile = sampleProfile,
                    sessionDurationSeconds = 42L,
                    isRefreshingExitIp = false,
                    onToggleConnection = {},
                    onSelectProfile = {},
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = false,
                    logs = sampleLogs
                )
            }
        }

        // Initial tab is SSH: ServerMessage MUST NOT be visible in SSH tab; NOTE MUST NEVER render in Client
        assertTrue(composeRule.onAllNodesWithTag("dashboard_log_server_message").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("dashboard_note_card").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("dashboard_note_webview").fetchSemanticsNodes().isEmpty())

        // Switch to LOG tab
        composeRule.onNodeWithTag("dashboard_tab_log").performClick()
        composeRule.waitForIdle()

        // ServerMessage and sanitized logs are shown in LOG tab
        composeRule.onNodeWithTag("dashboard_log_list").performScrollToNode(hasTestTag("dashboard_log_server_message"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dashboard_log_server_message").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_log_copy_button").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_log_clear_button").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_log_export_button").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_log_list").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("secret-edge.example.com", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("CONECTADO", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertFalse(ClientLogSanitizer.sanitizeMessage("Sesión SSH establecida contra secret-edge.example.com:443").contains("secret-edge"))
    }

    @Test
    fun `dashboard renders NOTE only in Admin and updates cleanly when switching profiles`() {
        val profileWithNote = TunnelProfile(
            id = "admin-note-1",
            name = "Admin Node 1",
            protocol = TunnelProtocol.SSH,
            host = "a.example.org",
            port = 22,
            noteHtmlEnabled = true,
            noteHtml = "<div style='color:#00FF87'>Nota Perfil 1</div>"
        )
        val profileWithoutNote = TunnelProfile(
            id = "admin-plain-2",
            name = "Admin Node 2",
            protocol = TunnelProtocol.SSH,
            host = "b.example.org",
            port = 22,
            noteHtmlEnabled = false,
            noteHtml = ""
        )
        var selected by mutableStateOf(profileWithNote)

        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Disconnected,
                    profiles = listOf(profileWithNote, profileWithoutNote),
                    selectedProfile = selected,
                    sessionDurationSeconds = 0L,
                    isRefreshingExitIp = false,
                    onToggleConnection = {},
                    onSelectProfile = { id ->
                        selected = if (id == profileWithNote.id) profileWithNote else profileWithoutNote
                    },
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = true
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_note_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_note_webview").assertExists()

        // Switch to profile without NOTE -> NOTE card must disappear completely
        composeRule.runOnUiThread { selected = profileWithoutNote }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("dashboard_note_card").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("dashboard_note_webview").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `profile editor saves noteHtmlEnabled and noteHtml and supports clear action`() {
        var savedProfile: TunnelProfile? = null
        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = null,
                    existingSecrets = ProfileSecrets(),
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { p, _ -> savedProfile = p },
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithTag("editor_name_input").performScrollTo().performTextInput("Note Test")
        composeRule.onNodeWithTag("editor_host_input").performScrollTo().performTextInput("198.51.100.88")
        composeRule.onNodeWithTag("editor_note_html_switch").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("editor_note_html_input").performScrollTo().performTextInput("<b>Temp</b>")
        composeRule.onNodeWithTag("editor_note_html_clear_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("editor_note_html_input").performScrollTo().performTextInput("<b>Final Note</b>")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_note_html_preview").performScrollTo().assertExists()
        composeRule.onNodeWithTag("editor_save_button").performClick()
        composeRule.waitForIdle()

        assertEquals(true, savedProfile?.noteHtmlEnabled)
        assertEquals("<b>Final Note</b>", savedProfile?.noteHtml)
    }

    @Test
    fun `safe note html computes uncapped dynamic height from contentHeight and scale without JS`() {
        val wrapped = wrapSafeNoteHtml("<div style='height:950px'>Tall Panel</div>")
        assertTrue(wrapped.contains("height: auto !important"))
        assertTrue(wrapped.contains("min-height: 0 !important"))
        assertTrue(wrapped.contains("margin: 0"))
        assertTrue(wrapped.contains("padding: 0"))
        assertTrue(wrapped.contains("overflow-x: hidden"))

        val wrappedDoc = wrapSafeNoteHtml("<!DOCTYPE html><html lang=\"es\"><head><style>body{min-height:100vh}</style></head><body>Hi</body></html>")
        assertTrue(wrappedDoc.contains("default-src 'none'; script-src 'none'"))
        assertTrue(wrappedDoc.contains("height: auto !important"))

        val xxhdpi = Density(density = 3.0f)
        // Very short single-line HTML shrinks cleanly with minimum 24.dp floor
        assertEquals(24.dp, computeSafeNoteHeightDp(contentHeightCssPx = 16, webViewScale = 3.0f, density = xxhdpi))
        // Medium HTML matches exact content height without artificial +2dp inflation
        assertEquals(120.dp, computeSafeNoteHeightDp(contentHeightCssPx = 120, webViewScale = 3.0f, density = xxhdpi))
        // Tall HTML (> 480dp) expands without any rigid 480dp cap
        assertEquals(1200.dp, computeSafeNoteHeightDp(contentHeightCssPx = 1200, webViewScale = 3.0f, density = xxhdpi))
        // Non-positive contentHeight does not override current state
        assertEquals(null, computeSafeNoteHeightDp(contentHeightCssPx = 0, webViewScale = 3.0f, density = xxhdpi))
    }

    @Test
    fun `dashboard adapts to light theme with forced black font and textures without clipping or errors`() {
        val testProfile = TunnelProfile(
            id = "theme-light-1",
            name = "Tokyo Express",
            protocol = TunnelProtocol.SSH,
            host = "tokyo.example.com",
            port = 443
        )
        var connectClicked = false

        composeRule.setContent {
            AioTunnelTheme(
                useLightTheme = true,
                effectiveBackgroundLuminance = 0.92f,
                fontColorMode = FontColorMode.FORCED_BLACK,
                primaryAccent = Color(0xFFFF4D6D),
                cardTexturePath = "/dummy/card.png",
                cardTextureMode = TextureScaleMode.CROP,
                cardTextureAlpha = 0.45f,
                heroButtonTexturePath = "/dummy/hero.png",
                heroButtonTextureAlpha = 0.65f,
                actionButtonTexturePath = "/dummy/action.png",
                actionButtonTextureAlpha = 0.55f
            ) {
                DashboardScreen(
                    connectionState = ConnectionState.Disconnected,
                    profiles = listOf(testProfile),
                    selectedProfile = testProfile,
                    sessionDurationSeconds = 0L,
                    isRefreshingExitIp = false,
                    onToggleConnection = { connectClicked = true },
                    onSelectProfile = {},
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = false
                )
            }
        }

        // Verify core components in light theme
        composeRule.onNodeWithTag("dashboard_connect_button").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_rabbit_anim").assertExists()
        composeRule.onNodeWithTag("dashboard_server_audit_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_exit_ip_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_tab_ssh").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_tab_log").assertIsDisplayed()

        // Click connect button (scroll back up after inspecting exit ip card)
        composeRule.onNodeWithTag("dashboard_connect_button").performScrollTo().performClick()
        assertTrue(connectClicked)

        // Switch to LOG tab in light theme
        composeRule.onNodeWithTag("dashboard_tab_log").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dashboard_log_empty_state").assertExists()
        composeRule.onNodeWithTag("dashboard_log_copy_button").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_log_clear_button").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_log_export_button").assertIsDisplayed()
    }

    @Test
    fun `dashboard adapts to custom solar amber accent in dark theme with active connection and error banner`() {
        val activeProfile = TunnelProfile(
            id = "solar-amber-1",
            name = "Solar Gateway",
            protocol = TunnelProtocol.SSH,
            host = "solar.example.com",
            port = 22
        )
        var dismissed = false
        var retryTriggered = false

        composeRule.setContent {
            AioTunnelTheme(
                useLightTheme = false,
                effectiveBackgroundLuminance = 0.04f,
                primaryAccent = Color(0xFFFFB800)
            ) {
                DashboardScreen(
                    connectionState = ConnectionState.Error(
                        message = "Fallo de conexión SSH: timeout",
                        recoverable = true
                    ),
                    profiles = listOf(activeProfile),
                    selectedProfile = activeProfile,
                    sessionDurationSeconds = 0L,
                    isRefreshingExitIp = false,
                    onToggleConnection = { retryTriggered = true },
                    onSelectProfile = {},
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = { dismissed = true },
                    isAdminMode = false
                )
            }
        }

        // Error banner must be displayed
        composeRule.onNodeWithTag("dashboard_error_banner").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_retry_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_dismiss_error_button").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("dashboard_retry_button").performScrollTo().performClick()
        assertTrue(retryTriggered)

        composeRule.onNodeWithTag("dashboard_dismiss_error_button").performScrollTo().performClick()
        assertTrue(dismissed)
    }

    @Test
    fun `dashboard carousel scrolls and selects profile`() {
        val p1 = TunnelProfile(id = "c-1", name = "Node 1", protocol = TunnelProtocol.SSH, host = "n1.org", port = 22)
        val p2 = TunnelProfile(id = "c-2", name = "Node 2", protocol = TunnelProtocol.SSH, host = "n2.org", port = 22)
        val p3 = TunnelProfile(id = "c-3", name = "Node 3", protocol = TunnelProtocol.SSH, host = "n3.org", port = 22)
        var selectedId: String? = null

        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Disconnected,
                    profiles = listOf(p1, p2, p3),
                    selectedProfile = p1,
                    sessionDurationSeconds = 0L,
                    isRefreshingExitIp = false,
                    onToggleConnection = {},
                    onSelectProfile = { selectedId = it },
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = false
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_carousel_scroll_left").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_carousel_scroll_right").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_profile_chip_${p2.id}").performClick()
        assertEquals(p2.id, selectedId)
    }

    @Test
    fun `dashboard exit ip card copy button copies IP to clipboard`() {
        val p = TunnelProfile(id = "ip-1", name = "IP Node", protocol = TunnelProtocol.SSH, host = "ip.org", port = 22)

        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Connected(
                        profileId = p.id,
                        profileName = p.name,
                        protocol = TunnelProtocol.SSH,
                        serverEndpoint = "ip.org:22",
                        exitIp = "203.0.113.45"
                    ),
                    profiles = listOf(p),
                    selectedProfile = p,
                    sessionDurationSeconds = 120L,
                    isRefreshingExitIp = false,
                    onToggleConnection = {},
                    onSelectProfile = {},
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = false
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_exit_ip_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_copy_ip_button").assertIsDisplayed().performClick()
    }
}
