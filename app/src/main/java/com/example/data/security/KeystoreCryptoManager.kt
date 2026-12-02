package com.example.data.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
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
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface SecretKeyProvider {
    fun getOrCreateSecretKey(): SecretKey
}

internal fun interface AtomicVaultWriter {
    fun writeAtomically(targetFile: File, content: ByteArray)
}

internal object DefaultAtomicVaultWriter : AtomicVaultWriter {
    override fun writeAtomically(targetFile: File, content: ByteArray) {
        val parent = targetFile.parentFile
            ?: throw IOException("Directorio de bóveda inválido.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("No se pudo crear el directorio seguro de credenciales.")
        }
        val tempFile = File.createTempFile("${targetFile.name}.", ".tmp", parent)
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
                        if (backup.exists()) backup.delete()
                        if (!targetFile.renameTo(backup)) {
                            throw IOException("No se pudo preparar el reemplazo seguro de credenciales.")
                        }
                        if (!tempFile.renameTo(targetFile)) {
                            backup.renameTo(targetFile)
                            throw IOException("No se pudo actualizar el archivo de credenciales.")
                        }
                        shredAndDeleteFile(backup)
                    } else {
                        throw IOException("No se pudo mover el archivo temporal de credenciales.")
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { shredAndDeleteFile(tempFile) }
            throw t
        }
    }
}

private fun shredAndDeleteFile(file: File) {
    if (!file.exists()) return
    runCatching {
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
        file.delete()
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

class KeystoreCryptoManager internal constructor(
    context: Context,
    private val keyProvider: SecretKeyProvider = AndroidKeystoreKeyProvider(),
    private val atomicWriter: AtomicVaultWriter = DefaultAtomicVaultWriter
) {
    constructor(
        context: Context,
        keyProvider: SecretKeyProvider = AndroidKeystoreKeyProvider()
    ) : this(context, keyProvider, DefaultAtomicVaultWriter)

    private val vaultDir = File(context.filesDir, "aio_vault").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }
    private val profileLocks = ConcurrentHashMap<String, Any>()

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
        val jumpPrivateKeyPem: String = ""
    )

    private fun lockFor(profileId: String): Any {
        val safeName = safeFileKey(profileId)
        return profileLocks.computeIfAbsent(safeName) { Any() }
    }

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

    fun saveProfileSecrets(profileId: String, secrets: ProfileSecrets) {
        saveProfileSecretsResult(profileId, secrets, allowClearExisting = false).getOrThrow()
    }

    fun saveProfileSecretsResult(
        profileId: String,
        secrets: ProfileSecrets,
        allowClearExisting: Boolean = false
    ): Result<Unit> = synchronized(lockFor(profileId)) {
        val file = secretFileFor(profileId)
        if (!secrets.hasAnySecret()) {
            return@synchronized if (file.exists() && allowClearExisting) {
                runCatching { shredAndDeleteFile(file) }
            } else {
                // Never delete existing credentials accidentally when empty secrets arrive without explicit clear intent.
                Result.success(Unit)
            }
        }
        return@synchronized runCatching {
            val payload = SecretPayload(
                password = secrets.password,
                privateKeyPem = secrets.privateKeyPem,
                keyPassphrase = secrets.keyPassphrase,
                jumpPassword = secrets.jumpPassword,
                jumpPrivateKeyPem = secrets.jumpPrivateKeyPem
            )
            val encoded = json.encodeToString(payload)
            val encrypted = encryptText(encoded)
            val bytes = encrypted.toByteArray(StandardCharsets.UTF_8)
            try {
                atomicWriter.writeAtomically(file, bytes)
            } finally {
                bytes.fill(0)
            }
        }
    }

    fun loadProfileSecretsState(profileId: String): SecretsLoadState = synchronized(lockFor(profileId)) {
        val file = secretFileFor(profileId)
        if (!file.exists()) {
            return@synchronized SecretsLoadState.Loaded(
                secrets = ProfileSecrets(),
                hasStoredVaultEntry = false
            )
        }
        if (file.length() == 0L) {
            return@synchronized SecretsLoadState.Error(
                reason = "El archivo de credenciales cifradas está vacío o incompleto.",
                hasStoredVaultEntry = true
            )
        }
        return@synchronized try {
            val rawEncrypted = file.readText(StandardCharsets.UTF_8)
            if (rawEncrypted.isBlank()) {
                SecretsLoadState.Error(
                    reason = "El archivo de credenciales cifradas no contiene datos legibles.",
                    hasStoredVaultEntry = true
                )
            } else {
                val decrypted = decryptText(rawEncrypted)
                val payload = json.decodeFromString<SecretPayload>(decrypted)
                SecretsLoadState.Loaded(
                    secrets = ProfileSecrets(
                        password = payload.password,
                        privateKeyPem = payload.privateKeyPem,
                        keyPassphrase = payload.keyPassphrase,
                        jumpPassword = payload.jumpPassword,
                        jumpPrivateKeyPem = payload.jumpPrivateKeyPem
                    ),
                    hasStoredVaultEntry = true
                )
            }
        } catch (err: Throwable) {
            SecretsLoadState.Error(
                reason = formatSafeDecryptionError(err),
                hasStoredVaultEntry = true
            )
        }
    }

    fun loadProfileSecrets(profileId: String): ProfileSecrets {
        return when (val state = loadProfileSecretsState(profileId)) {
            is SecretsLoadState.Loaded -> state.secrets
            SecretsLoadState.Loading, is SecretsLoadState.Error -> ProfileSecrets()
        }
    }

    fun deleteProfileSecrets(profileId: String) = synchronized(lockFor(profileId)) {
        shredAndDeleteFile(secretFileFor(profileId))
    }

    fun isKeystoreHardwareAvailable(): Boolean = try {
        keyProvider.getOrCreateSecretKey()
        true
    } catch (_: Exception) {
        false
    }

    private fun safeFileKey(profileId: String): String =
        profileId.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    private fun secretFileFor(profileId: String): File {
        return File(vaultDir, "${safeFileKey(profileId)}.enc")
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
}
