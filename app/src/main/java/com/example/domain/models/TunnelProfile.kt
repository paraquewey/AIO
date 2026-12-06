package com.example.domain.models

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import java.util.UUID

@Serializable
enum class ServerHealthStatus(val label: String) {
    UNTESTED("Sin probar"),
    WORKING("Sirve"),
    FAILED("No sirve")
}

@Serializable
enum class ProfileOrigin {
    LOCAL,
    REMOTE,
    DETACHED_LOCAL_COPY
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TunnelProfile(
    val id: String = UUID.randomUUID().toString(),
    val serverNumber: Int = 0,
    val name: String,
    val protocol: TunnelProtocol,
    val host: String,
    val port: Int,
    val username: String = "",
    // Secret fields are stored encrypted at rest via KeystoreCryptoManager; never exported by default
    val passwordSecretId: String? = null,
    val privateKeySecretId: String? = null,
    val passphraseSecretId: String? = null,
    val authMethod: SshAuthMethod = SshAuthMethod.PASSWORD,
    // Jump Host (SSH Multi-Hop or Intermediate HTTPS Proxy)
    val jumpHostEnabled: Boolean = false,
    val jumpHost: String = "",
    val jumpPort: Int = 22,
    val jumpUsername: String = "",
    val jumpAuthMethod: SshAuthMethod = SshAuthMethod.PASSWORD,
    val jumpPasswordSecretId: String? = null,
    val jumpPrivateKeySecretId: String? = null,
    val udpgwPort: Int = 7300,
    // TLS & Transport
    val transport: TransportType = TransportType.TCP,
    val tlsEnabled: Boolean = false,
    val tlsServerName: String = "",
    val tlsAlpn: String = "http/1.1",
    val verifyTlsCertificate: Boolean = true,
    val rawHttpPayload: String = "",
    // DNS & Routing
    val dnsMode: DnsMode = DnsMode.DNS_OVER_HTTPS,
    val useCustomDns: Boolean = false,
    val dnsServer: String = "1.1.1.1",
    val dnsServerSecondary: String = "1.0.0.1",
    val dohUrl: String = "https://cloudflare-dns.com/dns-query",
    val enableIpv6: Boolean = false,
    val bypassLan: Boolean = true,
    val mtu: Int = 1500,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.ALL_APPS,
    val splitTunnelPackages: List<String> = emptyList(),
    // Custom Server Message (HTML/CSS/JS)
    val serverMessageMode: ServerMessageMode = ServerMessageMode.ORIGINAL,
    val customServerMessageHtml: String = "",
    // Admin-only NOTE HTML card rendered in SSH tab (never distributed to Client)
    val noteHtmlEnabled: Boolean = false,
    val noteHtml: String = "",
    // Organization, Audit & Health Metadata
    val category: String = "General",
    val colorTagHex: Long = 0xFF7B61FFL,
    val tags: List<String> = emptyList(),
    val isFavorite: Boolean = false,
    val lastLatencyMs: Long? = null,
    @SerialName("createdAt")
    @JsonNames("createdAtMillis")
    val createdAtMillis: Long = System.currentTimeMillis(),
    @SerialName("updatedAt")
    @JsonNames("updatedAtMillis")
    val updatedAtMillis: Long = createdAtMillis,
    val editCount: Int = 0,
    @SerialName("expiresAt")
    @JsonNames("expiresAtMillis")
    val expiresAtMillis: Long? = null,
    val healthStatus: ServerHealthStatus = ServerHealthStatus.UNTESTED,
    val healthFailureReason: String? = null,
    // Optional raw config for imported Phase C native-core profiles
    val rawNativeConfigJson: String? = null,
    // Bloque 2B: provenance, immutable vault revision, policy flags, and deferred prune
    val origin: ProfileOrigin = ProfileOrigin.LOCAL,
    val remoteId: String? = null,
    val catalogVersion: Long = 0L,
    val secretRevision: Long = 0L,
    val isEditable: Boolean = true,
    val isExportable: Boolean = true,
    val pendingPrune: Boolean = false,
    val legacyProtocolName: String? = null
) {
    val createdAt: Long get() = createdAtMillis
    val updatedAt: Long get() = updatedAtMillis
    val expiresAt: Long? get() = expiresAtMillis

    fun effectiveProtocolLabel(): String =
        if (protocol.isSupportedSsh) {
            protocol.badgeCode
        } else {
            legacyProtocolName?.takeIf { it.isNotBlank() } ?: protocol.badgeCode
        }

    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean =
        expiresAtMillis != null && nowMillis > expiresAtMillis

    fun effectiveHealthStatus(nowMillis: Long = System.currentTimeMillis()): ServerHealthStatus =
        if (isExpired(nowMillis)) ServerHealthStatus.FAILED else healthStatus

    fun effectiveHealthReason(nowMillis: Long = System.currentTimeMillis()): String? =
        if (isExpired(nowMillis)) "Vencido" else healthFailureReason

    fun formattedServerNumber(): String =
        if (serverNumber > 0) "#%02d".format(serverNumber) else "#--"

    fun deepCopyForSnapshot(): TunnelProfile = copy(
        splitTunnelPackages = splitTunnelPackages.toList(),
        tags = tags.toList()
    )
}

data class ProfileSecrets(
    val password: String = "",
    val privateKeyPem: String = "",
    val keyPassphrase: String = "",
    val jumpPassword: String = "",
    val jumpPrivateKeyPem: String = "",
    val rawHttpPayload: String = ""
) {
    fun hasAnyCredential(): Boolean =
        password.isNotEmpty() || privateKeyPem.isNotEmpty() || keyPassphrase.isNotEmpty() ||
            jumpPassword.isNotEmpty() || jumpPrivateKeyPem.isNotEmpty()

    fun hasAnySecret(): Boolean = hasAnyCredential()

    fun hasAnyVaultMaterial(): Boolean =
        hasAnyCredential() || rawHttpPayload.isNotEmpty()
}
