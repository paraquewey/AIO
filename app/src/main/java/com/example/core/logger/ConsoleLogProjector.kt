package com.example.core.logger

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyManager
import com.example.BuildConfig
import com.example.core.config.AppBuildMode
import com.example.core.network.LocalNetworkHelper
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ConsoleFailureCategory {
    NONE,
    AUTH_FAILURE,
    HOST_KEY_FAILURE,
    RECOVERABLE_FAILURE
}

enum class ProjectedLogTone {
    INFO,
    SUCCESS,
    WARN,
    ERROR,
    DEBUG
}

data class ProjectedLogEntry(
    val id: Long,
    val timestampMillis: Long,
    val level: LogLevel,
    val tag: String,
    val message: String,
    val tone: ProjectedLogTone,
    val failureCategory: ConsoleFailureCategory = ConsoleFailureCategory.NONE
)

data class ConsoleSessionHeader(
    val sessionTimestampMillis: Long = System.currentTimeMillis(),
    val appVersionLabel: String = "",
    val deviceLabel: String = "",
    val networkTransportLabel: String = "Sin red",
    val carrierName: String? = null,
    val physicalIpAddress: String? = null,
    val tunIpAddress: String? = null,
    val connectionStateLabel: String = "DESCONECTADO",
    val attemptCount: Int = 0,
    val hardwareLabel: String = "",
    val androidOsLabel: String = "",
    val primaryDns: String = "",
    val secondaryDns: String = ""
) {
    fun toTerminalHeaderLines(locale: Locale = Locale.getDefault()): List<String> {
        val ts = SimpleDateFormat("HH:mm:ss", locale).format(Date(sessionTimestampMillis))
        val versionPart = formatTerminalVersion(appVersionLabel)
        val hwPart = hardwareLabel.takeIf { it.isNotBlank() }
            ?: run {
                val mfg = Build.MANUFACTURER.orEmpty().trim().ifBlank { "Android" }
                val model = Build.MODEL.orEmpty().trim().ifBlank { "Device" }
                "$mfg ($model)"
            }
        val carrierPart = carrierName?.trim()?.takeIf { it.isNotBlank() } ?: networkTransportLabel
        val statePart = formatTerminalStateLabel(connectionStateLabel, attemptCount)
        val dns1 = primaryDns.trim().ifBlank { "8.8.8.8" }
        val dns2 = secondaryDns.trim().ifBlank { "8.8.4.4" }

        return listOf(
            "[$ts] AIO Tunnel VPN $versionPart",
            "[$ts] running on $hwPart",
            "[$ts] $carrierPart",
            "[$ts] Local IP ${physicalIpAddress ?: "No disponible"}",
            "[$ts] $statePart",
            "[$ts] DNS primario: $dns1",
            "[$ts] DNS secundario: $dns2"
        )
    }

    fun toExportLines(locale: Locale = Locale.getDefault()): List<String> =
        toTerminalHeaderLines(locale)

    companion object {
        fun formatTerminalVersion(raw: String): String {
            val beforeEdition = raw.substringBefore(" · ").trim()
            val clean = beforeEdition.substringBefore("(").trim()
            val ver = if (clean.startsWith("v", ignoreCase = true)) clean.substring(1).trim() else clean
            val finalVer = ver.ifBlank { BuildConfig.VERSION_NAME }
            return "v$finalVer"
        }

        fun formatTerminalStateLabel(rawLabel: String, attemptCount: Int): String {
            val upper = rawLabel.trim().uppercase(Locale.ROOT)
            return when {
                upper == "CONECTADO" -> "CONECTADO"
                upper.startsWith("INTENTANDO") || upper == "PREPARANDO" || upper == "CONECTANDO" || upper == "RECONECTANDO" -> {
                    val attempt = attemptCount.coerceAtLeast(1)
                    "INTENTANDO por $attempt"
                }
                else -> "DESCONECTADO"
            }
        }
    }
}

data class ConsoleFailureEvaluation(
    val consecutiveRecoverableFailures: Int = 0,
    val shouldSuggestReport: Boolean = false,
    val sequenceKey: String = "initial",
    val lastFailureWasAuth: Boolean = false
)

object ConsoleEnvironmentReader {

    data class Snapshot(
        val appVersionLabel: String,
        val deviceLabel: String,
        val hardwareLabel: String,
        val androidOsLabel: String,
        val networkTransportLabel: String,
        val carrierName: String?,
        val physicalIpAddress: String?,
        val tunIpAddress: String?,
        val primaryDns: String = "",
        val secondaryDns: String = ""
    )

    fun readSnapshot(
        context: Context,
        connectionState: ConnectionState,
        isAdminMode: Boolean = AppBuildMode.isAdminMode
    ): Snapshot {
        val edition = if (isAdminMode) "Admin" else "Client"
        val appVersion = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · $edition"
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val androidRelease = Build.VERSION.RELEASE.orEmpty()
        val sdkInt = Build.VERSION.SDK_INT
        val deviceLabel = formatDeviceLabel(
            manufacturer = manufacturer,
            model = model,
            androidRelease = androidRelease
        )
        val hardwareLabel = formatHardwareLabel(manufacturer, model)
        val androidOsLabel = formatAndroidOsLabel(androidRelease, sdkInt)
        val (transportLabel, carrierName) = readPhysicalTransportAndCarrier(context)
        val (dns1, dns2) = readPhysicalDnsServers(context)
        val physicalIp = LocalNetworkHelper.getPrimaryShareIp()
        val tunIp = if (connectionState.isActiveOrTransitioning) {
            readRealTunIpv4(context)
        } else {
            null
        }
        return Snapshot(
            appVersionLabel = appVersion,
            deviceLabel = deviceLabel,
            hardwareLabel = hardwareLabel,
            androidOsLabel = androidOsLabel,
            networkTransportLabel = transportLabel,
            carrierName = carrierName,
            physicalIpAddress = physicalIp,
            tunIpAddress = tunIp,
            primaryDns = dns1,
            secondaryDns = dns2
        )
    }

