package com.example.core.logger

import com.example.domain.models.DiagnosticCheckResult
import com.example.domain.models.LogEntry

object ClientLogSanitizer {
    const val REDACTED_MARKER = "[OCULTO POR SEGURIDAD]"

    private val urlRegex = Regex("""(?i)\b(?:https?|wss?|ssh|socks5)://[^\s),;]+""")
    private val userAtHostRegex = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+(?::\d{1,5})?\b""")
    private val credentialPairRegex = Regex(
        """(?i)\b(username|usuario|user|password|passwd|pwd|passphrase|token|secret|auth)\s*[:=]\s*[^\s,;)]+"""
    )
    private val headerLineRegex = Regex(
        """(?im)(?:^|\n|\s)(Host|Upgrade|Connection|User-Agent|Proxy-Authorization|Proxy-Connection|X-Online-Host|X-Forward-Host|Sec-WebSocket-Key|Sec-WebSocket-Version|Authorization)\s*:\s*[^\r\n]+"""
    )
    private val rawHttpMethodRegex = Regex(
        """(?i)\b(?:GET|POST|HEAD|PUT|DELETE|OPTIONS|PATCH|CONNECT)\s+\S+\s+HTTP/\d\.\d"""
    )
    private val payloadTagRegex = Regex(
        """(?i)\[(?:crlf|lf|cr|split|delay_split|host|port|raw|protocol|ssh|ua|method)\]"""
    )
    private val ipv4PortRegex = Regex(
        """\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?\b"""
    )
    private val ipv6PortRegex = Regex(
        """(?i)(?:\[[0-9a-f:]+(?::\d{1,5})?\]|(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4})(?::\d{1,5})?"""
    )
    private val domainPortRegex = Regex(
        """\b(?:[a-zA-Z0-9-]{1,63}\.)+[a-zA-Z]{2,24}(?::\d{1,5})?\b"""
    )
    private val spaceUserRegex = Regex(
        """(?i)\b(usuario|user|username)\s+([A-Za-z0-9._@-]+)"""
    )
    private val privateKeyRegex = Regex(
        """-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----"""
    )
    private val bearerRegex = Regex("""(?i)\bbearer\s+[A-Za-z0-9\-._~+/]+=*""")

    private val httpTransitionMilestoneRegex = Regex("""^HTTP/1\.[01]\s+\d{3}\s*->\s*200 OK$""", RegexOption.IGNORE_CASE)
    private val httpAutoReplaceMilestoneRegex = Regex("""^HTTP/1\.[01]\s+\d{3}\s+recibido\s*->\s*Auto-Replace a 200 OK$""", RegexOption.IGNORE_CASE)
    private val fingerPrintMilestoneRegex = Regex("""^Finger Print:\s*[A-Za-z0-9:._+/=-]{8,128}$""")
    private val kexMilestoneRegex = Regex("""^Key exchange algorithm:\s*[A-Za-z0-9._@+-]{3,128}$""")
    private val usingAlgoMilestoneRegex = Regex("""^Using algorithm:\s*[A-Za-z0-9._@+-]+(?:\s+[A-Za-z0-9._@+-]+){0,3}$""")

    private val httpConnectingMilestoneRegex = Regex("""^HTTP/1\.[01]\s+Conectando\.\.\.\s+200 OK$""", RegexOption.IGNORE_CASE)
    private val retryAttemptMilestoneRegex = Regex("""^Intentando\.\.\s*\(Intento\s+\d+/6\)$""", RegexOption.IGNORE_CASE)

    internal fun isSafeProtocolMilestone(trimmed: String): Boolean {
        if (trimmed.isEmpty()) return false
        if (ipv4PortRegex.containsMatchIn(trimmed) || urlRegex.containsMatchIn(trimmed)) return false
        return trimmed.equals("Conectando... 200 OK", ignoreCase = true) ||
            trimmed.equals("Iniciando sesión SSH", ignoreCase = true) ||
            trimmed.equals("Iniciando session SSH", ignoreCase = true) ||
            trimmed.equals("CONECTADO", ignoreCase = true) ||
            trimmed.equals("Servidor vencido...", ignoreCase = true) ||
            httpConnectingMilestoneRegex.matches(trimmed) ||
            retryAttemptMilestoneRegex.matches(trimmed) ||
            httpTransitionMilestoneRegex.matches(trimmed) ||
            httpAutoReplaceMilestoneRegex.matches(trimmed) ||
            fingerPrintMilestoneRegex.matches(trimmed) ||
            kexMilestoneRegex.matches(trimmed) ||
            usingAlgoMilestoneRegex.matches(trimmed)
    }

    /**
     * Security-only sanitization for Client Dev projection:
     * removes/redacts credentials, tokens, hosts, IPs, URLs, private payloads, and SSH banners
     * while preserving technical structure and permitted metrics (win, buf, RTT, attempt, status codes).
     */
    fun sanitizeTechnicalMessage(rawMessage: String): String {
        val trimmed = rawMessage.trim()
        if (trimmed.isEmpty()) return trimmed

        if (isSafeProtocolMilestone(trimmed)) {
            return trimmed
        }

        if (trimmed.startsWith("SSH Banner", ignoreCase = true)) {
            return "SSH Banner recibido ($REDACTED_MARKER)"
        }

        if (payloadTagRegex.containsMatchIn(trimmed) ||
            rawHttpMethodRegex.containsMatchIn(trimmed) ||
            headerLineRegex.containsMatchIn(trimmed)
        ) {
            return "Trama de transporte / headers ($REDACTED_MARKER)"
        }

        var result = trimmed
        result = privateKeyRegex.replace(result, "[PRIVATE_KEY_REDACTED]")
        result = bearerRegex.replace(result, "Bearer $REDACTED_MARKER")
        result = urlRegex.replace(result, REDACTED_MARKER)
        result = credentialPairRegex.replace(result) { match ->
            "${match.groupValues[1]}=$REDACTED_MARKER"
        }
        result = spaceUserRegex.replace(result) { match ->
            "${match.groupValues[1]} $REDACTED_MARKER"
        }
        result = userAtHostRegex.replace(result, REDACTED_MARKER)
        result = ipv4PortRegex.replace(result) { match ->
            val raw = match.value
            val ipOnly = raw.substringBefore(':')
            if (ipOnly == "127.0.0.1" || ipOnly == "0.0.0.0") raw else REDACTED_MARKER
        }
        result = ipv6PortRegex.replace(result) { match ->
            val raw = match.value
            if (raw.equals("::1", ignoreCase = true) || raw.equals("[::1]", ignoreCase = true)) {
                raw
            } else if (raw.count { it == ':' } >= 2) {
                REDACTED_MARKER
            } else {
                raw
            }
        }
        result = domainPortRegex.replace(result, REDACTED_MARKER)
        return result
    }

    fun sanitizeEntryForClient(entry: LogEntry): LogEntry =
        entry.copy(message = sanitizeTechnicalMessage(entry.message))

    fun sanitizeEntriesForClient(entries: List<LogEntry>): List<LogEntry> =
        entries.map(::sanitizeEntryForClient)

    fun sanitizeMessage(rawMessage: String): String {
        val trimmed = rawMessage.trim()
        if (trimmed.isEmpty()) return trimmed

        if (isSafeProtocolMilestone(trimmed)) {
            return trimmed
        }

        // High-level clean progress milestones for client UX without leaking infrastructure internals
        when {
            trimmed.startsWith("Solicitando inicio de AioVpnService", ignoreCase = true) ->
                return "Iniciando túnel..."
            trimmed.startsWith("Conectando Jump Host SSH", ignoreCase = true) ->
                return "Iniciando enlace intermedio..."
            trimmed.startsWith("Túnel Jump Host activo", ignoreCase = true) ->
                return "Enlace intermedio activo"
            trimmed.startsWith("Autenticando sesión SSH contra", ignoreCase = true) ->
                return "Iniciando sesión SSH en $REDACTED_MARKER..."
            trimmed.startsWith("Sesión SSH establecida", ignoreCase = true) ->
                return "Sesión SSH activa"
            trimmed.startsWith("SSH Port Forwarding", ignoreCase = true) ->
                return "Sesión SSH activa (Reenvío local listo)"
            trimmed.startsWith("Payload SSH/WS aceptado", ignoreCase = true) ->
                return "Handshake completado"
            trimmed.contains("Auto-Replace a 200 OK", ignoreCase = true) ->
                return "Handshake completado"
            trimmed.startsWith("Túnel activo", ignoreCase = true) ->
                return "Túnel protegido"
            trimmed.startsWith("SSH Banner", ignoreCase = true) ->
                return "Banner SSH recibido ($REDACTED_MARKER)"
            trimmed.startsWith("Motor SOCKS5 validado contra", ignoreCase = true) ->
                return "Motor SOCKS5 validado ($REDACTED_MARKER)"
            trimmed.startsWith("Error en handshake SOCKS5", ignoreCase = true) ->
                return "Error en handshake SOCKS5 ($REDACTED_MARKER)"
            trimmed.startsWith("Error conectando hacia", ignoreCase = true) ->
                return "Error conectando hacia $REDACTED_MARKER"
        }

        // Mask raw HTTP/WebSocket payload blocks and custom injection headers completely
        if (payloadTagRegex.containsMatchIn(trimmed) ||
            rawHttpMethodRegex.containsMatchIn(trimmed) ||
            headerLineRegex.containsMatchIn(trimmed)
        ) {
            return "Trama de transporte / headers ($REDACTED_MARKER)"
        }

        var result = trimmed
        result = urlRegex.replace(result, REDACTED_MARKER)
        result = credentialPairRegex.replace(result) { match ->
            "${match.groupValues[1]}=$REDACTED_MARKER"
        }
        result = userAtHostRegex.replace(result, REDACTED_MARKER)
        result = ipv4PortRegex.replace(result) { match ->
            val raw = match.value
            val ipOnly = raw.substringBefore(':')
            if (ipOnly == "127.0.0.1" || ipOnly == "0.0.0.0") raw else REDACTED_MARKER
        }
        result = domainPortRegex.replace(result, REDACTED_MARKER)
        return result
    }

    fun sanitizeLogEntry(entry: LogEntry): LogEntry =
        entry.copy(message = sanitizeMessage(entry.message))

    fun sanitizeLogs(entries: List<LogEntry>): List<LogEntry> =
        entries.map(::sanitizeLogEntry)

    fun sanitizeCheck(check: DiagnosticCheckResult): DiagnosticCheckResult =
        check.copy(
            title = sanitizeMessage(check.title),
            summary = sanitizeMessage(check.summary)
        )

    fun sanitizeKnownHostEndpoint(@Suppress("UNUSED_PARAMETER") endpoint: String): String =
        REDACTED_MARKER
}
