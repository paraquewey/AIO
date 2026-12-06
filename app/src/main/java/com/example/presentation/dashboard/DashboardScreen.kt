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
import com.example.core.logger.ConsoleSessionHeader
import com.example.core.logger.ProjectedLogEntry
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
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
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceCoral
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.SpaceEmeraldDim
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
    projectedLogs: List<ProjectedLogEntry>? = null,
    consoleLogMode: ConsoleLogMode = ConsoleLogMode.SIMPLE,
    consoleSessionHeader: ConsoleSessionHeader? = null,
    showSixFailureBanner: Boolean = false,
    isAuthFailureBanner: Boolean = false,
    onConsoleLogModeChange: (ConsoleLogMode) -> Unit = {},
    onDismissSixFailureBanner: () -> Unit = {},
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

    val disconnectedAccent = MaterialTheme.colorScheme.onSurfaceVariant
    val transitioningAccent = if (uiStyle.isLightForeground) SpaceAmber else Color(0xFFB45309)
    val connectedAccent = if (uiStyle.isLightForeground) SpaceEmerald else SpaceEmeraldDim
    val errorAccent = if (uiStyle.isLightForeground) SpaceCoral else Color(0xFFBE123C)

    val (statusLabel, accentColor, statusSubLabel) = when (connectionState) {
        is ConnectionState.Disconnected -> Triple(
            "DESCONECTADO",
            disconnectedAccent,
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
        is ConnectionState.Preparing -> Triple("PREPARANDO", transitioningAccent, "Inicializando motor...")
        is ConnectionState.Connecting -> Triple(
            "CONECTANDO",
            transitioningAccent,
            connectionState.detail.ifBlank { "Estableciendo túnel cifrado..." }
        )
        is ConnectionState.Connected -> {
            val countryDisplayName = connectionState.exitCountry?.takeIf { it.isNotBlank() }
                ?: resolvedCountryName
                ?: connectionState.profileName
            val flagPart = selectedFlagEmoji?.let { " $it" } ?: ""
            Triple(
                "PROTEGIDO",
                connectedAccent,
                "Túnel cifrado activo • $countryDisplayName$flagPart"
            )
        }
        is ConnectionState.Reconnecting -> Triple(
            "RECONECTANDO",
            transitioningAccent,
            "Intento #${connectionState.attempt} (${connectionState.reason})"
        )
        is ConnectionState.Disconnecting -> Triple("DESCONECTANDO", transitioningAccent, "Cerrando interfaz TUN...")
        is ConnectionState.Error -> Triple("ERROR", errorAccent, "Toca el botón para reintentar")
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
        modifier = modifier.fillMaxSize()
    ) {
        val isWide = maxWidth >= 600.dp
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
                    .padding(horizontal = if (isWide) 24.dp else 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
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
                                .background(uiStyle.cardElevatedColor)
                                .border(1.dp, uiStyle.cardBorderColor, RoundedCornerShape(10.dp)),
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
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "TUNNEL VPN",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.5.sp
                                    ),
                                    color = MaterialTheme.colorScheme.onBackground,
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
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            color = animatedAccent.copy(alpha = if (uiStyle.isLightForeground) 0.16f else 0.12f),
                            border = BorderStroke(1.dp, animatedAccent.copy(alpha = if (uiStyle.isLightForeground) 0.65f else 0.50f))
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
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                // 2. HORIZONTAL TAB SELECTOR: SSH | LOG
                DashboardSegmentedTabs(
                    selectedTabIndex = pagerState.currentPage,
                    logCount = projectedLogs?.size ?: logs.size,
                    onSelectTab = { targetPage ->
                        coroutineScope.launch {
                            pagerState.scrollToPage(targetPage)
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
                            onNotify = onNotify,
                            projectedLogs = projectedLogs,
                            consoleLogMode = consoleLogMode,
                            consoleSessionHeader = consoleSessionHeader,
                            showSixFailureBanner = showSixFailureBanner,
                            isAuthFailureBanner = isAuthFailureBanner,
                            onConsoleLogModeChange = onConsoleLogModeChange,
                            onDismissSixFailureBanner = onDismissSixFailureBanner,
                            onSwitchServer = onOpenServers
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
    val uiStyle = LocalAioUiStyle.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = uiStyle.cardBackgroundColor,
        border = BorderStroke(1.dp, uiStyle.cardBorderSubtleColor),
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
    val uiStyle = LocalAioUiStyle.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val activeColor = if (selected) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant
    val pillBg = if (selected) {
        primaryColor.copy(alpha = if (uiStyle.isLightForeground) 0.20f else 0.15f)
    } else {
        Color.Transparent
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = pillBg,
        border = if (selected) BorderStroke(1.dp, primaryColor.copy(alpha = 0.65f)) else null,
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
                tint = activeColor,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    letterSpacing = 0.8.sp
                ),
                color = activeColor,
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
    val uiStyle = LocalAioUiStyle.current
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
        val connectedColor = if (uiStyle.isLightForeground) SpaceEmerald else SpaceEmeraldDim
        val timerColor = if (isConnected) connectedColor else MaterialTheme.colorScheme.onSurface
        val subLabelColor = if (isConnected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant

        EmeraldGlassCard(
            borderColor = if (isConnected) connectedColor.copy(alpha = 0.60f) else null,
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
                    color = timerColor,
                    modifier = Modifier.testTag("dashboard_timer")
                )

                Text(
                    text = statusSubLabel,
                    style = MaterialTheme.typography.bodySmall.copy(
                        letterSpacing = 0.3.sp
                    ),
                    color = subLabelColor,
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
            val errColor = if (uiStyle.isLightForeground) SpaceCoral else Color(0xFFBE123C)
            EmeraldGlassCard(
                borderColor = errColor.copy(alpha = 0.75f),
                modifier = Modifier.testTag("dashboard_error_banner")
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.ErrorOutline,
                        contentDescription = "Error de conexión",
                        tint = errColor,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Fallo en la conexión",
                        style = MaterialTheme.typography.titleMedium,
                        color = errColor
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
                    TextButton(
                        onClick = onOpenConsole,
                        modifier = Modifier.testTag("dashboard_open_console_error_button")
                    ) {
                        Text("Abrir consola", color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = onToggleConnection,
                        modifier = Modifier.testTag("dashboard_retry_button")
                    ) {
                        Text("Reintentar", color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = onDismissError,
                        modifier = Modifier.testTag("dashboard_dismiss_error_button")
                    ) {
                        Text("Cerrar", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        // LEGACY / UNKNOWN PROTOCOL WARNING BANNER
        if (selectedProfile != null && !selectedProfile.protocol.isSupportedSsh) {
            val warnColor = if (uiStyle.isLightForeground) SpaceAmber else Color(0xFFB45309)
            EmeraldGlassCard(
                borderColor = warnColor.copy(alpha = 0.72f),
                contentPadding = 12.dp,
                modifier = Modifier.testTag("dashboard_legacy_protocol_banner")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ErrorOutline,
                        contentDescription = "Protocolo legado no soportado",
                        tint = warnColor,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Perfil '${selectedProfile.name}' (${selectedProfile.effectiveProtocolLabel()}) usa un protocolo retirado. Edítalo y guárdalo como SSH válido antes de conectar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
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
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "PERFILES RÁPIDOS",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurface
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
                            color = MaterialTheme.colorScheme.primary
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
                        color = uiStyle.cardElevatedColor,
                        border = BorderStroke(1.dp, uiStyle.cardBorderSubtleColor),
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable {
                                coroutineScope.launch {
                                    val prev = (quickProfilesListState.firstVisibleItemIndex - 1).coerceAtLeast(0)
                                    quickProfilesListState.animateScrollToItem(prev)
                                }
                            }
                            .testTag("dashboard_carousel_scroll_left")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.ChevronLeft,
                                contentDescription = "Anterior perfil",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            val pillBorderColor = if (isSelected) MaterialTheme.colorScheme.primary else uiStyle.cardBorderSubtleColor
                            val pillBg = if (isSelected) {
                                MaterialTheme.colorScheme.primary.copy(alpha = if (uiStyle.isLightForeground) 0.22f else 0.16f)
                            } else {
                                uiStyle.cardElevatedColor
                            }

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
                                            tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }

                                    Text(
                                        text = profile.name,
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 140.dp)
                                    )

                                    ProtocolBadge(
                                        protocol = profile.protocol,
                                        customLabel = profile.effectiveProtocolLabel()
                                    )
                                }
                            }
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = uiStyle.cardElevatedColor,
                        border = BorderStroke(1.dp, uiStyle.cardBorderSubtleColor),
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
                            .testTag("dashboard_carousel_scroll_right")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.ChevronRight,
                                contentDescription = "Siguiente perfil",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        } else if (!isAdminMode && isInitialClientSyncing) {
            EmeraldGlassCard(
                borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.50f),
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
                        color = MaterialTheme.colorScheme.primary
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
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            val errorColor = if (uiStyle.isLightForeground) SpaceCoral else Color(0xFFBE123C)
            EmeraldGlassCard {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Sin perfiles configurados",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when {
                            isAdminMode -> "Añade un servidor SSH (ShieldSSH + Payload crudo) o importa una URI ssh:// o JSON AIO."
                            catalogSyncError != null -> catalogSyncError
                            else -> "Sincroniza el catálogo remoto en la pestaña Servidores para descargar nodos activos."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!isAdminMode && catalogSyncError != null) {
                            errorColor
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Spacer(Modifier.height(12.dp))
                    if (isAdminMode) {
                        AioActionButton(
                            onClick = onOpenCreateConfig,
                            modifier = Modifier.testTag("dashboard_create_first_profile_button")
                        ) {
                            Text("Crear o importar perfil", fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    } else {
                        AioActionButton(
                            onClick = onOpenServers,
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
                borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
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
                            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
                    )
                    Text(
                        text = "NOTE",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.1.sp
                        ),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(8.dp))
                // When in light theme or bright background (!isLightForeground), wrap in a dark translucent glass container
                // so the safe note HTML (which defaults to light text #F3F7F5) remains perfectly readable and high contrast.
                if (!uiStyle.isLightForeground) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xE00D111E),
                        border = BorderStroke(1.dp, Color(0x33FFFFFF)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(modifier = Modifier.padding(10.dp)) {
                            SafeNoteHtmlWebView(
                                profileKey = selectedProfile.id,
                                htmlContent = selectedProfile.noteHtml,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("dashboard_note_webview")
                            )
                        }
                    }
                } else {
                    SafeNoteHtmlWebView(
                        profileKey = selectedProfile.id,
                        htmlContent = selectedProfile.noteHtml,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("dashboard_note_webview")
                    )
                }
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