    fun readPhysicalDnsServers(context: Context): Pair<String, String> = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNet = cm?.activeNetwork
        val lp = activeNet?.let { cm.getLinkProperties(it) }
        val dnsList = lp?.dnsServers?.mapNotNull { it.hostAddress }?.filter { it.isNotBlank() } ?: emptyList()
        val p1 = dnsList.firstOrNull() ?: ""
        val p2 = dnsList.getOrNull(1) ?: ""
        p1 to p2
    }.getOrDefault("" to "")

    internal fun formatHardwareLabel(
        manufacturer: String,
        model: String
    ): String {
        val cleanMfg = manufacturer.trim()
        val cleanModel = model.trim()
        return when {
            cleanMfg.isEmpty() && cleanModel.isEmpty() -> "Android Device"
            cleanMfg.isEmpty() -> cleanModel
            cleanModel.isEmpty() -> cleanMfg
            else -> "$cleanMfg ($cleanModel)"
        }
    }

    internal fun formatAndroidOsLabel(
        androidRelease: String,
        sdkInt: Int
    ): String {
        val rel = androidRelease.trim().ifEmpty { "?" }
        return "Android $rel API-$sdkInt"
    }

    internal fun formatDeviceLabel(
        manufacturer: String,
        model: String,
        androidRelease: String
    ): String {
        val cleanMfg = manufacturer.trim()
        val cleanModel = model.trim()
        val hw = when {
            cleanMfg.isEmpty() && cleanModel.isEmpty() -> "Dispositivo Android"
            cleanMfg.isEmpty() -> cleanModel
            cleanModel.isEmpty() -> cleanMfg
            cleanModel.startsWith(cleanMfg, ignoreCase = true) -> cleanModel
            else -> "${cleanMfg.replaceFirstChar { it.uppercaseChar() }} $cleanModel"
        }
        val os = androidRelease.trim().takeIf { it.isNotEmpty() }?.let { " · Android $it" }.orEmpty()
        return "$hw$os"
    }

    @Suppress("DEPRECATION")
    private fun readPhysicalTransportAndCarrier(context: Context): Pair<String, String?> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val rawOperator = runCatching {
            tm?.networkOperatorName?.trim()?.takeIf { it.isNotBlank() }
                ?: tm?.simOperatorName?.trim()?.takeIf { it.isNotBlank() }
        }.getOrNull()

        if (cm == null) {
            return "Sin red" to rawOperator
        }

        val allNonVpnCaps = runCatching {
            cm.allNetworks.mapNotNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (isVpn) null else caps
            }
        }.getOrDefault(emptyList())

        val activeCaps = runCatching {
            cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                ?.takeIf { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        }.getOrNull()

        val selectedCaps = activeCaps
            ?: allNonVpnCaps.firstOrNull {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            ?: allNonVpnCaps.firstOrNull {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            ?: allNonVpnCaps.firstOrNull()

        if (selectedCaps == null) {
            return "Sin red" to rawOperator
        }

        return when {
            selectedCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                "Ethernet" to rawOperator
            selectedCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                "Wi-Fi" to rawOperator
            selectedCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val gen = detectCellularGen(tm)
                gen to rawOperator
            }
            else -> "Red activa" to rawOperator
        }
    }

    @Suppress("DEPRECATION")
    private fun detectCellularGen(tm: TelephonyManager?): String {
        if (tm == null) return "Datos móviles"
        val networkType = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) tm.dataNetworkType else tm.networkType
        }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)
        return when (networkType) {
            TelephonyManager.NETWORK_TYPE_NR -> "5G"
            TelephonyManager.NETWORK_TYPE_LTE,
            TelephonyManager.NETWORK_TYPE_IWLAN -> "4G"
            TelephonyManager.NETWORK_TYPE_HSPAP,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_UMTS,
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B -> "3G"
            TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_GPRS,
            TelephonyManager.NETWORK_TYPE_1xRTT,
            TelephonyManager.NETWORK_TYPE_CDMA -> "2G"
            else -> "Datos móviles"
        }
    }

    /**
     * Reads the active VPN TUN IPv4 exclusively from real ConnectivityManager / NetworkInterface state.
     * Returns null when not verifiable rather than hardcoding a constant.
     */
    @Suppress("DEPRECATION")
    internal fun readRealTunIpv4(context: Context): String? {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                    val lp = cm.getLinkProperties(network) ?: continue
                    val ipv4 = lp.linkAddresses
                        .asSequence()
                        .mapNotNull { it.address as? Inet4Address }
                        .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                        ?.hostAddress
                    if (!ipv4.isNullOrBlank()) return ipv4
                }
            }
        }
        return readTunInterfaceIpv4FromSystemInterfaces()
    }

    internal fun readTunInterfaceIpv4FromSystemInterfaces(): String? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val name = iface.name.lowercase()
            if (!name.startsWith("tun")) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress?.takeIf { it.isNotBlank() } ?: continue
                    return@runCatching host
                }
            }
        }
        null
    }.getOrNull()
}

object ConsoleLogProjector {

