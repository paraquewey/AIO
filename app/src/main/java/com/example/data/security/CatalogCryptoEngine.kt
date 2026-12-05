package com.example.data.security

import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class CatalogAppUpdate(
    @SerialName("latest_version_code") val latestVersionCode: Int = 1,
    @SerialName("latest_version_name") val latestVersionName: String = "1.0",
    @SerialName("apk_url") val apkUrl: String = "",
    @SerialName("mandatory") val mandatory: Boolean = false
)

@Serializable
data class RemoteCatalogDocument(
    @SerialName("catalog_version") val catalogVersion: Int = 1,
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("announcement") val announcement: String = "",
    @SerialName("app_update") val appUpdate: CatalogAppUpdate = CatalogAppUpdate(),
    @SerialName("encrypted_payload") val encryptedPayload: String = ""
)

@Serializable
data class CatalogServerSecrets(
    val password: String = "",
    val privateKeyPem: String = "",
    val keyPassphrase: String = "",
    val jumpPassword: String = "",
    val jumpPrivateKeyPem: String = "",
    val rawHttpPayload: String = ""
) {
    fun toProfileSecrets(): ProfileSecrets = ProfileSecrets(
        password = password,
        privateKeyPem = privateKeyPem,
        keyPassphrase = keyPassphrase,
        jumpPassword = jumpPassword,
        jumpPrivateKeyPem = jumpPrivateKeyPem,
        rawHttpPayload = rawHttpPayload
    )

    companion object {
        fun fromProfileSecrets(secrets: ProfileSecrets): CatalogServerSecrets = CatalogServerSecrets(
            password = secrets.password,
            privateKeyPem = secrets.privateKeyPem,
            keyPassphrase = secrets.keyPassphrase,
            jumpPassword = secrets.jumpPassword,
            jumpPrivateKeyPem = secrets.jumpPrivateKeyPem,
            rawHttpPayload = secrets.rawHttpPayload
        )
    }
}

@Serializable
data class CatalogServerEntry(
    val profile: TunnelProfile,
    val secrets: CatalogServerSecrets = CatalogServerSecrets()
) {
    fun resolvedSecrets(): ProfileSecrets {
        val base = secrets.toProfileSecrets()
        return if (base.rawHttpPayload.isNotEmpty()) {
            base
        } else {
            base.copy(rawHttpPayload = profile.rawHttpPayload)
        }
    }
}

@Serializable
data class CatalogEncryptedPayloadBundle(
    val schemaVersion: Int = 1,
    val servers: List<CatalogServerEntry> = emptyList()
)

object CatalogCryptoEngine {
    private const val IV_LENGTH_BYTES = 16
    private const val CIPHER_TRANSFORMATION = "AES/CBC/PKCS5Padding"
    private const val DEFAULT_MASTER_KEY = "AIO-Tunnel-VPN::SpaceGlass-v2::CatalogKey-2026!#9xQ"

    private val compactJson = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val secureRandom = SecureRandom()

    /**
     * Bijective 256-character non-ASCII Unicode alphabet starting in the Buhid block (0x1740..0x1840),
     * skipping U+180E (Mongolian Vowel Separator) to guarantee clean JSON/UTF-8 round-trips without
     * whitespace or Base64 artifacts.
     */
    private val encodeTable: CharArray = buildBijectiveAlphabet()
    private val decodeTable: Map<Char, Int> = encodeTable.withIndex().associate { (idx, ch) -> ch to idx }

    private fun buildBijectiveAlphabet(): CharArray {
        val codePoints = ArrayList<Char>(256)
        var cp = 0x1740
        while (codePoints.size < 256) {
            if (cp != 0x180E) {
                codePoints.add(cp.toChar())
            }
            cp++
        }
        // Deterministic affine permutation over Z_256 (gcd(173, 256) == 1 -> strict bijection)
        val table = CharArray(256)
        for (b in 0 until 256) {
            val permutedIndex = (b * 173 + 41) and 0xFF
            table[b] = codePoints[permutedIndex]
        }
        require(table.toSet().size == 256) { "La tabla Unicode debe ser estrictamente biyectiva" }
        return table
    }

    fun deriveAes256Key(masterKey: String = DEFAULT_MASTER_KEY): ByteArray {
        return MessageDigest.getInstance("SHA-256")
            .digest(masterKey.toByteArray(StandardCharsets.UTF_8))
    }

