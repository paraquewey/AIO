package com.example.presentation.dashboard

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.config.AppBuildMode
import com.example.domain.models.ConnectionState
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.presentation.components.AioActionButton
import com.example.presentation.components.EmeraldGlassCard
import com.example.presentation.components.EmeraldHolographicWorldMap
import com.example.presentation.components.EmeraldPillHeroButton
import com.example.presentation.components.EmeraldSquareIconButton
import com.example.presentation.components.ProtocolBadge
import com.example.presentation.components.ServerAuditFormatters
import com.example.presentation.components.formatDuration
import com.example.presentation.components.inferCountryFlagForProfile
import com.example.ui.theme.EmeraldBgDeep
import com.example.ui.theme.EmeraldBorder
import com.example.ui.theme.EmeraldBorderBright
import com.example.ui.theme.EmeraldBorderSubtle
import com.example.ui.theme.EmeraldCoral
import com.example.ui.theme.EmeraldGlassSurfaceElevated
import com.example.ui.theme.EmeraldGlow
import com.example.ui.theme.EmeraldGreen
import com.example.ui.theme.EmeraldMutedText
import com.example.ui.theme.EmeraldSecondary
import com.example.ui.theme.EmeraldTextPrimary
import com.example.ui.theme.EmeraldTextSecondary
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceAmber
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(
    connectionState: ConnectionState,
    profiles: List<TunnelProfile>,
    selectedProfile: TunnelProfile?,
    sessionDurationSeconds: Long,
    isRefreshingExitIp: Boolean,
    onToggleConnection: () -> Unit,
    onSelectProfile: (String) -> Unit,
    onRefreshExitIp: () -> Unit,
    onOpenServers: () -> Unit,
    onOpenCreateConfig: () -> Unit,
    onOpenConsole: () -> Unit,
    onDismissError: () -> Unit,
    isAdminMode: Boolean = AppBuildMode.isAdminMode,
    isInitialClientSyncing: Boolean = false,
    catalogSyncError: String? = null,
    modifier: Modifier = Modifier
) {
    val isConnected = connectionState is ConnectionState.Connected
    val isTransitioning = connectionState is ConnectionState.Preparing ||
        connectionState is ConnectionState.Connecting ||
        connectionState is ConnectionState.Reconnecting ||
        connectionState is ConnectionState.Disconnecting

    val uiStyle = LocalAioUiStyle.current
    val coroutineScope = rememberCoroutineScope()
    val quickProfilesListState = rememberLazyListState()
    val clipboardManager = LocalClipboardManager.current

    // Resolve active country code and localized country name
    val resolvedCountryCode = remember(connectionState, selectedProfile) {
        resolveCountryCode(connectionState, selectedProfile)
    }
    val resolvedCountryName = remember(resolvedCountryCode, selectedProfile) {
        resolvedCountryCode?.let { countryCodeToName(it) } ?: selectedProfile?.name
    }
    val selectedFlagEmoji = remember(resolvedCountryCode, selectedProfile) {
        resolvedCountryCode?.let { DnsManager.countryCodeToFlagEmoji(it) }
            ?: selectedProfile?.let { inferCountryFlagForProfile(it) }
    }

    val (statusLabel, accentColor, statusSubLabel) = when (connectionState) {
        is ConnectionState.Disconnected -> Triple(
            "DESCONECTADO",
            EmeraldTextSecondary,
            when {
                selectedProfile != null -> {
                    val flagPart = selectedFlagEmoji?.let { " $it" } ?: ""
                    "Listo · ${resolvedCountryName ?: selectedProfile.name}$flagPart"
                }
                !isAdminMode && isInitialClientSyncing -> "Descargando servidores disponibles..."
                !isAdminMode -> "Sincroniza el catálogo para comenzar"
                else -> "Selecciona o crea un perfil para conectar"
            }
        )
        is ConnectionState.Preparing -> Triple("PREPARANDO", SpaceAmber, "Inicializando motor...")
        is ConnectionState.Connecting -> Triple(
            "CONECTANDO",
            EmeraldGreen,
            connectionState.detail.ifBlank { "Estableciendo túnel cifrado..." }
        )
        is ConnectionState.Connected -> {
            val countryDisplayName = connectionState.exitCountry?.takeIf { it.isNotBlank() }
                ?: resolvedCountryName
                ?: connectionState.profileName
            val flagPart = selectedFlagEmoji?.let { " $it" } ?: ""
            Triple(
                "PROTEGIDO",
                EmeraldGlow,
                "Túnel cifrado activo • $countryDisplayName$flagPart"
            )
        }
        is ConnectionState.Reconnecting -> Triple(
            "RECONECTANDO",
            SpaceAmber,
            "Intento #${connectionState.attempt} (${connectionState.reason})"
        )
        is ConnectionState.Disconnecting -> Triple("DESCONECTANDO", SpaceAmber, "Cerrando interfaz TUN...")
        is ConnectionState.Error -> Triple("ERROR", EmeraldCoral, "Toca el botón para reintentar")
    }

    val animatedAccent by animateColorAsState(
        targetValue = accentColor,
        animationSpec = tween(320),
        label = "dashboardAccent"
    )

    val heroButtonLabel = when {
        connectionState is ConnectionState.Connecting -> "CONECTANDO..."
        connectionState is ConnectionState.Reconnecting -> "RECONECTANDO..."
        connectionState.isActiveOrTransitioning -> "DETENER"
        else -> "CONECTAR"
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        EmeraldBgDeep,
                        Color(0xFF06110B),
                        EmeraldBgDeep
                    )
                )
            )
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 1. TOP HEADER: Shield emblem, AIO TUNNEL VPN, Space Glass Engine, and Console Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Futuristic Shield Emblem
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF091F15))
                            .border(1.dp, EmeraldBorderBright, RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.img_aio_launcher_fg),
                            contentDescription = "AIO Tunnel VPN Emblem",
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp)),
                            contentScale = ContentScale.Crop
                        )
                    }

                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "AIO ",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.ExtraBold,
                                    letterSpacing = 0.5.sp
                                ),
                                color = EmeraldGreen
                            )
                            Text(
                                text = "TUNNEL VPN",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.5.sp
                                ),
                                color = Color.White
                            )
                        }
                        Text(
                            text = "Space Glass Engine",
                            style = MaterialTheme.typography.labelSmall.copy(
                                letterSpacing = 0.6.sp
                            ),
                            color = EmeraldMutedText
                        )
                    }
                }

                // Square Console Button (>_)
                EmeraldSquareIconButton(
                    onClick = onOpenConsole,
                    testTag = "home_console_button",
                    contentDescription = "Abrir consola"
                ) {
                    Icon(
                        imageVector = Icons.Default.Terminal,
                        contentDescription = "Abrir consola",
                        tint = EmeraldGlow,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 2. STATUS CAPSULE & MONOSPACE TIMER
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Status Pill
                Surface(
                    shape = RoundedCornerShape(50),
                    color = animatedAccent.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, animatedAccent.copy(alpha = 0.65f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(animatedAccent)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.3.sp
                            ),
                            color = animatedAccent,
                            modifier = Modifier.testTag("dashboard_status_label")
                        )
                    }
                }

                // Monospace Timer
                Text(
                    text = formatDuration(sessionDurationSeconds),
                    style = MaterialTheme.typography.displaySmall.copy(
                        fontFamily = uiStyle.titleFontFamily,
                        fontSize = (34f * uiStyle.titleFontScale).sp,
                        lineHeight = (40f * uiStyle.titleFontScale).sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp
                    ),
                    color = if (isConnected) EmeraldGlow else Color.White,
                    modifier = Modifier.testTag("dashboard_timer")
                )

                // Subtitle
                Text(
                    text = statusSubLabel,
                    style = MaterialTheme.typography.bodySmall.copy(
                        letterSpacing = 0.3.sp
                    ),
                    color = if (isConnected) EmeraldTextPrimary else EmeraldMutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 3. HOLOGRAPHIC WORLD MAP & SPEED RABBIT HERO PILL BUTTON
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.BottomCenter
            ) {
                // Holographic Vector Map
                EmeraldHolographicWorldMap(
                    countryCode = resolvedCountryCode,
                    modifier = Modifier.fillMaxWidth()
                )

                // Pill Hero Button (Overlapping lower radar circle)
                EmeraldPillHeroButton(
                    label = heroButtonLabel,
                    isConnected = isConnected,
                    isTransitioning = isTransitioning,
                    onClick = onToggleConnection
                )
            }

            // 4. ERROR BANNER (When in error state)
            AnimatedVisibility(visible = connectionState is ConnectionState.Error) {
                val errMsg = (connectionState as? ConnectionState.Error)?.message.orEmpty()
                EmeraldGlassCard(borderColor = EmeraldCoral.copy(alpha = 0.75f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = "Error de conexión",
                            tint = EmeraldCoral,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Fallo en la conexión",
                            style = MaterialTheme.typography.titleMedium,
                            color = EmeraldCoral
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = errMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onOpenConsole) {
                            Text("Abrir consola", color = EmeraldGlow)
                        }
                        TextButton(onClick = onDismissError) {
                            Text("Cerrar", color = EmeraldMutedText)
                        }
                    }
                }
            }

            // 5. QUICK PROFILES CAROUSEL
            if (profiles.isNotEmpty()) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Header: ⚡ PERFILES RÁPIDOS + Ver todos >
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "⚡",
                                fontSize = 16.sp,
                                color = EmeraldGreen
                            )
                            Text(
                                text = "PERFILES RÁPIDOS",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.1.sp
                                ),
                                color = EmeraldTextPrimary
                            )
                        }

                        TextButton(
                            onClick = onOpenServers,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.testTag("dashboard_quick_servers_button")
                        ) {
                            Text(
                                text = "Ver todos >",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = EmeraldGreen
                            )
                        }
                    }

                    // Carousel with navigation arrows
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // Previous Arrow Button
                        Surface(
                            shape = CircleShape,
                            color = Color(0xCC091E16),
                            border = BorderStroke(1.dp, EmeraldBorderSubtle),
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .clickable {
                                    coroutineScope.launch {
                                        val prev = (quickProfilesListState.firstVisibleItemIndex - 1).coerceAtLeast(0)
                                        quickProfilesListState.animateScrollToItem(prev)
                                    }
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.ChevronLeft,
                                    contentDescription = "Anterior perfil",
                                    tint = EmeraldSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        // Profiles list
                        LazyRow(
                            state = quickProfilesListState,
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(profiles, key = { it.id }) { profile ->
                                val isSelected = profile.id == selectedProfile?.id
                                val flagEmoji = inferCountryFlagForProfile(profile)
                                val pillBorderColor = if (isSelected) EmeraldGlow else EmeraldBorderSubtle
                                val pillBg = if (isSelected) Color(0x3300E676) else Color(0xB3071610)

                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = pillBg,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    border = BorderStroke(
                                        width = if (isSelected) 1.5.dp else 1.dp,
                                        color = pillBorderColor
                                    ),
                                    modifier = Modifier
                                        .sizeIn(minHeight = 48.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable { onSelectProfile(profile.id) }
                                        .testTag("dashboard_profile_chip_${profile.id}")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (flagEmoji != null) {
                                            Text(text = flagEmoji, fontSize = 18.sp)
                                        } else {
                                            Icon(
                                                imageVector = Icons.Default.Public,
                                                contentDescription = null,
                                                tint = if (isSelected) EmeraldGlow else EmeraldMutedText,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }

                                        Text(
                                            text = profile.name,
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                            ),
                                            color = if (isSelected) EmeraldGlow else EmeraldTextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 140.dp)
                                        )

                                        ProtocolBadge(profile.protocol)
                                    }
                                }
                            }
                        }

                        // Next Arrow Button
                        Surface(
                            shape = CircleShape,
                            color = Color(0xCC091E16),
                            border = BorderStroke(1.dp, EmeraldBorderSubtle),
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .clickable {
                                    coroutineScope.launch {
                                        val next = (quickProfilesListState.firstVisibleItemIndex + 1)
                                            .coerceAtMost(profiles.lastIndex)
                                        quickProfilesListState.animateScrollToItem(next)
                                    }
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.ChevronRight,
                                    contentDescription = "Siguiente perfil",
                                    tint = EmeraldSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    // Pagination indicator dots
                    val numDots = profiles.size.coerceIn(1, 4)
                    val activeIndex = remember(profiles, selectedProfile) {
                        val idx = profiles.indexOfFirst { it.id == selectedProfile?.id }
                        if (idx in 0 until numDots) idx else 0
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        repeat(numDots) { dotIdx ->
                            val isDotActive = dotIdx == activeIndex
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 3.dp)
                                    .size(width = if (isDotActive) 14.dp else 5.dp, height = 5.dp)
                                    .clip(CircleShape)
                                    .background(if (isDotActive) EmeraldGlow else EmeraldBorderSubtle)
                            )
                        }
                    }
                }
            } else if (!isAdminMode && isInitialClientSyncing) {
                // Client initial sync banner
                EmeraldGlassCard(
                    borderColor = EmeraldGreen.copy(alpha = 0.50f),
                    modifier = Modifier.testTag("dashboard_client_syncing_card")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.5.dp,
                            color = EmeraldGreen
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = "Descargando servidores disponibles...",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Conectando con el catálogo cifrado para seleccionar el primer nodo activo.",
                                style = MaterialTheme.typography.bodySmall,
                                color = EmeraldMutedText
                            )
                        }
                    }
                }
            } else {
                // No profiles card
                EmeraldGlassCard {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Sin perfiles configurados",
                            style = MaterialTheme.typography.titleMedium,
                            color = EmeraldTextPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = when {
                                isAdminMode -> "Añade un servidor SSH, HTTP, HTTPS o SOCKS5 real o importa una URI/JSON."
                                catalogSyncError != null -> catalogSyncError
                                else -> "Sincroniza el catálogo remoto en la pestaña Servidores para descargar nodos activos."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!isAdminMode && catalogSyncError != null) {
                                EmeraldCoral
                            } else {
                                EmeraldMutedText
                            }
                        )
                        Spacer(Modifier.height(12.dp))
                        if (isAdminMode) {
                            AioActionButton(
                                onClick = onOpenCreateConfig,
                                containerColor = EmeraldGreen,
                                contentColor = Color.Black,
                                modifier = Modifier.testTag("dashboard_create_first_profile_button")
                            ) {
                                Text("Crear o importar perfil", fontWeight = FontWeight.Bold)
                                Spacer(Modifier.width(6.dp))
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        } else {
                            AioActionButton(
                                onClick = onOpenServers,
                                containerColor = EmeraldGreen,
                                contentColor = Color.Black,
                                modifier = Modifier.testTag("dashboard_open_servers_button")
                            ) {
                                Text("Sincronizar en Servidores", fontWeight = FontWeight.Bold)
                                Spacer(Modifier.width(6.dp))
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            // 6. ACTIVE PROFILE AUDIT CARD
            if (selectedProfile != null) {
                DashboardServerAuditCard(
                    profile = selectedProfile,
                    modifier = Modifier.testTag("dashboard_server_audit_card")
                )
            }

            // 7. EXIT IP CARD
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
                modifier = Modifier.testTag("dashboard_exit_ip_card")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Circular Flag / Shield Container
                    Box(
                        modifier = Modifier
                            .size(54.dp)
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
                                fontSize = 28.sp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = "Estado protegido",
                                tint = EmeraldGreen,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }

                    // IP, Location & Technical Details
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

                        // IP with inline copy action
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
                                        }
                                )
                            }
                        }

                        // Location Line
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

                        // Technical Endpoint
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

                    // Refresh Button
                    IconButton(
                        onClick = onRefreshExitIp,
                        enabled = connected != null && !isRefreshingExitIp,
                        modifier = Modifier
                            .sizeIn(minWidth = 46.dp, minHeight = 46.dp)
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
    }
}