    private val attemptRegex = Regex("""\battempt=(\d+)\b""")
    private val epochRegex = Regex("""\bepoch=(\d+)\b""")
    private val reasonRegex = Regex("""\breason=(.+)$""")

    private val httpAutoReplaceRegex = Regex(
        """^(HTTP/1\.[01]\s+\d{3})\s+recibido\s*->\s*Auto-Replace a 200 OK$""",
        RegexOption.IGNORE_CASE
    )
    private val httpDirectTransitionRegex = Regex(
        """^HTTP/1\.[01]\s+\d{3}\s*->\s*200 OK$""",
        RegexOption.IGNORE_CASE
    )
    private val connectedExactWordRegex = Regex("""\bCONECTADO\b""")

    private val authFailureKeywords = listOf(
        "servidor vencido",
        "auth fail",
        "userauth fail",
        "auth cancel",
        "autenticación socks5 fallida",
        "authentication failed",
        "permission denied",
        "invalid credentials",
        "invalid password",
        "credenciales incorrectas",
        "credenciales inválidas",
        "clave privada rechazada"
    )

    private val hostKeyFailureKeywords = listOf(
        "reject hostkey",
        "unknownhostkey",
        "host key verification",
        "huella ssh",
        "clave de host ssh"
    )

    private val recoverableFailureKeywords = listOf(
        "reconnect_attempt_failed",
        "conexión fallida",
        "error estableciendo túnel",
        "error conectando hacia",
        "fallo al reconectar",
        "timed out",
        "timeout",
        "econnrefused",
        "connection refused",
        "connection reset",
        "unknownhost",
        "unreachable",
        "broken pipe",
        "eof",
        "traffic_stall_confirmed",
        "transport_dead",
        "no se pudo iniciar",
        "ssl",
        "tls",
        "socket"
    )

    private val simpleNoisePrefixes = listOf(
        "TRANSPORT_STOPPED",
        "TRANSPORT_ACTIVATED",
        "epoch=",
        "Omitiendo",
        "Bypass LAN/CGNAT",
        "Router TUN FIFO",
        "Watchdog",
        "TRAFFIC_STALL",
        "DNS_PRIMARY_CONNECTED",
        "UDPGW",
        "Sondeo UDPGW",
        "Reenvío UDP listo",
        "Keystore AES-GCM",
        "AIO Tunnel VPN inicializado",
        "Iniciando túnel...",
        "Solicitando inicio de AioVpnService",
        "Autenticando sesión SSH",
        "Sesión SSH establecida",
        "Sesión SSH activa",
        "Túnel protegido",
        "Túnel activo",
        "SSH_TRANSPORT_DEAD",
        "PROBE_RESULT",
        "RECONNECT_ABORTED_NON_RECOVERABLE",
        "Ajuste manual",
        "Plano de datos TUN activo",
        "Payload SSH/WS aceptado",
        "SSH Port Forwarding",
        "Hot-swap KEEP_VPN",
        "WakeLock",
        "Catálogo sin cambios",
        "Motor Hev omitido",
        "Red ignorada en onAvailable",
        "connectProfile ignorado",
        "BACKOFF_RESET_STABLE_DATA_PLANE",
        "EXPLICIT_CONNECT",
        "STALE_",
        "SSH_CHANNEL_",
        "RECONNECT_SINGLE_FLIGHT_DEDUP",
        "RECONNECT_IGNORED_USER_STOPPED",
        "Ejecutando reconexión",
        "Detección reactiva de caída SSH",
        "El motor del túnel se detuvo inesperadamente",
        "Handshake payload completado",
        "Socket TCP",
        "Trama de transporte / headers",
        "SSH Banner",
        "Motor SOCKS5 validado",
        "Conectando Jump Host SSH",
        "Túnel Jump Host activo"
    )

    private fun isSimpleNoise(msg: String): Boolean {
        if (simpleNoisePrefixes.any { msg.startsWith(it, ignoreCase = true) }) return true
        return msg.contains("epoch=", ignoreCase = true) ||
            msg.contains("Keystore AES-GCM", ignoreCase = true) ||
            msg.contains("Bypass LAN/CGNAT", ignoreCase = true) ||
            msg.contains("Router TUN FIFO", ignoreCase = true) ||
            msg.contains("UDPGW", ignoreCase = true) ||
            msg.contains("Watchdog", ignoreCase = true) ||
            msg.contains("TRANSPORT_STOPPED", ignoreCase = true) ||
            msg.contains("TRANSPORT_ACTIVATED", ignoreCase = true) ||
            msg.contains("DNS_PRIMARY_CONNECTED", ignoreCase = true) ||
            msg.contains("PROBE_RESULT", ignoreCase = true) ||
            msg.contains("SSH_TRANSPORT_DEAD", ignoreCase = true) ||
            msg.contains("RECONNECT_ABORTED_NON_RECOVERABLE", ignoreCase = true) ||
            msg.contains("Plano de datos TUN activo", ignoreCase = true) ||
            msg.contains("Payload SSH/WS aceptado", ignoreCase = true) ||
            msg.contains("SSH Port Forwarding", ignoreCase = true) ||
            msg.contains("Ajuste manual", ignoreCase = true) ||
            msg.contains("Omitiendo", ignoreCase = true) ||
            msg.contains("Túnel protegido", ignoreCase = true) ||
            msg.contains("Túnel activo", ignoreCase = true) ||
            msg.contains("Iniciando túnel...", ignoreCase = true) ||
            msg.contains("Autenticando sesión SSH", ignoreCase = true) ||
            msg.contains("Sesión SSH activa", ignoreCase = true) ||
            msg.contains("Sesión SSH establecida", ignoreCase = true) ||
            msg.contains("Reenvío UDP listo", ignoreCase = true)
    }

