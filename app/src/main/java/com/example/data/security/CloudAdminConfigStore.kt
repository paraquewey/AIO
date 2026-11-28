package com.example.data.security

import android.content.Context
import com.example.BuildConfig
import com.example.core.config.AppBuildMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

@Serializable
data class CloudAdminConfig(
    val githubPat: String = "",
    val repository: String = AppBuildMode.DEFAULT_GITHUB_REPOSITORY,
    val branch: String = AppBuildMode.DEFAULT_GITHUB_BRANCH,
    val catalogPath: String = AppBuildMode.DEFAULT_CATALOG_PATH,
    val lastPublishedVersion: Int = 0,
    val lastAnnouncement: String = "",
    val lastLatestVersionCode: Int = BuildConfig.VERSION_CODE,
    val lastLatestVersionName: String = BuildConfig.VERSION_NAME,
    val lastApkUrl: String = "",
    val lastUpdateMandatory: Boolean = false
)

class CloudAdminConfigStore(
    context: Context,
    private val cryptoManager: KeystoreCryptoManager
) {
    private val vaultFile = File(File(context.filesDir, "aio_vault").apply { mkdirs() }, "cloud_admin_config.enc")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    fun load(): CloudAdminConfig = synchronized(lock) {
        if (!vaultFile.exists()) return CloudAdminConfig()
        return runCatching {
            val decrypted = cryptoManager.decryptText(vaultFile.readText(StandardCharsets.UTF_8))
            json.decodeFromString<CloudAdminConfig>(decrypted)
        }.getOrDefault(CloudAdminConfig())
    }

    fun save(config: CloudAdminConfig) = synchronized(lock) {
        val sanitized = config.copy(
            githubPat = config.githubPat.trim(),
            repository = config.repository.trim().ifBlank { AppBuildMode.DEFAULT_GITHUB_REPOSITORY },
            branch = config.branch.trim().ifBlank { AppBuildMode.DEFAULT_GITHUB_BRANCH },
            catalogPath = config.catalogPath.trim().trimStart('/').ifBlank { AppBuildMode.DEFAULT_CATALOG_PATH },
            lastLatestVersionName = config.lastLatestVersionName.trim().ifBlank { BuildConfig.VERSION_NAME },
            lastApkUrl = config.lastApkUrl.trim()
        )
        val encoded = json.encodeToString(sanitized)
        val encrypted = cryptoManager.encryptText(encoded)
        vaultFile.writeText(encrypted, StandardCharsets.UTF_8)
    }
}