@Composable
private fun DashboardServerAuditCard(
    profile: TunnelProfile,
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

    EmeraldGlassCard(
        contentPadding = 14.dp,
        modifier = modifier
    ) {
        // Header row: #XX, Flag + Name, Category Pill, Health Status Pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // #XX Server Number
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

            // Location / Category Pill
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

            // Health Status Pill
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

/**
 * Resolves country code (2-letter ISO) reliably from connection state or profile flag.
 */
private fun resolveCountryCode(
    connectionState: ConnectionState,
    selectedProfile: TunnelProfile?
): String? {
    if (connectionState is ConnectionState.Connected) {
        val exitCode = connectionState.exitCountryCode?.takeIf { it.length == 2 }
        if (exitCode != null) return exitCode.uppercase()
    }
    if (selectedProfile != null) {
        val flag = inferCountryFlagForProfile(selectedProfile)
        if (flag != null) {
            val cps = flag.codePoints().toArray()
            if (cps.size >= 2 && cps[0] in 0x1F1E6..0x1F1FF && cps[1] in 0x1F1E6..0x1F1FF) {
                val c1 = (cps[0] - 0x1F1E6 + 'A'.code).toChar()
                val c2 = (cps[1] - 0x1F1E6 + 'A'.code).toChar()
                return "$c1$c2"
            }
        }
    }
    return null
}

/**
 * Maps ISO country codes to readable Spanish country names for the dashboard.
 */
private fun countryCodeToName(code: String): String? = when (code.uppercase()) {
    "CO" -> "Colombia"
    "BR" -> "Brasil"
    "AR" -> "Argentina"
    "CL" -> "Chile"
    "PE" -> "Perú"
    "EC" -> "Ecuador"
    "MX" -> "México"
    "US" -> "E.E.U.U"
    "CA" -> "Canadá"
    "ES" -> "España"
    "FR" -> "Francia"
    "DE" -> "Alemania"
    "GB" -> "Reino Unido"
    "NL" -> "Países Bajos"
    "IT" -> "Italia"
    "PT" -> "Portugal"
    "SG" -> "Singapur"
    "JP" -> "Japón"
    "AU" -> "Australia"
    "IN" -> "India"
    "KR" -> "Corea del Sur"
    else -> null
}
