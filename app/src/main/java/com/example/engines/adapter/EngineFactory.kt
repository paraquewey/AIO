package com.example.engines.adapter

import com.example.data.security.SshHostKeyStore
import com.example.domain.models.EngineFamily
import com.example.domain.models.TunnelProtocol
import com.example.engines.ssh.SshTunnelEngine

class EngineFactory(
    private val hostKeyStore: SshHostKeyStore
) {
    fun createForProtocol(protocol: TunnelProtocol): TunnelEngine {
        if (!protocol.isSupportedSsh) {
            throw UnsupportedOperationException(
                "El protocolo '${protocol.displayName}' no está soportado. Solo SSH con Payload está habilitado."
            )
        }
        return when (protocol.engineFamily) {
            EngineFamily.SSH -> SshTunnelEngine(hostKeyStore)
            null -> throw UnsupportedOperationException(
                "No existe motor activo para el protocolo '${protocol.displayName}'."
            )
        }
    }
}

