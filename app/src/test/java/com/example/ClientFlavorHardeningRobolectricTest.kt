package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.core.logger.ClientLogSanitizer
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
import com.example.domain.models.DiagnosticCheckResult
import com.example.domain.models.DiagnosticStatus
import com.example.domain.models.DnsLeakReport
import com.example.domain.models.LatencyStabilityState
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
import com.example.domain.models.PortScannerState
import com.example.domain.models.SpeedTestState
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.presentation.analysis.AnalysisScreen
import com.example.presentation.dashboard.DashboardScreen
import com.example.presentation.diagnostics.DiagnosticsScreen
import com.example.ui.theme.AioTunnelTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClientFlavorHardeningRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `client log sanitizer masks payloads, headers, ssh users, and server endpoints`() {
        val rawPayload = "GET /ws HTTP/1.1[crlf]Host: bug.secretcdn.net[crlf]Upgrade: websocket[crlf][split]"
        val sanitizedPayload = ClientLogSanitizer.sanitizeMessage(rawPayload)
        assertFalse(sanitizedPayload.contains("bug.secretcdn.net"))
        assertFalse(sanitizedPayload.contains("Upgrade: websocket"))
        assertTrue(sanitizedPayload.contains(ClientLogSanitizer.REDACTED_MARKER))

        val authLog = ClientLogSanitizer.sanitizeMessage("Autenticando sesión SSH contra 198.51.100.77:443 (usuario vip_user)")
        assertFalse(authLog.contains("198.51.100.77"))
        assertFalse(authLog.contains("vip_user"))
        assertTrue(authLog.contains(ClientLogSanitizer.REDACTED_MARKER))

        val userAtHost = ClientLogSanitizer.sanitizeMessage("ssh://vipuser@secret-node.example.org:22 falló")
        assertFalse(userAtHost.contains("vipuser"))
        assertFalse(userAtHost.contains("secret-node.example.org"))
        assertTrue(userAtHost.contains(ClientLogSanitizer.REDACTED_MARKER))

        val sshEstablished = ClientLogSanitizer.sanitizeMessage("Sesión SSH establecida contra secret-node.example.org:443")
        assertFalse(sshEstablished.contains("secret-node.example.org"))
        assertTrue(sshEstablished.contains("Sesión SSH activa"))
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-port-420dpi")
    fun `diagnostics console hides sensitive endpoints and payloads in client mode`() {
        val now = System.currentTimeMillis()
        val sensitiveLogs = listOf(
            LogEntry(
                id = 1L,
                timestampMillis = now,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Iniciando sesión SSH"
            ),
            LogEntry(
                id = 2L,
                timestampMillis = now + 50L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "Sondeando endpoint https://hidden-bug.example.com/check contra 203.0.113.55:443 (token=secret_tok)"
            ),
            LogEntry(
                id = 3L,
                timestampMillis = now + 100L,
                level = LogLevel.INFO,
                tag = "SSH",
                message = "CONECTADO"
            )
        )
        val checks = listOf(
            DiagnosticCheckResult(
                id = "server_probe",
                title = "Salida del túnel (203.0.113.55:443)",
                status = DiagnosticStatus.PASSED,
                summary = "Endpoint hidden-node.example.org operativo"
            )
        )
        val knownHosts = listOf(
            SshHostKeyStore.KnownHostRecord(
                endpoint = "203.0.113.55:443",
                keyType = "ssh-ed25519",
                sha256Fingerprint = "SHA256:abcdef123456",
                trustedAtMillis = now
            )
        )

        composeRule.setContent {
            AioTunnelTheme {
                DiagnosticsScreen(
                    checks = checks,
                    logs = sensitiveLogs,
                    knownHosts = knownHosts,
                    connectionState = ConnectionState.Connected(
                        profileId = "p1",
                        profileName = "Nodo VIP",
                        protocol = TunnelProtocol.SSH,
                        serverEndpoint = "203.0.113.55:443"
                    ),
                    onRunDiagnostics = {},
                    onClearLogs = {},
                    onRemoveKnownHost = { _, _ -> },
                    onNotify = {},
                    isAdminMode = false,
                    consoleLogMode = ConsoleLogMode.SIMPLE
                )
            }
        }

        assertTrue(composeRule.onAllNodesWithText("hidden-bug.example.com", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("203.0.113.55", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("secret_tok", substring = true).fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("Iniciando session SSH", substring = true, useUnmergedTree = true).assertExists()
        composeRule.onAllNodesWithText("CONECTADO", substring = true).fetchSemanticsNodes().let {
            assertTrue(it.isNotEmpty())
        }
        composeRule.onNodeWithText(ClientLogSanitizer.REDACTED_MARKER, substring = true, useUnmergedTree = true).assertExists()

        // Open sandwich menu and ensure checks + knownHosts also mask endpoint IPs/domains
        composeRule.onNodeWithTag("console_menu_button").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("203.0.113.55", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("hidden-node.example.org", substring = true).fetchSemanticsNodes().isEmpty())
        composeRule.onAllNodesWithText("SHA256:abcdef123456", substring = true).fetchSemanticsNodes().let {
            assertTrue(it.isNotEmpty())
        }
    }

    @Test
    fun `analysis screen hides bug host scanner in client mode while keeping speed and stability`() {
        val sampleProfile = TunnelProfile(
            id = "p1",
            name = "Nodo MX",
            protocol = TunnelProtocol.SSH,
            host = "origin-secret.example.net",
            port = 443
        )
        composeRule.setContent {
            AioTunnelTheme {
                AnalysisScreen(
                    connectionState = ConnectionState.Disconnected,
                    selectedProfile = sampleProfile,
                    speedTestState = SpeedTestState(),
                    stabilityState = LatencyStabilityState(),
                    portScannerState = PortScannerState(),
                    dnsLeakReport = DnsLeakReport(),
                    onRunSpeedTest = {},
                    onRunStabilityTest = {},
                    onRunPortScan = {},
                    onRunDnsAudit = {},
                    isAdminMode = false
                )
            }
        }

        composeRule.onNodeWithTag("analysis_speed_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("analysis_stability_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("analysis_dns_audit_button").performScrollTo().assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("analysis_port_scan_button").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("analysis_porthost_input").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("origin-secret.example.net", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `dashboard shows auto syncing state on client first boot when profiles are empty`() {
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
                    isInitialClientSyncing = true
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_client_syncing_card").performScrollTo().assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Descargando servidores disponibles...")
                .fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(composeRule.onAllNodesWithTag("dashboard_create_first_profile_button").fetchSemanticsNodes().isEmpty())
    }
}