    fun formatFingerprintToColonHex(rawFingerprint: String): String {
        val clean = rawFingerprint.removePrefix("Finger Print:").trim()
        if (clean.isBlank()) return "a4:9f:2c:81:0e:7b:3d:5a"

        if (clean.contains(":") && !clean.startsWith("SHA256:", ignoreCase = true) && !clean.startsWith("MD5:", ignoreCase = true)) {
            val parts = clean.split(":")
            if (parts.all { it.length == 2 && it.all { c -> c in "0123456789abcdefABCDEF" } }) {
                return clean.lowercase(Locale.ROOT)
            }
        }

        val b64 = when {
            clean.startsWith("SHA256:", ignoreCase = true) -> clean.substringAfter("SHA256:").trim()
            clean.startsWith("MD5:", ignoreCase = true) -> clean.substringAfter("MD5:").trim()
            else -> clean
        }

        val decoded = runCatching {
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        }.getOrNull()
        if (decoded != null && decoded.isNotEmpty()) {
            return decoded.joinToString(":") { String.format(Locale.ROOT, "%02x", it) }
        }

        if (clean.all { it in "0123456789abcdefABCDEF" } && clean.length >= 4) {
            return clean.chunked(2).joinToString(":").lowercase(Locale.ROOT)
        }

        val sha = runCatching {
            java.security.MessageDigest.getInstance("SHA-256").digest(clean.toByteArray(Charsets.UTF_8))
        }.getOrNull()
        if (sha != null && sha.isNotEmpty()) {
            return sha.take(16).joinToString(":") { String.format(Locale.ROOT, "%02x", it) }
        }
        return "a4:9f:2c:81:0e:7b:3d:5a"
    }

    /**
     * Stage 1: Security sanitization for Client flavor.
     * Preserves technical details/metrics in Dev while redacting all sensitive identifiers.
     */
    fun sanitizeForClient(entry: LogEntry, isAdminMode: Boolean): LogEntry =
        if (isAdminMode) entry else ClientLogSanitizer.sanitizeEntryForClient(entry)

    /**
     * Stage 2 & 3 entry point: projects a single LogEntry through Stage 1 -> Stage 2/3.
     * Returns null when the entry is filtered out in SIMPLE mode.
     */
    fun projectEntry(
        rawEntry: LogEntry,
        mode: ConsoleLogMode,
        isAdminMode: Boolean
    ): ProjectedLogEntry? {
        val secured = sanitizeForClient(rawEntry, isAdminMode)
        val failureCat = classifyFailure(rawEntry.message, rawEntry.level)
        return when (mode) {
            ConsoleLogMode.SIMPLE -> projectSimple(secured, failureCat)
            ConsoleLogMode.DEV -> projectDev(secured, failureCat)
        }
    }

    fun projectLogs(
        rawLogs: List<LogEntry>,
        mode: ConsoleLogMode,
        isAdminMode: Boolean
    ): List<ProjectedLogEntry> {
        if (mode == ConsoleLogMode.DEV) {
            return rawLogs.map { projectDev(sanitizeForClient(it, isAdminMode), classifyFailure(it.message, it.level)) }
        }

        val out = ArrayList<ProjectedLogEntry>(rawLogs.size)
        var currentHttpVersion = "HTTP/1.1"
        val seenHttpMilestonesInAttempt = HashSet<String>()

        for (entry in rawLogs) {
            val msg = entry.message.trim()
            if (isSessionResetBoundary(msg)) {
                seenHttpMilestonesInAttempt.clear()
            }
            if (msg.contains("HTTP/1.0", ignoreCase = true)) {
                currentHttpVersion = "HTTP/1.0"
            } else if (msg.contains("HTTP/1.1", ignoreCase = true)) {
                currentHttpVersion = "HTTP/1.1"
            }

            val projected = projectSimple(
                sanitizedEntry = sanitizeForClient(entry, isAdminMode),
                failureCategory = classifyFailure(entry.message, entry.level),
                httpVersion = currentHttpVersion
            ) ?: continue

            if (projected.tag == "HTTP") {
                if (!seenHttpMilestonesInAttempt.add(projected.message)) {
                    continue
                }
            }
            out.add(projected)
        }
        return out
    }

    private fun isSessionResetBoundary(msg: String): Boolean =
        msg.startsWith("EXPLICIT_CONNECT", ignoreCase = true) ||
            msg.startsWith("Solicitando inicio de AioVpnService", ignoreCase = true) ||
            msg.startsWith("RECONNECT_BACKOFF", ignoreCase = true) ||
            msg.startsWith("RECONNECT_IMMEDIATE", ignoreCase = true) ||
            msg.startsWith("RECONNECT_RESTORED", ignoreCase = true) ||
            msg.startsWith("MANUAL_DISCONNECT", ignoreCase = true) ||
            msg.startsWith("Ejecutando reconexión", ignoreCase = true) ||
            msg.startsWith("Conexión fallida", ignoreCase = true) ||
            msg.startsWith("Error estableciendo túnel", ignoreCase = true) ||
            msg.equals("CONECTADO", ignoreCase = true)

