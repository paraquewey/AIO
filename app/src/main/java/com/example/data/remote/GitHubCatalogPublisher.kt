package com.example.data.remote

import android.util.Base64
import com.example.core.logger.AppLogger
import com.example.data.security.CatalogAppUpdate
import com.example.data.security.CatalogCryptoEngine
import com.example.data.security.CloudAdminConfig
import com.example.data.security.CloudAdminConfigStore
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class PublishCatalogRequest(
    val announcement: String,
    val appUpdate: CatalogAppUpdate
)

data class PublishCatalogResult(
    val catalogVersion: Int,
    val serverCount: Int,
    val commitSha: String?,
    val documentJson: String
)

class GitHubCatalogPublisher(
    private val configStore: CloudAdminConfigStore,
    httpClient: OkHttpClient? = null,
    private val apiBaseUrl: String = "https://api.github.com",
    socksPortProvider: () -> Int? = { null },
    tunnelDnsResolver: ((String) -> List<InetAddress>?)? = null
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val clientFactory = CatalogHttpClientFactory(
        httpClientOverride = httpClient,
        socksPortProvider = socksPortProvider,
        tunnelDnsResolver = tunnelDnsResolver
    )

    @Serializable
    private data class GitHubContentGetResponse(
        val sha: String? = null,
        val content: String? = null,
        val encoding: String? = null,
        val message: String? = null
    )

    @Serializable
    private data class GitHubContentPutRequest(
        val message: String,
        val content: String,
        val branch: String,
        val sha: String? = null
    )

    @Serializable
    private data class GitHubCommitInfo(
        val sha: String? = null
    )

    @Serializable
    private data class GitHubContentPutResponse(
        val commit: GitHubCommitInfo? = null,
        val message: String? = null
    )

    @Serializable
    private data class GitHubErrorBody(
        val message: String? = null
    )

    suspend fun publishCatalog(
        servers: List<Pair<TunnelProfile, ProfileSecrets>>,
        request: PublishCatalogRequest
    ): Result<PublishCatalogResult> = withContext(Dispatchers.IO) {
        runCatching {
            val config = configStore.load()
            require(config.githubPat.isNotBlank()) {
                "Configura tu GitHub Personal Access Token (PAT) en el icono de engranaje (Nube)."
            }
            val repoParts = config.repository.trim().split('/').filter { it.isNotBlank() }
            require(repoParts.size == 2) {
                "Repositorio inválido. Usa el formato propietario/repositorio (ej. paraquewey/AIO)."
            }
            val owner = repoParts[0]
            val repo = repoParts[1]
            val branch = config.branch.trim().ifBlank { "main" }
            val cleanPath = config.catalogPath.trim().trimStart('/').ifBlank { "catalog/servers_catalog.json" }
            val base = apiBaseUrl.trimEnd('/')
            val contentsEndpoint = "$base/repos/$owner/$repo/contents/$cleanPath"

            // 1. Fetch existing SHA & remote catalog_version (if file already exists)
            val existingInfo = fetchExistingFileInfo(
                url = "$contentsEndpoint?ref=$branch",
                pat = config.githubPat
            )

            val nextVersion = maxOf(existingInfo.remoteCatalogVersion, config.lastPublishedVersion) + 1
            val updatedAt = currentIsoUtcTimestamp()
            val document = CatalogCryptoEngine.buildCatalogDocument(
                catalogVersion = nextVersion,
                updatedAtIsoUtc = updatedAt,
                announcement = request.announcement,
                appUpdate = request.appUpdate,
                servers = servers
            )
            val documentJson = CatalogCryptoEngine.encodeDocumentToJson(document)
            val base64Content = Base64.encodeToString(
                documentJson.toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP
            )

            // 2. Execute GitHub Contents API PUT commit
            val putPayload = GitHubContentPutRequest(
                message = "chore(catalog): publish servers catalog v$nextVersion",
                content = base64Content,
                branch = branch,
                sha = existingInfo.sha
            )
            val putBody = json.encodeToString(putPayload)
                .toRequestBody("application/json; charset=utf-8".toMediaType())

            val putReq = Request.Builder()
                .url(contentsEndpoint)
                .put(putBody)
                .header("Authorization", "Bearer ${config.githubPat}")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "AIOTunnelVPN-Admin")
                .build()

            val commitSha = clientFactory.executeWithRoutingAndRetry(
                tag = TAG,
                operationLabel = "PUT catálogo v$nextVersion en GitHub"
            ) { client, _ ->
                client.newCall(putReq).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val apiMsg = runCatching {
                            json.decodeFromString<GitHubErrorBody>(rawBody).message
                        }.getOrNull()
                        throw IllegalStateException(
                            "Error GitHub HTTP ${resp.code}: ${apiMsg ?: "No se pudo publicar el catálogo"}"
                        )
                    }
                    runCatching {
                        json.decodeFromString<GitHubContentPutResponse>(rawBody).commit?.sha
                    }.getOrNull()
                }
            }

            // 3. Persist updated admin metadata securely in Keystore vault
            configStore.save(
                config.copy(
                    lastPublishedVersion = nextVersion,
                    lastAnnouncement = request.announcement.trim(),
                    lastLatestVersionCode = request.appUpdate.latestVersionCode,
                    lastLatestVersionName = request.appUpdate.latestVersionName.trim(),
                    lastApkUrl = request.appUpdate.apkUrl.trim(),
                    lastUpdateMandatory = request.appUpdate.mandatory
                )
            )

            AppLogger.info(
                TAG,
                "Catálogo v$nextVersion publicado en $owner/$repo:$branch ($cleanPath, ${servers.size} servidores)"
            )
            PublishCatalogResult(
                catalogVersion = nextVersion,
                serverCount = servers.size,
                commitSha = commitSha,
                documentJson = documentJson
            )
        }
    }

    fun buildOfflineCatalogJson(
        servers: List<Pair<TunnelProfile, ProfileSecrets>>,
        request: PublishCatalogRequest
    ): Pair<Int, String> {
        val config = configStore.load()
        val version = maxOf(1, config.lastPublishedVersion + 1)
        val document = CatalogCryptoEngine.buildCatalogDocument(
            catalogVersion = version,
            updatedAtIsoUtc = currentIsoUtcTimestamp(),
            announcement = request.announcement,
            appUpdate = request.appUpdate,
            servers = servers
        )
        return version to CatalogCryptoEngine.encodeDocumentToJson(document)
    }

    private data class ExistingGitHubFileInfo(
        val sha: String?,
        val remoteCatalogVersion: Int
    )

    private suspend fun fetchExistingFileInfo(url: String, pat: String): ExistingGitHubFileInfo {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $pat")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "AIOTunnelVPN-Admin")
            .build()

        return clientFactory.executeWithRoutingAndRetry(
            tag = TAG,
            operationLabel = "GET SHA remoto GitHub"
        ) { client, _ ->
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> ExistingGitHubFileInfo(sha = null, remoteCatalogVersion = 0)
                    in 200..299 -> {
                        val body = resp.body?.string().orEmpty()
                        val parsed = json.decodeFromString<GitHubContentGetResponse>(body)
                        val remoteVersion = parsed.content
                            ?.replace("\n", "")
                            ?.replace("\r", "")
                            ?.let { b64 ->
                                runCatching {
                                    val decoded = String(
                                        Base64.decode(b64, Base64.DEFAULT),
                                        StandardCharsets.UTF_8
                                    )
                                    CatalogCryptoEngine.decodeDocumentFromJson(decoded)
                                        .getOrNull()?.catalogVersion ?: 0
                                }.getOrDefault(0)
                            } ?: 0
                        ExistingGitHubFileInfo(sha = parsed.sha, remoteCatalogVersion = remoteVersion)
                    }
                    else -> {
                        val rawBody = resp.body?.string().orEmpty()
                        val apiMsg = runCatching {
                            json.decodeFromString<GitHubErrorBody>(rawBody).message
                        }.getOrNull()
                        throw IllegalStateException(
                            "Error al consultar catálogo existente (HTTP ${resp.code}): ${apiMsg ?: "Verifica PAT y repositorio"}"
                        )
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "GitHubPublisher"

        fun currentIsoUtcTimestamp(): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date())
        }
    }
}