    fun encodeBytesToUnicode(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size)
        for (byte in bytes) {
            sb.append(encodeTable[byte.toInt() and 0xFF])
        }
        return sb.toString()
    }

    fun decodeUnicodeToBytes(encoded: String): Result<ByteArray> {
        if (encoded.isEmpty()) {
            return Result.failure(IllegalArgumentException("El payload cifrado está vacío."))
        }
        val out = ByteArray(encoded.length)
        for (i in encoded.indices) {
            val mapped = decodeTable[encoded[i]]
                ?: return Result.failure(
                    IllegalArgumentException("Carácter inválido fuera del alfabeto Unicode esperado en posición $i.")
                )
            out[i] = mapped.toByte()
        }
        return Result.success(out)
    }

    fun encryptServers(
        servers: List<Pair<TunnelProfile, ProfileSecrets>>,
        masterKey: String = DEFAULT_MASTER_KEY
    ): String {
        val sanitizedEntries = servers.map { (profile, secrets) ->
            val effectiveHealth = profile.effectiveHealthStatus()
            val effectiveReason = profile.effectiveHealthReason()
            val effectiveRawPayload = secrets.rawHttpPayload.ifEmpty { profile.rawHttpPayload }
            val mergedSecrets = secrets.copy(rawHttpPayload = effectiveRawPayload)
            val cleanProfile = profile.copy(
                passwordSecretId = null,
                privateKeySecretId = null,
                passphraseSecretId = null,
                jumpPasswordSecretId = null,
                jumpPrivateKeySecretId = null,
                rawHttpPayload = "",
                noteHtmlEnabled = false,
                noteHtml = "",
                healthStatus = effectiveHealth,
                healthFailureReason = effectiveReason
            )
            CatalogServerEntry(
                profile = cleanProfile,
                secrets = CatalogServerSecrets.fromProfileSecrets(mergedSecrets)
            )
        }
        val bundle = CatalogEncryptedPayloadBundle(schemaVersion = 1, servers = sanitizedEntries)
        val plainBytes = compactJson.encodeToString(bundle).toByteArray(StandardCharsets.UTF_8)

        val keyBytes = deriveAes256Key(masterKey)
        val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        val ciphertext = cipher.doFinal(plainBytes)
        plainBytes.fill(0)
        keyBytes.fill(0)

        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return encodeBytesToUnicode(combined)
    }

    fun decryptServers(
        encryptedPayload: String,
        masterKey: String = DEFAULT_MASTER_KEY
    ): Result<List<CatalogServerEntry>> = runCatching {
        val combined = decodeUnicodeToBytes(encryptedPayload).getOrThrow()
        require(combined.size > IV_LENGTH_BYTES) {
            "Payload cifrado incompleto (faltan bytes de IV/bloque)."
        }

        val iv = combined.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = combined.copyOfRange(IV_LENGTH_BYTES, combined.size)
        val keyBytes = deriveAes256Key(masterKey)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))

        val plainBytes = cipher.doFinal(ciphertext)
        keyBytes.fill(0)
        val jsonText = try {
            String(plainBytes, StandardCharsets.UTF_8)
        } finally {
            plainBytes.fill(0)
        }

        val bundle = compactJson.decodeFromString<CatalogEncryptedPayloadBundle>(jsonText)
        bundle.servers
    }

    fun buildCatalogDocument(
        catalogVersion: Int,
        updatedAtIsoUtc: String,
        announcement: String,
        appUpdate: CatalogAppUpdate,
        servers: List<Pair<TunnelProfile, ProfileSecrets>>,
        masterKey: String = DEFAULT_MASTER_KEY
    ): RemoteCatalogDocument {
        val encrypted = encryptServers(servers = servers, masterKey = masterKey)
        return RemoteCatalogDocument(
            catalogVersion = catalogVersion,
            updatedAt = updatedAtIsoUtc,
            announcement = announcement.trim(),
            appUpdate = appUpdate,
            encryptedPayload = encrypted
        )
    }

    fun encodeDocumentToJson(document: RemoteCatalogDocument): String =
        prettyJson.encodeToString(document)

    fun decodeDocumentFromJson(rawJson: String): Result<RemoteCatalogDocument> = runCatching {
        compactJson.decodeFromString<RemoteCatalogDocument>(rawJson)
    }
}
