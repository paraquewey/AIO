package com.example

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.example.core.logger.AppLogger
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import com.example.domain.models.SshAuthMethod
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.presentation.configs.ProfileEditorScreen
import com.example.ui.theme.AioTunnelTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Block2AProfileEditorRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        AppLogger.clear()
    }

    @After
    fun tearDown() {
        AppLogger.clear()
    }

    private fun sampleSshProfile(
        host: String = "orig.example.com",
        port: Int = 2222,
        username: String = "orig_user"
    ) = TunnelProfile(
        id = "profile-2a-1",
        name = "Nodo SSH 2A",
        protocol = TunnelProtocol.SSH,
        host = host,
        port = port,
        username = username,
        authMethod = SshAuthMethod.PRIVATE_KEY,
        udpgwPort = 7355,
        tlsEnabled = true,
        tlsServerName = "cdn.example.net",
        rawHttpPayload = ""
    )

    @Test
    fun `apply unified endpoint updates host port user password while preserving payload sni udpgw and zero logging`() {
        val samplePayload = "GET /ws HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf][crlf]"
        val initialProfile = sampleSshProfile()
        val initialSecrets = ProfileSecrets(
            password = "OldPassword",
            privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nKEY\n-----END OPENSSH PRIVATE KEY-----",
            rawHttpPayload = samplePayload
        )
        var savedProfile: TunnelProfile? = null
        var savedSecrets: ProfileSecrets? = null
        val newPassword = "  Cl@ve:Con Espacios 🔐  "

        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = initialProfile,
                    existingSecrets = initialSecrets,
                    secretsLoadState = SecretsLoadState.Loaded(initialSecrets),
                    expectedProfileId = initialProfile.id,
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { _, _ -> },
                    onSaveRequest = { profile, secrets, _ ->
                        savedProfile = profile
                        savedSecrets = secrets
                    },
                    onBack = {},
                    isAdminMode = true
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("unified_ssh_input")
            .performScrollTo()
            .performTextReplacement("[2001:db8::10]:8443@nuevo_user:$newPassword")
        composeRule.onNodeWithTag("apply_unified_ssh_button")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("unified_ssh_applied_hint").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("unified_ssh_error").assertDoesNotExist()

        composeRule.onNodeWithTag("editor_save_button").performClick()
        composeRule.waitForIdle()

        assertNotNull(savedProfile)
        assertEquals("2001:db8::10", savedProfile?.host)
        assertEquals(8443, savedProfile?.port)
        assertEquals("nuevo_user", savedProfile?.username)
        assertEquals(SshAuthMethod.PASSWORD, savedProfile?.authMethod)
        assertEquals("", savedProfile?.rawHttpPayload)
        assertEquals(initialProfile.tlsServerName, savedProfile?.tlsServerName)
        assertEquals(initialProfile.udpgwPort, savedProfile?.udpgwPort)
        assertEquals(initialProfile.tlsEnabled, savedProfile?.tlsEnabled)

        assertNotNull(savedSecrets)
        assertEquals(newPassword, savedSecrets?.password)
        assertEquals(samplePayload, savedSecrets?.rawHttpPayload)
        assertFalse(AppLogger.logs.value.any { it.message.contains("Cl@ve:Con Espacios") })
    }

    @Test
    fun `invalid unified input shows inline error without mutating existing fields or logging secret`() {
        val initialProfile = sampleSshProfile(
            host = "keep.example.com",
            port = 2200,
            username = "keep_user"
        )
        val initialSecrets = ProfileSecrets(password = "KeepSecret!77")
        var savedProfile: TunnelProfile? = null
        var savedSecrets: ProfileSecrets? = null
        val leakedSecretCandidate = "SHOULD_NEVER_APPEAR_IN_LOGS_999"

        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = initialProfile,
                    existingSecrets = initialSecrets,
                    secretsLoadState = SecretsLoadState.Loaded(initialSecrets),
                    expectedProfileId = initialProfile.id,
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { _, _ -> },
                    onSaveRequest = { profile, secrets, _ ->
                        savedProfile = profile
                        savedSecrets = secrets
                    },
                    onBack = {},
                    isAdminMode = true
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("unified_ssh_input")
            .performScrollTo()
            .performTextReplacement("2001:db8::1:443@bad@user:$leakedSecretCandidate")
        composeRule.onNodeWithTag("apply_unified_ssh_button")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        val errorNode = composeRule.onNodeWithTag("unified_ssh_error").performScrollTo()
        errorNode.assertIsDisplayed()
        val errorText = errorNode.fetchSemanticsNode().config[SemanticsProperties.Text]
            .joinToString("") { it.text }
        assertFalse(errorText.contains(leakedSecretCandidate))

        composeRule.onNodeWithTag("editor_save_button").performClick()
        composeRule.waitForIdle()

        assertEquals("keep.example.com", savedProfile?.host)
        assertEquals(2200, savedProfile?.port)
        assertEquals("keep_user", savedProfile?.username)
        assertEquals(null, savedSecrets)
        assertFalse(AppLogger.logs.value.any { it.message.contains(leakedSecretCandidate) })
        assertFalse(AppLogger.logs.value.any { it.message.contains("KeepSecret!77") })
    }

    @Test
    fun `fill from fields formats IPv6 cleanly into unified input`() {
        val initialProfile = sampleSshProfile(
            host = "2001:db8::99",
            port = 443,
            username = "alice"
        )
        val initialSecrets = ProfileSecrets(password = "Pw:123 ")

        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = initialProfile,
                    existingSecrets = initialSecrets,
                    secretsLoadState = SecretsLoadState.Loaded(initialSecrets),
                    expectedProfileId = initialProfile.id,
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { _, _ -> },
                    onBack = {},
                    isAdminMode = true
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("fill_unified_ssh_button")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        val inputText = composeRule.onNodeWithTag("unified_ssh_input")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("[2001:db8::99]:443@alice:Pw:123 ", inputText)
    }

    @Test
    fun `defensive client guard hides unified ssh card when not admin mode`() {
        val initialProfile = sampleSshProfile()
        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = initialProfile,
                    existingSecrets = ProfileSecrets(password = "secret"),
                    secretsLoadState = SecretsLoadState.Loaded(ProfileSecrets(password = "secret")),
                    expectedProfileId = initialProfile.id,
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { _, _ -> },
                    onBack = {},
                    isAdminMode = false
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("unified_ssh_card").assertDoesNotExist()
        composeRule.onNodeWithTag("unified_ssh_input").assertDoesNotExist()
    }
}
