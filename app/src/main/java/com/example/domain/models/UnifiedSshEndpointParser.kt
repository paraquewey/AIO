package com.example.domain.models

data class UnifiedSshEndpoint(
    val host: String,
    val port: Int,
    val username: String,
    val password: String
)

object UnifiedSshEndpointParser {
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65535

    fun parse(rawInput: String): Result<UnifiedSshEndpoint> {
        if (rawInput.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("Introduce una cadena con formato HOST:PUERTO@USUARIO:CONTRASEÑA.")
            )
        }

        val atIndex = rawInput.indexOf('@')
        if (atIndex < 0) {
            return Result.failure(
                IllegalArgumentException("Falta el separador '@' entre host:puerto y usuario:contraseña.")
            )
        }

        val rawEndpoint = rawInput.substring(0, atIndex).trim()
        val rawCredentials = rawInput.substring(atIndex + 1)

        val endpointResult = parseEndpointSection(rawEndpoint)
        val (normalizedHost, port) = endpointResult.getOrElse { return Result.failure(it) }

        val credentialsResult = parseCredentialsSection(rawCredentials)
        val (username, password) = credentialsResult.getOrElse { return Result.failure(it) }

        return Result.success(
            UnifiedSshEndpoint(
                host = normalizedHost,
                port = port,
                username = username,
                password = password
            )
        )
    }

    fun format(
        host: String,
        port: Int,
        username: String,
        password: String
    ): String {
        val normalizedHost = normalizeAndValidateHostForFormat(host).getOrThrow()
        require(port in MIN_PORT..MAX_PORT) {
            "El puerto debe estar entre $MIN_PORT y $MAX_PORT."
        }
        val cleanUser = username.trim()
        require(cleanUser.isNotEmpty()) {
            "El usuario no puede estar vacío."
        }
        require(!cleanUser.contains('@') && !cleanUser.contains(':')) {
            "El usuario no puede contener '@' ni ':'."
        }
        val serializedHost = if (normalizedHost.contains(':')) {
            "[$normalizedHost]"
        } else {
            normalizedHost
        }
        return "$serializedHost:$port@$cleanUser:$password"
    }

    private fun parseEndpointSection(rawEndpoint: String): Result<Pair<String, Int>> {
        if (rawEndpoint.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("El host y el puerto no pueden estar vacíos.")
            )
        }

        val normalizedHost: String
        val rawPort: String

        if (rawEndpoint.startsWith("[")) {
            val closeBracketIdx = rawEndpoint.indexOf(']')
            if (closeBracketIdx < 0) {
                return Result.failure(
                    IllegalArgumentException("Falta el corchete de cierre ']' en la dirección IPv6.")
                )
            }
            if (rawEndpoint.indexOf('[', startIndex = 1) >= 0 ||
                rawEndpoint.indexOf(']', startIndex = closeBracketIdx + 1) >= 0
            ) {
                return Result.failure(
                    IllegalArgumentException("Corchetes IPv6 mal balanceados en el host.")
                )
            }

            val innerHost = rawEndpoint.substring(1, closeBracketIdx).trim()
            validateHostContent(innerHost, requireIpv6 = true).onFailure {
                return Result.failure(it)
            }

            val afterBracket = rawEndpoint.substring(closeBracketIdx + 1).trimStart()
            if (!afterBracket.startsWith(":")) {
                return Result.failure(
                    IllegalArgumentException("Falta el puerto (':PUERTO') después de la dirección IPv6.")
                )
            }
            normalizedHost = innerHost
            rawPort = afterBracket.substring(1).trim()
        } else {
            if (rawEndpoint.contains('[') || rawEndpoint.contains(']')) {
                return Result.failure(
                    IllegalArgumentException("Corchetes IPv6 mal balanceados o en posición inválida.")
                )
            }

            val firstColon = rawEndpoint.indexOf(':')
            val lastColon = rawEndpoint.lastIndexOf(':')
            if (firstColon < 0) {
                return Result.failure(
                    IllegalArgumentException("Falta el puerto en el endpoint (usa HOST:PUERTO@USUARIO:CONTRASEÑA).")
                )
            }
            if (firstColon != lastColon) {
                return Result.failure(
                    IllegalArgumentException("Las direcciones IPv6 deben ir entre corchetes, por ejemplo [2001:db8::1]:443.")
                )
            }

            val candidateHost = rawEndpoint.substring(0, firstColon).trim()
            validateHostContent(candidateHost, requireIpv6 = false).onFailure {
                return Result.failure(it)
            }
            normalizedHost = candidateHost
            rawPort = rawEndpoint.substring(firstColon + 1).trim()
        }

        if (rawPort.isEmpty() || !rawPort.all { it in '0'..'9' }) {
            return Result.failure(
                IllegalArgumentException("El puerto debe ser un número entero entre $MIN_PORT y $MAX_PORT.")
            )
        }
        val port = rawPort.toIntOrNull()
        if (port == null || port !in MIN_PORT..MAX_PORT) {
            return Result.failure(
                IllegalArgumentException("El puerto debe estar entre $MIN_PORT y $MAX_PORT.")
            )
        }
        return Result.success(normalizedHost to port)
    }

    private fun parseCredentialsSection(rawCredentials: String): Result<Pair<String, String>> {
        val colonIdx = rawCredentials.indexOf(':')
        if (colonIdx < 0) {
            return Result.failure(
                IllegalArgumentException("Falta el separador ':' entre usuario y contraseña.")
            )
        }

        val username = rawCredentials.substring(0, colonIdx).trim()
        val password = rawCredentials.substring(colonIdx + 1)

        if (username.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("El usuario no puede estar vacío.")
            )
        }
        if (username.contains('@') || username.contains(':')) {
            return Result.failure(
                IllegalArgumentException("El usuario no puede contener '@' ni ':'.")
            )
        }

        return Result.success(username to password)
    }

    private fun normalizeAndValidateHostForFormat(rawHost: String): Result<String> {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("El host no puede estar vacío."))
        }
        if (trimmed.contains('@')) {
            return Result.failure(IllegalArgumentException("El host no puede contener '@'."))
        }

        return if (trimmed.startsWith("[") || trimmed.endsWith("]")) {
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]") || trimmed.length < 3) {
                return Result.failure(
                    IllegalArgumentException("Corchetes IPv6 malformados en el host.")
                )
            }
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            validateHostContent(inner, requireIpv6 = true).map { inner }
        } else {
            if (trimmed.contains('[') || trimmed.contains(']')) {
                return Result.failure(
                    IllegalArgumentException("Corchetes IPv6 malformados en el host.")
                )
            }
            val hasColon = trimmed.contains(':')
            validateHostContent(trimmed, requireIpv6 = hasColon).map { trimmed }
        }
    }

    private fun validateHostContent(
        host: String,
        requireIpv6: Boolean
    ): Result<Unit> {
        if (host.isEmpty()) {
            return Result.failure(IllegalArgumentException("El host no puede estar vacío."))
        }
        if (host.any { it.isWhitespace() }) {
            return Result.failure(IllegalArgumentException("El host no puede contener espacios en blanco."))
        }
        if (host.contains('@')) {
            return Result.failure(IllegalArgumentException("El host no puede contener '@'."))
        }
        if (host.contains('[') || host.contains(']')) {
            return Result.failure(IllegalArgumentException("Corchetes IPv6 mal balanceados en el host."))
        }
        if (host.contains('/') || host.contains('?') || host.contains('#')) {
            return Result.failure(IllegalArgumentException("El host contiene caracteres de ruta o esquema no válidos."))
        }
        if (requireIpv6) {
            val colonCount = host.count { it == ':' }
            if (colonCount < 2) {
                return Result.failure(
                    IllegalArgumentException("Los dos puntos ':' o corchetes en el host solo son válidos para direcciones IPv6.")
                )
            }
        } else if (host.contains(':')) {
            return Result.failure(
                IllegalArgumentException("Las direcciones IPv6 deben ir entre corchetes.")
            )
        }
        return Result.success(Unit)
    }
}
