package com.example.presentation.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.models.ConnectionState
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.presentation.components.EmeraldGlassCard
import com.example.presentation.components.ProtocolBadge
import com.example.presentation.components.ServerAuditFormatters
import com.example.presentation.components.inferCountryFlagForProfile
import com.example.ui.theme.EmeraldBorder
import com.example.ui.theme.EmeraldBorderSubtle
import com.example.ui.theme.EmeraldCoral
import com.example.ui.theme.EmeraldGlow
import com.example.ui.theme.EmeraldGreen
import com.example.ui.theme.EmeraldMutedText
import com.example.ui.theme.EmeraldSecondary
import com.example.ui.theme.EmeraldTextPrimary
import com.example.ui.theme.EmeraldTextSecondary
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceAmber
import com.example.vpn.tun.DnsManager

@Composable
internal fun DashboardServerAuditCard(
    profile: TunnelProfile,
    isAdminMode: Boolean,
    modifier: Modifier = Modifier
) {
    val uiStyle = LocalAioUiStyle.current
    val auditSnapshot = remember(profile) {
        val nowMillis = System.currentTimeMillis()
        val effHealth = profile.effectiveHealthStatus(nowMillis)
        val effReason = profile.effectiveHealthReason(nowMillis)
        val expInfo = ServerAuditFormatters.formatExpiration(profile.expiresAtMillis, nowMillis)
        val createdText = ServerAuditFormatters.formatTimestamp(profile.createdAtMillis)
        val modifiedText = ServerAuditFormatters.formatModifiedOrUnchanged(
            createdAtMillis = profile.createdAtMillis,
            updatedAtMillis = profile.updatedAtMillis,
            editCount = profile.editCount
        )
        val editCountText = ServerAuditFormatters.formatEditCount(profile.editCount)
        val flagEmoji = inferCountryFlagForProfile(profile) ?: "🌐"
        AuditSnapshot(
            effHealth = effHealth,
            effReason = effReason,
            expInfo = expInfo,
            createdText = createdText,
            modifiedText = modifiedText,
            editCountText = editCountText,
            flagEmoji = flagEmoji
        )
    }
    val categoryLabel = profile.category.trim().ifBlank { "General" }
    val effHealth = auditSnapshot.effHealth
    val effReason = auditSnapshot.effReason
    val flagEmoji = auditSnapshot.flagEmoji
    val expInfo = auditSnapshot.expInfo

    val (healthColor, healthLabel) = when (effHealth) {
        ServerHealthStatus.WORKING -> {
            val msPart = profile.lastLatencyMs?.let { " • $it MS" } ?: ""
            EmeraldGreen to "SERVE$msPart"
        }
        ServerHealthStatus.FAILED -> {
            val reasonPart = effReason?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
            EmeraldCoral to "NO SIRVE$reasonPart"
        }
        ServerHealthStatus.UNTESTED -> {
            EmeraldMutedText to "SIN PROBAR"
        }
    }

    val endpointDisplay = if (isAdminMode) {
        "${profile.host}:${profile.port}"
    } else {
        "Nodo cifrado"
    }

    EmeraldGlassCard(
        contentPadding = 14.dp,
        modifier = modifier
    ) {
        // Header row: #XX, Flag + Name, Health Status Pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color(profile.colorTagHex).copy(alpha = 0.22f),
                border = BorderStroke(1.dp, Color(profile.colorTagHex).copy(alpha = 0.60f))
            ) {
                Text(
                    text = profile.formattedServerNumber(),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    ),
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }

            Text(text = flagEmoji, fontSize = 16.sp)

            Text(
                text = profile.name,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = EmeraldTextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Surface(
                shape = RoundedCornerShape(50),
                color = healthColor.copy(alpha = 0.15f),
                border = BorderStroke(1.dp, healthColor.copy(alpha = 0.55f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(healthColor)
                    )
                    Text(
                        text = healthLabel,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = uiStyle.terminalFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        ),
                        color = healthColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Protocol, Endpoint/Protection & Category Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ProtocolBadge(profile.protocol)

            Text(
                text = endpointDisplay,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = uiStyle.terminalFontFamily
                ),
                color = EmeraldTextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Surface(
                shape = RoundedCornerShape(50),
                color = Color(0x990A1F16),
                border = BorderStroke(1.dp, EmeraldBorderSubtle)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.LocationOn,
                        contentDescription = null,
                        tint = EmeraldMutedText,
                        modifier = Modifier.size(11.dp)
                    )
                    Text(
                        text = categoryLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = EmeraldTextSecondary,
                        maxLines = 1
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 3 compact audit columns: Creado / Modificado / Ediciones
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF06140E))
                .border(1.dp, EmeraldBorderSubtle, RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AuditColumn(
                icon = "📅",
                label = "Creado",
                value = auditSnapshot.createdText,
                modifier = Modifier.weight(1f)
            )
            AuditColumn(
                icon = "✏️",
                label = "Modificado",
                value = auditSnapshot.modifiedText,
                modifier = Modifier.weight(1f)
            )
            AuditColumn(
                icon = "📑",
                label = "Ediciones",
                value = auditSnapshot.editCountText,
                modifier = Modifier.weight(0.85f)
            )
        }

        if (expInfo != null) {
            val expColor = when {
                expInfo.isExpired -> EmeraldCoral
                expInfo.isUrgent -> SpaceAmber
                else -> EmeraldGreen
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Vigencia SSH",
                    style = MaterialTheme.typography.labelSmall,
                    color = EmeraldMutedText
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = expColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, expColor.copy(alpha = 0.45f))
                ) {
                    Text(
                        text = expInfo.label,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = expColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun DashboardExitIpCard(
    connectionState: ConnectionState,
    selectedProfile: TunnelProfile?,
    selectedFlagEmoji: String?,
    isRefreshingExitIp: Boolean,
    isAdminMode: Boolean,
    onRefreshExitIp: () -> Unit,
    onNotify: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiStyle = LocalAioUiStyle.current
    val clipboardManager = LocalClipboardManager.current

    val connected = connectionState as? ConnectionState.Connected
    val exitFlag = if (connected != null) {
        connected.exitCountryCode?.takeIf { it.length == 2 }?.let {
            DnsManager.countryCodeToFlagEmoji(it)
        } ?: selectedFlagEmoji ?: "🌐"
    } else {
        selectedFlagEmoji
    }
    val locationParts = if (connected != null) {
        listOfNotNull(
            connected.exitCountry?.takeIf { it.isNotBlank() },
            connected.exitCity?.takeIf { it.isNotBlank() }
        )
    } else {
        emptyList()
    }
    val locationSummary = when {
        connected == null -> "Conecta el túnel para consultar tu IP pública de salida"
        locationParts.isNotEmpty() -> locationParts.joinToString(" • ")
        else -> "Consultando ubicación del servidor de salida..."
    }
    val nodeLabel = if (connected != null) {
        if (isAdminMode) {
            "${connected.protocol.badgeCode} • ${connected.serverEndpoint.uppercase()}"
        } else {
            "${connected.protocol.badgeCode} • ${connected.profileName.uppercase()}"
        }
    } else {
        selectedProfile?.let {
            if (isAdminMode) {
                "${it.protocol.badgeCode} • Puerto ${it.port}"
            } else {
                "${it.protocol.badgeCode} • ${it.name}"
            }
        }
    }

    EmeraldGlassCard(
        borderColor = if (connected != null) EmeraldGreen.copy(alpha = 0.55f) else EmeraldBorder,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF091F16))
                    .border(
                        width = 1.5.dp,
                        color = if (connected != null) EmeraldGlow else EmeraldBorder,
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (exitFlag != null) {
                    Text(
                        text = exitFlag,
                        fontSize = 26.sp
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = "Estado protegido",
                        tint = EmeraldGreen,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "IP DE SALIDA",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp
                    ),
                    color = EmeraldMutedText
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = when {
                            connected?.exitIp != null -> connected.exitIp
                            connected != null -> "Consultando..."
                            else -> "Tu IP aparecerá al conectar"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = if (connected?.exitIp != null) uiStyle.terminalFontFamily else uiStyle.bodyFontFamily,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp
                        ),
                        color = EmeraldTextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (connected?.exitIp != null) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copiar IP",
                            tint = EmeraldMutedText,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable {
                                    clipboardManager.setText(AnnotatedString(connected.exitIp))
                                    onNotify("IP de salida copiada al portapapeles.")
                                }
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (connected != null) {
                        Icon(
                            imageVector = Icons.Default.LocationOn,
                            contentDescription = null,
                            tint = EmeraldGreen,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                    Text(
                        text = locationSummary,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontWeight = if (connected != null) FontWeight.Medium else FontWeight.Normal
                        ),
                        color = if (connected != null) EmeraldGreen else EmeraldMutedText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (nodeLabel != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = null,
                            tint = EmeraldSecondary,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = nodeLabel,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = uiStyle.terminalFontFamily,
                                fontSize = 10.sp,
                                letterSpacing = 0.5.sp
                            ),
                            color = EmeraldTextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            IconButton(
                onClick = onRefreshExitIp,
                enabled = connected != null && !isRefreshingExitIp,
                modifier = Modifier
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF091E16))
                    .border(1.dp, EmeraldBorder, CircleShape)
                    .testTag("dashboard_refresh_ip_button")
            ) {
                if (isRefreshingExitIp) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = EmeraldGreen
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refrescar IP de salida",
                        tint = if (connected != null) EmeraldGreen else EmeraldMutedText
                    )
                }
            }
        }
    }
}

@Composable
private fun AuditColumn(
    icon: String,
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    val uiStyle = LocalAioUiStyle.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(text = icon, fontSize = 11.sp)
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = EmeraldMutedText,
                maxLines = 1
            )
        }
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = uiStyle.terminalFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp
            ),
            color = EmeraldTextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private data class AuditSnapshot(
    val effHealth: ServerHealthStatus,
    val effReason: String?,
    val expInfo: ServerAuditFormatters.ExpirationBadgeInfo?,
    val createdText: String,
    val modifiedText: String,
    val editCountText: String,
    val flagEmoji: String
)