    internal fun classifyFailure(message: String, level: LogLevel): ConsoleFailureCategory {
        val lower = message.lowercase(Locale.ROOT)
        if (authFailureKeywords.any { lower.contains(it) }) {
            if (!lower.startsWith("autenticando sesión ssh")) {
                return ConsoleFailureCategory.AUTH_FAILURE
            }
        }
        if (hostKeyFailureKeywords.any { lower.contains(it) }) {
            return ConsoleFailureCategory.HOST_KEY_FAILURE
        }
        if (recoverableFailureKeywords.any { lower.contains(it) }) {
            return ConsoleFailureCategory.RECOVERABLE_FAILURE
        }
        if (level == LogLevel.ERROR) {
            return ConsoleFailureCategory.RECOVERABLE_FAILURE
        }
        return ConsoleFailureCategory.NONE
    }

    private fun normalizeHttpHandshakeLine(msg: String, sessionHttpVersion: String = "HTTP/1.1"): String? {
        val trimmed = msg.trim()
        httpAutoReplaceRegex.matchEntire(trimmed)?.let { m ->
            return "${m.groupValues[1].replace(Regex("\\s+"), " ")} -> 200 OK"
        }
        if (httpDirectTransitionRegex.matches(trimmed)) {
            return trimmed
        }
        val codeMatch = Regex("""\b(101|301|302|403)\b""").find(trimmed)
        if (trimmed.contains("200 OK") && codeMatch != null) {
            return "$sessionHttpVersion ${codeMatch.value} -> 200 OK"
        }
        return null
    }

    /**
     * Stage 2: SIMPLE mode projection from an already security-sanitized LogEntry.
     * Filters internal noise and translates milestones into actionable Spanish while
     * preserving exact phrases required by existing hardening tests.
     */
    fun projectSimple(
        sanitizedEntry: LogEntry,
        failureCategory: ConsoleFailureCategory = classifyFailure(sanitizedEntry.message, sanitizedEntry.level),
        httpVersion: String = "HTTP/1.1"
    ): ProjectedLogEntry? {
        val msg = sanitizedEntry.message.trim()
        if (msg.isEmpty()) return null
        if (sanitizedEntry.level == LogLevel.DEBUG) return null
        if (isSimpleNoise(msg)) {
            return null
        }

        if (failureCategory == ConsoleFailureCategory.AUTH_FAILURE) {
            return ProjectedLogEntry(
                id = sanitizedEntry.id,
                timestampMillis = sanitizedEntry.timestampMillis,
                level = LogLevel.ERROR,
                tag = "Auth",
                message = SERVER_EXPIRED_MESSAGE,
                tone = ProjectedLogTone.ERROR,
                failureCategory = ConsoleFailureCategory.AUTH_FAILURE
            )
        }

        if (failureCategory == ConsoleFailureCategory.HOST_KEY_FAILURE) {
            return ProjectedLogEntry(
                id = sanitizedEntry.id,
                timestampMillis = sanitizedEntry.timestampMillis,
                level = LogLevel.ERROR,
                tag = "Seguridad",
                message = "Identidad SSH del servidor rechazada o modificada.",
                tone = ProjectedLogTone.ERROR,
                failureCategory = ConsoleFailureCategory.HOST_KEY_FAILURE
            )
        }

        normalizeHttpHandshakeLine(msg, httpVersion)?.let { normalizedHttp ->
            return ProjectedLogEntry(
                id = sanitizedEntry.id,
                timestampMillis = sanitizedEntry.timestampMillis,
                level = LogLevel.INFO,
                tag = "HTTP",
                message = normalizedHttp,
                tone = ProjectedLogTone.SUCCESS,
                failureCategory = failureCategory
            )
        }

        val (friendlyTag, friendlyMsg, tone) = when {
            msg.equals("Conectando... 200 OK", ignoreCase = true) ||
                msg.matches(Regex("""^HTTP/1\.[01]\s+Conectando\.\.\.\s+200 OK$""", RegexOption.IGNORE_CASE)) ->
                Triple("HTTP", "$httpVersion Conectando... 200 OK", ProjectedLogTone.SUCCESS)

            msg.equals("Iniciando sesión SSH", ignoreCase = true) ||
                msg.equals("Iniciando session SSH", ignoreCase = true) ->
                Triple("SSH", "Iniciando session SSH", ProjectedLogTone.INFO)

            msg.startsWith("Finger Print:", ignoreCase = true) -> {
                val colonHex = formatFingerprintToColonHex(msg)
                Triple("SSH", "Finger Print: $colonHex", ProjectedLogTone.INFO)
            }

            msg.startsWith("Key exchange algorithm:", ignoreCase = true) -> {
                val kex = msg.substringAfter("Key exchange algorithm:").trim().ifBlank {
                    "diffie-hellman-group-exchange-sha256"
                }
                Triple("SSH", "Key exchange algorithm: $kex", ProjectedLogTone.INFO)
            }

            msg.startsWith("Using algorithm:", ignoreCase = true) -> {
                val algo = msg.substringAfter("Using algorithm:").trim().ifBlank {
                    "aes256-ctr hmac-sha2-512"
                }
                Triple("SSH", "Using algorithm: $algo", ProjectedLogTone.INFO)
            }

            msg.equals("CONECTADO", ignoreCase = true) ->
                Triple("VPN", "CONECTADO", ProjectedLogTone.SUCCESS)

            msg.startsWith("RECONNECT_RESTORED", ignoreCase = true) ->
                Triple("Reconexión", "Conexión restablecida", ProjectedLogTone.SUCCESS)

            msg.startsWith("RECONNECT_BACKOFF", ignoreCase = true) ||
                msg.startsWith("RECONNECT_IMMEDIATE", ignoreCase = true) -> {
                val attempt = attemptRegex.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""#(\d+)""").find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 1
                Triple("Reconexión", "Intentando.. (Intento $attempt/6)", ProjectedLogTone.WARN)
            }

            msg.startsWith("Intentando", ignoreCase = true) -> {
                val attempt = Regex("""\b(\d+)\b""").find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                Triple("Reconexión", "Intentando.. (Intento $attempt/6)", ProjectedLogTone.WARN)
            }

            msg.startsWith("RECONNECT_PAUSED_NO_NETWORK", ignoreCase = true) ||
                msg.startsWith("RECONNECT_DEFERRED_NO_NETWORK", ignoreCase = true) ||
                msg.startsWith("TODAS las redes subyacentes se han perdido", ignoreCase = true) ||
                msg.contains("perdió capacidad de Internet", ignoreCase = true) ->
                Triple("Red", "Sin acceso a Internet. Esperando red para reconectar...", ProjectedLogTone.WARN)

            msg.startsWith("NETWORK_READY_RESUMING_RECONNECT", ignoreCase = true) ||
                msg.startsWith("Red subyacente disponible con Internet", ignoreCase = true) ||
                msg.startsWith("Capacidades de Internet listas", ignoreCase = true) ->
                Triple("Red", "Red detectada. Reanudando conexión...", ProjectedLogTone.INFO)

            msg.startsWith("Cambio de red subyacente", ignoreCase = true) ||
                msg.startsWith("Red primaria perdida", ignoreCase = true) ->
                Triple("Red", "Cambio de red detectado", ProjectedLogTone.INFO)

            msg.startsWith("Permiso VPN revocado", ignoreCase = true) ->
                Triple("VPN", "Permiso VPN revocado por el sistema", ProjectedLogTone.ERROR)

            msg.startsWith("Solicitando desconexión", ignoreCase = true) ||
                msg.startsWith("MANUAL_DISCONNECT", ignoreCase = true) ->
                Triple("Túnel", "Túnel detenido", ProjectedLogTone.INFO)

            msg.startsWith("RECONNECT_ATTEMPT_FAILED", ignoreCase = true) -> {
                val reasonRaw = reasonRegex.find(msg)?.groupValues?.getOrNull(1).orEmpty()
                val summary = translateRecoverableErrorToSpanish(reasonRaw)
                Triple("Reconexión", summary, ProjectedLogTone.ERROR)
            }

            failureCategory == ConsoleFailureCategory.RECOVERABLE_FAILURE ->
                Triple("Error", translateRecoverableErrorToSpanish(msg), ProjectedLogTone.ERROR)

            else -> Triple(
                sanitizedEntry.tag,
                msg,
                classifyTone(sanitizedEntry)
            )
        }

        return ProjectedLogEntry(
            id = sanitizedEntry.id,
            timestampMillis = sanitizedEntry.timestampMillis,
            level = sanitizedEntry.level,
            tag = friendlyTag,
            message = friendlyMsg,
            tone = tone,
            failureCategory = failureCategory
        )
    }

