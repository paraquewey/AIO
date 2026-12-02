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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.config.AppBuildMode
import com.example.domain.models.ConnectionState
import com.example.domain.models.LogEntry
import com.example.domain.models.TunnelProfile
import com.example.presentation.components.AioActionButton
import com.example.presentation.components.EmeraldGlassCard
import com.example.presentation.components.EmeraldPillHeroButton
import com.example.presentation.components.EmeraldSquareIconButton
import com.example.presentation.components.ProtocolBadge
import com.example.presentation.components.SafeNoteHtmlWebView
import com.example.presentation.components.formatDuration
import com.example.presentation.components.inferCountryFlagForProfile
import com.example.ui.theme.EmeraldBgDeep
import com.example.ui.theme.EmeraldBorder
import com.example.ui.theme.EmeraldBorderBright
import com.example.ui.theme.EmeraldBorderSubtle
import com.example.ui.theme.EmeraldCoral
import com.example.ui.theme.EmeraldGlassSurface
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
    logs: List<LogEntry> = emptyList(),
    onClearLogs: () -> Unit = {},
    onNotify: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isConnected = connectionState is ConnectionState.Connected
    val isTransitioning = connectionState is ConnectionState.Preparing ||
        connectionState is ConnectionState.Connecting ||
        connectionState is ConnectionState.Reconnecting ||
        connectionState is ConnectionState.Disconnecting

    val uiStyle = LocalAioUiStyle.current
    val coroutineScope = rememberCoroutineScope()
    val pagerState = rememberPagerState(pageCount = { 2 })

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

    BoxWithConstraints(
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
    ) {
        val viewportHeight = maxOf(maxHeight, 440.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .height(viewportHeight)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 1. COMPACT TOP HEADER: Shield, AIO TUNNEL VPN, Status Badge & Console Button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF091F15))
                                .border(1.dp, EmeraldBorderBright, RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.img_aio_launcher_fg),
                                contentDescription = "AIO Tunnel VPN Emblem",
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                                contentScale = ContentScale.Crop
                            )
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "AIO ",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = 0.5.sp
                                    ),
                                    color = EmeraldGreen
                                )
                                Text(
                                    text = "TUNNEL VPN",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.5.sp
                                    ),
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = "Space Glass Engine",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    letterSpacing = 0.4.sp
                                ),
                                color = EmeraldMutedText,
                                maxLines = 1
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = animatedAccent.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, animatedAccent.copy(alpha = 0.65f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(animatedAccent)
                                )
                                Text(
                                    text = statusLabel,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.8.sp,
                                        fontSize = 10.sp
                                    ),
                                    color = animatedAccent,
                                    maxLines = 1,
                                    modifier = Modifier.testTag("dashboard_status_label")
                                )
                            }
                        }

                        EmeraldSquareIconButton(
                            onClick = onOpenConsole,
                            testTag = "home_console_button",
                            contentDescription = "Abrir consola"
                        ) {
                            Icon(
                                imageVector = Icons.Default.Terminal,
                                contentDescription = "Abrir consola",
                                tint = EmeraldGlow,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                // 2. HORIZONTAL TAB SELECTOR: SSH | LOG
                DashboardSegmentedTabs(
                    selectedTabIndex = pagerState.currentPage,
                    logCount = logs.size,
                    onSelectTab = { targetPage ->
                        coroutineScope.launch {
                            pagerState.animateScrollToPage(targetPage)
                        }
                    }
                )

                // 3. HORIZONTAL PAGER: Page 0 = SSH, Page 1 = LOG
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) { page ->
                    when (page) {
                        0 -> DashboardSshTabContent(
                            connectionState = connectionState,
                            profiles = profiles,
                            selectedProfile = selectedProfile,
                            sessionDurationSeconds = sessionDurationSeconds,
                            heroButtonLabel = heroButtonLabel,
                            statusSubLabel = statusSubLabel,
                            isConnected = isConnected,
                            isTransitioning = isTransitioning,
                            isRefreshingExitIp = isRefreshingExitIp,
                            isAdminMode = isAdminMode,
                            isInitialClientSyncing = isInitialClientSyncing,
                            catalogSyncError = catalogSyncError,
                            selectedFlagEmoji = selectedFlagEmoji,
                            timerFontFamily = uiStyle.titleFontFamily,
                            timerFontScale = uiStyle.titleFontScale,
                            onToggleConnection = onToggleConnection,
                            onSelectProfile = onSelectProfile,
                            onRefreshExitIp = onRefreshExitIp,
                            onOpenServers = onOpenServers,
                            onOpenCreateConfig = onOpenCreateConfig,
                            onOpenConsole = onOpenConsole,
                            onDismissError = onDismissError,
                            onNotify = onNotify
                        )
                        else -> DashboardLogTabContent(
                            connectionState = connectionState,
                            logs = logs,
                            isAdminMode = isAdminMode,
                            onClearLogs = onClearLogs,
                            onNotify = onNotify
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardSegmentedTabs(
    selectedTabIndex: Int,
    logCount: Int,
    onSelectTab: (Int) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = EmeraldGlassSurface,
        border = BorderStroke(1.dp, EmeraldBorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            DashboardTabPill(
                title = "SSH",
                icon = Icons.Default.Shield,
                selected = selectedTabIndex == 0,
                onClick = { onSelectTab(0) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag("dashboard_tab_ssh")
            )
            DashboardTabPill(
                title = if (logCount > 0) "LOG ($logCount)" else "LOG",
                icon = Icons.Default.Terminal,
                selected = selectedTabIndex == 1,
                onClick = { onSelectTab(1) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag("dashboard_tab_log")
            )
        }
    }
}

@Composable
private fun DashboardTabPill(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) EmeraldGreen.copy(alpha = 0.20f) else Color.Transparent,
        border = if (selected) BorderStroke(1.dp, EmeraldBorderBright) else null,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) EmeraldGlow else EmeraldMutedText,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    letterSpacing = 0.8.sp
                ),
                color = if (selected) EmeraldGlow else EmeraldTextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DashboardSshTabContent(
    connectionState: ConnectionState,
    profiles: List<TunnelProfile>,
    selectedProfile: TunnelProfile?,
    sessionDurationSeconds: Long,
    heroButtonLabel: String,
    statusSubLabel: String,
    isConnected: Boolean,
    isTransitioning: Boolean,
    isRefreshingExitIp: Boolean,
    isAdminMode: Boolean,
    isInitialClientSyncing: Boolean,
    catalogSyncError: String?,
    selectedFlagEmoji: String?,
    timerFontFamily: androidx.compose.ui.text.font.FontFamily,
    timerFontScale: Float,
    onToggleConnection: () -> Unit,
    onSelectProfile: (String) -> Unit,
    onRefreshExitIp: () -> Unit,
    onOpenServers: () -> Unit,
    onOpenCreateConfig: () -> Unit,
    onOpenConsole: () -> Unit,
    onDismissError: () -> Unit,
    onNotify: (String) -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val quickProfilesListState = rememberLazyListState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // BLOQUE B — CONNECTION CONTROL (Timer, Status Subtitle & Hero Connect/Disconnect)
        EmeraldGlassCard(
            borderColor = if (isConnected) EmeraldGlow.copy(alpha = 0.60f) else EmeraldBorder,
            contentPadding = 14.dp
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = formatDuration(sessionDurationSeconds),
                    style = MaterialTheme.typography.displaySmall.copy(
                        fontFamily = timerFontFamily,
                        fontSize = (32f * timerFontScale).sp,
                        lineHeight = (38f * timerFontScale).sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp
                    ),
                    color = if (isConnected) EmeraldGlow else Color.White,
                    modifier = Modifier.testTag("dashboard_timer")
                )

                Text(
                    text = statusSubLabel,
                    style = MaterialTheme.typography.bodySmall.copy(
                        letterSpacing = 0.3.sp
                    ),
                    color = if (isConnected) EmeraldTextPrimary else EmeraldMutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                EmeraldPillHeroButton(
                    label = heroButtonLabel,
                    isConnected = isConnected,
                    isTransitioning = isTransitioning,
                    onClick = onToggleConnection
                )
            }
        }

        // ERROR BANNER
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

        // QUICK PROFILES CAROUSEL OR SYNC/EMPTY STATE
        if (profiles.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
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
                            fontSize = 15.sp,
                            color = EmeraldGreen
                        )
                        Text(
                            text = "PERFILES RÁPIDOS",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.sp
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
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
            }
        } else if (!isAdminMode && isInitialClientSyncing) {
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

        // BLOQUE A — COMPACT SELECTED SERVER CARD
        if (selectedProfile != null) {
            DashboardServerAuditCard(
                profile = selectedProfile,
                isAdminMode = isAdminMode,
                modifier = Modifier.testTag("dashboard_server_audit_card")
            )
        }

        // EXIT IP CARD
        DashboardExitIpCard(
            connectionState = connectionState,
            selectedProfile = selectedProfile,
            selectedFlagEmoji = selectedFlagEmoji,
            isRefreshingExitIp = isRefreshingExitIp,
            isAdminMode = isAdminMode,
            onRefreshExitIp = onRefreshExitIp,
            onNotify = onNotify,
            modifier = Modifier.testTag("dashboard_exit_ip_card")
        )

        // BLOQUE C — NOTE HTML (STRICTLY Admin only; never rendered or reserved in Client)
        if (isAdminMode && selectedProfile != null && selectedProfile.noteHtmlEnabled && selectedProfile.noteHtml.isNotBlank()) {
            EmeraldGlassCard(
                borderColor = EmeraldBorderBright,
                contentPadding = 14.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dashboard_note_card")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .height(14.dp)
                            .background(EmeraldGlow, RoundedCornerShape(2.dp))
                    )
                    Text(
                        text = "NOTE",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.1.sp
                        ),
                        color = EmeraldGlow
                    )
                }
                Spacer(Modifier.height(8.dp))
                SafeNoteHtmlWebView(
                    profileKey = selectedProfile.id,
                    htmlContent = selectedProfile.noteHtml,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dashboard_note_webview")
                )
            }
        }

        Spacer(Modifier.height(6.dp))
    }
}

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
