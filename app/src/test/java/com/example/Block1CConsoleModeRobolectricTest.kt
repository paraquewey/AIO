package com.example

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.core.logger.AppLogger
import com.example.core.logger.ClientLogSanitizer
import com.example.core.logger.ConsoleEnvironmentReader
import com.example.core.logger.ConsoleFailureCategory
import com.example.core.logger.ConsoleLogProjector
import com.example.core.logger.ConsoleSessionHeader
import com.example.core.logger.IncrementalLogProjectionCache
import com.example.data.preferences.SettingsDataStore
import com.example.domain.models.AppSettings
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
import com.example.domain.models.DnsMode
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.presentation.dashboard.DashboardScreen
import com.example.presentation.diagnostics.DiagnosticsScreen
import com.example.presentation.state.MainViewModel
import com.example.ui.theme.AioTunnelTheme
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
    fun `single source projection differentiates simple and dev modes while preserving metrics and redacting client secrets`() {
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
                timestampMillis = 1_700_000_000_200L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Autenticando sesión SSH contra secret.vip-node.org:443 (usuario vip_user password=supersecret token=tok_9988) win=2097152 buf=65536"
            ),
            LogEntry(
                id = 4L,
                timestampMillis = 1_700_000_000_300L,
                level = LogLevel.INFO,
                tag = "Catalog",
                message = "GET catálogo (https://raw.githubusercontent.com/private/repo/main/catalog.json?token=ghp_abc123) Bearer my_secret_bearer"
            ),
            LogEntry(
                id = 5L,
                timestampMillis = 1_700_000_000_400L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Sesión SSH establecida contra 198.51.100.77:443 rtt=38ms"
            )
        )

        val simpleClient = ConsoleLogProjector.projectLogs(rawEntries, ConsoleLogMode.SIMPLE, isAdminMode = false)
        // DEBUG and SSH_CHANNEL_OPEN filtered out in SIMPLE mode
        assertFalse(simpleClient.any { it.id == 1L })
        assertTrue(simpleClient.any { it.message == "Iniciando túnel..." })
        assertTrue(simpleClient.any { it.message == "Autenticando sesión SSH..." })
        assertTrue(simpleClient.any { it.message == "Sesión SSH activa" })

        val devClient = ConsoleLogProjector.projectLogs(rawEntries, ConsoleLogMode.DEV, isAdminMode = false)
        // DEV retains DEBUG & technical metrics while redacting ALL sensitive values
        assertEquals(rawEntries.size, devClient.size)
        val channelDev = devClient.first { it.id == 1L }.message
        assertTrue(channelDev.contains("SSH_CHANNEL_OPEN"))
        assertTrue(channelDev.contains("win=2097152"))
        assertFalse(channelDev.contains("203.0.113.44"))

        val authDev = devClient.first { it.id == 3L }.message
        assertTrue(authDev.contains("win=2097152"))
        assertTrue(authDev.contains("buf=65536"))
        assertFalse(authDev.contains("secret.vip-node.org"))
        assertFalse(authDev.contains("vip_user"))
        assertFalse(authDev.contains("supersecret"))
        assertFalse(authDev.contains("tok_9988"))
        assertTrue(authDev.contains(ClientLogSanitizer.REDACTED_MARKER))

        val catalogDev = devClient.first { it.id == 4L }.message
        assertFalse(catalogDev.contains("raw.githubusercontent.com"))
        assertFalse(catalogDev.contains("ghp_abc123"))
        assertFalse(catalogDev.contains("my_secret_bearer"))
        assertTrue(catalogDev.contains(ClientLogSanitizer.REDACTED_MARKER))

        // Admin DEV retains host/IP telemetry
        val devAdmin = ConsoleLogProjector.projectLogs(rawEntries, ConsoleLogMode.DEV, isAdminMode = true)
        assertTrue(devAdmin.first { it.id == 5L }.message.contains("198.51.100.77:443"))

        // Incremental cache returns matching results and reacts to mode switches cleanly
        val cache = IncrementalLogProjectionCache()
        assertEquals(simpleClient, cache.project(rawEntries, ConsoleLogMode.SIMPLE, isAdminMode = false))
        assertEquals(devClient, cache.project(rawEntries, ConsoleLogMode.DEV, isAdminMode = false))
    }

    @Test
    fun `client sanitization holds across UI, Copy, and Export in both SIMPLE and DEV for Dashboard and Diagnostics`() {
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
            appVersionLabel = "v1.0.0 · Client",
            deviceLabel = "Samsung Galaxy A54 · Android 14",
            networkTransportLabel = "Wi-Fi",
            carrierName = null,
            physicalIpAddress = "192.168.1.45",
            tunIpAddress = null,
            connectionStateLabel = "Inactivo"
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

        // Verify SIMPLE UI hides secrets and shows persistent header + IPs
        composeRule.onNodeWithTag("dashboard_log_session_header").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("IP física: 192.168.1.45 · IP TUN: No disponible", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("jump.secret-host.io", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("topsecretpass", substring = true).fetchSemanticsNodes().isEmpty())

        // Verify SIMPLE Copy & Export
        composeRule.onNodeWithTag("dashboard_log_copy_button").performClick()
        composeRule.waitForIdle()
        val copiedSimple = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(copiedSimple.contains("Modo de consola: Sencillo"))
        assertTrue(copiedSimple.contains("IP física: 192.168.1.45"))
        assertTrue(copiedSimple.contains("IP TUN: No disponible"))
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
        assertTrue(copiedDev.contains("Modo de consola: Dev"))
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
                LogEntry(2L, 1_700_000_001_000L, LogLevel.INFO, "SSH", "Sesión SSH establecida contra 203.0.113.55:443")
            )
        )
        var mode by mutableStateOf(ConsoleLogMode.SIMPLE)
        val header = ConsoleSessionHeader(
            sessionTimestampMillis = 1_700_000_000_000L,
            appVersionLabel = "v1.0.0 · Client",
            deviceLabel = "Pixel · Android 14",
            networkTransportLabel = "Móvil 4G",
            carrierName = "OperadoraDemo",
            physicalIpAddress = "10.0.0.15",
            tunIpAddress = null,
            connectionStateLabel = "Inactivo"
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
        assertTrue(composeRule.onAllNodesWithText("Sesión SSH activa", substring = true).fetchSemanticsNodes().isNotEmpty())
        // DEBUG entry hidden in SIMPLE mode
        assertTrue(composeRule.onAllNodesWithText("SSH_CHANNEL_OPEN", substring = true).fetchSemanticsNodes().isEmpty())

        // Switch to DEV -> DEBUG line becomes visible (without raw IP)
        composeRule.onNodeWithTag("console_mode_dev").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("SSH_CHANNEL_OPEN", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("203.0.113.55", substring = true).fetchSemanticsNodes().isEmpty())

        // Clear logs -> empty state shows, BUT persistent session header MUST survive and remain copyable
        composeRule.onNodeWithTag("console_clear_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("console_empty_state").assertIsDisplayed()
        composeRule.onNodeWithTag("console_session_header").assertIsDisplayed()

        composeRule.onNodeWithTag("console_copy_button").performClick()
        composeRule.waitForIdle()
        val copiedAfterClear = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(copiedAfterClear.contains("=== SESIÓN AIO TUNNEL ==="))
        assertTrue(copiedAfterClear.contains("IP física: 10.0.0.15"))
        assertTrue(copiedAfterClear.contains("IP TUN: No disponible"))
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
    fun `auth failures are excluded from 6-failure counter and 6 recoverable failures show banner once per sequence`() {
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
            connectionState = ConnectionState.Error("Auth fail"),
            readOnlyCoordinatorFailures = 0
        )
        assertTrue(authEval.lastFailureWasAuth)
        assertEquals(0, authEval.consecutiveRecoverableFailures)
        assertFalse(authEval.shouldSuggestReport)
        assertEquals(
            ConsoleFailureCategory.AUTH_FAILURE,
            ConsoleLogProjector.projectEntry(authSequenceLogs[3], ConsoleLogMode.SIMPLE, isAdminMode = false)?.failureCategory
        )
        val projectedAuthMsg = ConsoleLogProjector.projectEntry(authSequenceLogs[3], ConsoleLogMode.SIMPLE, isAdminMode = false)?.message.orEmpty()
        assertTrue(projectedAuthMsg.contains("autenticación", ignoreCase = true))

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

        // Connected resets immediately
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
    fun `mainViewModel manages 6-failure banner dismissal per sequence, resets on new session, and survives log clear`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<AioTunnelApplication>()
        val vm = MainViewModel(app)
        AppLogger.clear()

        val mainLooperShadow = shadowOf(Looper.getMainLooper())
        mainLooperShadow.idle()

        // Emit EXPLICIT_CONNECT + 6 consecutive recoverable failures
        AppLogger.info("Conn", "EXPLICIT_CONNECT epoch=10 profile=NodeA")
        for (i in 1..6) {
            AppLogger.info("Reconn", "RECONNECT_BACKOFF attempt=$i delay=1000ms reason=TIMEOUT")
            AppLogger.warn("Reconn", "RECONNECT_ATTEMPT_FAILED attempt=$i reason=connect timed out")
        }

        // Wait briefly for Dispatchers.Default + MainLooper flow collection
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
    fun `banner UI dismissal hides banner and local environment reader returns null tun ip when unverifiable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snap = ConsoleEnvironmentReader.readSnapshot(context, ConnectionState.Disconnected, isAdminMode = false)
        assertNull(snap.tunIpAddress)
        assertTrue(snap.appVersionLabel.contains("Client"))

        var bannerVisible by mutableStateOf(true)
        composeRule.setContent {
            AioTunnelTheme {
                DashboardScreen(
                    connectionState = ConnectionState.Disconnected,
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
                    onDismissSixFailureBanner = { bannerVisible = false }
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_tab_log").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dashboard_log_six_failure_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_log_six_failure_dismiss_button").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("dashboard_log_six_failure_banner").fetchSemanticsNodes().isEmpty())
    }
}
