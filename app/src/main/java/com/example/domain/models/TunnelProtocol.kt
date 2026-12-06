package com.example.domain.models

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

object TunnelProtocolSerializer : KSerializer<TunnelProtocol> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.example.domain.models.TunnelProtocol", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: TunnelProtocol) {
        encoder.encodeString(value.name)
    }

    override fun deserialize(decoder: Decoder): TunnelProtocol =
        TunnelProtocol.fromStoredName(decoder.decodeString())
}

@Serializable(with = TunnelProtocolSerializer::class)
enum class TunnelProtocol(
    val displayName: String,
    val badgeCode: String,
    val defaultPort: Int,
    val isBuiltInEngine: Boolean,
    val engineFamily: EngineFamily?,
    val requirementNote: String? = null
) {
    SSH(
        displayName = "SSH Tunnel",
        badgeCode = "SSH",
        defaultPort = 22,
        isBuiltInEngine = true,
        engineFamily = EngineFamily.SSH
    ),
    SSH_JUMP(
        displayName = "SSH + Jump Host",
        badgeCode = "SSH-JUMP",
        defaultPort = 22,
        isBuiltInEngine = true,
        engineFamily = EngineFamily.SSH
    ),
    LEGACY_UNSUPPORTED(
        displayName = "Legado (No soportado)",
        badgeCode = "LEGADO",
        defaultPort = 22,
        isBuiltInEngine = false,
        engineFamily = null,
        requirementNote = "Este perfil usa un protocolo legado retirado. Edítalo y guárdalo como SSH válido para volver a conectarte."
    ),
    UNKNOWN(
        displayName = "Desconocido (No soportado)",
        badgeCode = "DESCONOCIDO",
        defaultPort = 22,
        isBuiltInEngine = false,
        engineFamily = null,
        requirementNote = "Protocolo desconocido en almacenamiento. Edítalo y guárdalo como SSH válido antes de conectar."
    );

    val isSupportedSsh: Boolean
        get() = this == SSH || this == SSH_JUMP

    companion object {
        val selectableProtocols: List<TunnelProtocol> = listOf(SSH, SSH_JUMP)

        val KNOWN_LEGACY_PROTOCOL_NAMES: Set<String> = setOf(
            "HTTP_PROXY",
            "HTTPS_PROXY",
            "SOCKS5",
            "SOCKS",
            "VLESS",
            "VMESS",
            "TROJAN",
            "SHADOWSOCKS",
            "SS",
            "WIREGUARD",
            "WG",
            "HYSTERIA2",
            "HY2",
            "TUIC",
            "NAIVE_PROXY",
            "NAIVE",
            "ANYTLS",
            "REALITY",
            "DNSTT",
            "SLIPSTREAM",
            "SLIP"
        )

        fun fromStoredName(rawName: String?): TunnelProtocol {
            val clean = rawName?.trim()?.uppercase().orEmpty()
            return when {
                clean == SSH.name -> SSH
                clean == SSH_JUMP.name -> SSH_JUMP
                clean == LEGACY_UNSUPPORTED.name || clean in KNOWN_LEGACY_PROTOCOL_NAMES -> LEGACY_UNSUPPORTED
                else -> UNKNOWN
            }
        }
    }
}

@Serializable
enum class EngineFamily {
    SSH
}

@Serializable
enum class SshAuthMethod {
    PASSWORD,
    PRIVATE_KEY
}

@Serializable
enum class DnsMode {
    SYSTEM_DEFAULT,
    PLAIN_DNS,
    DNS_OVER_HTTPS
}

@Serializable
enum class TransportType {
    TCP,
    TLS,
    WEBSOCKET,
    GRPC,
    QUIC
}

@Serializable
enum class SplitTunnelMode {
    ALL_APPS,
    INCLUDE_SELECTED,
    EXCLUDE_SELECTED
}

@Serializable
enum class ServerMessageMode(val label: String) {
    ORIGINAL("Original del servidor"),
    HIDDEN("Ocultar mensaje (Remove Server Message)"),
    CUSTOM_HTML("Personalizado (Custom HTML/CSS)")
}
