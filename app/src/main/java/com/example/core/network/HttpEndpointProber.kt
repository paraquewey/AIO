package com.example.core.network

import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import com.example.engines.http.RawTcpPayloadExecutor
import java.io.BufferedInputStream

/**
 * Sonda TCP/HTTP/WebSocket reutilizable para verificar conectividad y respuesta de payloads crudos
 * antes del handshake SSH o en diagnósticos puntuales.
 */
object HttpEndpointProber {
    fun probeHttpEndpoint(
        profile: TunnelProfile,
        secrets: ProfileSecrets,
        timeoutMs: Int = 3_500
    ): Pair<Long, String> {
        val useTls = RawTcpPayloadExecutor.usesTls(profile)
        val t0 = System.currentTimeMillis()
        val socket = RawTcpPayloadExecutor.connectRawSocket(
            host = profile.host.trim(),
            port = profile.port,
            useTls = useTls,
            sniHost = profile.tlsServerName.ifBlank { profile.host.trim() },
            verifyTlsCertificate = profile.verifyTlsCertificate,
            connectTimeoutMs = timeoutMs,
            readTimeoutMs = timeoutMs,
            protectSocket = null
        )

        return socket.use { sock ->
            val statusLine = if (profile.rawHttpPayload.isNotEmpty()) {
                val bufferedIn = BufferedInputStream(sock.getInputStream())
                RawTcpPayloadExecutor.executeRawPayloadHandshake(
                    socket = sock,
                    bufferedIn = bufferedIn,
                    profile = profile,
                    secrets = secrets,
                    baseReadTimeoutMs = timeoutMs
                )
            } else {
                if (useTls) {
                    "Handshake TLS directo (sin payload)"
                } else {
                    "Conexión TCP directa (sin payload)"
                }
            }
            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            elapsed to statusLine
        }
    }
}
