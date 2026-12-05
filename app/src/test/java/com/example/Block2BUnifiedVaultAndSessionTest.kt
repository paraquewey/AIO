package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.config.AppBuildMode
import com.example.core.connection.SessionPhase
import com.example.core.connection.VpnSessionCoordinator
import com.example.data.database.AioDatabase
import com.example.data.database.TunnelProfileEntity
import com.example.data.database.toEntity
import com.example.data.import_export.ConfigParserAndExporter
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.SecretKeyProvider
import com.example.data.security.StartupReconciliationState
import com.example.data.security.VaultLockCoordinator
import com.example.data.security.shredAndDeleteFile
import com.example.domain.models.ProfileOrigin
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.repositories.ProfileRepository
import com.example.domain.repositories.SaveProfileOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class Block2BUnifiedVaultAndSessionTest {

    private class TestAesKeyProvider : SecretKeyProvider {
        private val key: SecretKey by lazy {
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
        override fun getOrCreateSecretKey(): SecretKey = key
    }

    private lateinit var context: Context
    private lateinit var vaultDir: File
    private lateinit var tempDbFiles: MutableList<File>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        vaultDir = File(context.filesDir, "aio_vault")
        vaultDir.deleteRecursively()
        tempDbFiles = mutableListOf()
    }

    @After
    fun tearDown() {
        vaultDir.deleteRecursively()
        tempDbFiles.forEach { file ->
            file.delete()
            File("${file.path}-wal").delete()
            File("${file.path}-shm").delete()
            File("${file.path}-journal").delete()
        }
    }

    private fun createV7RawDatabaseFile(name: String): File {
        val dbFile = context.getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        tempDbFiles += dbFile
        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            sqlite.execSQL(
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
                    noteHtmlEnabled INTEGER NOT NULL DEFAULT 0,
                    noteHtml TEXT NOT NULL DEFAULT '',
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
            sqlite.execSQL(
                """
                INSERT INTO tunnel_profiles (
                    id, name, protocolName, host, port, username, authMethodName,
                    jumpHostEnabled, jumpHost, jumpPort, jumpUsername, jumpAuthMethodName,
                    transportName, tlsEnabled, tlsServerName, tlsAlpn, verifyTlsCertificate,
                    rawHttpPayload, dnsModeName, dnsServer, dohUrl, enableIpv6, bypassLan, mtu,
                    splitTunnelModeName, splitTunnelPackagesJson, category, colorTagHex, tagsJson,
                    isFavorite, createdAtMillis, updatedAtMillis
                ) VALUES (
                    'cloud-v7-1', 'Cloud Node', 'HTTP_PROXY', 'cloud.example.net', 8080, 'u', 'PASSWORD',
                    0, '', 22, '', 'PASSWORD', 'TCP', 0, '', '', 1,
                    'GET / HTTP/1.1[crlf][crlf]', 'DNS_OVER_HTTPS', '', 'https://1.1.1.1/dns-query',
                    0, 1, 1500, 'ALL_APPS', '[]', 'General', 0, '["cloud-catalog","vip"]',
                    0, 1000, 1000
                )
                """.trimIndent()
            )
            sqlite.execSQL(
                """
                INSERT INTO tunnel_profiles (
                    id, name, protocolName, host, port, username, authMethodName,
                    jumpHostEnabled, jumpHost, jumpPort, jumpUsername, jumpAuthMethodName,
                    transportName, tlsEnabled, tlsServerName, tlsAlpn, verifyTlsCertificate,
                    rawHttpPayload, dnsModeName, dnsServer, dohUrl, enableIpv6, bypassLan, mtu,
                    splitTunnelModeName, splitTunnelPackagesJson, category, colorTagHex, tagsJson,
                    isFavorite, createdAtMillis, updatedAtMillis
                ) VALUES (
                    'local-v7-1', 'Local Node', 'SSH', 'local.example.net', 22, 'u', 'PASSWORD',
                    0, '', 22, '', 'PASSWORD', 'TCP', 0, '', '', 1,
                    '', 'DNS_OVER_HTTPS', '', 'https://1.1.1.1/dns-query',
                    0, 1, 1500, 'ALL_APPS', '[]', 'General', 0, '["cloud-catalog-backup"]',
                    0, 1000, 1000
                )
                """.trimIndent()
            )
            sqlite.version = 7
        } finally {
            sqlite.close()
        }
        return dbFile
    }

    private fun openMigratedV8Db(dbFile: File, isAdminMode: Boolean): AioDatabase {
        return Room.databaseBuilder(context, AioDatabase::class.java, dbFile.name)
            .allowMainThreadQueries()
            .addMigrations(AioDatabase.createMigration7To8(isAdminMode))
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .build()
    }

    private fun testProfile(
        id: String = "prof-1",
        name: String = "Node 1",
        protocol: TunnelProtocol = TunnelProtocol.HTTP_PROXY,
        origin: ProfileOrigin = ProfileOrigin.LOCAL,
        remoteId: String? = null
    ) = TunnelProfile(
        id = id,
        name = name,
        protocol = protocol,
        host = "node.example.com",
        port = 8080,
        username = "alice",
        origin = origin,
        remoteId = remoteId
    )

    @Test
    fun `migration 7 to 8 enforces remoteId triggers and client cloud-catalog backfill while preserving admin rows`() = runBlocking {
        // 1. Verify Client backfill promotes exact "cloud-catalog" tag but NOT "cloud-catalog-backup"
        val clientFile = createV7RawDatabaseFile("test_mig_client.db")
        val clientDb = openMigratedV8Db(clientFile, isAdminMode = false)
        try {
            val dao = clientDb.tunnelProfileDao()
            val cloud = dao.getById("cloud-v7-1")!!
            assertEquals(ProfileOrigin.REMOTE.name, cloud.originName)
            assertEquals("cloud-v7-1", cloud.remoteId)
            assertFalse(cloud.isEditable)
            assertFalse(cloud.isExportable)
            assertEquals(0L, cloud.secretRevision)

            val local = dao.getById("local-v7-1")!!
            assertEquals(ProfileOrigin.LOCAL.name, local.originName)
            assertNull(local.remoteId)
            assertTrue(local.isEditable)
            assertTrue(local.isExportable)

            // Triggers: multiple NULL remoteIds allowed
            dao.upsert(local.copy(id = "local-null-2", remoteId = null))
            // Same-row update with existing non-null remoteId allowed
            dao.upsert(cloud.copy(name = "Cloud Updated"))
            // Duplicate non-null remoteId on distinct id MUST fail via trigger
            var threwDuplicate = false
            try {
                dao.upsert(local.copy(id = "dup-remote-row", remoteId = "cloud-v7-1"))
            } catch (_: SQLiteException) {
                threwDuplicate = true
            }
            assertTrue("Partial unique remoteId trigger should reject duplicate non-null remoteId", threwDuplicate)
        } finally {
            clientDb.close()
        }

        // 2. Verify Admin migration preserves LOCAL origin & editability
        val adminFile = createV7RawDatabaseFile("test_mig_admin.db")
        val adminDb = openMigratedV8Db(adminFile, isAdminMode = true)
        try {
            val cloudAdmin = adminDb.tunnelProfileDao().getById("cloud-v7-1")!!
            assertEquals(ProfileOrigin.LOCAL.name, cloudAdmin.originName)
            assertNull(cloudAdmin.remoteId)
            assertTrue(cloudAdmin.isEditable)
            assertTrue(cloudAdmin.isExportable)
        } finally {
            adminDb.close()
        }
    }

    @Test
    fun `vault revision rotation skips orphan higher revision and protects colliding safeFileKey profiles`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
        try {
            val crypto = KeystoreCryptoManager(context, TestAesKeyProvider())
            val repo = ProfileRepository(db.tunnelProfileDao(), crypto)

            // Pre-place an orphan r4 file for "node/a" safeKey (collides with "node:a")
            val safeKey = crypto.safeFileKey("node/a")
            assertEquals(safeKey, crypto.safeFileKey("node:a"))
            val orphanR4 = File(vaultDir, "$safeKey.r4.enc").apply {
                parentFile?.mkdirs()
                writeText("ORPHAN_FROM_HIGHER_REV")
            }

            // Commit node/a -> skips r4 -> writes .r5.enc!
            var committedRevA = 0L
            val resA = crypto.saveProfileSecretsVersioned(
                profileId = "node/a",
                expectedOldRevision = 0L,
                secrets = ProfileSecrets(password = "pass-A", rawHttpPayload = "GET /a[crlf][crlf]")
            ) { newRev ->
                committedRevA = newRev
                db.tunnelProfileDao().upsert(testProfile(id = "node/a").toEntity().copy(secretRevision = newRev))
            }
            assertTrue(resA.isSuccess)
            assertEquals(5L, committedRevA)
            assertTrue(File(vaultDir, "$safeKey.r5.enc").exists())
            // Orphan r4 has no matching identity or doesn't belong to node/a? Actually belongsToProfile returns true when unreadable ->
            // Wait: if orphanR4 is garbage text, belongsToProfile cannot verify identity, so deleteOwnedRevisionedFiles preserves it!
            assertTrue(orphanR4.exists())

            // Save colliding "node:a" -> writes .r6.enc and MUST preserve "node/a"'s .r5.enc!
            var committedRevB = 0L
            val resB = crypto.saveProfileSecretsVersioned(
                profileId = "node:a",
                expectedOldRevision = 0L,
                secrets = ProfileSecrets(password = "pass-B")
            ) { newRev ->
                committedRevB = newRev
                db.tunnelProfileDao().upsert(testProfile(id = "node:a").toEntity().copy(secretRevision = newRev))
            }
            assertTrue(resB.isSuccess)
            assertEquals(6L, committedRevB)
            assertTrue(File(vaultDir, "$safeKey.r5.enc").exists())
            assertTrue(File(vaultDir, "$safeKey.r6.enc").exists())

            // Deleting node:a shreds .r6.enc ONLY and leaves .r5.enc intact
            crypto.deleteProfileSecretsVersioned("node:a")
            db.tunnelProfileDao().deleteById("node:a")
            assertFalse(File(vaultDir, "$safeKey.r6.enc").exists())
            assertTrue(File(vaultDir, "$safeKey.r5.enc").exists())

            val loadedA = repo.loadSessionMaterialForVpn("node/a").getOrThrow()
            assertEquals("pass-A", loadedA.second.password)
            assertEquals("GET /a[crlf][crlf]", loadedA.first.rawHttpPayload)
        } finally {
            db.close()
        }
    }

    @Test
    fun `vault handles all three failure and clearing scenarios cleanly`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
        try {
            val failOldDelete = AtomicBoolean(false)
            val customCrypto = KeystoreCryptoManager(
                context = context,
                keyProvider = TestAesKeyProvider(),
                atomicWriterOverride = null,
                lockCoordinator = VaultLockCoordinator(requireStartupReconciliation = false),
                fileDeleter = { file ->
                    if (failOldDelete.get() && file.name.endsWith(".r1.enc")) {
                        throw IOException("Simulated failure deleting old revision")
                    }
                    shredAndDeleteFile(file)
                }
            )
            val id = "scenarios-1"
            val r1 = customCrypto.saveProfileSecretsVersioned(id, 0L, ProfileSecrets(password = "rev1-pass")) { newRev ->
                db.tunnelProfileDao().upsert(testProfile(id = id).toEntity().copy(secretRevision = newRev))
            }.getOrThrow()
            assertEquals(1L, r1)
            val r1File = File(vaultDir, "$id.r1.enc")
            assertTrue(r1File.exists())

            // Scenario 1: Room commit fails -> deletes ONLY new .r2.enc, preserves .r1.enc and DB r1
            val s1Res = customCrypto.saveProfileSecretsVersioned(id, r1, ProfileSecrets(password = "rev2-failed")) {
                throw IllegalStateException("Simulated SQLite write failure")
            }
            assertTrue(s1Res.isFailure)
            assertFalse(File(vaultDir, "$id.r2.enc").exists())
            assertTrue(r1File.exists())
            assertEquals(1L, db.tunnelProfileDao().getById(id)?.secretRevision)
            assertEquals(
                "rev1-pass",
                (customCrypto.loadProfileSecretsStateVersioned(id, 1L) as SecretsLoadState.Loaded).secrets.password
            )

            // Scenario 2: Deleting .r1.enc fails AFTER Room commit -> save succeeds at r2, orphan r1 left for GC
            failOldDelete.set(true)
            val s2Res = customCrypto.saveProfileSecretsVersioned(id, r1, ProfileSecrets(password = "rev2-ok")) { newRev ->
                db.tunnelProfileDao().upsert(testProfile(id = id).toEntity().copy(secretRevision = newRev))
            }
            assertTrue(s2Res.isSuccess)
            val r2 = s2Res.getOrThrow()
            assertEquals(2L, r2)
            assertTrue(r1File.exists())
            assertTrue(File(vaultDir, "$id.r2.enc").exists())
            assertEquals(2L, db.tunnelProfileDao().getById(id)?.secretRevision)
            failOldDelete.set(false)

            // Scenario 3: Explicit secret clearing commits negative revision and shreds .r*.enc
            val s3Res = customCrypto.saveProfileSecretsVersioned(
                profileId = id,
                expectedOldRevision = r2,
                secrets = ProfileSecrets(),
                allowClearExisting = true
            ) { newRev ->
                db.tunnelProfileDao().upsert(testProfile(id = id).toEntity().copy(secretRevision = newRev))
            }
            assertTrue(s3Res.isSuccess)
            val clearedRev = s3Res.getOrThrow()
            assertTrue(clearedRev < 0L)
            assertFalse(File(vaultDir, "$id.r1.enc").exists())
            assertFalse(File(vaultDir, "$id.r2.enc").exists())
        } finally {
            db.close()
        }
    }

    @Test
    fun `lazy migration moves legacy enc secrets and sqlite rawHttpPayload into Vault and clears sqlite column`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
        try {
            val crypto = KeystoreCryptoManager(context, TestAesKeyProvider())
            val repo = ProfileRepository(db.tunnelProfileDao(), crypto)

            val id = "legacy-row-1"
            val encryptedLegacy = crypto.encryptText("""{"password":"legacy-pw","privateKeyPem":"","keyPassphrase":"","jumpPassword":"","jumpPrivateKeyPem":""}""")
            val legacyEncFile = File(vaultDir, "$id.enc").apply {
                parentFile?.mkdirs()
                writeText(encryptedLegacy)
            }
            db.tunnelProfileDao().upsert(
                testProfile(id = id).toEntity().copy(
                    secretRevision = 0L,
                    rawHttpPayload = "GET /ws HTTP/1.1[crlf]Upgrade: websocket[crlf][crlf]"
                )
            )

            val (hydratedProfile, loadedSecrets) = repo.loadSessionMaterialForVpn(id).getOrThrow()
            assertEquals("legacy-pw", loadedSecrets.password)
            assertEquals("GET /ws HTTP/1.1[crlf]Upgrade: websocket[crlf][crlf]", loadedSecrets.rawHttpPayload)
            assertEquals("GET /ws HTTP/1.1[crlf]Upgrade: websocket[crlf][crlf]", hydratedProfile.rawHttpPayload)

            val dbAfter = db.tunnelProfileDao().getById(id)!!
            assertEquals(1L, dbAfter.secretRevision)
            assertEquals("", dbAfter.rawHttpPayload)
            assertTrue(File(vaultDir, "$id.r1.enc").exists())
            assertFalse("Legacy .enc must be removed once legacyCount reaches 0", legacyEncFile.exists())
        } finally {
            db.close()
        }
    }

    @Test
    fun `startup GC fails closed without deleting files on missing revision and unlocks after retry`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
        try {
            val lockCoord = VaultLockCoordinator(requireStartupReconciliation = true)
            val crypto = KeystoreCryptoManager(context, TestAesKeyProvider(), lockCoord)
            val repo = ProfileRepository(db.tunnelProfileDao(), crypto, lockCoordinator = lockCoord)

            // Seed two rows: rowA(r1 intact) and rowB(r1 MISSING!), plus orphan r9, unknown notes.txt, untracked .tmp
            crypto.saveProfileSecretsVersioned("row-a", 0L, ProfileSecrets(password = "ok-a")) { rev ->
                db.tunnelProfileDao().upsert(testProfile(id = "row-a").toEntity().copy(secretRevision = rev))
            }.getOrThrow()
            val backupBytes = crypto.saveProfileSecretsVersioned("row-b", 0L, ProfileSecrets(password = "ok-b")) { rev ->
                db.tunnelProfileDao().upsert(testProfile(id = "row-b").toEntity().copy(secretRevision = rev))
            }.getOrThrow().let {
                val f = File(vaultDir, "row-b.r1.enc")
                val bytes = f.readBytes()
                f.delete()
                bytes
            }
            val orphanR9 = File(vaultDir, "ghost.r9.enc").apply { writeText("ORPHAN") }
            val unknownFile = File(vaultDir, "notes.txt").apply { writeText("keep-unknown") }
            val cloudAdminFile = File(vaultDir, "cloud_admin_config.enc").apply { writeText("keep-admin-config") }
            val staleTmp = File(vaultDir, "leftover.enc.tmp").apply { writeText("tmp") }

            val failRes = repo.runStartupVaultReconciliation()
            assertTrue(failRes.isFailure)
            assertTrue(lockCoord.startupState.value is StartupReconciliationState.Failed)
            // Fail-closed must NOT delete orphan or unknown files while failed
            assertTrue(orphanR9.exists())
            assertTrue(unknownFile.exists())
            assertTrue(cloudAdminFile.exists())
            assertTrue(staleTmp.exists())

            // Mutations/reads MUST reject fail-closed until repaired
            assertTrue(repo.loadSessionMaterialForVpn("row-a").isFailure)

            // Restore missing file & retry reconciliation
            File(vaultDir, "row-b.r1.enc").writeBytes(backupBytes)
            val retryRes = repo.retryStartupReconciliation()
            assertTrue(retryRes.isSuccess)
            assertTrue(lockCoord.startupState.value is StartupReconciliationState.Succeeded)
            // Orphans & stale .tmp are cleaned, while Unknown and cloud_admin_config.enc files are preserved
            assertFalse(orphanR9.exists())
            assertFalse(staleTmp.exists())
            assertTrue(unknownFile.exists())
            assertTrue(cloudAdminFile.exists())
            assertEquals("ok-a", repo.loadSessionMaterialForVpn("row-a").getOrThrow().second.password)
        } finally {
            db.close()
        }
    }

    @Test
    fun `client flavor blocks user write and secret ui APIs while sanitizing exports`() = runBlocking {
        assumeTrue(!AppBuildMode.isAdminMode)
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
        try {
            val crypto = KeystoreCryptoManager(context, TestAesKeyProvider())
            val repo = ProfileRepository(db.tunnelProfileDao(), crypto)

            val remote = testProfile(id = "rem-1", name = "Catalog 1", origin = ProfileOrigin.REMOTE, remoteId = "rem-1")
            repo.upsertCatalogBatch(
                syncedEntries = listOf(remote to ProfileSecrets(password = "secret-rem", rawHttpPayload = "GET /p[crlf][crlf]")),
                catalogVersion = 3L,
                pruneRemovedRemoteProfiles = false
            ).getOrThrow()

            // Blocked client operations
            assertTrue(runCatching { repo.loadProfileSecretsForUi("rem-1") }.exceptionOrNull() is SecurityException)
            assertTrue(repo.saveUserProfileResult(testProfile(), ProfileSecrets()).exceptionOrNull() is SecurityException)
            assertTrue(runCatching { repo.duplicateUserProfile("rem-1") }.exceptionOrNull() is SecurityException)
            assertTrue(repo.deleteUserProfile("rem-1").exceptionOrNull() is SecurityException)
            assertTrue(repo.loadUserExportableProfilesWithSecrets().exceptionOrNull() is SecurityException)
            assertTrue(repo.loadCatalogPublishEntries().exceptionOrNull() is SecurityException)

            // Sanitized export excludes REMOTE (isExportable == false in Client)
            assertTrue(repo.loadSanitizedProfilesForExport().isEmpty())

            // VPN execution path still hydrates secrets & payload inside repository
            val (vpnProfile, vpnSecrets) = repo.loadSessionMaterialForVpn("rem-1").getOrThrow()
            assertEquals("secret-rem", vpnSecrets.password)
            assertEquals("GET /p[crlf][crlf]", vpnProfile.rawHttpPayload)
        } finally {
            db.close()
        }
    }

    @Test
    fun `admin editing REMOTE profile creates DETACHED_LOCAL_COPY leaving original REMOTE row untouched`() = runBlocking {
        assumeTrue(AppBuildMode.isAdminMode)
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
        try {
            val crypto = KeystoreCryptoManager(context, TestAesKeyProvider())
            val repo = ProfileRepository(db.tunnelProfileDao(), crypto)

            val remote = testProfile(id = "rem-admin-1", name = "Catalog Server", origin = ProfileOrigin.REMOTE, remoteId = "rem-admin-1")
            repo.upsertCatalogBatch(
                syncedEntries = listOf(remote to ProfileSecrets(password = "orig-remote-pw", rawHttpPayload = "GET /remote[crlf][crlf]")),
                catalogVersion = 4L,
                pruneRemovedRemoteProfiles = false
            ).getOrThrow()

            val loadedRemote = repo.getProfile("rem-admin-1")!!
            val outcome = repo.saveUserProfileResult(
                profile = loadedRemote.copy(name = "Custom Detached Copy"),
                secrets = null
            ).getOrThrow()
            assertTrue(outcome is SaveProfileOutcome.DetachedLocalCopy)
            val copy = (outcome as SaveProfileOutcome.DetachedLocalCopy).copiedProfile
            assertEquals(ProfileOrigin.DETACHED_LOCAL_COPY, copy.origin)
            assertNull(copy.remoteId)
            assertEquals("", copy.rawHttpPayload)

            // Original REMOTE row must remain intact
            val originalAfter = repo.getProfile("rem-admin-1")!!
            assertEquals("Catalog Server", originalAfter.name)
            assertEquals(ProfileOrigin.REMOTE, originalAfter.origin)
            assertEquals("rem-admin-1", originalAfter.remoteId)

            // Detached copy inherited Vault payload + password cleanly
            val (copyVpnProfile, copySecrets) = repo.loadSessionMaterialForVpn(copy.id).getOrThrow()
            assertEquals("orig-remote-pw", copySecrets.password)
            assertEquals("GET /remote[crlf][crlf]", copyVpnProfile.rawHttpPayload)
        } finally {
            db.close()
        }
    }

    @Test
    fun `vpnSessionCoordinator defers catalog prune until disconnect then reconciles room and vault`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AioDatabase::class.java)
            .addCallback(AioDatabase.TRIGGERS_CALLBACK)
            .allowMainThreadQueries()
            .build()
        try {
            var fakeNowMs = 1_000L
            val coordinator = VpnSessionCoordinator(clockMs = { fakeNowMs })
            val crypto = KeystoreCryptoManager(context, TestAesKeyProvider())
            val repo = ProfileRepository(db.tunnelProfileDao(), crypto, vpnSessionCoordinator = coordinator)

            // Test Preparing 15s TTL eviction and snapshot deep copy isolation
            val reqTtl = coordinator.registerPreparing("temp-id", "temp-remote")
            assertTrue(coordinator.isProfileProtected("temp-id", "temp-remote"))
            fakeNowMs += VpnSessionCoordinator.PREPARING_TTL_MS + 1L
            assertFalse(coordinator.isProfileProtected("temp-id", "temp-remote"))
            coordinator.cancelPreparing(reqTtl)

            val mutableTags = mutableListOf("vip")
            val remoteA = testProfile(id = "rem-a", name = "Node A", origin = ProfileOrigin.REMOTE, remoteId = "rem-a")
                .copy(tags = mutableTags)
            repo.upsertCatalogBatch(
                syncedEntries = listOf(remoteA to ProfileSecrets(password = "pw-a", rawHttpPayload = "GET /a[crlf][crlf]")),
                catalogVersion = 1L,
                pruneRemovedRemoteProfiles = true
            ).getOrThrow()

            // Start active VPN session for rem-a
            val reqId = repo.prepareProfileForVpnLocked("rem-a").getOrThrow()
            val (hydrated, secrets) = repo.loadSessionMaterialForVpn("rem-a").getOrThrow()
            val gen = coordinator.beginStarting("rem-a", "rem-a", reqId, "sess-1", hydrated, secrets)
            val activeSnap = coordinator.promoteToActive("sess-1", gen)!!
            mutableTags += "mutated-externally"
            assertFalse(activeSnap.hydratedProfile.tags.contains("mutated-externally"))
            assertTrue(coordinator.currentPhase() is SessionPhase.Active)

            // Sync v2 removes rem-a -> MUST mark pendingPrune=true, keep DB row & Vault .r1.enc while Active, hide from observeAll
            val batch2 = repo.upsertCatalogBatch(
                syncedEntries = listOf(testProfile(id = "rem-b", name = "Node B", origin = ProfileOrigin.REMOTE, remoteId = "rem-b") to ProfileSecrets(password = "pw-b")),
                catalogVersion = 2L,
                pruneRemovedRemoteProfiles = true
            ).getOrThrow()
            assertTrue("rem-a" in batch2.deferredPruneIds)
            assertTrue(db.tunnelProfileDao().getById("rem-a")?.pendingPrune == true)
            assertTrue(File(vaultDir, "rem-a.r1.enc").exists())
            assertFalse(repo.profiles.first().any { it.id == "rem-a" })
            assertEquals("pw-a", coordinator.currentActiveSnapshot()?.secrets?.password)

            // Reconcile while STILL active does nothing
            assertEquals(0, repo.reconcilePendingPrunes())
            assertNotNull(db.tunnelProfileDao().getById("rem-a"))

            // Disconnect then reconcile -> purges Room row and shreds Vault file
            assertTrue(coordinator.transitionToDisconnected(gen))
            assertEquals(1, repo.reconcilePendingPrunes())
            assertNull(db.tunnelProfileDao().getById("rem-a"))
            assertFalse(File(vaultDir, "rem-a.r1.enc").exists())
        } finally {
            db.close()
        }
    }

    @Test
    fun `config export and import moves rawHttpPayload into secrets and resets remote provenance`() {
        val profile = testProfile(
            id = "export-1",
            name = "Exportable",
            origin = ProfileOrigin.REMOTE,
            remoteId = "remote-xyz"
        ).copy(catalogVersion = 9L, secretRevision = 5L)
        val secrets = ProfileSecrets(
            password = "pw-export",
            rawHttpPayload = "GET /exp HTTP/1.1[crlf]Host: [host][crlf][crlf]"
        )

        val jsonWithSecrets = ConfigParserAndExporter.exportProfilesToJson(listOf(profile to secrets), includeSecrets = true)
        val importedWithSecrets = ConfigParserAndExporter.importFromText(jsonWithSecrets).getOrThrow().single()
        assertEquals("", importedWithSecrets.profile.rawHttpPayload)
        assertEquals(secrets.rawHttpPayload, importedWithSecrets.secrets.rawHttpPayload)
        assertEquals("pw-export", importedWithSecrets.secrets.password)
        assertEquals(ProfileOrigin.LOCAL, importedWithSecrets.profile.origin)
        assertNull(importedWithSecrets.profile.remoteId)
        assertEquals(0L, importedWithSecrets.profile.catalogVersion)
        assertEquals(0L, importedWithSecrets.profile.secretRevision)

        val jsonSanitized = ConfigParserAndExporter.exportProfilesToJson(listOf(profile to secrets), includeSecrets = false)
        val importedSanitized = ConfigParserAndExporter.importFromText(jsonSanitized).getOrThrow().single()
        assertEquals("", importedSanitized.profile.rawHttpPayload)
        assertEquals("", importedSanitized.secrets.rawHttpPayload)
        assertEquals("", importedSanitized.secrets.password)
    }
}
