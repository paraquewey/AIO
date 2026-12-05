package com.example

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.style.TextDecoration
import androidx.test.core.app.ApplicationProvider
import com.example.core.connection.ConnectionManager
import com.example.core.connection.ReconnectCoordinator
import com.example.core.connection.ReconnectOutcome
import com.example.core.connection.ReconnectReason
import com.example.core.logger.AppLogger
import com.example.core.logger.ClientLogSanitizer
import com.example.core.logger.ConsoleEnvironmentReader
import com.example.core.logger.ConsoleFailureCategory
import com.example.core.logger.ConsoleLogProjector
import com.example.core.logger.ConsoleSessionHeader
import com.example.core.logger.IncrementalLogProjectionCache
import com.example.core.logger.ProjectedLogTone
import com.example.data.preferences.SettingsDataStore
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
import com.example.domain.models.DnsMode
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.engines.ssh.SshAuthenticationExpiredException
import com.example.engines.ssh.SshTunnelEngine
import com.example.presentation.components.TerminalTextFormatter
import com.example.presentation.dashboard.DashboardScreen
import com.example.presentation.diagnostics.DiagnosticsScreen
import com.example.presentation.state.MainViewModel
import com.example.ui.theme.AioTunnelTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Block1CConsoleModeRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        AppLogger.clear()
        AppLogger.verboseEnabled = true
    }

    @After
    fun tearDown() {
        AppLogger.clear()
    }

    @Test
    fun `single source projection differentiates simple and dev modes while preserving safe SSH HTTP milestones`() {
        val rawEntries = listOf(
            LogEntry(
                id = 1L,
                timestampMillis = 1_700_000_000_000L,
                level = LogLevel.DEBUG,
                tag = "SshEngine",
                message = "SSH_CHANNEL_OPEN streamId=12 target=203.0.113.44:443 win=2097152"
            ),
            LogEntry(
                id = 2L,
                timestampMillis = 1_700_000_000_100L,
                level = LogLevel.INFO,
                tag = "ConnMgr",
                message = "Solicitando inicio de AioVpnService para perfil VIP"
            ),
            LogEntry(
                id = 3L,
                timestampMillis = 1_700_000_000_150L,
                level = LogLevel.INFO,
                tag = "RawTcpPayloadExecutor",
                message = "HTTP/1.1 301 recibido -> Auto-Replace a 200 OK"
            ),
            LogEntry(
                id = 4L,
                timestampMillis = 1_700_000_000_180L,
                level = LogLevel.INFO,
                tag = "RawTcpPayloadExecutor",
                message = "Conectando... 200 OK"
            ),
            LogEntry(
                id = 5L,
                timestampMillis = 1_700_000_000_200L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Iniciando sesión SSH"
            ),
            LogEntry(
                id = 6L,
                timestampMillis = 1_700_000_000_220L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Autenticando sesión SSH contra secret.vip-node.org:443 (usuario vip_user password=supersecret token=tok_9988) win=2097152 buf=65536"
            ),
            LogEntry(
                id = 7L,
                timestampMillis = 1_700_000_000_250L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Finger Print: SHA256:9xAbCdEfGhIjKlMnOpQrStUvWxYz0123456789"
            ),
            LogEntry(
                id = 8L,
                timestampMillis = 1_700_000_000_260L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Key exchange algorithm: curve25519-sha256@libssh.org"
            ),
            LogEntry(
                id = 9L,
                timestampMillis = 1_700_000_000_270L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Using algorithm: aes256-gcm@openssh.com hmac-sha2-256-etm@openssh.com"
            ),
            LogEntry(
                id = 10L,
                timestampMillis = 1_700_000_000_300L,
                level = LogLevel.INFO,
                tag = "Catalog",
                message = "GET catálogo (https://raw.githubusercontent.com/private/repo/main/catalog.json?token=ghp_abc123) Bearer my_secret_bearer"
            ),
            LogEntry(
                id = 11L,
                timestampMillis = 1_700_000_000_400L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Sesión SSH establecida contra 198.51.100.77:443 rtt=38ms"
            ),
            LogEntry(
                id = 12L,
                timestampMillis = 1_700_000_000_450L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "CONECTADO"
            ),
            LogEntry(
                id = 13L,
                timestampMillis = 1_700_000_000_500L,
                level = LogLevel.INFO,
                tag = "Reconn",
                message = "RECONNECT_BACKOFF attempt=3 delay=2000ms reason=TRANSPORT_DEAD"
            )
        )

        val simpleClient = ConsoleLogProjector.projectLogs(rawEntries, ConsoleLogMode.SIMPLE, isAdminMode = false)
        assertFalse(simpleClient.any { it.id == 1L })
        assertFalse(simpleClient.any { it.message == "Iniciando túnel..." })
        assertFalse(simpleClient.any { it.message == "Autenticando sesión SSH..." })
        assertFalse(simpleClient.any { it.message == "Sesión SSH activa" })
        assertTrue(simpleClient.any { it.id == 3L && it.message == "HTTP/1.1 301 -> 200 OK" && it.tone == ProjectedLogTone.SUCCESS })
        assertTrue(simpleClient.any { it.id == 4L && it.message == "HTTP/1.1 Conectando... 200 OK" && it.tone == ProjectedLogTone.SUCCESS })
        assertTrue(simpleClient.any { it.id == 5L && it.message == "Iniciando session SSH" })
        assertTrue(simpleClient.any { it.id == 7L && it.message.startsWith("Finger Print:") && it.message.contains(":") })
        assertTrue(simpleClient.any { it.id == 8L && it.message == "Key exchange algorithm: curve25519-sha256@libssh.org" })
        assertTrue(simpleClient.any { it.id == 9L && it.message == "Using algorithm: aes256-gcm@openssh.com hmac-sha2-256-etm@openssh.com" })
        assertTrue(simpleClient.any { it.id == 12L && it.message == "CONECTADO" && it.tone == ProjectedLogTone.SUCCESS })
        assertTrue(simpleClient.any { it.id == 13L && it.message == "Intentando.. (Intento 3/6)" && it.tone == ProjectedLogTone.WARN })

        val devClient = ConsoleLogProjector.projectLogs(rawEntries, ConsoleLogMode.DEV, isAdminMode = false)
        assertEquals(rawEntries.size, devClient.size)
        val channelDev = devClient.first { it.id == 1L }.message
        assertTrue(channelDev.contains("SSH_CHANNEL_OPEN"))
        assertTrue(channelDev.contains("win=2097152"))
        assertFalse(channelDev.contains("203.0.113.44"))
        assertTrue(devClient.any { it.id == 2L && it.message.contains("Solicitando inicio") })
        assertTrue(devClient.any { it.id == 6L && it.message.contains("Autenticando sesión SSH") })
        assertTrue(devClient.any { it.id == 11L && it.message.contains("Sesión SSH establecida") })

        // Safe SSH algorithm identifiers must NOT be stripped by @/domain regex in Client DEV
        assertEquals("Key exchange algorithm: curve25519-sha256@libssh.org", devClient.first { it.id == 8L }.message)
        assertEquals("Using algorithm: aes256-gcm@openssh.com hmac-sha2-256-etm@openssh.com", devClient.first { it.id == 9L }.message)
        assertEquals("HTTP/1.1 301 -> 200 OK", devClient.first { it.id == 3L }.message)

        val authDev = devClient.first { it.id == 6L }.message
        assertTrue(authDev.contains("win=2097152"))
        assertTrue(authDev.contains("buf=65536"))
        assertFalse(authDev.contains("secret.vip-node.org"))
        assertFalse(authDev.contains("vip_user"))
        assertFalse(authDev.contains("supersecret"))
        assertFalse(authDev.contains("tok_9988"))
        assertTrue(authDev.contains(ClientLogSanitizer.REDACTED_MARKER))

        val catalogDev = devClient.first { it.id == 10L }.message
        assertFalse(catalogDev.contains("raw.githubusercontent.com"))
        assertFalse(catalogDev.contains("ghp_abc123"))
        assertFalse(catalogDev.contains("my_secret_bearer"))
        assertTrue(catalogDev.contains(ClientLogSanitizer.REDACTED_MARKER))

        // Admin DEV retains host/IP telemetry
        val devAdmin = ConsoleLogProjector.projectLogs(rawEntries, ConsoleLogMode.DEV, isAdminMode = true)
        assertTrue(devAdmin.first { it.id == 11L }.message.contains("198.51.100.77:443"))

        // Incremental cache returns matching results and reacts to mode switches cleanly
        val cache = IncrementalLogProjectionCache()
        assertEquals(simpleClient, cache.project(rawEntries, ConsoleLogMode.SIMPLE, isAdminMode = false))
        assertEquals(devClient, cache.project(rawEntries, ConsoleLogMode.DEV, isAdminMode = false))
    }

    @Test
    fun `client sanitization holds across UI, Copy, and Export with unified 7-line terminal header`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val appShadow = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        while (appShadow.nextStartedActivity != null) { /* drain */ }

        val rawLogs = listOf(
            LogEntry(10L, 1_700_000_001_000L, LogLevel.INFO, "SSH", "Conectando Jump Host SSH jump.secret-host.io:22 usuario jumpuser"),
            LogEntry(11L, 1_700_000_002_000L, LogLevel.INFO, "HTTP", "GET /ws HTTP/1.1 Host: hidden-bug.net Upgrade: websocket"),
            LogEntry(12L, 1_700_000_003_000L, LogLevel.ERROR, "SSH", "Error conectando hacia 198.51.100.22:443 password=topsecretpass"),
            LogEntry(13L, 1_700_000_004_000L, LogLevel.INFO, "Catalog", "GET catálogo (https://api.hidden-catalog.org/v1/servers?token=secret_tok)")
        )
        val header = ConsoleSessionHeader(
            sessionTimestampMillis = 1_700_000_000_000L,
            appVersionLabel = "v1.0.0 (1) · Client",
            deviceLabel = "samsung SM-A546E · Android 14",
            hardwareLabel = "samsung (SM-A546E)",
            androidOsLabel = "Android 14 API-34",
            networkTransportLabel = "Wi-Fi",
            carrierName = null,
            physicalIpAddress = "192.168.1.45",
            tunIpAddress = null,
            connectionStateLabel = "DESCONECTADO"
        )
        val profile = TunnelProfile(id = "p1", name = "Nodo 1", protocol = TunnelProtocol.SSH, host = "hidden.origin.net", port = 443)

        var mode by mutableStateOf(ConsoleLogMode.SIMPLE)
        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Disconnected,
                    profiles = listOf(profile),
                    selectedProfile = profile,
                    sessionDurationSeconds = 0L,
                    isRefreshingExitIp = false,
                    onToggleConnection = {},
                    onSelectProfile = {},
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = false,
                    logs = rawLogs,
                    consoleLogMode = mode,
                    consoleSessionHeader = header,
                    onConsoleLogModeChange = { mode = it }
                )
            }
        }

        // Open LOG tab in SIMPLE mode
        composeRule.onNodeWithTag("dashboard_tab_log").performClick()
        composeRule.waitForIdle()

        fun assertNoLeaks(text: String) {
            listOf(
                "jump.secret-host.io",
                "jumpuser",
                "hidden-bug.net",
                "198.51.100.22",
                "topsecretpass",
                "api.hidden-catalog.org",
                "secret_tok",
                "hidden.origin.net",
                "10.89.0.2" // Must never invent hardcoded TUN IP
            ).forEach { secret ->
                assertFalse("Leaked '$secret' in:\n$text", text.contains(secret, ignoreCase = true))
            }
        }

        // Verify SIMPLE UI shows the exact 7-line persistent header and hides secrets
        composeRule.onNodeWithTag("dashboard_log_session_header").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("AIO Tunnel VPN v1.0.0", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("running on samsung (SM-A546E)", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("Wi-Fi", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("Local IP 192.168.1.45", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("DESCONECTADO", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("DNS primario:", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("DNS secundario:", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("jump.secret-host.io", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("topsecretpass", substring = true).fetchSemanticsNodes().isEmpty())

        // Verify SIMPLE Copy & Export use exact same header and clean lines (no [tag] prefix)
        composeRule.onNodeWithTag("dashboard_log_copy_button").performClick()
        composeRule.waitForIdle()
        val copiedSimple = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(copiedSimple.contains("AIO Tunnel VPN v1.0.0"))
        assertTrue(copiedSimple.contains("running on samsung (SM-A546E)"))
        assertTrue(copiedSimple.contains("Wi-Fi"))
        assertTrue(copiedSimple.contains("Local IP 192.168.1.45"))
        assertTrue(copiedSimple.contains("DESCONECTADO"))
        assertTrue(copiedSimple.contains("DNS primario:"))
        assertTrue(copiedSimple.contains("DNS secundario:"))
        assertFalse(copiedSimple.contains("IP TUN"))
        assertFalse(copiedSimple.contains("[Túnel]"))
        assertNoLeaks(copiedSimple)

        composeRule.onNodeWithTag("dashboard_log_export_button").performClick()
        composeRule.waitForIdle()
        val exportedSimpleIntent = appShadow.nextStartedActivity
        assertNotNull(exportedSimpleIntent)
        val chooserSimpleTarget = exportedSimpleIntent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        val exportedSimpleText = chooserSimpleTarget?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        assertEquals(copiedSimple, exportedSimpleText)

        // Switch to DEV mode and verify UI, Copy, and Export
        composeRule.onNodeWithTag("dashboard_log_mode_dev").performClick()
        composeRule.waitForIdle()
        assertEquals(ConsoleLogMode.DEV, mode)
        assertTrue(composeRule.onAllNodesWithText("198.51.100.22", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("secret_tok", substring = true).fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithTag("dashboard_log_copy_button").performClick()
        composeRule.waitForIdle()
        val copiedDev = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(copiedDev.contains("INFO/"))
        assertNoLeaks(copiedDev)

        while (appShadow.nextStartedActivity != null) { /* drain */ }
        composeRule.onNodeWithTag("dashboard_log_export_button").performClick()
        composeRule.waitForIdle()
        val exportedDevIntent = appShadow.nextStartedActivity
        assertNotNull(exportedDevIntent)
        val chooserDevTarget = exportedDevIntent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        val exportedDevText = chooserDevTarget?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        assertEquals(copiedDev, exportedDevText)
    }

    @Test
    fun `diagnostics console preserves session header after clear and switches between simple and dev`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        var logsState by mutableStateOf(
            listOf(
                LogEntry(1L, 1_700_000_000_000L, LogLevel.DEBUG, "SSH", "SSH_CHANNEL_OPEN stream=1 win=2097152"),
                LogEntry(2L, 1_700_000_001_000L, LogLevel.INFO, "SSH", "CONECTADO")
            )
        )
        var mode by mutableStateOf(ConsoleLogMode.SIMPLE)
        val header = ConsoleSessionHeader(
            sessionTimestampMillis = 1_700_000_000_000L,
            appVersionLabel = "v1.0.0 (1) · Client",
            deviceLabel = "Pixel · Android 14",
            hardwareLabel = "Google (Pixel)",
            androidOsLabel = "Android 14 API-34",
            networkTransportLabel = "4G",
            carrierName = "OperadoraDemo",
            physicalIpAddress = "10.0.0.15",
            tunIpAddress = null,
            connectionStateLabel = "DESCONECTADO"
        )

        composeRule.setContent {
            AioTunnelTheme {
                DiagnosticsScreen(
                    checks = emptyList(),
                    logs = logsState,
                    knownHosts = emptyList(),
                    connectionState = ConnectionState.Disconnected,
                    onRunDiagnostics = {},
                    onClearLogs = { logsState = emptyList() },
                    onRemoveKnownHost = { _, _ -> },
                    onNotify = {},
                    isAdminMode = false,
                    consoleLogMode = mode,
                    consoleSessionHeader = header,
                    onConsoleLogModeChange = { mode = it }
                )
            }
        }

        // Session header visible initially
        composeRule.onNodeWithTag("console_session_header").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("OperadoraDemo", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("CONECTADO", substring = true).fetchSemanticsNodes().isNotEmpty())
        // DEBUG entry hidden in SIMPLE mode
        assertTrue(composeRule.onAllNodesWithText("SSH_CHANNEL_OPEN", substring = true).fetchSemanticsNodes().isEmpty())

        // Switch to DEV -> DEBUG line becomes visible (without raw IP)
        composeRule.onNodeWithTag("console_mode_dev").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("SSH_CHANNEL_OPEN", substring = true).fetchSemanticsNodes().isNotEmpty())

        // Clear logs -> empty state shows, BUT persistent session header MUST survive and remain copyable
        composeRule.onNodeWithTag("console_clear_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("console_empty_state").assertIsDisplayed()
        composeRule.onNodeWithTag("console_session_header").assertIsDisplayed()

        composeRule.onNodeWithTag("console_copy_button").performClick()
        composeRule.waitForIdle()
        val copiedAfterClear = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(copiedAfterClear.contains("AIO Tunnel VPN v1.0.0"))
        assertTrue(copiedAfterClear.contains("OperadoraDemo"))
        assertTrue(copiedAfterClear.contains("Local IP 10.0.0.15"))
        assertTrue(copiedAfterClear.contains("DNS primario:"))
        assertTrue(copiedAfterClear.contains("DNS secundario:"))
        assertFalse(copiedAfterClear.contains("IP TUN"))
    }

    @Test
    fun `consoleLogMode persists in DataStore, does not interfere with DNS_DEFAULTS_MIGRATED_V1, and survives factory UI reset`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SettingsDataStore(context, hasExistingProfiles = { false })

        // Writing CONSOLE_LOG_MODE before migration must NOT be misclassified as a legacy install
        store.seedRawPreferencesForTesting(clearFirst = true) { prefs ->
            prefs[SettingsDataStore.Keys.CONSOLE_LOG_MODE] = ConsoleLogMode.DEV.name
        }
        store.ensureDnsDefaultsMigrated()

        val migrated = store.settingsFlow.first()
        assertEquals(ConsoleLogMode.DEV, migrated.consoleLogMode)
        assertEquals(DnsMode.SYSTEM_DEFAULT, migrated.defaultDnsMode)

        // Unknown/corrupt enum falls back to SIMPLE
        store.seedRawPreferencesForTesting(clearFirst = false) { prefs ->
            prefs[SettingsDataStore.Keys.CONSOLE_LOG_MODE] = "INVALID_MODE"
        }
        assertEquals(ConsoleLogMode.SIMPLE, store.settingsFlow.first().consoleLogMode)

        // restoreFactoryUiDefaults preserves consoleLogMode
        store.updateSettings { it.copy(consoleLogMode = ConsoleLogMode.DEV) }
        val resetUi = store.settingsFlow.first().restoreFactoryUiDefaults()
        assertEquals(ConsoleLogMode.DEV, resetUi.consoleLogMode)
    }

    @Test
    fun `auth failures project Servidor vencido in SIMPLE and DEV, trigger immediate banner, and stay out of 6-failure counter`() {
        val authSequenceLogs = listOf(
            LogEntry(1L, 1000L, LogLevel.INFO, "Conn", "EXPLICIT_CONNECT epoch=1 profile=Test"),
            LogEntry(2L, 1100L, LogLevel.ERROR, "SSH", "Error estableciendo túnel SSH"),
            LogEntry(3L, 1200L, LogLevel.ERROR, "AioVpn", "Conexión fallida para Test: Auth fail"),
            LogEntry(4L, 1300L, LogLevel.WARN, "Reconn", "RECONNECT_ATTEMPT_FAILED attempt=1 reason=USERAUTH fail"),
            LogEntry(5L, 1400L, LogLevel.ERROR, "SOCKS5", "Autenticación SOCKS5 fallida"),
            LogEntry(6L, 1500L, LogLevel.ERROR, "SSH", "Permission denied (publickey)"),
            LogEntry(7L, 1600L, LogLevel.ERROR, "SSH", "Auth cancel")
        )
        val authEval = ConsoleLogProjector.evaluateFailures(
            rawLogs = authSequenceLogs,
            connectionState = ConnectionState.Error(ConsoleLogProjector.SERVER_EXPIRED_MESSAGE, recoverable = false),
            readOnlyCoordinatorFailures = 0
        )
        assertTrue(authEval.lastFailureWasAuth)
        assertEquals(0, authEval.consecutiveRecoverableFailures)
        assertTrue("Auth expiration must immediately trigger suggestion banner", authEval.shouldSuggestReport)

        listOf(3, 4, 5, 6).forEach { idx ->
            val simpleProj = ConsoleLogProjector.projectEntry(authSequenceLogs[idx], ConsoleLogMode.SIMPLE, isAdminMode = false)
            val devProj = ConsoleLogProjector.projectEntry(authSequenceLogs[idx], ConsoleLogMode.DEV, isAdminMode = true)
            assertEquals(ConsoleFailureCategory.AUTH_FAILURE, simpleProj?.failureCategory)
            assertEquals(ConsoleLogProjector.SERVER_EXPIRED_MESSAGE, simpleProj?.message)
            assertEquals(ConsoleFailureCategory.AUTH_FAILURE, devProj?.failureCategory)
            assertEquals(ConsoleLogProjector.SERVER_EXPIRED_MESSAGE, devProj?.message)
        }

        // Ensure engine error + RECONNECT_ATTEMPT_FAILED in the same cycle counts once (not twice!)
        val fiveAttemptsLogs = mutableListOf(
            LogEntry(10L, 2000L, LogLevel.INFO, "Conn", "EXPLICIT_CONNECT epoch=2 profile=Test")
        )
        for (attempt in 1..5) {
            fiveAttemptsLogs.add(LogEntry(10L + attempt * 3L, 2000L + attempt * 100L, LogLevel.INFO, "Reconn", "RECONNECT_BACKOFF attempt=$attempt delay=1000ms reason=NETWORK_LOSS"))
            fiveAttemptsLogs.add(LogEntry(11L + attempt * 3L, 2010L + attempt * 100L, LogLevel.ERROR, "SSH", "Error estableciendo túnel SSH"))
            fiveAttemptsLogs.add(LogEntry(12L + attempt * 3L, 2020L + attempt * 100L, LogLevel.WARN, "Reconn", "RECONNECT_ATTEMPT_FAILED attempt=$attempt reason=connect timed out"))
        }
        val fiveEval = ConsoleLogProjector.evaluateFailures(fiveAttemptsLogs, ConnectionState.Reconnecting("Test", 5, "timeout"))
        assertEquals(5, fiveEval.consecutiveRecoverableFailures)
        assertFalse(fiveEval.shouldSuggestReport)

        // 6th failure crosses threshold
        val sixAttemptsLogs = fiveAttemptsLogs + listOf(
            LogEntry(40L, 3000L, LogLevel.INFO, "Reconn", "RECONNECT_BACKOFF attempt=6 delay=2000ms reason=NETWORK_LOSS"),
            LogEntry(41L, 3020L, LogLevel.WARN, "Reconn", "RECONNECT_ATTEMPT_FAILED attempt=6 reason=connect timed out")
        )
        val sixEval = ConsoleLogProjector.evaluateFailures(sixAttemptsLogs, ConnectionState.Reconnecting("Test", 6, "timeout"))
        assertEquals(6, sixEval.consecutiveRecoverableFailures)
        assertTrue(sixEval.shouldSuggestReport)
        assertEquals("epoch_2", sixEval.sequenceKey)

        // CONECTADO / Connected resets immediately
        val connectedEval = ConsoleLogProjector.evaluateFailures(
            rawLogs = sixAttemptsLogs,
            connectionState = ConnectionState.Connected("id1", "Test", TunnelProtocol.SSH, "1.1.1.1:22", connectedSinceMillis = 5000L)
        )
        assertEquals(0, connectedEval.consecutiveRecoverableFailures)
        assertFalse(connectedEval.shouldSuggestReport)

        // New session epoch starts a fresh sequence key
        val nextSessionLogs = sixAttemptsLogs + listOf(
            LogEntry(50L, 6000L, LogLevel.INFO, "Conn", "EXPLICIT_CONNECT epoch=3 profile=Test"),
            LogEntry(51L, 6100L, LogLevel.WARN, "Reconn", "RECONNECT_ATTEMPT_FAILED attempt=1 reason=timeout")
        )
        val nextSessionEval = ConsoleLogProjector.evaluateFailures(nextSessionLogs, ConnectionState.Reconnecting("Test", 1, "timeout"))
        assertEquals(1, nextSessionEval.consecutiveRecoverableFailures)
        assertFalse(nextSessionEval.shouldSuggestReport)
        assertEquals("epoch_3", nextSessionEval.sequenceKey)
    }

    @Test
    fun `auth failure triggers immediate non-recoverable cutoff in ReconnectCoordinator and ConnectionManager with zero retries`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var lastState: ConnectionState = ConnectionState.Disconnected
            var watchdogStopped = false
            val coordinator = ReconnectCoordinator(
                scope = scope,
                delayFn = { /* no-op */ },
                jitterProvider = { 0L },
                hasValidConnectivity = { true },
                shouldAutoReconnect = { true },
                onStateUpdate = { lastState = it },
                onStopWatchdog = { watchdogStopped = true }
            )

            var executorCalls = 0
            coordinator.registerExecutor { _, _, _, _, _ ->
                executorCalls++
                ReconnectOutcome.Failed(ReconnectCoordinator.SERVER_EXPIRED_MESSAGE, recoverable = false)
            }

            coordinator.onExplicitConnect("p1", "ServerVIP")
            coordinator.requestReconnect(
                reason = ReconnectReason.TRANSPORT_DEAD,
                expectedEpoch = coordinator.currentEpoch,
                profileId = "p1",
                profileName = "ServerVIP"
            )

            assertEquals(1, executorCalls)
            assertFalse(coordinator.isReconnecting)
            assertFalse(coordinator.isAwaitingNetworkResume)
            assertEquals(0, coordinator.currentConsecutiveFailures)
            assertTrue(watchdogStopped)
            assertEquals(
                ConnectionState.Error(ReconnectCoordinator.SERVER_EXPIRED_MESSAGE, recoverable = false),
                lastState
            )

            // Also verify throwing SshAuthenticationExpiredException aborts immediately
            executorCalls = 0
            coordinator.registerExecutor { _, _, _, _, _ ->
                executorCalls++
                throw SshAuthenticationExpiredException(cause = RuntimeException("Auth fail"))
            }
            coordinator.onExplicitConnect("p1", "ServerVIP")
            coordinator.requestReconnect(
                reason = ReconnectReason.TRANSPORT_DEAD,
                expectedEpoch = coordinator.currentEpoch,
                profileId = "p1",
                profileName = "ServerVIP"
            )
            assertEquals(1, executorCalls)
            assertEquals(
                ConnectionState.Error(ReconnectCoordinator.SERVER_EXPIRED_MESSAGE, recoverable = false),
                lastState
            )

            // Verify ConnectionManager stops immediately without scheduling reconnects on auth failure
            val connMgr = ConnectionManager(context)
            connMgr.handleUnexpectedDisconnectOrFailure(
                profileId = "p1",
                profileName = "ServerVIP",
                reason = "USERAUTH fail",
                expectedEpoch = connMgr.reconnectCoordinator.currentEpoch,
                initialFailure = true,
                reconnectReason = ReconnectReason.CONNECTION_FAILED,
                recoverable = false
            )
            assertFalse(connMgr.reconnectCoordinator.isReconnecting)
            assertEquals(0, connMgr.reconnectCoordinator.currentConsecutiveFailures)
            assertEquals(
                ConnectionState.Error(ReconnectCoordinator.SERVER_EXPIRED_MESSAGE, recoverable = false),
                connMgr.connectionState.value
            )
            assertTrue(SshTunnelEngine.isAuthenticationFailure(SshAuthenticationExpiredException()))
            assertTrue(SshTunnelEngine.isAuthenticationFailure(RuntimeException("Permission denied (publickey)")))
            assertFalse(SshTunnelEngine.isAuthenticationFailure(RuntimeException("SocketTimeoutException: connect timed out")))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mainViewModel manages 6-failure banner dismissal per sequence, resets on new session, and survives log clear`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<AioTunnelApplication>()
        val vm = MainViewModel(app)
        val mainLooperShadow = shadowOf(Looper.getMainLooper())
        runCatching { app.startupInitJob.join() }
        repeat(5) {
            delay(20)
            mainLooperShadow.idle()
        }
        kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            while (vm.isSyncingCatalog.value) {
                delay(20)
                mainLooperShadow.idle()
            }
        }
        AppLogger.clear()
        mainLooperShadow.idle()

        // Emit EXPLICIT_CONNECT + 6 consecutive recoverable failures
        AppLogger.info("Conn", "EXPLICIT_CONNECT epoch=10 profile=NodeA")
        for (i in 1..6) {
            AppLogger.info("Reconn", "RECONNECT_BACKOFF attempt=$i delay=1000ms reason=TIMEOUT")
            AppLogger.warn("Reconn", "RECONNECT_ATTEMPT_FAILED attempt=$i reason=connect timed out")
        }

        var appeared = false
        repeat(40) {
            mainLooperShadow.idle()
            if (vm.showSixFailureBanner.value) {
                appeared = true
                return@repeat
            }
            delay(25)
        }
        assertTrue("Expected 6-failure banner to appear", appeared)

        // Dismiss banner and trigger attempt 7 in the SAME sequence -> banner MUST NOT reappear
        vm.dismissSixFailureBanner()
        mainLooperShadow.idle()
        assertFalse(vm.showSixFailureBanner.value)
        AppLogger.info("Reconn", "RECONNECT_BACKOFF attempt=7 delay=2000ms reason=TIMEOUT")
        AppLogger.warn("Reconn", "RECONNECT_ATTEMPT_FAILED attempt=7 reason=connect timed out")
        repeat(5) {
            mainLooperShadow.idle()
            delay(20)
        }
        assertFalse("Banner must remain dismissed during same sequence on attempt 7", vm.showSixFailureBanner.value)

        // Clear logs -> session header remains non-empty and valid
        vm.clearLogs()
        repeat(4) {
            mainLooperShadow.idle()
            delay(20)
        }
        assertTrue(vm.logs.value.isEmpty())
        assertTrue(vm.consoleSessionHeader.value.appVersionLabel.isNotBlank())
        assertNull(vm.consoleSessionHeader.value.tunIpAddress)

        // Start a brand-new session epoch and trigger 6 failures -> banner MUST appear again
        AppLogger.info("Conn", "EXPLICIT_CONNECT epoch=11 profile=NodeB")
        for (i in 1..6) {
            AppLogger.info("Reconn", "RECONNECT_BACKOFF attempt=$i delay=1000ms reason=TIMEOUT")
            AppLogger.warn("Reconn", "RECONNECT_ATTEMPT_FAILED attempt=$i reason=connect timed out")
        }
        var reappearedInNewSession = false
        repeat(40) {
            mainLooperShadow.idle()
            if (vm.showSixFailureBanner.value) {
                reappearedInNewSession = true
                return@repeat
            }
            delay(25)
        }
        assertTrue("Expected 6-failure banner to reappear on a new failure sequence", reappearedInNewSession)
    }

    @Test
    fun `terminal text formatter highlights valid IPs green underlined, 200 OK and CONECTADO green, retries amber, never DESCONECTADO or redacted`() {
        val tsColor = Color.Gray
        val baseColor = Color.White
        val green = TerminalTextFormatter.DarkGreenHighlight
        val amber = TerminalTextFormatter.DarkAmberHighlight

        val ipAnnotated = TerminalTextFormatter.formatTerminalLine(
            timestamp = "12:34:56",
            body = "Local IP 192.168.1.45",
            timestampColor = tsColor,
            baseColor = baseColor,
            greenColor = green,
            amberColor = amber
        )
        assertTrue(
            ipAnnotated.spanStyles.any {
                it.item.color == green &&
                    it.item.textDecoration == TextDecoration.Underline &&
                    ipAnnotated.text.substring(it.start, it.end) == "192.168.1.45"
            }
        )

        val okAnnotated = TerminalTextFormatter.formatTerminalLine(
            timestamp = "12:34:57",
            body = "Conectando... 200 OK",
            timestampColor = tsColor,
            baseColor = baseColor,
            greenColor = green,
            amberColor = amber
        )
        assertTrue(
            okAnnotated.spanStyles.any {
                it.item.color == green &&
                    okAnnotated.text.substring(it.start, it.end) == "200 OK"
            }
        )

        val retryAnnotated = TerminalTextFormatter.formatTerminalLine(
            timestamp = "12:34:58",
            body = "Intentando.. (Intento 2/6)",
            timestampColor = tsColor,
            baseColor = baseColor,
            greenColor = green,
            amberColor = amber
        )
        assertTrue(
            retryAnnotated.spanStyles.any {
                it.item.color == amber &&
                    retryAnnotated.text.substring(it.start, it.end) == "Intentando.. (Intento 2/6)"
            }
        )

        val disconnectedAnnotated = TerminalTextFormatter.formatTerminalLine(
            timestamp = "12:34:59",
            body = "DESCONECTADO",
            timestampColor = tsColor,
            baseColor = baseColor,
            greenColor = green,
            amberColor = amber
        )
        assertFalse(disconnectedAnnotated.spanStyles.any { it.item.color == green })

        val redactedAnnotated = TerminalTextFormatter.formatTerminalLine(
            timestamp = "12:35:00",
            body = "Error conectando hacia ${ClientLogSanitizer.REDACTED_MARKER}",
            timestampColor = tsColor,
            baseColor = baseColor,
            greenColor = green,
            amberColor = amber
        )
        assertFalse(redactedAnnotated.spanStyles.any { it.item.color == green })
    }

    @Test
    fun `session header formats separate IP TUN only when verifiable and banner shows auth expiration message`() {
        val headerWithTun = ConsoleSessionHeader(
            sessionTimestampMillis = 1_700_000_000_000L,
            appVersionLabel = "v1.0.0 (1) · Client",
            hardwareLabel = "samsung (SM-A546E)",
            androidOsLabel = "Android 14 API-34",
            networkTransportLabel = "5G",
            carrierName = "Claro",
            physicalIpAddress = "10.12.0.4",
            tunIpAddress = "10.89.0.2",
            connectionStateLabel = "CONECTADO"
        )
        val linesWithTun = headerWithTun.toTerminalHeaderLines()
        assertEquals(7, linesWithTun.size)
        assertTrue(linesWithTun.any { it.endsWith("Local IP 10.12.0.4") })
        assertTrue(linesWithTun.any { it.endsWith("CONECTADO") })
        assertTrue(linesWithTun.any { it.contains("DNS primario:") })
        assertTrue(linesWithTun.any { it.contains("DNS secundario:") })

        val headerAttemptNoCarrier = headerWithTun.copy(
            carrierName = null,
            networkTransportLabel = "Wi-Fi",
            tunIpAddress = null,
            connectionStateLabel = "INTENTANDO",
            attemptCount = 4
        )
        val linesAttempt = headerAttemptNoCarrier.toTerminalHeaderLines()
        assertEquals(7, linesAttempt.size)
        assertTrue(linesAttempt.any { it.endsWith("] Wi-Fi") })
        assertTrue(linesAttempt.any { it.endsWith("INTENTANDO por 4") })
        assertTrue(linesAttempt.any { it.contains("DNS primario:") })
        assertTrue(linesAttempt.any { it.contains("DNS secundario:") })

        val context = ApplicationProvider.getApplicationContext<Context>()
        val snap = ConsoleEnvironmentReader.readSnapshot(context, ConnectionState.Disconnected, isAdminMode = false)
        assertNull(snap.tunIpAddress)
        assertTrue(snap.appVersionLabel.contains("Client"))

        var bannerVisible by mutableStateOf(true)
        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Error(ConsoleLogProjector.SERVER_EXPIRED_MESSAGE, recoverable = false),
                    profiles = emptyList(),
                    selectedProfile = null,
                    sessionDurationSeconds = 0L,
                    isRefreshingExitIp = false,
                    onToggleConnection = {},
                    onSelectProfile = {},
                    onRefreshExitIp = {},
                    onOpenServers = {},
                    onOpenCreateConfig = {},
                    onOpenConsole = {},
                    onDismissError = {},
                    isAdminMode = false,
                    showSixFailureBanner = bannerVisible,
                    isAuthFailureBanner = true,
                    onDismissSixFailureBanner = { bannerVisible = false }
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_tab_log").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dashboard_log_six_failure_banner").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Este servidor venció o dejó de funcionar", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        )
        composeRule.onNodeWithTag("dashboard_log_six_failure_dismiss_button").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("dashboard_log_six_failure_banner").fetchSemanticsNodes().isEmpty())
    }
}
