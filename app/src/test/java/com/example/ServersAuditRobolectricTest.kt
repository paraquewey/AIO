package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import com.example.data.security.CloudAdminConfig
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.presentation.servers.PublishCatalogDialog
import com.example.presentation.servers.ServersScreen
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
class ServersAuditRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleProfiles(): List<TunnelProfile> {
        val now = System.currentTimeMillis()
        return listOf(
            TunnelProfile(
                id = "p1",
                serverNumber = 1,
                name = "MX Ultra 4G",
                protocol = TunnelProtocol.SSH,
                host = "hidden-mx.secret.org",
                port = 443,
                category = "Personal 4G",
                healthStatus = ServerHealthStatus.WORKING,
                lastLatencyMs = 84L,
                createdAtMillis = now - 7_200_000L,
                updatedAtMillis = now - 3_600_000L,
                editCount = 2
            ),
            TunnelProfile(
                id = "p2",
                serverNumber = 5,
                name = "US Gaming",
                protocol = TunnelProtocol.HTTPS_PROXY,
                host = "hidden-us.secret.org",
                port = 8443,
                category = "Gaming",
                isFavorite = true,
                healthStatus = ServerHealthStatus.FAILED,
                healthFailureReason = "Timeout",
                createdAtMillis = now - 1_200_000L,
                updatedAtMillis = now - 1_200_000L,
                editCount = 0
            )
        )
    }

    @Test
    fun `client mode hides host and port while filtering by health status and dynamic category`() {
        val list = sampleProfiles()
        composeRule.setContent {
            AioTunnelTheme {
                ServersScreen(
                    profiles = list,
                    selectedProfileId = "p1",
                    isMeasuringLatency = false,
                    onSelectProfile = {},
                    onToggleFavorite = {},
                    onProbeAllVisible = {},
                    onSelectBestServer = {},
                    onAddProfile = {},
                    isAdminMode = false
                )
            }
        }

        // Verify #05, #01 and health badges appear, and raw host:port is completely hidden in Client mode
        composeRule.onNodeWithTag("servers_lazy_column").performScrollToNode(hasTestTag("server_card_p2"))
        composeRule.onNodeWithTag("server_card_p2").assertIsDisplayed()
        composeRule.onAllNodesWithText("#05").fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
        composeRule.onNodeWithTag("servers_lazy_column").performScrollToNode(hasTestTag("server_card_p1"))
        composeRule.onNodeWithTag("server_card_p1").assertIsDisplayed()
        composeRule.onAllNodesWithText("#01").fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
        assertTrue(composeRule.onAllNodesWithTag("server_host_p1").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("hidden-mx.secret.org", substring = true).fetchSemanticsNodes().isEmpty())

        // Filter by "Sirve" -> p1 visible, p2 hidden
        composeRule.onNodeWithTag("servers_lazy_column").performScrollToNode(hasTestTag("servers_filter_working"))
        composeRule.onNodeWithTag("servers_filter_working").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("server_card_p1").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithTag("server_card_p2").fetchSemanticsNodes().isEmpty())

        // Filter by "No sirve" -> p2 visible, p1 hidden
        composeRule.onNodeWithTag("servers_filter_failed").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("server_card_p2").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithTag("server_card_p1").fetchSemanticsNodes().isEmpty())

        // Reset to Todos & filter by dynamic category "Personal 4G"
        composeRule.onNodeWithTag("servers_filter_all").performClick()
        composeRule.onNodeWithTag("servers_category_chip_Personal 4G").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("server_card_p1").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithTag("server_card_p2").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `publish catalog dialog defaults onlyWorkingServers on when failed servers exist`() {
        val list = sampleProfiles()
        var confirmedOnlyWorking: Boolean? = null

        composeRule.setContent {
            AioTunnelTheme {
                PublishCatalogDialog(
                    profiles = list,
                    config = CloudAdminConfig(githubPat = "ghp_test"),
                    onOpenCloudConfig = {},
                    onConfirmPublish = { _, _, onlyWorking -> confirmedOnlyWorking = onlyWorking },
                    onDismiss = {}
                )
            }
        }

        composeRule.onNodeWithText("Incluir solo servidores que sirven (Recomendado)").assertIsDisplayed()
        composeRule.onNodeWithTag("publish_only_working_switch").assertIsOn()
        composeRule.onNodeWithTag("publish_confirm_button").performClick()
        composeRule.waitForIdle()

        assertTrue(confirmedOnlyWorking == true)
    }

    @Test
    fun `publish catalog dialog allows toggling off onlyWorkingServers to include all`() {
        val list = sampleProfiles()
        var confirmedOnlyWorking: Boolean? = null

        composeRule.setContent {
            AioTunnelTheme {
                PublishCatalogDialog(
                    profiles = list,
                    config = CloudAdminConfig(githubPat = "ghp_test"),
                    onOpenCloudConfig = {},
                    onConfirmPublish = { _, _, onlyWorking -> confirmedOnlyWorking = onlyWorking },
                    onDismiss = {}
                )
            }
        }

        composeRule.onNodeWithTag("publish_only_working_switch").performClick()
        composeRule.onNodeWithTag("publish_confirm_button").performClick()
        composeRule.waitForIdle()

        assertFalse(confirmedOnlyWorking!!)
    }
}
