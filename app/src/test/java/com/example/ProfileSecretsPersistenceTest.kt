package com.example

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.logger.AppLogger
import com.example.data.database.AioDatabase
import com.example.data.security.AtomicVaultWriter
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.SecretKeyProvider
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import com.example.domain.models.SshAuthMethod
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.repositories.ProfileRepository
import com.example.presentation.configs.ProfileEditorScreen
import com.example.ui.theme.AioTunnelTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileSecretsPersistenceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class TestAesKeyProvider : SecretKeyProvider {
        private val key: SecretKey by lazy {
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
        override fun getOrCreateSecretKey(): SecretKey = key
    }

    private lateinit var context: Context
    private lateinit var db: AioDatabase
    private lateinit var vaultDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vaultDir = File(context.filesDir, "aio_vault")
        vaultDir.deleteRecursively()
        AppLogger.clear()
    }

    @After
    fun tearDown() {
        db.close()
        vaultDir.deleteRecursively()
        AppLogger.clear()
    }

    private fun createCryptoManager(
        keyProvider: SecretKeyProvider = TestAesKeyProvider(),
        writer: AtomicVaultWriter? = null
    ): KeystoreCryptoManager {
        return if (writer == null) {
            KeystoreCryptoManager(context, keyProvider)
        } else {
            KeystoreCryptoManager(context, keyProvider, writer)
        }
    }

    private fun buildProfile(
        id: String = UUID.randomUUID().toString(),
        name: String = "Servidor SSH",
        protocol: TunnelProtocol = TunnelProtocol.SSH,
        authMethod: SshAuthMethod = SshAuthMethod.PASSWORD,
        jumpEnabled: Boolean = false
    ) = TunnelProfile(
        id = id,
        name = name,
        protocol = protocol,
        host = "vpn.example.org",
        port = 22,
        username = "alice",
        authMethod = authMethod,
        jumpHostEnabled = jumpEnabled,
        jumpHost = if (jumpEnabled) "jump.example.org" else "",
        jumpPort = 2222,
        jumpUsername = if (jumpEnabled) "bastion" else ""
    )

    @Test
    fun `corrupt vault file returns explicit Error instead of empty secrets and preserves file`() {
        val crypto = createCryptoManager()
        val profileId = "corrupt-profile-1"
        val original = ProfileSecrets(password = "KeepMeSafe!2026")
        assertTrue(crypto.saveProfileSecretsResult(profileId, original).isSuccess)

        val encFile = File(vaultDir, "$profileId.enc")
        assertTrue(encFile.exists())
        // Corrupt GCM payload
        encFile.writeText("{\"v\":1,\"data\":\"INVALID_BASE64_TAMPERED\"}")
        val corruptedSnapshot = encFile.readBytes()

        val state = crypto.loadProfileSecretsState(profileId)
        assertTrue("Expected SecretsLoadState.Error on corrupt .enc, got $state", state is SecretsLoadState.Error)
        assertTrue(encFile.exists())
        assertArrayEquals(corruptedSnapshot, encFile.readBytes())

        // Also test 0-byte truncated file
        encFile.writeBytes(ByteArray(0))
        val emptyFileState = crypto.loadProfileSecretsState(profileId)
        assertTrue(emptyFileState is SecretsLoadState.Error)
    }

    @Test
    fun `empty secrets write without allowClearExisting preserves existing encrypted vault`() {
        val crypto = createCryptoManager()
        val profileId = "preserve-vault-1"
        val original = ProfileSecrets(password = "UltraSecret99!")
        assertTrue(crypto.saveProfileSecretsResult(profileId, original).isSuccess)

        val encFile = File(vaultDir, "$profileId.enc")
        assertFalse(encFile.readText().contains("UltraSecret99!"))

        // Non-clearing write with empty secrets MUST NOT wipe existing .enc
        val nonClear = crypto.saveProfileSecretsResult(
            profileId = profileId,
            secrets = ProfileSecrets(),
            allowClearExisting = false
        )
        assertTrue(nonClear.isSuccess)
        val stillLoaded = crypto.loadProfileSecretsState(profileId) as SecretsLoadState.Loaded
        assertEquals("UltraSecret99!", stillLoaded.secrets.password)

        // Explicit clearing removes .enc
        val explicitClear = crypto.saveProfileSecretsResult(
            profileId = profileId,
            secrets = ProfileSecrets(),
            allowClearExisting = true
        )
        assertTrue(explicitClear.isSuccess)
        assertFalse(encFile.exists())
        val afterClear = crypto.loadProfileSecretsState(profileId) as SecretsLoadState.Loaded
        assertEquals(ProfileSecrets(), afterClear.secrets)
        assertFalse(afterClear.hasStoredVaultEntry)
    }

    @Test
    fun `atomic vault write failure preserves previous encrypted file and aborts Room commit`() = runBlocking {
        val keyProvider = TestAesKeyProvider()
        var failWrite = false
        val flakyWriter = AtomicVaultWriter { targetFile, content ->
            if (failWrite) {
                throw IOException("Simulated disk full error")
            }
            val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
            tmp.writeBytes(content)
            if (targetFile.exists()) targetFile.delete()
            check(tmp.renameTo(targetFile))
        }
        val crypto = createCryptoManager(keyProvider, flakyWriter)
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto)

        val profileId = "atomic-fail-profile"
        val initialProfile = buildProfile(id = profileId, name = "Original Server")
        val initialSecrets = ProfileSecrets(password = "InitialVaultPass!1")
        assertTrue(repo.saveProfileResult(initialProfile, initialSecrets).isSuccess)

        val encFile = File(vaultDir, "$profileId.enc")
        val initialBytes = encFile.readBytes()

        // Simulate IO failure when saving updated password + name
        failWrite = true
        val failedResult = repo.saveProfileResult(
            profile = initialProfile.copy(name = "Renamed Should Rollback"),
            secrets = ProfileSecrets(password = "NewPasswordThatFailed!2")
        )
        assertTrue(failedResult.isFailure)

        // Vault and Room must BOTH remain at their prior valid state
        assertArrayEquals(initialBytes, encFile.readBytes())
        assertEquals("InitialVaultPass!1", (repo.getSecretsState(profileId) as SecretsLoadState.Loaded).secrets.password)
        assertEquals("Original Server", repo.getProfile(profileId)?.name)
        assertFalse(AppLogger.logs.value.any { it.message.contains("NewPasswordThatFailed!2") })
    }

    @Test
    fun `duplicateProfile refuses to clone when secrets cannot be decrypted`() = runBlocking {
        val crypto = createCryptoManager()
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto)
        val profile = buildProfile(id = "dup-guard-1", name = "Source Node")
        assertTrue(repo.saveProfileResult(profile, ProfileSecrets(password = "SecretForCopy")).isSuccess)

        // Corrupt vault
        File(vaultDir, "${profile.id}.enc").writeText("CORRUPTED")
        assertNull(repo.duplicateProfile(profile.id))
    }

    @Test
    fun `concurrent vault writes for same profile stay serialized and uncorrupted`() = runBlocking {
        val crypto = createCryptoManager()
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto)
        val profile = buildProfile(id = "concurrent-1", name = "Concurrent Node")

        val jobs = (1..12).map { idx ->
            async(Dispatchers.IO) {
                repo.saveProfileResult(
                    profile = profile.copy(name = "Concurrent Node $idx"),
                    secrets = ProfileSecrets(password = "Pass#$idx")
                )
            }
        }
        val results = jobs.awaitAll()
        assertTrue(results.all { it.isSuccess })
        val loaded = repo.getSecretsState(profile.id)
        assertTrue(loaded is SecretsLoadState.Loaded)
        assertTrue((loaded as SecretsLoadState.Loaded).secrets.password.startsWith("Pass#"))
    }

    @Test
    fun `ui create profile with password then reopen edit only name preserves password`() {
        val crypto = createCryptoManager()
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto)

        var editorOpen by mutableStateOf(true)
        var editingProfileId by mutableStateOf<String?>(null)
        var loadedProfile by mutableStateOf<TunnelProfile?>(null)
        var secretsState by mutableStateOf<SecretsLoadState>(
            SecretsLoadState.Loaded(ProfileSecrets(), hasStoredVaultEntry = false)
        )
        var savedProfileId by mutableStateOf<String?>(null)

        composeRule.setContent {
            AioTunnelTheme {
                if (editorOpen) {
                    val scope = rememberCoroutineScope()
                    ProfileEditorScreen(
                        existingProfile = loadedProfile,
                        existingSecrets = (secretsState as? SecretsLoadState.Loaded)?.secrets ?: ProfileSecrets(),
                        secretsLoadState = secretsState,
                        expectedProfileId = editingProfileId,
                        installedApps = emptyList(),
                        onLoadInstalledApps = {},
                        onSave = { _, _ -> },
                        onSaveRequest = { profile, secretsToPersist, allowClear ->
                            scope.launch {
                                val res = repo.saveProfileResult(profile, secretsToPersist, allowClear)
                                if (res.isSuccess) {
                                    savedProfileId = profile.id
                                    editorOpen = false
                                }
                            }
                        },
                        onBack = { editorOpen = false }
                    )
                }
            }
        }

        // 1. Create profile with password
        composeRule.onNodeWithTag("editor_name_input").performScrollTo().performTextInput("Server Password UI")
        composeRule.onNodeWithTag("editor_host_input").performScrollTo().performTextInput("ssh.ui.example")
        composeRule.onNodeWithTag("editor_password_input").performScrollTo().performTextInput("MySshPass!2026")
        composeRule.onNodeWithTag("editor_save_button").performClick()

        composeRule.waitUntil(3_000L) { !editorOpen && savedProfileId != null }
        val profileId = savedProfileId!!

        // Verify encrypted on disk (no plaintext)
        val rawEnc = File(vaultDir, "$profileId.enc").readText()
        assertFalse(rawEnc.contains("MySshPass!2026"))

        // 2. Reopen editor for the created profile
        runBlocking {
            loadedProfile = repo.getProfile(profileId)
            secretsState = repo.getSecretsState(profileId)
            editingProfileId = profileId
            editorOpen = true
        }
        composeRule.waitForIdle()

        // Verify password field is hydrated with saved password (masked in EditableText + exact in loaded state)
        val loadedPasswordNode = composeRule.onNodeWithTag("editor_password_input").fetchSemanticsNode()
        assertEquals("\u2022".repeat("MySshPass!2026".length), loadedPasswordNode.config[SemanticsProperties.EditableText].text)
        assertEquals("MySshPass!2026", (secretsState as SecretsLoadState.Loaded).secrets.password)

        // 3. Edit ONLY the profile name, save, close, and reopen again
        composeRule.onNodeWithTag("editor_name_input").performScrollTo().performTextReplacement("Server Renamed Only")
        composeRule.onNodeWithTag("editor_save_button").performClick()

        composeRule.waitUntil(3_000L) { !editorOpen }
        runBlocking {
            loadedProfile = repo.getProfile(profileId)
            secretsState = repo.getSecretsState(profileId)
            editorOpen = true
        }
        composeRule.waitForIdle()

        assertEquals("Server Renamed Only", loadedProfile?.name)
        assertEquals("MySshPass!2026", (secretsState as SecretsLoadState.Loaded).secrets.password)
        val reopenedPassword = composeRule.onNodeWithTag("editor_password_input")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("\u2022".repeat("MySshPass!2026".length), reopenedPassword)
    }

    @Test
    fun `ui preserves privateKeyPem, keyPassphrase, and jumpPassword across partial edit`() = runBlocking {
        val crypto = createCryptoManager()
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto)
        val profileId = "pem-jump-profile-1"
        val profile = buildProfile(
            id = profileId,
            name = "PEM Jump Server",
            protocol = TunnelProtocol.SSH_JUMP,
            authMethod = SshAuthMethod.PRIVATE_KEY,
            jumpEnabled = true
        )
        val secrets = ProfileSecrets(
            privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nTESTKEYDATA\n-----END OPENSSH PRIVATE KEY-----",
            keyPassphrase = "PemPassphrase!77",
            jumpPassword = "BastionJumpPass!88"
        )
        assertTrue(repo.saveProfileResult(profile, secrets).isSuccess)

        var editorOpen by mutableStateOf(true)
        var currentProfile by mutableStateOf(repo.getProfile(profileId))
        var currentSecretsState by mutableStateOf(repo.getSecretsState(profileId))

        composeRule.setContent {
            AioTunnelTheme {
                if (editorOpen) {
                    val scope = rememberCoroutineScope()
                    ProfileEditorScreen(
                        existingProfile = currentProfile,
                        existingSecrets = (currentSecretsState as? SecretsLoadState.Loaded)?.secrets ?: ProfileSecrets(),
                        secretsLoadState = currentSecretsState,
                        expectedProfileId = profileId,
                        installedApps = emptyList(),
                        onLoadInstalledApps = {},
                        onSave = { _, _ -> },
                        onSaveRequest = { updated, secretsToPersist, allowClear ->
                            scope.launch {
                                val res = repo.saveProfileResult(updated, secretsToPersist, allowClear)
                                if (res.isSuccess) editorOpen = false
                            }
                        },
                        onBack = { editorOpen = false }
                    )
                }
            }
        }

        // Verify all 3 credential fields are hydrated on reopen
        composeRule.waitForIdle()
        assertEquals(
            secrets.privateKeyPem,
            composeRule.onNodeWithTag("editor_private_key_input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        )
        assertEquals(
            "\u2022".repeat(secrets.keyPassphrase.length),
            composeRule.onNodeWithTag("editor_key_passphrase_input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        )
        assertEquals(
            "\u2022".repeat(secrets.jumpPassword.length),
            composeRule.onNodeWithTag("editor_jump_password_input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        )

        // Edit ONLY the name and save
        composeRule.onNodeWithTag("editor_name_input").performScrollTo().performTextReplacement("PEM Jump Renamed")
        composeRule.onNodeWithTag("editor_save_button").performClick()

        composeRule.waitUntil(3_000L) { !editorOpen }
        currentProfile = repo.getProfile(profileId)
        currentSecretsState = repo.getSecretsState(profileId)
        assertEquals("PEM Jump Renamed", currentProfile?.name)
        val persisted = (currentSecretsState as SecretsLoadState.Loaded).secrets
        assertEquals(secrets.privateKeyPem, persisted.privateKeyPem)
        assertEquals(secrets.keyPassphrase, persisted.keyPassphrase)
        assertEquals(secrets.jumpPassword, persisted.jumpPassword)

        // Reopen UI and verify all 3 still appear
        editorOpen = true
        composeRule.waitForIdle()
        assertEquals(
            secrets.privateKeyPem,
            composeRule.onNodeWithTag("editor_private_key_input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        )
        assertEquals(
            "\u2022".repeat(secrets.keyPassphrase.length),
            composeRule.onNodeWithTag("editor_key_passphrase_input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        )
        assertEquals(
            "\u2022".repeat(secrets.jumpPassword.length),
            composeRule.onNodeWithTag("editor_jump_password_input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        )
    }

    @Test
    fun `ui explicitly clearing password clears persisted secret intentionally`() = runBlocking {
        val crypto = createCryptoManager()
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto)
        val profileId = "clear-pass-1"
        val profile = buildProfile(id = profileId, name = "Clearable Node")
        assertTrue(repo.saveProfileResult(profile, ProfileSecrets(password = "OldPassToClear")).isSuccess)

        var editorOpen by mutableStateOf(true)
        val currentProfile = repo.getProfile(profileId)
        val currentSecretsState = repo.getSecretsState(profileId)

        composeRule.setContent {
            AioTunnelTheme {
                if (editorOpen) {
                    val scope = rememberCoroutineScope()
                    ProfileEditorScreen(
                        existingProfile = currentProfile,
                        existingSecrets = (currentSecretsState as SecretsLoadState.Loaded).secrets,
                        secretsLoadState = currentSecretsState,
                        expectedProfileId = profileId,
                        installedApps = emptyList(),
                        onLoadInstalledApps = {},
                        onSave = { _, _ -> },
                        onSaveRequest = { updated, secretsToPersist, allowClear ->
                            scope.launch {
                                val res = repo.saveProfileResult(updated, secretsToPersist, allowClear)
                                if (res.isSuccess) editorOpen = false
                            }
                        },
                        onBack = { editorOpen = false }
                    )
                }
            }
        }

        composeRule.onNodeWithTag("editor_password_input").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("editor_save_button").performClick()

        composeRule.waitUntil(3_000L) { !editorOpen }
        val reloaded = repo.getSecretsState(profileId) as SecretsLoadState.Loaded
        assertEquals("", reloaded.secrets.password)
        assertFalse(reloaded.hasStoredVaultEntry)
    }

    @Test
    fun `delayed async secret loading preserves manual user edits and hydrates untouched secrets`() {
        val profile = buildProfile(id = "async-load-1", name = "Initial Name")
        var loadState by mutableStateOf<SecretsLoadState>(SecretsLoadState.Loading)
        var capturedProfile: TunnelProfile? = null
        var capturedSecrets: ProfileSecrets? = null

        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = profile,
                    existingSecrets = (loadState as? SecretsLoadState.Loaded)?.secrets ?: ProfileSecrets(),
                    secretsLoadState = loadState,
                    expectedProfileId = profile.id,
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { _, _ -> },
                    onSaveRequest = { updated, secretsToPersist, _ ->
                        capturedProfile = updated
                        capturedSecrets = secretsToPersist ?: (loadState as SecretsLoadState.Loaded).secrets
                    },
                    onBack = {}
                )
            }
        }

        // While Loading: banner visible and Save button blocked
        composeRule.onNodeWithTag("editor_secrets_loading_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_save_button").assertIsNotEnabled()

        // User edits name BEFORE async secret load finishes
        composeRule.onNodeWithTag("editor_name_input").performScrollTo().performTextReplacement("Edited Before Load Finished")
        composeRule.waitForIdle()

        // Async decryption completes
        loadState = SecretsLoadState.Loaded(
            ProfileSecrets(
                password = "LoadedAsyncPassword!1",
                jumpPassword = "LoadedJumpPassword!2"
            )
        )
        composeRule.waitForIdle()

        // Banner gone, Save enabled, manual name preserved, secrets hydrated
        composeRule.onNodeWithTag("editor_save_button").assertIsEnabled()
        val nameText = composeRule.onNodeWithTag("editor_name_input")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("Edited Before Load Finished", nameText)

        val passText = composeRule.onNodeWithTag("editor_password_input")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("\u2022".repeat("LoadedAsyncPassword!1".length), passText)

        composeRule.onNodeWithTag("editor_save_button").performClick()
        composeRule.waitForIdle()
        assertNotNull(capturedProfile)
        assertEquals("Edited Before Load Finished", capturedProfile?.name)
        assertEquals("LoadedAsyncPassword!1", capturedSecrets?.password)
        assertEquals("LoadedJumpPassword!2", capturedSecrets?.jumpPassword)
    }

    @Test
    fun `decryption error blocks save and shows error banner while keeping vault intact`() = runBlocking {
        val crypto = createCryptoManager()
        val profile = buildProfile(id = "err-ui-1", name = "Protected Node")
        assertTrue(crypto.saveProfileSecretsResult(profile.id, ProfileSecrets(password = "DoNotWipe")).isSuccess)
        val encFile = File(vaultDir, "${profile.id}.enc")
        encFile.writeText("CORRUPT_PAYLOAD")
        val corruptSnapshot = encFile.readBytes()

        val errorState = crypto.loadProfileSecretsState(profile.id)
        assertTrue(errorState is SecretsLoadState.Error)

        var saveInvoked = false
        composeRule.setContent {
            AioTunnelTheme {
                ProfileEditorScreen(
                    existingProfile = profile,
                    existingSecrets = ProfileSecrets(),
                    secretsLoadState = errorState,
                    expectedProfileId = profile.id,
                    installedApps = emptyList(),
                    onLoadInstalledApps = {},
                    onSave = { _, _ -> saveInvoked = true },
                    onSaveRequest = { _, _, _ -> saveInvoked = true },
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithTag("editor_secrets_error_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_save_button").assertIsNotEnabled()
        assertFalse(saveInvoked)
        assertArrayEquals(corruptSnapshot, encFile.readBytes())
    }

    @Test
    fun `save write failure keeps editor open, displays error banner, and preserves prior vault`() = runBlocking {
        val keyProvider = TestAesKeyProvider()
        var failWrite = false
        val writer = AtomicVaultWriter { targetFile, content ->
            if (failWrite) throw IOException("Write failure test")
            val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
            tmp.writeBytes(content)
            if (targetFile.exists()) targetFile.delete()
            check(tmp.renameTo(targetFile))
        }
        val crypto = createCryptoManager(keyProvider, writer)
        val repo = ProfileRepository(db.tunnelProfileDao(), crypto)

        val profileId = "save-err-ui-1"
        val profile = buildProfile(id = profileId, name = "Stable Node")
        assertTrue(repo.saveProfileResult(profile, ProfileSecrets(password = "OriginalSecret")).isSuccess)
        val encFile = File(vaultDir, "$profileId.enc")
        val originalEncBytes = encFile.readBytes()

        var editorOpen by mutableStateOf(true)
        var saveErrorMessage by mutableStateOf<String?>(null)
        val currentProfile = repo.getProfile(profileId)
        val currentSecretsState = repo.getSecretsState(profileId)

        failWrite = true
        composeRule.setContent {
            AioTunnelTheme {
                if (editorOpen) {
                    val scope = rememberCoroutineScope()
                    ProfileEditorScreen(
                        existingProfile = currentProfile,
                        existingSecrets = (currentSecretsState as SecretsLoadState.Loaded).secrets,
                        secretsLoadState = currentSecretsState,
                        expectedProfileId = profileId,
                        saveErrorMessage = saveErrorMessage,
                        installedApps = emptyList(),
                        onLoadInstalledApps = {},
                        onSave = { _, _ -> },
                        onSaveRequest = { updated, secretsToPersist, allowClear ->
                            scope.launch {
                                val res = repo.saveProfileResult(updated, secretsToPersist, allowClear)
                                if (res.isSuccess) {
                                    editorOpen = false
                                } else {
                                    saveErrorMessage = res.exceptionOrNull()?.message ?: "Error al guardar"
                                }
                            }
                        },
                        onBack = { editorOpen = false }
                    )
                }
            }
        }

        composeRule.onNodeWithTag("editor_password_input").performScrollTo().performTextReplacement("AttemptedNewPass")
        composeRule.onNodeWithTag("editor_save_button").performClick()

        composeRule.waitUntil(3_000L) { saveErrorMessage != null }
        assertTrue("Editor must stay open on save failure", editorOpen)
        composeRule.onNodeWithTag("editor_save_error_banner").performScrollTo().assertIsDisplayed()
        assertArrayEquals(originalEncBytes, encFile.readBytes())
        assertEquals("OriginalSecret", (repo.getSecretsState(profileId) as SecretsLoadState.Loaded).secrets.password)
    }
}