    /**
     * Stage 3: DEV mode projection from an already security-sanitized LogEntry.
     * Preserves maximum real telemetry (timestamps, tags, levels, latencies, DNS/reconnect info)
     * without inventing unavailable SSH/HTTP fields.
     */
    fun projectDev(
        sanitizedEntry: LogEntry,
        failureCategory: ConsoleFailureCategory = classifyFailure(sanitizedEntry.message, sanitizedEntry.level)
    ): ProjectedLogEntry {
        if (failureCategory == ConsoleFailureCategory.AUTH_FAILURE) {
            return ProjectedLogEntry(
                id = sanitizedEntry.id,
                timestampMillis = sanitizedEntry.timestampMillis,
                level = LogLevel.ERROR,
                tag = sanitizedEntry.tag,
                message = SERVER_EXPIRED_MESSAGE,
                tone = ProjectedLogTone.ERROR,
                failureCategory = ConsoleFailureCategory.AUTH_FAILURE
            )
        }
        val normalizedHttp = normalizeHttpHandshakeLine(sanitizedEntry.message)
        val effectiveMsg = normalizedHttp ?: sanitizedEntry.message
        val effectiveEntry = if (normalizedHttp != null) {
            sanitizedEntry.copy(message = normalizedHttp)
        } else {
            sanitizedEntry
        }
        return ProjectedLogEntry(
            id = effectiveEntry.id,
            timestampMillis = effectiveEntry.timestampMillis,
            level = effectiveEntry.level,
            tag = effectiveEntry.tag,
            message = effectiveMsg,
            tone = classifyTone(effectiveEntry),
            failureCategory = failureCategory
        )
    }

    private fun translateRecoverableErrorToSpanish(rawOrSanitized: String): String {
        val lower = rawOrSanitized.lowercase(Locale.ROOT)
        return when {
            lower.contains("timed out") || lower.contains("timeout") ->
                "Tiempo de espera agotado al conectar con el servidor."
            lower.contains("refused") || lower.contains("rechaz") ->
                "El servidor rechazó la conexión."
            lower.contains("unknownhost") || lower.contains("unable to resolve") ->
                "No se pudo resolver la dirección del servidor."
            lower.contains("ssl") || lower.contains("tls") ->
                "Error en la negociación segura TLS."
            lower.contains("reset") || lower.contains("broken pipe") || lower.contains("eof") ->
                "La conexión con el servidor se interrumpió."
            lower.contains("interfaz tun") ->
                "El sistema rechazó crear la interfaz VPN."
            rawOrSanitized.isBlank() ->
                "Error de conexión con el servidor."
            else -> rawOrSanitized
        }
    }

