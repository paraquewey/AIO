package com.example.data.remote

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.core.config.AppBuildMode
import com.example.core.logger.AppLogger
import com.example.data.security.CatalogAppUpdate
import com.example.data.security.CatalogCryptoEngine
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.domain.repositories.ProfileRepository
import com.example.domain.repositories.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress

sealed class CatalogSyncOutcome {
    data class Updated(
        val catalogVersion: Int,
        val importedCount: Int,
        val announcement: String,
        val pendingAppUpdate: CatalogAppUpdate?
    ) : CatalogSyncOutcome()

    data class NotModified(
        val catalogVersion: Int,
        val cooldownSkipped: Boolean = false
    ) : CatalogSyncOutcome()
}

class CatalogSyncRepository(
    private val context: Context,
    private val profileRepository: ProfileRepository,
    private val settingsRepository: SettingsRepository,
    httpClient: OkHttpClient? = null,
    socksPortProvider: () -> Int? = { null },
    tunnelDnsResolver: ((String) -> List<InetAddress>?)? = null
) {
    private val clientFactory = CatalogHttpClientFactory(
        httpClientOverride = httpClient,
        socksPortProvider = socksPortProvider,
        tunnelDnsResolver = tunnelDnsResolver
    )

    suspend fun syncCatalog(
        forceNetworkCheck: Boolean = true,
        overrideUrl: String? = null
    ): Result<CatalogSyncOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsRepository.settings.first()
            val localProfiles = profileRepository.getAllProfiles()
            val now = System.currentTimeMillis()

            if (!forceNetworkCheck &&
                localProfiles.isNotEmpty() &&
                (now - settings.lastCatalogSyncMillis) in 0 until SYNC_COOLDOWN_MS
            ) {
                return@runCatching CatalogSyncOutcome.NotModified(
                    catalogVersion = settings.lastCatalogVersion,
                    cooldownSkipped = true
                )
            }

            val url = (overrideUrl ?: settings.catalogSyncUrl)
                .trim()
                .ifBlank { AppBuildMode.DEFAULT_RAW_CATALOG_URL }

            val reqBuilder = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", "AIOTunnelVPN-Client")

            val savedEtag = settings.catalogEtag?.takeIf { it.isNotBlank() }
            if (savedEtag != null && localProfiles.isNotEmpty()) {
                reqBuilder.header("If-None-Match", savedEtag)
            }
            val request = reqBuilder.build()

            clientFactory.executeWithRoutingAndRetry(
                tag = TAG,
                operationLabel = "GET catálogo ($url)"
            ) { client, _ ->
                client.newCall(request).execute().use { resp ->
                    if (resp.code == 304) {
                        settingsRepository.update {
                            it.copy(lastCatalogSyncMillis = now)
                        }
                        AppLogger.info(TAG, "Catálogo sin cambios (304 Not Modified · 0 bytes descargados)")
                        return@executeWithRoutingAndRetry CatalogSyncOutcome.NotModified(
                            catalogVersion = settings.lastCatalogVersion,
                            cooldownSkipped = false
                        )
                    }

                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code} al consultar catálogo remoto")
                    }

                    val rawJson = resp.body?.string().orEmpty()
                    if (rawJson.isBlank()) {
                        throw IllegalStateException("El catálogo remoto está vacío.")
                    }

                    val newEtag = resp.header("ETag")?.trim()?.takeIf { it.isNotBlank() }
                    val doc = CatalogCryptoEngine.decodeDocumentFromJson(rawJson).getOrThrow()
                    val decryptedServers = CatalogCryptoEngine.decryptServers(doc.encryptedPayload).getOrThrow()

                    val existingMap = localProfiles.associateBy { it.id }
                    val syncedIds = HashSet<String>(decryptedServers.size)
                    val syncedProfiles = ArrayList<TunnelProfile>(decryptedServers.size)

                    for (entry in decryptedServers) {
                        val existing = existingMap[entry.profile.id]
                        val mergedTags = (entry.profile.tags + CLOUD_CATALOG_TAG).distinct()
                        val sameRevision = existing != null && existing.updatedAtMillis == entry.profile.updatedAtMillis
                        val keepExistingHealth = sameRevision && existing != null && existing.healthStatus != ServerHealthStatus.UNTESTED
                        val profileToSave = entry.profile.copy(
                            isFavorite = existing?.isFavorite ?: entry.profile.isFavorite,
                            lastLatencyMs = if (sameRevision && existing != null) {
                                existing.lastLatencyMs ?: entry.profile.lastLatencyMs
                            } else {
                                entry.profile.lastLatencyMs
                            },
                            healthStatus = if (keepExistingHealth && existing != null) {
                                existing.healthStatus
                            } else {
                                entry.profile.healthStatus
                            },
                            healthFailureReason = if (keepExistingHealth && existing != null) {
                                existing.healthFailureReason
                            } else {
                                entry.profile.healthFailureReason
                            },
                            noteHtmlEnabled = if (AppBuildMode.isAdminMode) existing?.noteHtmlEnabled ?: false else false,
                            noteHtml = if (AppBuildMode.isAdminMode) existing?.noteHtml.orEmpty() else "",
                            tags = mergedTags
                        )
                        profileRepository.saveProfile(
                            profile = profileToSave,
                            secrets = entry.secrets.toProfileSecrets()
                        )
                        syncedIds.add(profileToSave.id)
                        syncedProfiles.add(profileToSave)
                    }

                    val preferredActiveId = syncedProfiles.firstOrNull {
                        it.effectiveHealthStatus(now) == ServerHealthStatus.WORKING
                    }?.id ?: syncedProfiles.firstOrNull { !it.isExpired(now) }?.id ?: syncedProfiles.firstOrNull()?.id

                    // In Client mode, prune stale cloud-catalog servers removed remotely
                    val prunedIds = HashSet<String>()
                    if (!AppBuildMode.isAdminMode) {
                        for (local in localProfiles) {
                            if (CLOUD_CATALOG_TAG in local.tags && local.id !in syncedIds) {
                                profileRepository.deleteProfile(local.id)
                                prunedIds.add(local.id)
                            }
                        }
                    }

                    settingsRepository.update { current ->
                        val currentSelectedValid = current.selectedProfileId != null &&
                            current.selectedProfileId !in prunedIds &&
                            (AppBuildMode.isAdminMode || current.selectedProfileId in syncedIds)
                        current.copy(
                            selectedProfileId = if (currentSelectedValid) {
                                current.selectedProfileId
                            } else {
                                preferredActiveId ?: current.selectedProfileId
                            },
                            catalogEtag = newEtag ?: current.catalogEtag,
                            lastCatalogSyncMillis = now,
                            lastCatalogVersion = doc.catalogVersion,
                            lastCatalogAnnouncement = doc.announcement
                        )
                    }

                    val pendingUpdate = doc.appUpdate.takeIf {
                        it.latestVersionCode > BuildConfig.VERSION_CODE &&
                            it.apkUrl.isNotBlank() &&
                            (it.mandatory || it.latestVersionCode != settings.dismissedUpdateVersionCode)
                    }

                    AppLogger.info(
                        TAG,
                        "Catálogo v${doc.catalogVersion} sincronizado en RAM (${decryptedServers.size} servidores)"
                    )

                    CatalogSyncOutcome.Updated(
                        catalogVersion = doc.catalogVersion,
                        importedCount = decryptedServers.size,
                        announcement = doc.announcement,
                        pendingAppUpdate = pendingUpdate
                    )
                }
            }
        }
    }

    suspend fun downloadApkUpdate(
        apkUrl: String,
        onProgress: (Int) -> Unit
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = apkUrl.trim()
            require(
                cleanUrl.startsWith("https://", ignoreCase = true) ||
                    cleanUrl.startsWith("http://127.0.0.1", ignoreCase = true)
            ) {
                "La URL de actualización debe usar HTTPS seguro."
            }

            val req = Request.Builder()
                .url(cleanUrl)
                .get()
                .header("User-Agent", "AIOTunnelVPN-Updater")
                .build()

            val updateDir = File(context.cacheDir, "apk_updates").apply { mkdirs() }
            val outFile = File(updateDir, "aio-tunnel-update.apk")
            if (outFile.exists()) outFile.delete()

            clientFactory.executeWithRoutingAndRetry(
                tag = TAG,
                operationLabel = "GET actualización APK"
            ) { client, _ ->
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("No se pudo descargar la actualización (HTTP ${resp.code}).")
                    }
                    val body = resp.body ?: throw IllegalStateException("Respuesta vacía al descargar APK.")
                    val totalBytes = body.contentLength()
                    val buf = ByteArray(16_384)
                    var downloaded = 0L
                    var lastPct = -1

                    body.byteStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            while (true) {
                                val read = input.read(buf)
                                if (read == -1) break
                                if (read > 0) {
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    if (totalBytes > 0) {
                                        val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            onProgress(pct)
                                        }
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                }
            }
            onProgress(100)
            require(outFile.exists() && outFile.length() > 0L) {
                "El archivo APK descargado está vacío."
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        }
    }

    companion object {
        private const val TAG = "CatalogSyncRepo"
        const val CLOUD_CATALOG_TAG = "cloud-catalog"
        const val SYNC_COOLDOWN_MS = 30L * 60L * 1000L
    }
}
