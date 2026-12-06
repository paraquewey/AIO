package com.example.presentation.configs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.config.AppBuildMode
import com.example.domain.models.AppSettings
import com.example.domain.models.DnsMode
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.ServerMessageMode
import com.example.domain.models.SplitTunnelMode
import com.example.domain.models.SshAuthMethod
import com.example.domain.models.TransportType
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.UnifiedSshEndpointParser
import com.example.presentation.components.GlassCard
import com.example.presentation.components.SafeNoteHtmlWebView
import com.example.presentation.components.ServerAuditFormatters
import com.example.presentation.state.InstalledAppInfo
import com.example.vpn.tun.DnsManager
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceCoral
import com.example.ui.theme.SpaceCyan
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.computeContrastingOnAccent
import java.util.UUID

internal val VERIFIED_PAYLOAD_MACROS: List<Pair<String, String>> = listOf(
    "crlf" to "[crlf]",
    "lf" to "[lf]",
    "cr" to "[cr]",
    "lfcr" to "[lfcr]",
    "raw" to "[raw]",
    "real_raw" to "[real_raw]",
    "netData" to "[netData]",
    "method" to "[method]",
    "protocol" to "[protocol]",
    "host" to "[host]",
    "port" to "[port]",
    "host_port" to "[host_port]",
    "ip" to "[ip]",
    "ssh" to "[ssh]",
    "auth" to "[auth]",
    "ua" to "[ua]",
    "split" to "[split]",
    "instant_split" to "[instant_split]",
    "splitNoDelay" to "[splitNoDelay]",
    "delay_split" to "[delay_split]",
    "split_delay" to "[split_delay=100]",
    "rotate" to "[rotate=a;b]",
    "random" to "[random=a;b]"
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProfileEditorScreen(
    existingProfile: TunnelProfile?,
    existingSecrets: ProfileSecrets,
    appSettings: AppSettings = AppSettings(),
    installedApps: List<InstalledAppInfo>,
    onLoadInstalledApps: () -> Unit,
    onSave: (TunnelProfile, ProfileSecrets) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    secretsLoadState: SecretsLoadState = SecretsLoadState.Loaded(existingSecrets),
    expectedProfileId: String? = existingProfile?.id,
    isSaving: Boolean = false,
    saveErrorMessage: String? = null,
    onSaveRequest: ((TunnelProfile, ProfileSecrets?, Boolean) -> Unit)? = null,
    isAdminMode: Boolean = AppBuildMode.isAdminMode
) {
    LaunchedEffect(Unit) { onLoadInstalledApps() }

    val profileKey = expectedProfileId ?: existingProfile?.id ?: "__new__"
    val initialLoadedSecrets = (secretsLoadState as? SecretsLoadState.Loaded)?.secrets
    val colorChoices = listOf(0xFF7B61FFL, 0xFF00E5A8L, 0xFF38BDF8L, 0xFFFFB800L, 0xFFFF4D6DL, 0xFFA78BFAL)

    var name by remember(profileKey) { mutableStateOf(existingProfile?.name ?: "") }
    var nameDirty by remember(profileKey) { mutableStateOf(false) }
    var category by remember(profileKey) { mutableStateOf(existingProfile?.category ?: "General") }
    var tagsRaw by remember(profileKey) { mutableStateOf(existingProfile?.tags?.joinToString(", ") ?: "") }
    var colorTagHex by remember(profileKey) { mutableLongStateOf(existingProfile?.colorTagHex ?: 0xFF7B61FFL) }
    val isLegacyOrUnknownExisting = existingProfile != null && !existingProfile.protocol.isSupportedSsh
    var protocol by remember(profileKey) {
        mutableStateOf(
            existingProfile?.protocol?.takeIf { it.isSupportedSsh } ?: TunnelProtocol.SSH
        )
    }
    var protocolDirty by remember(profileKey) { mutableStateOf(false) }
    var host by remember(profileKey) { mutableStateOf(existingProfile?.host ?: "") }
    var hostDirty by remember(profileKey) { mutableStateOf(false) }
    var portStr by remember(profileKey) { mutableStateOf((existingProfile?.port ?: TunnelProtocol.SSH.defaultPort).toString()) }
    var portDirty by remember(profileKey) { mutableStateOf(false) }
    var username by remember(profileKey) { mutableStateOf(existingProfile?.username ?: "") }
    var usernameDirty by remember(profileKey) { mutableStateOf(false) }

    var password by remember(profileKey) { mutableStateOf(initialLoadedSecrets?.password ?: "") }
    var passwordDirty by remember(profileKey) { mutableStateOf(false) }
    var authMethod by remember(profileKey) { mutableStateOf(existingProfile?.authMethod ?: SshAuthMethod.PASSWORD) }
    var authMethodDirty by remember(profileKey) { mutableStateOf(false) }
    var privateKeyPem by remember(profileKey) { mutableStateOf(initialLoadedSecrets?.privateKeyPem ?: "") }
    var privateKeyDirty by remember(profileKey) { mutableStateOf(false) }
    var keyPassphrase by remember(profileKey) { mutableStateOf(initialLoadedSecrets?.keyPassphrase ?: "") }
    var passphraseDirty by remember(profileKey) { mutableStateOf(false) }

    var jumpEnabled by remember(profileKey) { mutableStateOf(existingProfile?.jumpHostEnabled ?: false) }
    var jumpHost by remember(profileKey) { mutableStateOf(existingProfile?.jumpHost ?: "") }
    var jumpPortStr by remember(profileKey) { mutableStateOf((existingProfile?.jumpPort ?: 22).toString()) }
    var jumpUser by remember(profileKey) { mutableStateOf(existingProfile?.jumpUsername ?: "") }
    var jumpAuthMethod by remember(profileKey) { mutableStateOf(existingProfile?.jumpAuthMethod ?: SshAuthMethod.PASSWORD) }
    var jumpPassword by remember(profileKey) { mutableStateOf(initialLoadedSecrets?.jumpPassword ?: "") }
    var jumpPasswordDirty by remember(profileKey) { mutableStateOf(false) }
    var jumpKeyPem by remember(profileKey) { mutableStateOf(initialLoadedSecrets?.jumpPrivateKeyPem ?: "") }
    var jumpKeyDirty by remember(profileKey) { mutableStateOf(false) }
    var udpgwPortStr by remember(profileKey) { mutableStateOf((existingProfile?.udpgwPort ?: 7300).toString()) }

    var transport by remember(profileKey) { mutableStateOf(existingProfile?.transport ?: TransportType.TCP) }
    var tlsEnabled by remember(profileKey) {
        mutableStateOf(existingProfile?.tlsEnabled ?: false)
    }
    var tlsSni by remember(profileKey) { mutableStateOf(existingProfile?.tlsServerName ?: "") }
    var verifyTls by remember(profileKey) { mutableStateOf(existingProfile?.verifyTlsCertificate ?: true) }
    var rawHttpPayload by remember(profileKey) { mutableStateOf(initialLoadedSecrets?.rawHttpPayload ?: "") }
    var rawHttpPayloadDirty by remember(profileKey) { mutableStateOf(false) }

    var useCustomDns by remember(profileKey) { mutableStateOf(existingProfile?.useCustomDns ?: false) }
    var dnsMode by remember(profileKey) {
        mutableStateOf(
            if (existingProfile?.useCustomDns == true) existingProfile.dnsMode else appSettings.defaultDnsMode
        )
    }
    var dnsServer by remember(profileKey) {
        mutableStateOf(
            if (existingProfile?.useCustomDns == true) existingProfile.dnsServer else appSettings.defaultDnsServer
        )
    }
    var dnsServerSecondary by remember(profileKey) {
        mutableStateOf(
            if (existingProfile?.useCustomDns == true) existingProfile.dnsServerSecondary else appSettings.defaultDnsServerSecondary
        )
    }
    var dohUrl by remember(profileKey) {
        mutableStateOf(
            if (existingProfile?.useCustomDns == true) existingProfile.dohUrl else appSettings.defaultDohUrl
        )
    }
    var enableIpv6 by remember(profileKey) { mutableStateOf(existingProfile?.enableIpv6 ?: false) }
    var bypassLan by remember(profileKey) { mutableStateOf(existingProfile?.bypassLan ?: true) }
    var mtuStr by remember(profileKey) { mutableStateOf((existingProfile?.mtu ?: 1500).toString()) }
    var splitMode by remember(profileKey) { mutableStateOf(existingProfile?.splitTunnelMode ?: SplitTunnelMode.ALL_APPS) }
    val selectedPackages = remember(profileKey) {
        mutableStateListOf<String>().apply {
            addAll(existingProfile?.splitTunnelPackages ?: emptyList())
        }
    }
    var serverMessageMode by remember(profileKey) {
        mutableStateOf(existingProfile?.serverMessageMode ?: ServerMessageMode.ORIGINAL)
    }
    var customServerMessageHtml by remember(profileKey) {
        mutableStateOf(existingProfile?.customServerMessageHtml ?: "")
    }
    var noteHtmlEnabled by remember(profileKey) {
        mutableStateOf(existingProfile?.noteHtmlEnabled ?: false)
    }
    var noteHtml by remember(profileKey) {
        mutableStateOf(existingProfile?.noteHtml ?: "")
    }
    var expiresAtMillis by remember(profileKey) { mutableStateOf(existingProfile?.expiresAtMillis) }
    var expiryDaysText by remember(profileKey) { mutableStateOf("") }
    var showAppPicker by remember { mutableStateOf(false) }
    var validationError by remember(profileKey) { mutableStateOf<String?>(null) }
    var unifiedSshInput by remember(profileKey) { mutableStateOf("") }
    var unifiedSshError by remember(profileKey) { mutableStateOf<String?>(null) }
    var unifiedSshAppliedHint by remember(profileKey) { mutableStateOf(false) }

    var hydratedProfileId by remember(profileKey) { mutableStateOf(existingProfile?.id) }
    var lastHydratedSecrets by remember(profileKey) { mutableStateOf(initialLoadedSecrets) }

    LaunchedEffect(profileKey, existingProfile) {
        if (existingProfile != null && hydratedProfileId != existingProfile.id) {
            if (!nameDirty) name = existingProfile.name
            category = existingProfile.category
            tagsRaw = existingProfile.tags.joinToString(", ")
            colorTagHex = existingProfile.colorTagHex
            if (!protocolDirty) {
                protocol = existingProfile.protocol.takeIf { it.isSupportedSsh } ?: TunnelProtocol.SSH
            }
            if (!hostDirty) host = existingProfile.host
            if (!portDirty) portStr = existingProfile.port.toString()
            if (!usernameDirty) username = existingProfile.username
            if (!authMethodDirty) authMethod = existingProfile.authMethod
            jumpEnabled = existingProfile.jumpHostEnabled
            jumpHost = existingProfile.jumpHost
            jumpPortStr = existingProfile.jumpPort.toString()
            jumpUser = existingProfile.jumpUsername
            jumpAuthMethod = existingProfile.jumpAuthMethod
            udpgwPortStr = existingProfile.udpgwPort.toString()
            transport = existingProfile.transport
            tlsEnabled = existingProfile.tlsEnabled
            tlsSni = existingProfile.tlsServerName
            verifyTls = existingProfile.verifyTlsCertificate
            useCustomDns = existingProfile.useCustomDns
            if (existingProfile.useCustomDns) {
                dnsMode = existingProfile.dnsMode
                dnsServer = existingProfile.dnsServer
                dnsServerSecondary = existingProfile.dnsServerSecondary
                dohUrl = existingProfile.dohUrl
            } else {
                dnsMode = appSettings.defaultDnsMode
                dnsServer = appSettings.defaultDnsServer
                dnsServerSecondary = appSettings.defaultDnsServerSecondary
                dohUrl = appSettings.defaultDohUrl
            }
            enableIpv6 = existingProfile.enableIpv6
            bypassLan = existingProfile.bypassLan
            mtuStr = existingProfile.mtu.toString()
            splitMode = existingProfile.splitTunnelMode
            selectedPackages.clear()
            selectedPackages.addAll(existingProfile.splitTunnelPackages)
            serverMessageMode = existingProfile.serverMessageMode
            customServerMessageHtml = existingProfile.customServerMessageHtml
            noteHtmlEnabled = existingProfile.noteHtmlEnabled
            noteHtml = existingProfile.noteHtml
            expiresAtMillis = existingProfile.expiresAtMillis
            hydratedProfileId = existingProfile.id
        }
    }

    LaunchedEffect(profileKey, secretsLoadState) {
        val loaded = (secretsLoadState as? SecretsLoadState.Loaded)?.secrets
        if (loaded != null && loaded != lastHydratedSecrets) {
            if (!passwordDirty) password = loaded.password
            if (!privateKeyDirty) privateKeyPem = loaded.privateKeyPem
            if (!passphraseDirty) keyPassphrase = loaded.keyPassphrase
            if (!jumpPasswordDirty) jumpPassword = loaded.jumpPassword
            if (!jumpKeyDirty) jumpKeyPem = loaded.jumpPrivateKeyPem
            if (!rawHttpPayloadDirty) rawHttpPayload = loaded.rawHttpPayload
            lastHydratedSecrets = loaded
        }
    }

    val awaitingExistingProfile = expectedProfileId != null && existingProfile == null
    val canSave = !isSaving && secretsLoadState is SecretsLoadState.Loaded && !awaitingExistingProfile

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (existingProfile == null && expectedProfileId == null) "Nuevo perfil" else "Editar perfil") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("editor_back_button")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver")
                    }
                },
                actions = {
                    Button(
                        enabled = canSave,
                        onClick = {
                            if (!canSave) return@Button
                            val parsedPort = portStr.toIntOrNull()
                            val parsedMtu = mtuStr.toIntOrNull() ?: 1500
                            val parsedJumpPort = jumpPortStr.toIntOrNull() ?: 22
                            val parsedUdpgwPort = if (udpgwPortStr.isBlank()) 7300 else udpgwPortStr.toIntOrNull()
                            if (parsedUdpgwPort == null || parsedUdpgwPort !in 0..65535) {
                                validationError = "El puerto UDPGW debe ser 0 (desactivado) o entre 1 y 65535."
                                return@Button
                            }
                            if (name.isBlank()) {
                                validationError = "Asigna un nombre al perfil."
                                return@Button
                            }
                            if (host.isBlank() || host.any { it.isWhitespace() }) {
                                validationError = "Introduce un host o IP válido."
                                return@Button
                            }
                            if (parsedPort == null || parsedPort !in 1..65535) {
                                validationError = "El puerto debe estar entre 1 y 65535."
                                return@Button
                            }
                            if (parsedMtu !in 1200..9000) {
                                validationError = "El MTU debe estar entre 1200 y 9000."
                                return@Button
                            }
                            val tags = tagsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            val isCustomDns = useCustomDns
                            val cleanDns1: String
                            val cleanDns2: String
                            val cleanDoh: String
                            val effectiveProfileDnsMode: DnsMode
                            if (!isCustomDns) {
                                effectiveProfileDnsMode = appSettings.defaultDnsMode
                                cleanDns1 = ""
                                cleanDns2 = ""
                                cleanDoh = ""
                            } else {
                                effectiveProfileDnsMode = dnsMode
                                cleanDns1 = dnsServer.trim()
                                cleanDns2 = dnsServerSecondary.trim()
                                cleanDoh = dohUrl.trim()
                                if (cleanDns1.isNotEmpty() && !DnsManager.isValidIpv4(cleanDns1)) {
                                    validationError = "Servidor DNS 1 inválido (debe ser una IPv4 válida)."
                                    return@Button
                                }
                                if (cleanDns2.isNotEmpty() && !DnsManager.isValidIpv4(cleanDns2)) {
                                    validationError = "Servidor DNS 2 inválido (debe ser una IPv4 válida)."
                                    return@Button
                                }
                                if (dnsMode == DnsMode.PLAIN_DNS && cleanDns1.isEmpty() && cleanDns2.isEmpty()) {
                                    validationError = "Ingresa al menos una IPv4 válida para DNS personalizado."
                                    return@Button
                                }
                            }
                            val hasWebSocketUpgrade = rawHttpPayload.contains("upgrade:", ignoreCase = true) &&
                                rawHttpPayload.contains("websocket", ignoreCase = true)
                            val nowMillis = System.currentTimeMillis()
                            val createdAt = existingProfile?.createdAtMillis ?: nowMillis
                            val updatedAt = if (existingProfile == null) createdAt else nowMillis
                            val nextEditCount = if (existingProfile == null) 0 else existingProfile.editCount + 1
                            val resolvedExpiry = expiresAtMillis
                            val isExpiredNow = resolvedExpiry != null && nowMillis > resolvedExpiry
                            val resolvedHealthStatus = when {
                                isExpiredNow -> ServerHealthStatus.FAILED
                                existingProfile != null -> {
                                    if (existingProfile.healthStatus == ServerHealthStatus.FAILED &&
                                        existingProfile.healthFailureReason == "Vencido"
                                    ) {
                                        ServerHealthStatus.UNTESTED
                                    } else {
                                        existingProfile.healthStatus
                                    }
                                }
                                else -> ServerHealthStatus.UNTESTED
                            }
                            val resolvedHealthReason = when {
                                isExpiredNow -> "Vencido"
                                existingProfile != null && resolvedHealthStatus == existingProfile.healthStatus ->
                                    existingProfile.healthFailureReason
                                else -> null
                            }
                            val profile = TunnelProfile(
                                id = existingProfile?.id ?: UUID.randomUUID().toString(),
                                serverNumber = existingProfile?.serverNumber ?: 0,
                                name = name.trim(),
                                protocol = protocol,
                                host = host.trim(),
                                port = parsedPort,
                                username = username.trim(),
                                authMethod = authMethod,
                                jumpHostEnabled = jumpEnabled || protocol == TunnelProtocol.SSH_JUMP,
                                jumpHost = jumpHost.trim(),
                                jumpPort = parsedJumpPort,
                                jumpUsername = jumpUser.trim(),
                                jumpAuthMethod = jumpAuthMethod,
                                udpgwPort = parsedUdpgwPort,
                                transport = if (hasWebSocketUpgrade) TransportType.WEBSOCKET else transport,
                                tlsEnabled = tlsEnabled,
                                tlsServerName = tlsSni.trim(),
                                verifyTlsCertificate = verifyTls,
                                rawHttpPayload = "",
                                dnsMode = effectiveProfileDnsMode,
                                useCustomDns = isCustomDns,
                                dnsServer = cleanDns1,
                                dnsServerSecondary = cleanDns2,
                                dohUrl = cleanDoh,
                                enableIpv6 = enableIpv6,
                                bypassLan = bypassLan,
                                mtu = parsedMtu,
                                splitTunnelMode = splitMode,
                                splitTunnelPackages = selectedPackages.toList(),
                                serverMessageMode = serverMessageMode,
                                customServerMessageHtml = customServerMessageHtml,
                                noteHtmlEnabled = noteHtmlEnabled,
                                noteHtml = noteHtml,
                                category = category.trim().ifBlank { "General" },
                                colorTagHex = colorTagHex,
                                tags = tags,
                                isFavorite = existingProfile?.isFavorite ?: false,
                                lastLatencyMs = existingProfile?.lastLatencyMs,
                                createdAtMillis = createdAt,
                                updatedAtMillis = updatedAt,
                                editCount = nextEditCount,
                                expiresAtMillis = resolvedExpiry,
                                healthStatus = resolvedHealthStatus,
                                healthFailureReason = resolvedHealthReason,
                                legacyProtocolName = null
                            )
                            val loadedSecrets = secretsLoadState.secrets
                            val resolvedSecrets = ProfileSecrets(
                                password = if (passwordDirty) password else loadedSecrets.password,
                                privateKeyPem = if (privateKeyDirty) privateKeyPem else loadedSecrets.privateKeyPem,
                                keyPassphrase = if (passphraseDirty) keyPassphrase else loadedSecrets.keyPassphrase,
                                jumpPassword = if (jumpPasswordDirty) jumpPassword else loadedSecrets.jumpPassword,
                                jumpPrivateKeyPem = if (jumpKeyDirty) jumpKeyPem else loadedSecrets.jumpPrivateKeyPem,
                                rawHttpPayload = if (rawHttpPayloadDirty) rawHttpPayload else loadedSecrets.rawHttpPayload
                            )
                            val anySecretDirty = passwordDirty || privateKeyDirty || passphraseDirty ||
                                jumpPasswordDirty || jumpKeyDirty || rawHttpPayloadDirty
                            val secretsToPersist: ProfileSecrets? = if (existingProfile != null && !anySecretDirty) {
                                null
                            } else {
                                resolvedSecrets
                            }
                            val allowClearExisting = existingProfile != null &&
                                anySecretDirty &&
                                !resolvedSecrets.hasAnyVaultMaterial()

                            validationError = null
                            if (onSaveRequest != null) {
                                onSaveRequest(profile, secretsToPersist, allowClearExisting)
                            } else {
                                onSave(profile, resolvedSecrets)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = SpaceEmerald),
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .testTag("editor_save_button")
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Guardando...")
                        } else {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Guardar")
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (secretsLoadState is SecretsLoadState.Loading || awaitingExistingProfile) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = SpaceCyan.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, SpaceCyan.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_secrets_loading_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = SpaceCyan
                            )
                            Text(
                                text = "Cargando credenciales cifradas desde Android Keystore...",
                                color = MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                if (secretsLoadState is SecretsLoadState.Error) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_secrets_error_banner")
                    ) {
                        Text(
                            text = "No se pudieron descifrar las credenciales guardadas (${secretsLoadState.reason}). El guardado está bloqueado para evitar sobrescribir o perder tus secretos.",
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                saveErrorMessage?.let { err ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_save_error_banner")
                    ) {
                        Text(
                            text = err,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                validationError?.let { err ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            text = err,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                // Identity & Category
                GlassCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Identificación", style = MaterialTheme.typography.titleMedium, color = SpaceAmber)
                        if (existingProfile != null) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                                modifier = Modifier.testTag("editor_audit_badge")
                            ) {
                                Text(
                                    text = "${existingProfile.formattedServerNumber()} · Editado ${ServerAuditFormatters.formatEditCount(existingProfile.editCount)}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = name,
                        onValueChange = {
                            name = it
                            nameDirty = true
                        },
                        label = { Text("Nombre del perfil") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_name_input")
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = category,
                            onValueChange = { category = it },
                            label = { Text("Categoría") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = tagsRaw,
                            onValueChange = { tagsRaw = it },
                            label = { Text("Etiquetas (coma)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Color:", style = MaterialTheme.typography.bodySmall)
                        colorChoices.forEach { hex ->
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(Color(hex))
                                    .clickable { colorTagHex = hex }
                                    .padding(3.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                if (colorTagHex == hex) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = "Color seleccionado",
                                        tint = computeContrastingOnAccent(Color(hex)),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "Vigencia de cuenta SSH (opcional)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = expiresAtMillis == null,
                            onClick = {
                                expiresAtMillis = null
                                expiryDaysText = ""
                            },
                            label = { Text("Sin límite") }
                        )
                        listOf(3, 7, 15, 30).forEach { days ->
                            FilterChip(
                                selected = expiryDaysText == days.toString() && expiresAtMillis != null,
                                onClick = {
                                    expiryDaysText = days.toString()
                                    expiresAtMillis = System.currentTimeMillis() + days * 86_400_000L
                                },
                                label = { Text("+$days días") }
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = expiryDaysText,
                        onValueChange = { raw ->
                            val clean = raw.filter { ch -> ch.isDigit() }.take(4)
                            expiryDaysText = clean
                            val parsedDays = clean.toLongOrNull()
                            expiresAtMillis = if (parsedDays != null && parsedDays > 0L) {
                                System.currentTimeMillis() + parsedDays * 86_400_000L
                            } else if (clean.isBlank()) {
                                existingProfile?.expiresAtMillis
                            } else {
                                null
                            }
                        },
                        label = { Text("Vigencia personalizada (días desde hoy)") },
                        placeholder = { Text("Ej: 7, 15, 30 (vacío = mantener actual)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_expiry_days_input")
                    )
                    expiresAtMillis?.let { exp ->
                        val expInfo = ServerAuditFormatters.formatExpiration(exp)
                        val expColor = when {
                            expInfo?.isExpired == true -> SpaceCoral
                            expInfo?.isUrgent == true -> SpaceAmber
                            else -> SpaceEmerald
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Vence: ${ServerAuditFormatters.formatTimestamp(exp)}${expInfo?.let { " · ${it.label}" } ?: ""}",
                            style = MaterialTheme.typography.labelSmall,
                            color = expColor
                        )
                    }
                }

                // Protocol Selection (SSH / SSH Jump Host + Raw Payload)
                GlassCard {
                    Text("Protocolo de túnel", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Motor SSH integrado (ShieldSSH + Payload HTTP/WS crudo + UDPGW 7300).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        TunnelProtocol.selectableProtocols.forEach { item ->
                            FilterChip(
                                selected = protocol == item,
                                onClick = {
                                    val oldDefault = protocol.defaultPort.toString()
                                    protocol = item
                                    protocolDirty = true
                                    if (portStr == oldDefault || portStr.isBlank()) {
                                        portStr = item.defaultPort.toString()
                                    }
                                    if (item == TunnelProtocol.SSH_JUMP) jumpEnabled = true
                                },
                                label = { Text(item.badgeCode) },
                                modifier = Modifier.testTag("editor_protocol_chip_${item.name}")
                            )
                        }
                    }
                    if (isLegacyOrUnknownExisting) {
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = SpaceAmber.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, SpaceAmber.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("editor_legacy_protocol_banner")
                        ) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Warning, contentDescription = null, tint = SpaceAmber, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Este perfil tenía el protocolo retirado '${existingProfile.effectiveProtocolLabel()}'. Al guardar, se convertirá explícitamente a ${protocol.displayName}.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SpaceAmber
                                )
                            }
                        }
                    }
                }

                // Endpoint & Auth
                GlassCard {
                    Text("Servidor y credenciales", style = MaterialTheme.typography.titleMedium, color = SpaceEmerald)
                    Spacer(Modifier.height(8.dp))
                    if (isAdminMode) {
                        val fallbackUnifiedError = stringResource(R.string.unified_ssh_invalid_fallback)
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = SpaceCyan.copy(alpha = 0.08f),
                            border = BorderStroke(1.dp, SpaceCyan.copy(alpha = 0.35f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("unified_ssh_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Bolt,
                                        contentDescription = null,
                                        tint = SpaceCyan,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.unified_ssh_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = SpaceCyan
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.unified_ssh_subtitle),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedTextField(
                                    value = unifiedSshInput,
                                    onValueChange = {
                                        unifiedSshInput = it
                                        unifiedSshError = null
                                        unifiedSshAppliedHint = false
                                    },
                                    label = { Text(stringResource(R.string.unified_ssh_input_label)) },
                                    placeholder = { Text(stringResource(R.string.unified_ssh_input_placeholder)) },
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    singleLine = true,
                                    isError = unifiedSshError != null,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("unified_ssh_input")
                                )
                                unifiedSshError?.let { errText ->
                                    Text(
                                        text = errText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.testTag("unified_ssh_error")
                                    )
                                }
                                if (unifiedSshAppliedHint && unifiedSshError == null) {
                                    Text(
                                        text = stringResource(R.string.unified_ssh_applied_hint),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = SpaceEmerald,
                                        modifier = Modifier.testTag("unified_ssh_applied_hint")
                                    )
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            UnifiedSshEndpointParser.parse(unifiedSshInput)
                                                .onSuccess { parsed ->
                                                    host = parsed.host
                                                    hostDirty = true
                                                    portStr = parsed.port.toString()
                                                    portDirty = true
                                                    username = parsed.username
                                                    usernameDirty = true
                                                    password = parsed.password
                                                    passwordDirty = true
                                                    if (parsed.password.isNotEmpty()) {
                                                        authMethod = SshAuthMethod.PASSWORD
                                                        authMethodDirty = true
                                                    }
                                                    unifiedSshError = null
                                                    unifiedSshAppliedHint = true
                                                }
                                                .onFailure { err ->
                                                    unifiedSshError = err.message ?: fallbackUnifiedError
                                                    unifiedSshAppliedHint = false
                                                }
                                        },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("apply_unified_ssh_button")
                                    ) {
                                        Text(stringResource(R.string.unified_ssh_apply_button))
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                val parsedPort = portStr.trim().toIntOrNull() ?: 0
                                                UnifiedSshEndpointParser.format(
                                                    host = host,
                                                    port = parsedPort,
                                                    username = username,
                                                    password = password
                                                )
                                            }.onSuccess { formatted ->
                                                unifiedSshInput = formatted
                                                unifiedSshError = null
                                                unifiedSshAppliedHint = false
                                            }.onFailure { err ->
                                                unifiedSshError = err.message ?: fallbackUnifiedError
                                                unifiedSshAppliedHint = false
                                            }
                                        },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("fill_unified_ssh_button")
                                    ) {
                                        Text(stringResource(R.string.unified_ssh_fill_button))
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = {
                                host = it
                                hostDirty = true
                            },
                            label = { Text("Host o IP") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(2f)
                                .testTag("editor_host_input")
                        )
                        OutlinedTextField(
                            value = portStr,
                            onValueChange = {
                                portStr = it.filter { ch -> ch.isDigit() }
                                portDirty = true
                            },
                            label = { Text("Puerto") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("editor_port_input")
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = username,
                        onValueChange = {
                            username = it
                            usernameDirty = true
                        },
                        label = { Text("Usuario SSH") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_username_input")
                    )

                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = authMethod == SshAuthMethod.PASSWORD,
                            onClick = {
                                authMethod = SshAuthMethod.PASSWORD
                                authMethodDirty = true
                            },
                            label = { Text("Contraseña") },
                            modifier = Modifier.testTag("editor_auth_method_password")
                        )
                        FilterChip(
                            selected = authMethod == SshAuthMethod.PRIVATE_KEY,
                            onClick = {
                                authMethod = SshAuthMethod.PRIVATE_KEY
                                authMethodDirty = true
                            },
                            label = { Text("Clave privada PEM") },
                            modifier = Modifier.testTag("editor_auth_method_private_key")
                        )
                    }

                    if (authMethod == SshAuthMethod.PASSWORD) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = password,
                            onValueChange = {
                                password = it
                                passwordDirty = true
                            },
                            label = { Text("Contraseña (cifrada con Keystore AES-GCM)") },
                            placeholder = if (secretsLoadState is SecretsLoadState.Loading && !passwordDirty) {
                                { Text("Cargando credencial...") }
                            } else {
                                null
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("editor_password_input")
                        )
                    } else {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = privateKeyPem,
                            onValueChange = {
                                privateKeyPem = it
                                privateKeyDirty = true
                            },
                            label = { Text("Clave privada OpenSSH / PEM") },
                            placeholder = if (secretsLoadState is SecretsLoadState.Loading && !privateKeyDirty) {
                                { Text("Cargando clave cifrada...") }
                            } else {
                                null
                            },
                            minLines = 3,
                            maxLines = 5,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("editor_private_key_input")
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = keyPassphrase,
                            onValueChange = {
                                keyPassphrase = it
                                passphraseDirty = true
                            },
                            label = { Text("Passphrase de clave (opcional)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("editor_key_passphrase_input")
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = udpgwPortStr,
                        onValueChange = { udpgwPortStr = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Puerto UDPGW (BadVPN, por defecto 7300; 0 = desactivar)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_udpgw_port_input")
                    )
                }

                // Jump Host (SSH Multi-hop)
                GlassCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Jump Host SSH (Multi-salto)", style = MaterialTheme.typography.titleMedium)
                            Switch(
                                checked = jumpEnabled || protocol == TunnelProtocol.SSH_JUMP,
                                onCheckedChange = { jumpEnabled = it }
                            )
                        }
                        if (jumpEnabled || protocol == TunnelProtocol.SSH_JUMP) {
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = jumpHost,
                                    onValueChange = { jumpHost = it },
                                    label = { Text("Host Jump") },
                                    singleLine = true,
                                    modifier = Modifier.weight(2f)
                                )
                                OutlinedTextField(
                                    value = jumpPortStr,
                                    onValueChange = { jumpPortStr = it.filter { ch -> ch.isDigit() } },
                                    label = { Text("Puerto") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = jumpUser,
                                onValueChange = { jumpUser = it },
                                label = { Text("Usuario Jump Host") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = jumpPassword,
                                onValueChange = {
                                    jumpPassword = it
                                    jumpPasswordDirty = true
                                },
                                label = { Text("Contraseña Jump Host") },
                                placeholder = if (secretsLoadState is SecretsLoadState.Loading && !jumpPasswordDirty) {
                                    { Text("Cargando credencial...") }
                                } else {
                                    null
                                },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_jump_password_input")
                            )
                    }
                }

                // Raw HTTP / WebSocket Payload (ShieldSSH)
                GlassCard {
                    Text("Payload HTTP / WebSocket (Crudo)", style = MaterialTheme.typography.titleMedium, color = SpaceCyan)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Toca una macro verificada para añadirla al payload o edítalo manualmente:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        VERIFIED_PAYLOAD_MACROS.forEach { (key, token) ->
                            FilterChip(
                                selected = false,
                                onClick = {
                                    rawHttpPayload += token
                                    rawHttpPayloadDirty = true
                                },
                                label = {
                                    Text(
                                        text = token,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
                                    )
                                },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("payload_macro_chip_$key")
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = rawHttpPayload,
                        onValueChange = {
                            rawHttpPayload = it
                            rawHttpPayloadDirty = true
                        },
                        label = { Text("Payload HTTP / WebSocket (Crudo)") },
                        placeholder = {
                            Text("Ej: GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf][crlf][split]")
                        },
                        supportingText = {
                            Text(
                                "Acepta peticiones múltiples y macros verificadas: [crlf] [lf] [cr] [lfcr] [raw] [real_raw] [netData] [method] [protocol] [host_port] [host] [port] [ip] [ssh] [auth] [ua] [rotate=a;b] [random=a;b] [split] [instant_split] [splitNoDelay] [delay_split] [split_delay=N]",
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        singleLine = false,
                        minLines = 6,
                        maxLines = 14,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_raw_payload_input")
                    )
                }

                // DNS & TUN Routing & Split Tunneling
                GlassCard {
                    Text("DNS, enrutamiento y Split Tunneling", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("Usar DNS personalizado en este perfil", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (useCustomDns) {
                                    "Sobrescribe la configuración DNS global."
                                } else {
                                    "Hereda el modo y servidores DNS de Ajustes."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = useCustomDns,
                            onCheckedChange = { enabled ->
                                useCustomDns = enabled
                                if (!enabled) {
                                    dnsMode = appSettings.defaultDnsMode
                                    dnsServer = appSettings.defaultDnsServer
                                    dnsServerSecondary = appSettings.defaultDnsServerSecondary
                                    dohUrl = appSettings.defaultDohUrl
                                }
                            },
                            modifier = Modifier.testTag("editor_use_custom_dns_switch")
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DnsMode.entries.forEach { mode ->
                            FilterChip(
                                selected = dnsMode == mode,
                                onClick = {
                                    useCustomDns = true
                                    dnsMode = mode
                                },
                                label = {
                                    Text(
                                        when (mode) {
                                            DnsMode.DNS_OVER_HTTPS -> "DoH"
                                            DnsMode.PLAIN_DNS -> "DNS TCP"
                                            DnsMode.SYSTEM_DEFAULT -> "Sistema"
                                        }
                                    )
                                }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (dnsMode == DnsMode.DNS_OVER_HTTPS) {
                        OutlinedTextField(
                            value = dohUrl,
                            onValueChange = {
                                useCustomDns = true
                                dohUrl = it
                            },
                            label = { Text("URL DNS-over-HTTPS (RFC 8484)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    OutlinedTextField(
                        value = dnsServer,
                        onValueChange = {
                            useCustomDns = true
                            dnsServer = it
                        },
                        label = { Text("Servidor DNS 1 (Primario)") },
                        placeholder = { Text("Automático del sistema (red física)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_dns1_input")
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = dnsServerSecondary,
                        onValueChange = {
                            useCustomDns = true
                            dnsServerSecondary = it
                        },
                        label = { Text("Servidor DNS 2 (Secundario)") },
                        placeholder = { Text("Automático del sistema o vacío") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_dns2_input")
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = mtuStr,
                        onValueChange = { mtuStr = it.filter { ch -> ch.isDigit() } },
                        label = { Text("MTU de interfaz TUN (1280-9000)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Enrutar IPv6 cuando sea compatible")
                        Switch(checked = enableIpv6, onCheckedChange = { enableIpv6 = it })
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Split Tunneling por aplicación")
                        OutlinedButton(onClick = { showAppPicker = true }) {
                            Text("${selectedPackages.size} apps")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SplitTunnelMode.entries.forEach { mode ->
                            FilterChip(
                                selected = splitMode == mode,
                                onClick = { splitMode = mode },
                                label = {
                                    Text(
                                        when (mode) {
                                            SplitTunnelMode.ALL_APPS -> "Todas"
                                            SplitTunnelMode.INCLUDE_SELECTED -> "Solo elegidas"
                                            SplitTunnelMode.EXCLUDE_SELECTED -> "Excluir elegidas"
                                        }
                                    )
                                }
                            )
                        }
                    }
                }

                // Custom Server Message (HTML / CSS / JS)
                GlassCard {
                    Text("Mensaje del Servidor (Server Message)", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Controla cómo se muestra el banner al conectarse en la consola de registros.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ServerMessageMode.entries.forEach { mode ->
                            val chipTag = when (mode) {
                                ServerMessageMode.ORIGINAL -> "editor_server_msg_mode_original"
                                ServerMessageMode.HIDDEN -> "editor_server_msg_mode_hidden"
                                ServerMessageMode.CUSTOM_HTML -> "editor_server_msg_mode_custom"
                            }
                            FilterChip(
                                selected = serverMessageMode == mode,
                                onClick = { serverMessageMode = mode },
                                label = { Text(mode.label) },
                                modifier = Modifier.testTag(chipTag)
                            )
                        }
                    }
                    if (serverMessageMode == ServerMessageMode.CUSTOM_HTML) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = customServerMessageHtml,
                            onValueChange = { customServerMessageHtml = it },
                            label = { Text("Código HTML / CSS del mensaje") },
                            placeholder = {
                                Text("<style>@keyframes pulse{0%{opacity:.6}50%{opacity:1}100%{opacity:.6}}</style><div style=\"animation:pulse 2s infinite;color:#B8BB26;\">Servidor conectado</div>")
                            },
                            supportingText = {
                                Text(
                                    "Admite HTML, estilos <style> y animaciones CSS @keyframes en WebView sin acceso externo a red.",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            singleLine = false,
                            minLines = 5,
                            maxLines = 12,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("editor_server_msg_html_input")
                        )
                    }
                }

                // Admin-only NOTE HTML card rendered in Dashboard SSH tab
                GlassCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "NOTE HTML",
                                style = MaterialTheme.typography.titleMedium,
                                color = SpaceEmerald
                            )
                            Text(
                                text = "Nota HTML privada visible solo en Inicio (SSH) de Admin. Nunca se exporta al cliente.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = noteHtmlEnabled,
                            onCheckedChange = { noteHtmlEnabled = it },
                            modifier = Modifier.testTag("editor_note_html_switch")
                        )
                    }

                    if (noteHtmlEnabled) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = noteHtml,
                            onValueChange = { noteHtml = it },
                            label = { Text("Código HTML / CSS de la nota") },
                            placeholder = {
                                Text("<div style=\"color:#00FF87;font-weight:bold;\">Cuenta VIP · Renovación día 15</div>")
                            },
                            supportingText = {
                                Text(
                                    "Renderizado offline sin JavaScript ni acceso externo a red.",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            singleLine = false,
                            minLines = 4,
                            maxLines = 10,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("editor_note_html_input")
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = { noteHtml = "" },
                                enabled = noteHtml.isNotEmpty(),
                                modifier = Modifier.testTag("editor_note_html_clear_button")
                            ) {
                                Text("Limpiar")
                            }
                        }

                        if (noteHtml.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "Vista previa segura",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(6.dp))
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = Color(0xFF07140F),
                                border = BorderStroke(1.dp, SpaceEmerald.copy(alpha = 0.45f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                SafeNoteHtmlWebView(
                                    profileKey = existingProfile?.id ?: "editor_preview",
                                    htmlContent = noteHtml,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp)
                                        .testTag("editor_note_html_preview")
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAppPicker) {
        AlertDialog(
            onDismissRequest = { showAppPicker = false },
            title = { Text("Split Tunneling (${selectedPackages.size})") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    if (installedApps.isEmpty()) {
                        Text("No se detectaron aplicaciones instaladas en este entorno.")
                    } else {
                        installedApps.forEach { appInfo ->
                            val checked = appInfo.packageName in selectedPackages
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (checked) selectedPackages.remove(appInfo.packageName)
                                        else selectedPackages.add(appInfo.packageName)
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        if (isChecked) {
                                            if (appInfo.packageName !in selectedPackages) selectedPackages.add(appInfo.packageName)
                                        } else selectedPackages.remove(appInfo.packageName)
                                    }
                                )
                                Column {
                                    Text(appInfo.label, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        appInfo.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAppPicker = false }) { Text("Listo") }
            }
        )
    }
}