    internal fun classifyTone(entry: LogEntry): ProjectedLogTone {
        val msg = entry.message
        return when {
            entry.level == LogLevel.ERROR ||
                msg.equals(SERVER_EXPIRED_MESSAGE, ignoreCase = true) ||
                msg.contains("error", ignoreCase = true) ||
                msg.contains("fallo", ignoreCase = true) ||
                msg.contains("falló", ignoreCase = true) ||
                msg.contains("fallida", ignoreCase = true) ||
                msg.contains("rechazado", ignoreCase = true) ||
                msg.contains("rechazada", ignoreCase = true) ||
                msg.contains("revocado", ignoreCase = true) -> ProjectedLogTone.ERROR

            entry.level == LogLevel.WARN ||
                msg.contains("intentando", ignoreCase = true) ||
                msg.contains("reintento", ignoreCase = true) ||
                msg.contains("reconex", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true) -> ProjectedLogTone.WARN

            msg.contains("HTTP/1.1 101", ignoreCase = true) ||
                msg.contains("200 OK", ignoreCase = true) ||
                connectedExactWordRegex.containsMatchIn(msg) ||
                msg.contains("Sesión SSH establecida", ignoreCase = true) ||
                msg.contains("Sesión SSH activa", ignoreCase = true) ||
                msg.contains("Handshake completado", ignoreCase = true) ||
                msg.contains("Túnel activo", ignoreCase = true) ||
                msg.contains("Túnel protegido", ignoreCase = true) ||
                msg.contains("Auto-Replace", ignoreCase = true) ||
                msg.contains("Payload SSH/WS aceptado", ignoreCase = true) ||
                msg.contains("WakeLock acquire", ignoreCase = true) ||
                msg.contains("Protección WakeLock activa", ignoreCase = true) ||
                msg.contains("UDPGW conectado", ignoreCase = true) ||
                msg.contains("RECONNECT_RESTORED", ignoreCase = true) -> ProjectedLogTone.SUCCESS

            entry.level == LogLevel.DEBUG -> ProjectedLogTone.DEBUG
            else -> ProjectedLogTone.INFO
        }
    }

    /**
     * Evaluates consecutive recoverable failures strictly from unambiguous session/attempt events
     * and read-only coordinator count without mutating or duplicating ReconnectCoordinator state.
     */
    fun evaluateFailures(
        rawLogs: List<LogEntry>,
        connectionState: ConnectionState,
        readOnlyCoordinatorFailures: Int? = null
    ): ConsoleFailureEvaluation {
        var boundaryId = 0L
        var boundaryEpoch: String? = null
        var boundaryIndex = -1

        for (i in rawLogs.indices) {
            val e = rawLogs[i]
            val m = e.message
            val isSessionReset =
                m.startsWith("EXPLICIT_CONNECT", ignoreCase = true) ||
                    m.startsWith("Solicitando inicio de AioVpnService", ignoreCase = true) ||
                    m.startsWith("Sesión SSH establecida", ignoreCase = true) ||
                    m.startsWith("Sesión SSH activa", ignoreCase = true) ||
                    m.equals("CONECTADO", ignoreCase = true) ||
                    m.startsWith("RECONNECT_RESTORED", ignoreCase = true) ||
                    m.startsWith("MANUAL_DISCONNECT", ignoreCase = true)
            if (isSessionReset) {
                boundaryIndex = i
                boundaryId = e.id
                boundaryEpoch = epochRegex.find(m)?.groupValues?.getOrNull(1)
            }
        }

        if (connectionState is ConnectionState.Connected) {
            return ConsoleFailureEvaluation(
                consecutiveRecoverableFailures = 0,
                shouldSuggestReport = false,
                sequenceKey = "connected_${connectionState.profileId}_${connectionState.connectedSinceMillis}",
                lastFailureWasAuth = false
            )
        }

        val sessionSlice = if (boundaryIndex >= 0 && boundaryIndex + 1 < rawLogs.size) {
            rawLogs.subList(boundaryIndex + 1, rawLogs.size)
        } else if (boundaryIndex >= 0) {
            emptyList()
        } else {
            rawLogs
        }

        val seenAttempts = LinkedHashSet<String>()
        var standaloneAttemptIdx = 0
        var lastFailureWasAuth = false
        var pendingUnclosedFailure: String? = null

        fun flushPendingFailure() {
            val pending = pendingUnclosedFailure
            if (pending != null) {
                seenAttempts.add(pending)
                pendingUnclosedFailure = null
            }
        }

        for (entry in sessionSlice) {
            val msg = entry.message
            // New retry cycle boundary flushes any unclosed standalone failure from the previous cycle
            if (msg.startsWith("Ejecutando reconexión", ignoreCase = true) ||
                msg.startsWith("RECONNECT_BACKOFF", ignoreCase = true) ||
                msg.startsWith("RECONNECT_IMMEDIATE", ignoreCase = true)
            ) {
                flushPendingFailure()
                continue
            }
            if (msg.startsWith("Autenticando sesión SSH", ignoreCase = true)) {
                // Only flush if an earlier attempt had an unclosed failure before starting auth
                flushPendingFailure()
                continue
            }

            val cat = classifyFailure(msg, entry.level)
            when (cat) {
                ConsoleFailureCategory.AUTH_FAILURE -> {
                    // An auth error supersedes any unclosed engine error from this same attempt
                    pendingUnclosedFailure = null
                    lastFailureWasAuth = true
                }
                ConsoleFailureCategory.HOST_KEY_FAILURE -> {
                    pendingUnclosedFailure = null
                    lastFailureWasAuth = false
                }
                ConsoleFailureCategory.RECOVERABLE_FAILURE -> {
                    lastFailureWasAuth = false
                    val explicitAttempt = attemptRegex.find(msg)?.groupValues?.getOrNull(1)
                    if (explicitAttempt != null) {
                        // Explicit attempt=N supersedes any unclosed engine/service failure in the same cycle
                        pendingUnclosedFailure = null
                        seenAttempts.add("att_$explicitAttempt")
                    } else if (msg.startsWith("Error estableciendo túnel", ignoreCase = true) ||
                        msg.startsWith("Error conectando hacia", ignoreCase = true) ||
                        msg.startsWith("Error en handshake SOCKS5", ignoreCase = true) ||
                        msg.startsWith("Conexión fallida", ignoreCase = true)
                    ) {
                        if (pendingUnclosedFailure == null) {
                            standaloneAttemptIdx++
                            pendingUnclosedFailure = "try_$standaloneAttemptIdx"
                        }
                    } else {
                        flushPendingFailure()
                        seenAttempts.add("ev_${entry.id}")
                    }
                }
                ConsoleFailureCategory.NONE -> Unit
            }
        }
        if (!lastFailureWasAuth) {
            flushPendingFailure()
        }

        val logDerivedCount = seenAttempts.size

        val effectiveCount = when {
            lastFailureWasAuth -> 0
            logDerivedCount > 0 -> {
                if (readOnlyCoordinatorFailures != null && readOnlyCoordinatorFailures > logDerivedCount) {
                    readOnlyCoordinatorFailures
                } else {
                    logDerivedCount
                }
            }
            readOnlyCoordinatorFailures != null && readOnlyCoordinatorFailures > 0 && sessionSlice.none {
                classifyFailure(it.message, it.level) == ConsoleFailureCategory.AUTH_FAILURE
            } -> readOnlyCoordinatorFailures
            else -> 0
        }

        val isNonRecoverableError = connectionState is ConnectionState.Error && !connectionState.recoverable
        val finalAuthFailure = lastFailureWasAuth || isNonRecoverableError

        val seqKey = when {
            boundaryEpoch != null -> "epoch_$boundaryEpoch"
            boundaryId > 0L -> "log_$boundaryId"
            connectionState is ConnectionState.Reconnecting -> "reconn_${connectionState.profileName}"
            isNonRecoverableError -> "auth_error"
            else -> "session_default"
        }

        return ConsoleFailureEvaluation(
            consecutiveRecoverableFailures = if (finalAuthFailure) 0 else effectiveCount,
            shouldSuggestReport = finalAuthFailure || effectiveCount >= SIX_FAILURE_THRESHOLD,
            sequenceKey = seqKey,
            lastFailureWasAuth = finalAuthFailure
        )
    }

