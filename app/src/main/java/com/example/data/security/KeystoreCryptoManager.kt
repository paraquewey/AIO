package com.example.data.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.core.logger.AppLogger
import com.example.data.database.VaultGcProfileSnapshot
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs

interface SecretKeyProvider {
    fun getOrCreateSecretKey(): SecretKey
}

internal fun interface AtomicVaultWriter {
    fun writeAtomically(targetFile: File, content: ByteArray)
}

internal class DefaultAtomicVaultWriter(
    private val activeTempFiles: MutableSet<String>
) : AtomicVaultWriter {
    override fun writeAtomically(targetFile: File, content: ByteArray) {
        val parent = targetFile.parentFile
            ?: throw IOException("Directorio de bóveda inválido.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("No se pudo crear el directorio seguro de credenciales.")
        }
        val tempFile = File.createTempFile("${targetFile.name}.", ".tmp", parent)
        activeTempFiles.add(tempFile.name)
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(content)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    Files.move(
                        tempFile.toPath(),
                        targetFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tempFile.toPath(),
                        targetFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } else {
                if (!tempFile.renameTo(targetFile)) {
                    if (targetFile.exists()) {
                        val backup = File(parent, "${targetFile.name}.bak")
                        activeTempFiles.add(backup.name)
                        try {
                            if (backup.exists()) backup.delete()
                            if (!targetFile.renameTo(backup)) {
                                throw IOException("No se pudo preparar el reemplazo seguro de credenciales.")
                            }
                            if (!tempFile.renameTo(targetFile)) {
                                backup.renameTo(targetFile)
                                throw IOException("No se pudo actualizar el archivo de credenciales.")
                            }
                            shredAndDeleteFile(backup)
                        } finally {
                            activeTempFiles.remove(backup.name)
                        }
                    } else {
                        throw IOException("No se pudo mover el archivo temporal de credenciales.")
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { shredAndDeleteFile(tempFile) }
            throw t
        } finally {
            activeTempFiles.remove(tempFile.name)
        }
    }
}

internal fun shredAndDeleteFile(file: File) {
    if (!file.exists()) return
    val length = file.length().toInt().coerceIn(0, 1024 * 1024)
    if (length > 0) {
        val random = ByteArray(length)
        SecureRandom().nextBytes(random)
        FileOutputStream(file).use { fos ->
            fos.write(random)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        random.fill(0)
    }
    if (!file.delete() && file.exists()) {
        throw IOException("No se pudo eliminar el archivo de bóveda: ${file.name}")
    }
}

class AndroidKeystoreKeyProvider(
    private val alias: String = "aio_tunnel_master_aes_gcm_v1"
) : SecretKeyProvider {
    override fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }
}

internal sealed interface VaultFileKind {
    data class Revisioned(val safeKey: String, val revision: Long) : VaultFileKind
    data class Legacy(val safeKey: String) : VaultFileKind
    data class TempOrBak(val rawName: String, val baseSafeKey: String?) : VaultFileKind
    data class Unknown(val rawName: String) : VaultFileKind
}

class KeystoreCryptoManager internal constructor(
    context: Context,
    private val keyProvider: SecretKeyProvider = AndroidKeystoreKeyProvider(),
    atomicWriterOverride: AtomicVaultWriter? = null,
    internal val lockCoordinator: VaultLockCoordinator = VaultLockCoordinator(),
    private val fileDeleter: (File) -> Unit = ::shredAndDeleteFile
) {
    constructor(
        context: Context,
        keyProvider: SecretKeyProvider = AndroidKeystoreKeyProvider()
    ) : this(context, keyProvider, null, VaultLockCoordinator(), ::shredAndDeleteFile)

    internal constructor(
        context: Context,
        keyProvider: SecretKeyProvider,
        atomicWriter: AtomicVaultWriter
    ) : this(context, keyProvider, atomicWriter, VaultLockCoordinator(), ::shredAndDeleteFile)

    internal constructor(
        context: Context,
        keyProvider: SecretKeyProvider,
        lockCoordinator: VaultLockCoordinator
    ) : this(context, keyProvider, null, lockCoordinator, ::shredAndDeleteFile)

    private val atomicWriter: AtomicVaultWriter =
        atomicWriterOverride ?: DefaultAtomicVaultWriter(lockCoordinator.activeTempFiles)

    private val vaultDir = File(context.filesDir, "aio_vault").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class EncryptedBlob(
        val ivBase64: String,
        val ciphertextBase64: String
    )

    @Serializable
    private data class SecretPayload(
        val password: String = "",
        val privateKeyPem: String = "",
        val keyPassphrase: String = "",
        val jumpPassword: String = "",
        val jumpPrivateKeyPem: String = "",
        val rawHttpPayload: String = "",
        val embeddedProfileId: String = "",
        val embeddedSecretRevision: Long = 0L
    )

    fun encryptText(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        val key = keyProvider.getOrCreateSecretKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val blob = EncryptedBlob(
            ivBase64 = Base64.encodeToString(iv, Base64.NO_WRAP),
            ciphertextBase64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        )
        return json.encodeToString(blob)
    }

    fun decryptText(encryptedJson: String): String {
        if (encryptedJson.isBlank()) return ""
        val blob = json.decodeFromString<EncryptedBlob>(encryptedJson)
        val key = keyProvider.getOrCreateSecretKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = Base64.decode(blob.ivBase64, Base64.NO_WRAP)
        val ciphertext = Base64.decode(blob.ciphertextBase64, Base64.NO_WRAP)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        val plainBytes = cipher.doFinal(ciphertext)
        return try {
            String(plainBytes, StandardCharsets.UTF_8)
        } finally {
            plainBytes.fill(0)
        }
    }

    fun isKeystoreHardwareAvailable(): Boolean = try {
        keyProvider.getOrCreateSecretKey()
        true
    } catch (_: Exception) {
        false
    }

    internal fun safeFileKey(profileId: String): String =
        lockCoordinator.safeFileKey(profileId)

    internal fun legacyFileFor(profileId: String): File =
        File(vaultDir, "${safeFileKey(profileId)}.enc")

    internal fun revisionedFileFor(safeKey: String, revision: Long): File =
        File(vaultDir, "$safeKey.r$revision.enc")

    internal fun revisionedFileForProfile(profileId: String, revision: Long): File =
        revisionedFileFor(safeFileKey(profileId), revision)

    internal fun hasLegacySecretFile(profileId: String): Boolean =
        legacyFileFor(profileId).exists()

    internal fun parseVaultFileName(
        rawName: String,
        knownLegacySafeKeys: Set<String> = emptySet()
    ): VaultFileKind {
        if (RESERVED_NON_PROFILE_FILES.any { rawName == it || rawName.startsWith("$it.") }) {
            return VaultFileKind.Unknown(rawName)
        }

        if (rawName.endsWith(".tmp") || rawName.endsWith(".bak")) {
            val encIdx = rawName.lastIndexOf(".enc")
            val baseSafeKey = if (encIdx > 0) {
                val beforeEnc = rawName.substring(0, encIdx)
                val rIdx = beforeEnc.lastIndexOf(".r")
                if (rIdx > 0 && !knownLegacySafeKeys.contains(beforeEnc)) {
                    val revPart = beforeEnc.substring(rIdx + 2)
                    val parsedRev = if (revPart.isNotEmpty() && revPart.all(Char::isDigit)) {
                        revPart.toLongOrNull()
                    } else null
                    if (parsedRev != null && parsedRev >= 1L) {
                        beforeEnc.substring(0, rIdx)
                    } else {
                        beforeEnc
                    }
                } else {
                    beforeEnc
                }
            } else {
                null
            }
            return VaultFileKind.TempOrBak(rawName = rawName, baseSafeKey = baseSafeKey)
        }

        if (rawName.endsWith(".enc")) {
            val stem = rawName.removeSuffix(".enc")
            if (stem.isEmpty()) return VaultFileKind.Unknown(rawName)
            if (knownLegacySafeKeys.contains(stem)) {
                return VaultFileKind.Legacy(stem)
            }
            val rIdx = stem.lastIndexOf(".r")
            if (rIdx > 0) {
                val revPart = stem.substring(rIdx + 2)
                val rev = if (revPart.isNotEmpty() && revPart.all(Char::isDigit)) {
                    revPart.toLongOrNull()
                } else null
                if (rev != null && rev >= 1L) {
                    return VaultFileKind.Revisioned(safeKey = stem.substring(0, rIdx), revision = rev)
                }
            }
            return VaultFileKind.Legacy(stem)
        }

        return VaultFileKind.Unknown(rawName)
    }

    /**
     * Caller MUST hold N3 (lockCoordinator.profileMutex(profileId)).
     * Computes nextRevision = max(abs(expectedOldRevision), maxOnDiskRevisionForSafeKey) + 1.
     * Enforces 2-phase commit with rollback of new file if Room commit fails, and preserves
     * Room state if post-commit old-revision deletion fails.
     */
    internal suspend fun saveProfileSecretsVersionedLocked(
        profileId: String,
        expectedOldRevision: Long,
        secrets: ProfileSecrets,
        allowClearExisting: Boolean = false,
        canDeleteLegacyFile: suspend () -> Boolean = { false },
        commitRoomRevision: suspend (newRevision: Long) -> Unit
    ): Result<Long> {
        val safeKey = safeFileKey(profileId)
        val existingRevFiles = listRevisionedFilesForSafeKey(safeKey)
        val maxOnDiskRev = existingRevFiles.maxOfOrNull { it.first } ?: 0L
        val baseRev = maxOf(abs(expectedOldRevision), maxOnDiskRev)

        if (!secrets.hasAnyVaultMaterial()) {
            if (!allowClearExisting) {
                // Never clear existing Vault secrets implicitly; if already versioned or holding revisioned files, keep revision.
                if (expectedOldRevision > 0L || existingRevFiles.any { (_, f) -> belongsToProfile(f, profileId) }) {
                    return runCatching {
                        val retainedRev = if (expectedOldRevision > 0L) expectedOldRevision else maxOnDiskRev
                        commitRoomRevision(retainedRev)
                        retainedRev
                    }
                }
                // Brand new secretless profile (or migrated empty profile): commit negative revision marker (no disk file needed)
                val clearedRev = -(baseRev + 1L)
                return runCatching {
                    commitRoomRevision(clearedRev)
                    clearedRev
                }
            } else {
                // Scenario 3: explicit secret clearing — commit negative revision to Room FIRST, then shred old files.
                val clearedRev = -(baseRev + 1L)
                try {
                    commitRoomRevision(clearedRev)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    return Result.failure(t)
                }
                deleteOwnedRevisionedFiles(
                    files = existingRevFiles,
                    profileId = profileId,
                    maxRevisionExclusive = Long.MAX_VALUE
                )
                if (canDeleteLegacyFile()) {
                    deleteLegacyFileSafely(profileId)
                }
                return Result.success(clearedRev)
            }
        }

        val nextRevision = baseRev + 1L
        val targetFile = revisionedFileFor(safeKey, nextRevision)
        return try {
            val payload = SecretPayload(
                password = secrets.password,
                privateKeyPem = secrets.privateKeyPem,
                keyPassphrase = secrets.keyPassphrase,
                jumpPassword = secrets.jumpPassword,
                jumpPrivateKeyPem = secrets.jumpPrivateKeyPem,
                rawHttpPayload = secrets.rawHttpPayload,
                embeddedProfileId = profileId,
                embeddedSecretRevision = nextRevision
            )
            val encoded = json.encodeToString(payload)
            val encrypted = encryptText(encoded)
            val bytes = encrypted.toByteArray(StandardCharsets.UTF_8)
            try {
                atomicWriter.writeAtomically(targetFile, bytes)
            } finally {
                bytes.fill(0)
            }

            // Verify written GCM integrity + embedded profile identity before committing Room
            val verifiedState = readAndVerifyVaultFile(
                file = targetFile,
                expectedProfileId = profileId,
                expectedRevision = nextRevision,
                requireEmbeddedIdentity = true
            )
            if (verifiedState !is SecretsLoadState.Loaded) {
                runCatching { fileDeleter(targetFile) }
                val reason = (verifiedState as? SecretsLoadState.Error)?.reason
                    ?: "Fallo de verificación post-escritura de bóveda."
                return Result.failure(IOException(reason))
            }

            // Phase 2: commit Room revision (N4)
            try {
                commitRoomRevision(nextRevision)
            } catch (ce: CancellationException) {
                runCatching { fileDeleter(targetFile) }
                throw ce
            } catch (roomErr: Throwable) {
                // Scenario 1: failure before/during Room commit -> clean only targetFile; keep old revisions intact
                runCatching { fileDeleter(targetFile) }
                return Result.failure(roomErr)
            }

            // Scenario 2: Room committed -> delete older owned revisions best-effort (never fail or rollback Room)
            deleteOwnedRevisionedFiles(
                files = existingRevFiles,
                profileId = profileId,
                maxRevisionExclusive = nextRevision
            )
            if (canDeleteLegacyFile()) {
                deleteLegacyFileSafely(profileId)
            }
            Result.success(nextRevision)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    internal suspend fun saveProfileSecretsVersioned(
        profileId: String,
        expectedOldRevision: Long,
        secrets: ProfileSecrets,
        allowClearExisting: Boolean = false,
        canDeleteLegacyFile: suspend () -> Boolean = { false },
        commitRoomRevision: suspend (newRevision: Long) -> Unit = {}
    ): Result<Long> = lockCoordinator.profileMutex(profileId).withLock {
        saveProfileSecretsVersionedLocked(
            profileId = profileId,
            expectedOldRevision = expectedOldRevision,
            secrets = secrets,
            allowClearExisting = allowClearExisting,
            canDeleteLegacyFile = canDeleteLegacyFile,
            commitRoomRevision = commitRoomRevision
        )
    }

    internal fun loadProfileSecretsStateVersionedLocked(
        profileId: String,
        secretRevision: Long
    ): SecretsLoadState {
        return when {
            secretRevision < 0L -> SecretsLoadState.Loaded(
                secrets = ProfileSecrets(),
                hasStoredVaultEntry = false
            )
            secretRevision == 0L -> loadLegacyProfileSecretsStateLocked(profileId)
            else -> {
                val file = revisionedFileForProfile(profileId, secretRevision)
                if (!file.exists()) {
                    SecretsLoadState.Error(
                        reason = "Falta el archivo de credenciales cifradas para la revisión r$secretRevision.",
                        hasStoredVaultEntry = true
                    )
                } else {
                    readAndVerifyVaultFile(
                        file = file,
                        expectedProfileId = profileId,
                        expectedRevision = secretRevision,
                        requireEmbeddedIdentity = true
                    )
                }
            }
        }
    }

    internal suspend fun loadProfileSecretsStateVersioned(
        profileId: String,
        secretRevision: Long
    ): SecretsLoadState = lockCoordinator.profileMutex(profileId).withLock {
        loadProfileSecretsStateVersionedLocked(profileId, secretRevision)
    }

    internal fun loadLegacyProfileSecretsStateLocked(profileId: String): SecretsLoadState {
        val file = legacyFileFor(profileId)
        if (!file.exists()) {
            return SecretsLoadState.Loaded(
                secrets = ProfileSecrets(),
                hasStoredVaultEntry = false
            )
        }
        return readAndVerifyVaultFile(
            file = file,
            expectedProfileId = profileId,
            expectedRevision = 0L,
            requireEmbeddedIdentity = false
        )
    }

    internal fun deleteProfileSecretsVersionedLocked(
        profileId: String,
        canDeleteLegacyFile: Boolean = false
    ) {
        val safeKey = safeFileKey(profileId)
        val revFiles = listRevisionedFilesForSafeKey(safeKey)
        for ((_, file) in revFiles) {
            if (belongsToProfile(file, profileId)) {
                runCatching { fileDeleter(file) }.onFailure { err ->
                    AppLogger.warn(TAG, "No se pudo limpiar revisión obsoleta ${file.name}: ${err.message}")
                }
            }
        }
        if (canDeleteLegacyFile) {
            deleteLegacyFileSafely(profileId)
        }
    }

    internal suspend fun deleteProfileSecretsVersioned(
        profileId: String,
        canDeleteLegacyFile: Boolean = false
    ) = lockCoordinator.profileMutex(profileId).withLock {
        deleteProfileSecretsVersionedLocked(profileId, canDeleteLegacyFile)
    }

    internal suspend fun reconcileVaultStartupInternal(
        snapshotProvider: suspend () -> List<VaultGcProfileSnapshot>,
        legacyCountProvider: suspend () -> Int
    ): Result<Unit> = lockCoordinator.batchOrGcMutex.withLock {
        if (!lockCoordinator.tryBeginStartupReconciliation()) {
            val current = lockCoordinator.startupState.value
            return@withLock when (current) {
                StartupReconciliationState.Succeeded -> Result.success(Unit)
                is StartupReconciliationState.Failed ->
                    Result.failure(IllegalStateException(current.reason))
                else -> Result.success(Unit)
            }
        }
        try {
            val snapshots = snapshotProvider()
            val legacyCount = legacyCountProvider()
            val hasAnyLegacyRow = legacyCount > 0 || snapshots.any { it.secretRevision == 0L }
            val knownLegacySafeKeys = snapshots
                .filter { it.secretRevision == 0L }
                .map { safeFileKey(it.id) }
                .toSet()

            val failedIds = mutableListOf<String>()
            val failureReasons = mutableListOf<String>()

            // 1. Fail-closed verification: every Room row with secretRevision > 0L MUST have a valid,
            //    non-empty, GCM-authentic file matching its embedded (profileId, secretRevision).
            for (snap in snapshots) {
                if (snap.secretRevision > 0L) {
                    val file = revisionedFileForProfile(snap.id, snap.secretRevision)
                    if (!file.exists()) {
                        failedIds += snap.id
                        failureReasons += "Archivo Vault faltante (${file.name}) para perfil ${snap.id}"
                    } else {
                        val state = readAndVerifyVaultFile(
                            file = file,
                            expectedProfileId = snap.id,
                            expectedRevision = snap.secretRevision,
                            requireEmbeddedIdentity = true
                        )
                        if (state is SecretsLoadState.Error) {
                            failedIds += snap.id
                            failureReasons += "Vault corrupto (${file.name}): ${state.reason}"
                        }
                    }
                }
            }

            if (failedIds.isNotEmpty()) {
                val combinedReason = failureReasons.joinToString("; ")
                lockCoordinator.markStartupFailed(combinedReason, failedIds.distinct())
                AppLogger.error(TAG, "Reconciliación inicial de Vault fallida (fail-closed): $combinedReason")
                return@withLock Result.failure(IllegalStateException(combinedReason))
            }

            // 2. Build active revision keys set `(safeKey, revision)` for orphan cleanup.
            val activeRevKeys = snapshots
                .filter { it.secretRevision > 0L }
                .map { safeFileKey(it.id) to it.secretRevision }
                .toSet()

            val files = vaultDir.listFiles().orEmpty()
            for (file in files) {
                when (val kind = parseVaultFileName(file.name, knownLegacySafeKeys)) {
                    is VaultFileKind.Unknown -> {
                        // Never touch non-Vault files
                    }
                    is VaultFileKind.Legacy -> {
                        if (!hasAnyLegacyRow) {
                            lockCoordinator.profileMutexForSafeKey(kind.safeKey).withLock {
                                // Re-verify legacy count inside N3 before deletion
                                val latestLegacyCount = legacyCountProvider()
                                if (latestLegacyCount == 0 && file.exists()) {
                                    runCatching { fileDeleter(file) }
                                }
                            }
                        }
                    }
                    is VaultFileKind.Revisioned -> {
                        val keyPair = kind.safeKey to kind.revision
                        if (keyPair !in activeRevKeys) {
                            lockCoordinator.profileMutexForSafeKey(kind.safeKey).withLock {
                                val currentSnapshots = snapshotProvider()
                                val stillActive = currentSnapshots.any {
                                    it.secretRevision == kind.revision &&
                                        safeFileKey(it.id) == kind.safeKey
                                }
                                if (!stillActive && file.exists()) {
                                    runCatching { fileDeleter(file) }
                                }
                            }
                        }
                    }
                    is VaultFileKind.TempOrBak -> {
                        if (kind.baseSafeKey != null && !lockCoordinator.activeTempFiles.contains(kind.rawName)) {
                            lockCoordinator.profileMutexForSafeKey(kind.baseSafeKey).withLock {
                                if (!lockCoordinator.activeTempFiles.contains(kind.rawName) && file.exists()) {
                                    runCatching { fileDeleter(file) }
                                }
                            }
                        }
                    }
                }
            }

            lockCoordinator.markStartupSucceeded()
            Result.success(Unit)
        } catch (ce: CancellationException) {
            lockCoordinator.resetForRetry()
            throw ce
        } catch (t: Throwable) {
            val reason = t.message ?: t::class.java.simpleName
            lockCoordinator.markStartupFailed(reason, emptyList())
            AppLogger.error(TAG, "Error inesperado en reconciliación inicial de Vault: $reason", t)
            Result.failure(t)
        }
    }

    private fun listRevisionedFilesForSafeKey(safeKey: String): List<Pair<Long, File>> {
        val files = vaultDir.listFiles().orEmpty()
        return files.mapNotNull { f ->
            when (val kind = parseVaultFileName(f.name, emptySet())) {
                is VaultFileKind.Revisioned ->
                    if (kind.safeKey == safeKey) kind.revision to f else null
                else -> null
            }
        }
    }

    private fun belongsToProfile(file: File, profileId: String): Boolean {
        val payload = runCatching {
            val raw = file.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) null else json.decodeFromString<SecretPayload>(decryptText(raw))
        }.getOrNull() ?: return false
        return payload.embeddedProfileId == profileId
    }

    private fun deleteOwnedRevisionedFiles(
        files: List<Pair<Long, File>>,
        profileId: String,
        maxRevisionExclusive: Long
    ) {
        for ((rev, oldFile) in files) {
            if (rev < maxRevisionExclusive && belongsToProfile(oldFile, profileId)) {
                runCatching { fileDeleter(oldFile) }.onFailure { err ->
                    AppLogger.warn(
                        TAG,
                        "Revisión previa ${oldFile.name} diferida para GC de arranque: ${err.message}"
                    )
                }
            }
        }
    }

    private fun deleteLegacyFileSafely(profileId: String) {
        val legacy = legacyFileFor(profileId)
        if (!legacy.exists()) return
        val payload = runCatching {
            val raw = legacy.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) null else json.decodeFromString<SecretPayload>(decryptText(raw))
        }.getOrNull()
        if (payload == null || payload.embeddedProfileId.isEmpty() || payload.embeddedProfileId == profileId) {
            runCatching { fileDeleter(legacy) }.onFailure { err ->
                AppLogger.warn(TAG, "Archivo legado ${legacy.name} diferido para GC: ${err.message}")
            }
        }
    }

    private fun readAndVerifyVaultFile(
        file: File,
        expectedProfileId: String,
        expectedRevision: Long,
        requireEmbeddedIdentity: Boolean
    ): SecretsLoadState {
        if (file.length() == 0L) {
            return SecretsLoadState.Error(
                reason = "El archivo de credenciales cifradas está vacío o incompleto.",
                hasStoredVaultEntry = true
            )
        }
        return try {
            val rawEncrypted = file.readText(StandardCharsets.UTF_8)
            if (rawEncrypted.isBlank()) {
                SecretsLoadState.Error(
                    reason = "El archivo de credenciales cifradas no contiene datos legibles.",
                    hasStoredVaultEntry = true
                )
            } else {
                val decrypted = decryptText(rawEncrypted)
                val payload = json.decodeFromString<SecretPayload>(decrypted)
                if (requireEmbeddedIdentity) {
                    if (payload.embeddedProfileId != expectedProfileId ||
                        payload.embeddedSecretRevision != expectedRevision
                    ) {
                        return SecretsLoadState.Error(
                            reason = "Identidad o revisión de bóveda inconsistente (${payload.embeddedProfileId}/r${payload.embeddedSecretRevision} vs $expectedProfileId/r$expectedRevision).",
                            hasStoredVaultEntry = true
                        )
                    }
                } else if (payload.embeddedProfileId.isNotEmpty() && payload.embeddedProfileId != expectedProfileId) {
                    return SecretsLoadState.Error(
                        reason = "Identidad de perfil inconsistente en bóveda legada.",
                        hasStoredVaultEntry = true
                    )
                }
                val secrets = ProfileSecrets(
                    password = payload.password,
                    privateKeyPem = payload.privateKeyPem,
                    keyPassphrase = payload.keyPassphrase,
                    jumpPassword = payload.jumpPassword,
                    jumpPrivateKeyPem = payload.jumpPrivateKeyPem,
                    rawHttpPayload = payload.rawHttpPayload
                )
                SecretsLoadState.Loaded(
                    secrets = secrets,
                    hasStoredVaultEntry = secrets.hasAnyVaultMaterial()
                )
            }
        } catch (err: Throwable) {
            SecretsLoadState.Error(
                reason = formatSafeDecryptionError(err),
                hasStoredVaultEntry = true
            )
        }
    }

    private fun formatSafeDecryptionError(err: Throwable): String = when (err) {
        is AEADBadTagException ->
            "No se pudo verificar la integridad AES-GCM de las credenciales (clave Keystore distinta o archivo alterado)."
        is GeneralSecurityException ->
            "Error criptográfico al descifrar credenciales con Android Keystore (${err::class.java.simpleName})."
        is IOException ->
            "Error de lectura del almacenamiento seguro al cargar credenciales."
        else ->
            "No se pudieron leer las credenciales cifradas (${err::class.java.simpleName})."
    }

    companion object {
        private const val TAG = "KeystoreCrypto"
        private val RESERVED_NON_PROFILE_FILES = setOf("cloud_admin_config.enc")
    }
}