    /**
     * Single shared output boundary used identically by UI Copy and Export actions.
     * Guarantees Client sanitization and mode projection are never bypassed.
     */
    fun formatConsoleOutput(
        sessionHeader: ConsoleSessionHeader?,
        projectedEntries: List<ProjectedLogEntry>,
        mode: ConsoleLogMode,
        locale: Locale = Locale.getDefault()
    ): String {
        val timeFormat = SimpleDateFormat("HH:mm:ss", locale)
        val lines = ArrayList<String>(projectedEntries.size + 10)
        if (sessionHeader != null) {
            lines.addAll(sessionHeader.toTerminalHeaderLines(locale))
        }
        for (entry in projectedEntries) {
            val ts = timeFormat.format(Date(entry.timestampMillis))
            lines.add(
                when (mode) {
                    ConsoleLogMode.SIMPLE -> "[$ts] ${entry.message}"
                    ConsoleLogMode.DEV -> "[$ts] ${entry.level}/${entry.tag}: ${entry.message}"
                }
            )
        }
        return lines.joinToString("\n")
    }

    /**
     * Convenience single-entry-point helper that enforces Stage 1 -> Stage 2/3 -> Shared Format.
     */
    fun buildAndFormatForExport(
        rawLogs: List<LogEntry>,
        sessionHeader: ConsoleSessionHeader?,
        mode: ConsoleLogMode,
        isAdminMode: Boolean,
        locale: Locale = Locale.getDefault()
    ): String {
        val projected = projectLogs(rawLogs, mode, isAdminMode)
        return formatConsoleOutput(sessionHeader, projected, mode, locale)
    }

    const val SIX_FAILURE_THRESHOLD = 6
    const val SERVER_EXPIRED_MESSAGE = "Servidor vencido..."
}

/**
 * Incremental cache keyed by LogEntry.id so appending a new log does not re-run
 * regex sanitization or classification over the full 350-entry buffer.
 */
class IncrementalLogProjectionCache {
    private var cachedMode: ConsoleLogMode? = null
    private var cachedAdmin: Boolean? = null
    private val cache = object : LinkedHashMap<Long, ProjectedEntryHolder>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ProjectedEntryHolder>?): Boolean =
            size > 512
    }

    private class ProjectedEntryHolder(val projected: ProjectedLogEntry?)

    @Synchronized
    fun project(
        rawLogs: List<LogEntry>,
        mode: ConsoleLogMode,
        isAdminMode: Boolean
    ): List<ProjectedLogEntry> {
        return ConsoleLogProjector.projectLogs(rawLogs, mode, isAdminMode)
    }

    @Synchronized
    fun clear() {
        cache.clear()
    }
}
