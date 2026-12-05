package com.example.presentation.diagnostics

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.config.AppBuildMode
import com.example.core.logger.ClientLogSanitizer
import com.example.core.logger.ConsoleEnvironmentReader
import com.example.core.logger.ConsoleLogProjector
import com.example.core.logger.ConsoleSessionHeader
import com.example.core.logger.ProjectedLogEntry
import com.example.core.logger.ProjectedLogTone
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
import com.example.domain.models.DiagnosticCheckResult
import com.example.domain.models.DiagnosticStatus
import com.example.domain.models.LogEntry
import com.example.domain.models.ServerMessageMode
import com.example.presentation.components.AioActionButton
import com.example.presentation.components.ServerMessageWebView
import com.example.presentation.components.TerminalTextFormatter
import com.example.presentation.components.TexturedNavContainer
import com.example.presentation.components.formatServerBannerAsHtml
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceCyan
import com.example.ui.theme.TerminalBg
import com.example.ui.theme.TerminalDivider
import com.example.ui.theme.TerminalError
import com.example.ui.theme.TerminalSuccess
import com.example.ui.theme.TerminalTextInfo
import com.example.ui.theme.TerminalTimestamp
import com.example.ui.theme.TerminalTopBarBg
import com.example.ui.theme.TerminalWarn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    checks: List<DiagnosticCheckResult>,
    logs: List<LogEntry>,
    knownHosts: List<SshHostKeyStore.KnownHostRecord>,
    connectionState: ConnectionState = ConnectionState.Disconnected,
    onRunDiagnostics: () -> Unit,
    onClearLogs: () -> Unit,
    onRemoveKnownHost: (String, Int) -> Unit,
    onNotify: (String) -> Unit,
    onBack: (() -> Unit)? = null,
    isAdminMode: Boolean = AppBuildMode.isAdminMode,
    projectedLogs: List<ProjectedLogEntry>? = null,
    consoleLogMode: ConsoleLogMode = ConsoleLogMode.SIMPLE,
    consoleSessionHeader: ConsoleSessionHeader? = null,
    showSixFailureBanner: Boolean = false,
    isAuthFailureBanner: Boolean = false,
    onConsoleLogModeChange: (ConsoleLogMode) -> Unit = {},
    onDismissSixFailureBanner: () -> Unit = {},
    onSwitchServer: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (onBack != null) {
        BackHandler(onBack = onBack)
    }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    var autoScrollEnabled by rememberSaveable { mutableStateOf(true) }
    var menuSheetOpen by rememberSaveable { mutableStateOf(false) }
    var activeMode by rememberSaveable { mutableStateOf(consoleLogMode) }
    LaunchedEffect(consoleLogMode) {
        activeMode = consoleLogMode
    }

    val displayLogs = remember(projectedLogs, logs, activeMode, isAdminMode) {
        projectedLogs ?: ConsoleLogProjector.projectLogs(logs, activeMode, isAdminMode)
    }
    val displayChecks = remember(checks, isAdminMode) {
        if (isAdminMode) checks else checks.map(ClientLogSanitizer::sanitizeCheck)
    }

    val effectiveHeader = remember(consoleSessionHeader, context, connectionState, isAdminMode) {
        consoleSessionHeader ?: run {
            val snap = ConsoleEnvironmentReader.readSnapshot(context, connectionState, isAdminMode)
            ConsoleSessionHeader(
                appVersionLabel = snap.appVersionLabel,
                deviceLabel = snap.deviceLabel,
                networkTransportLabel = snap.networkTransportLabel,
                carrierName = snap.carrierName,
                physicalIpAddress = snap.physicalIpAddress,
                tunIpAddress = snap.tunIpAddress,
                connectionStateLabel = when (connectionState) {
                    is ConnectionState.Connected -> "CONECTADO"
                    is ConnectionState.Preparing,
                    is ConnectionState.Connecting,
                    is ConnectionState.Reconnecting -> "INTENTANDO"
                    is ConnectionState.Disconnecting,
                    is ConnectionState.Error,
                    ConnectionState.Disconnected -> "DESCONECTADO"
                },
                attemptCount = (connectionState as? ConnectionState.Reconnecting)?.attempt
                    ?: if (connectionState is ConnectionState.Preparing || connectionState is ConnectionState.Connecting) 1 else 0,
                hardwareLabel = snap.hardwareLabel,
                androidOsLabel = snap.androidOsLabel
            )
        }
    }

    val connectedState = connectionState as? ConnectionState.Connected
    val serverBannerHtml = remember(connectedState) {
        when {
            connectedState == null -> null
            connectedState.serverMessageMode == ServerMessageMode.HIDDEN -> null
            connectedState.serverMessageMode == ServerMessageMode.CUSTOM_HTML ->
                connectedState.customServerMessageHtml.takeIf { it.isNotBlank() }
            connectedState.serverMessageMode == ServerMessageMode.ORIGINAL ->
                connectedState.originalServerBanner?.takeIf { it.isNotBlank() }?.let {
                    formatServerBannerAsHtml(it)
                }
            else -> null
        }
    }

    // Locate the SSH establishment log so the server banner renders chronologically right after it
    val bannerAnchorIndex = remember(displayLogs, serverBannerHtml) {
        if (serverBannerHtml == null || displayLogs.isEmpty()) {
            -1
        } else {
            displayLogs.indexOfLast {
                it.message.equals("CONECTADO", ignoreCase = true) ||
                    it.message.contains("Sesión SSH establecida", ignoreCase = true) ||
                    it.message.contains("Sesión SSH activa", ignoreCase = true) ||
                    it.message.contains("Túnel activo", ignoreCase = true) ||
                    it.message.contains("Túnel protegido", ignoreCase = true)
            }
        }
    }

    val totalTerminalItems = displayLogs.size + if (serverBannerHtml != null) 1 else 0

    // Pause auto-scroll only on user drag upward; resume automatically when scrolled back to bottom
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start && listState.canScrollForward && autoScrollEnabled) {
                autoScrollEnabled = false
            }
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .distinctUntilChanged()
            .collect { (inProgress, canScrollForward) ->
                if (!inProgress && !canScrollForward && !autoScrollEnabled) {
                    autoScrollEnabled = true
                }
            }
    }

    val lastLogId = displayLogs.lastOrNull()?.id ?: 0L
    LaunchedEffect(lastLogId, displayLogs.size, serverBannerHtml, autoScrollEnabled) {
        if (autoScrollEnabled && totalTerminalItems > 0 && (serverBannerHtml == null || displayLogs.size > 1)) {
            listState.animateScrollToItem(totalTerminalItems - 1)
        }
    }

    fun formatConsoleForShare(): String = ConsoleLogProjector.formatConsoleOutput(
        sessionHeader = effectiveHeader,
        projectedEntries = displayLogs,
        mode = activeMode
    )

    val (statusLabel, statusDotColor) = when (connectionState) {
        is ConnectionState.Connected -> "Conectado" to TerminalSuccess
        is ConnectionState.Connecting,
        is ConnectionState.Preparing,
        is ConnectionState.Reconnecting -> "Conectando" to TerminalWarn
        is ConnectionState.Disconnecting -> "Deteniendo" to TerminalWarn
        is ConnectionState.Error -> "Error" to TerminalError
        ConnectionState.Disconnected -> "Inactivo" to TerminalTimestamp
    }

    val uiStyle = LocalAioUiStyle.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(TerminalBg)
    ) {
        // TopBar (Title + status badge on left; Copy + Clear + Menu on right; Sencillo|Dev + Export row below)
        TexturedNavContainer(
            backgroundColor = TerminalTopBarBg,
            modifier = Modifier.fillMaxWidth()
        ) {
            Surface(
                color = Color.Transparent,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (onBack != null) {
                                IconButton(
                                    onClick = onBack,
                                    modifier = Modifier.testTag("console_back_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Volver",
                                        tint = TerminalTextInfo
                                    )
                                }
                            }
                            Text(
                                text = "Consola",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    color = TerminalTextInfo
                                ),
                                modifier = Modifier.testTag("console_title")
                            )
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = statusDotColor.copy(alpha = 0.14f),
                                border = BorderStroke(0.5.dp, statusDotColor.copy(alpha = 0.45f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .background(statusDotColor, CircleShape)
                                    )
                                    Text(
                                        text = "$statusLabel · ${displayLogs.size}",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontFamily = uiStyle.terminalFontFamily,
                                            fontSize = (10.5f * uiStyle.terminalFontScale).coerceIn(9f, 15f).sp,
                                            color = TerminalTextInfo
                                        ),
                                        modifier = Modifier.testTag("console_status_badge")
                                    )
                                }
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(formatConsoleForShare()))
                                    onNotify(
                                        if (isAdminMode) {
                                            "Registros copiados al portapapeles."
                                        } else {
                                            "Registros sanitizados copiados al portapapeles."
                                        }
                                    )
                                },
                                modifier = Modifier.testTag("console_copy_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = "Copiar logs",
                                    tint = TerminalTextInfo,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            IconButton(
                                onClick = onClearLogs,
                                modifier = Modifier.testTag("console_clear_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteSweep,
                                    contentDescription = "Limpiar consola",
                                    tint = TerminalTextInfo,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            IconButton(
                                onClick = { menuSheetOpen = true },
                                modifier = Modifier.testTag("console_menu_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Menu,
                                    contentDescription = "Menú de pruebas, claves SSH y auto-scroll",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    // Dual Mode Switcher (Sencillo | Dev) + Export action
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TerminalModeSegmentedSelector(
                            selectedMode = activeMode,
                            onSelectMode = { chosen ->
                                activeMode = chosen
                                onConsoleLogModeChange(chosen)
                            },
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                val text = formatConsoleForShare()
                                runCatching {
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "AIO Tunnel VPN Logs (${activeMode.label})")
                                        putExtra(Intent.EXTRA_TEXT, text)
                                    }
                                    val chooser = Intent.createChooser(sendIntent, "Exportar logs")
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    context.startActivity(chooser)
                                }.onFailure {
                                    onNotify("No se encontró aplicación para compartir registros.")
                                }
                            },
                            modifier = Modifier.testTag("console_export_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = "Exportar logs",
                                tint = TerminalTextInfo,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = TerminalDivider)
                }
            }
        }

        // Persistent Session Header (decoupled from AppLogger; survives Limpiar LOG)
        TerminalSessionHeaderBar(header = effectiveHeader)

        // Suggestion Banner (auth failure immediately OR 6 consecutive recoverable failures)
        AnimatedVisibility(visible = showSixFailureBanner) {
            val bannerAccent = if (isAuthFailureBanner) TerminalError else TerminalTextFormatter.amberHighlight(isDarkTerminal = true)
            Surface(
                color = bannerAccent.copy(alpha = 0.12f),
                border = BorderStroke(0.5.dp, bannerAccent.copy(alpha = 0.55f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("console_six_failure_banner")
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.WarningAmber,
                            contentDescription = if (isAuthFailureBanner) "Servidor vencido" else "Sugerencia tras fallos repetidos",
                            tint = bannerAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (isAuthFailureBanner) {
                                "Este servidor venció o dejó de funcionar (error de autenticación). Prueba otro servidor o copia el diagnóstico."
                            } else {
                                "No se pudo establecer conexión tras varios intentos seguidos. Prueba otro servidor o copia el diagnóstico."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = TerminalTextInfo,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = onSwitchServer,
                            modifier = Modifier.testTag("console_six_failure_switch_button")
                        ) {
                            Text("Otro servidor", color = TerminalSuccess)
                        }
                        TextButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(formatConsoleForShare()))
                                onNotify("Diagnóstico copiado al portapapeles.")
                            },
                            modifier = Modifier.testTag("console_six_failure_copy_button")
                        ) {
                            Text("Copiar diagnóstico", color = SpaceCyan)
                        }
                        TextButton(
                            onClick = onDismissSixFailureBanner,
                            modifier = Modifier.testTag("console_six_failure_dismiss_button")
                        ) {
                            Text("Cerrar", color = TerminalTimestamp)
                        }
                    }
                }
            }
        }

        // Maximized Full-Screen Terminal Viewport (natural chronological order: top -> bottom)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(TerminalBg)
        ) {
            if (displayLogs.isEmpty() && serverBannerHtml == null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Terminal,
                        contentDescription = null,
                        tint = TerminalTimestamp.copy(alpha = 0.6f),
                        modifier = Modifier.size(34.dp)
                    )
                    Text(
                        text = if (activeMode == ConsoleLogMode.SIMPLE) {
                            "Sin eventos recientes.\nConecta un perfil o ejecuta pruebas desde el menú ☰."
                        } else {
                            "Sin eventos registrados.\nConecta un perfil o ejecuta pruebas desde el menú ☰."
                        },
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = uiStyle.terminalFontFamily,
                            fontSize = (12f * uiStyle.terminalFontScale).coerceIn(9.5f, 16.5f).sp,
                            lineHeight = (17f * uiStyle.terminalFontScale).coerceIn(13f, 23f).sp,
                            color = TerminalTimestamp
                        ),
                        modifier = Modifier.testTag("console_empty_state")
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("console_terminal_list"),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp)
                ) {
                    if (serverBannerHtml != null && displayLogs.isEmpty()) {
                        item(key = "server_message_banner_only") {
                            TerminalServerBannerItem(serverBannerHtml)
                        }
                    }

                    itemsIndexed(
                        items = displayLogs,
                        key = { _, entry -> entry.id }
                    ) { index, entry ->
                        TerminalLogRow(
                            entry = entry,
                            mode = activeMode,
                            formattedTime = timeFormat.format(Date(entry.timestampMillis))
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = TerminalDivider)

                        if (serverBannerHtml != null && index == bannerAnchorIndex) {
                            TerminalServerBannerItem(serverBannerHtml)
                        }
                    }

                    // If connected with banner but anchor wasn't matched (e.g. user cleared logs while connected)
                    if (serverBannerHtml != null && displayLogs.isNotEmpty() && bannerAnchorIndex < 0) {
                        item(key = "server_message_banner_tail") {
                            TerminalServerBannerItem(serverBannerHtml)
                        }
                    }
                }
            }

            // Quick jump-to-bottom pill when user paused auto-scroll to read history
            androidx.compose.animation.AnimatedVisibility(
                visible = !autoScrollEnabled && totalTerminalItems > 0 && listState.canScrollForward,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(14.dp)
            ) {
                SmallFloatingActionButton(
                    onClick = {
                        autoScrollEnabled = true
                        coroutineScope.launch {
                            if (totalTerminalItems > 0) {
                                listState.animateScrollToItem(totalTerminalItems - 1)
                            }
                        }
                    },
                    containerColor = TerminalTopBarBg,
                    contentColor = TerminalSuccess,
                    modifier = Modifier.testTag("console_scroll_bottom_fab")
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Ir al final de la consola"
                    )
                }
            }
        }
    }

    if (menuSheetOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { menuSheetOpen = false },
            sheetState = sheetState,
            containerColor = TerminalTopBarBg,
            contentColor = TerminalTextInfo
        ) {
            ConsoleToolsBottomSheetContent(
                checks = displayChecks,
                knownHosts = knownHosts,
                isAdminMode = isAdminMode,
                isTunnelConnected = connectionState is ConnectionState.Connected,
                autoScrollEnabled = autoScrollEnabled,
                onToggleAutoScroll = { enabled ->
                    autoScrollEnabled = enabled
                    if (enabled && totalTerminalItems > 0) {
                        coroutineScope.launch {
                            listState.animateScrollToItem(totalTerminalItems - 1)
                        }
                    }
                },
                onRunDiagnostics = onRunDiagnostics,
                onRemoveKnownHost = onRemoveKnownHost
            )
        }
    }
}

@Composable
private fun TerminalModeSegmentedSelector(
    selectedMode: ConsoleLogMode,
    onSelectMode: (ConsoleLogMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = TerminalBg,
        border = BorderStroke(0.5.dp, TerminalDivider),
        modifier = modifier.height(48.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                Triple(ConsoleLogMode.SIMPLE, "Sencillo", "console_mode_simple"),
                Triple(ConsoleLogMode.DEV, "Dev", "console_mode_dev")
            ).forEach { (mode, label, tag) ->
                val selected = selectedMode == mode
                Surface(
                    onClick = { onSelectMode(mode) },
                    shape = RoundedCornerShape(7.dp),
                    color = if (selected) TerminalSuccess.copy(alpha = 0.16f) else Color.Transparent,
                    border = if (selected) BorderStroke(0.75.dp, TerminalSuccess.copy(alpha = 0.60f)) else null,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag(tag)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) TerminalSuccess else TerminalTimestamp
                            ),
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalSessionHeaderBar(
    header: ConsoleSessionHeader
) {
    val uiStyle = LocalAioUiStyle.current
    val lines = remember(header) { header.toTerminalHeaderLines() }
    val greenColor = TerminalTextFormatter.greenHighlight(isDarkTerminal = true)
    val amberColor = TerminalTextFormatter.amberHighlight(isDarkTerminal = true)
    val dividerColor = TerminalDivider.copy(alpha = 0.55f)

    val annotated = remember(lines, greenColor, amberColor) {
        TerminalTextFormatter.formatRawPrefixedLinesBlock(
            lines = lines,
            timestampColor = TerminalTimestamp,
            baseColor = TerminalTextInfo,
            greenColor = greenColor,
            amberColor = amberColor
        )
    }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val headerFontSize = (9.5f * uiStyle.terminalFontScale.coerceIn(0.80f, 1.35f)).coerceIn(8f, 13f).sp
    val headerLineHeight = (12.5f * uiStyle.terminalFontScale.coerceIn(0.80f, 1.35f)).coerceIn(10.5f, 17f).sp

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(TerminalBg)
            .testTag("console_session_header")
    ) {
        Text(
            text = annotated,
            style = TextStyle(
                fontFamily = uiStyle.terminalFontFamily,
                fontSize = headerFontSize,
                lineHeight = headerLineHeight,
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            ),
            onTextLayout = { textLayout = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .drawBehind {
                    val layout = textLayout ?: return@drawBehind
                    val strokePx = 0.5.dp.toPx()
                    for (lineIdx in 0 until (layout.lineCount - 1)) {
                        val y = layout.getLineBottom(lineIdx)
                        drawLine(
                            color = dividerColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = strokePx
                        )
                    }
                }
        )
        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
    }
}

@Composable
private fun TerminalLogRow(
    entry: ProjectedLogEntry,
    mode: ConsoleLogMode,
    formattedTime: String
) {
    val uiStyle = LocalAioUiStyle.current
    val msgColor = remember(entry.tone) {
        toneToTerminalColor(entry.tone)
    }
    val greenColor = TerminalTextFormatter.greenHighlight(isDarkTerminal = true)
    val amberColor = TerminalTextFormatter.amberHighlight(isDarkTerminal = true)
    val bodyText = remember(entry.id, mode, entry.message, entry.tag, entry.level) {
        if (mode == ConsoleLogMode.DEV) {
            "${entry.level}/${entry.tag}: ${entry.message}"
        } else {
            entry.message
        }
    }

    val lineText = remember(entry.id, bodyText, formattedTime, msgColor, greenColor, amberColor) {
        TerminalTextFormatter.formatTerminalLine(
            timestamp = formattedTime,
            body = bodyText,
            timestampColor = TerminalTimestamp,
            baseColor = msgColor,
            greenColor = greenColor,
            amberColor = amberColor
        )
    }

    val scaledSize = (11.5f * uiStyle.terminalFontScale.coerceIn(0.80f, 1.35f)).coerceIn(9f, 16f)
    val scaledLineHeight = (scaledSize * 1.40f)

    Text(
        text = lineText,
        fontFamily = uiStyle.terminalFontFamily,
        fontSize = scaledSize.sp,
        lineHeight = scaledLineHeight.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 5.dp)
    )
}

private fun toneToTerminalColor(tone: ProjectedLogTone): Color = when (tone) {
    ProjectedLogTone.ERROR -> TerminalError
    ProjectedLogTone.WARN -> TerminalTextFormatter.amberHighlight(isDarkTerminal = true)
    ProjectedLogTone.SUCCESS -> TerminalTextFormatter.greenHighlight(isDarkTerminal = true)
    ProjectedLogTone.DEBUG -> TerminalTimestamp
    ProjectedLogTone.INFO -> TerminalTextInfo
}

@Composable
private fun TerminalServerBannerItem(serverBannerHtml: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(TerminalTopBarBg.copy(alpha = 0.65f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(14.dp)
                    .background(TerminalSuccess, RoundedCornerShape(2.dp))
            )
            Text(
                text = "MENSAJE DEL SERVIDOR",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalSuccess
                )
            )
        }
        ServerMessageWebView(
            htmlContent = serverBannerHtml,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp)
                .testTag("diagnostics_server_message_webview")
        )
        Spacer(Modifier.height(4.dp))
        HorizontalDivider(thickness = 0.5.dp, color = TerminalDivider)
    }
}

@Composable
private fun ConsoleToolsBottomSheetContent(
    checks: List<DiagnosticCheckResult>,
    knownHosts: List<SshHostKeyStore.KnownHostRecord>,
    isAdminMode: Boolean,
    isTunnelConnected: Boolean,
    autoScrollEnabled: Boolean,
    onToggleAutoScroll: (Boolean) -> Unit,
    onRunDiagnostics: () -> Unit,
    onRemoveKnownHost: (String, Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 1. Auto-scroll quick toggle
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = TerminalBg,
            border = BorderStroke(0.5.dp, TerminalDivider)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-scroll",
                        style = MaterialTheme.typography.titleSmall,
                        color = TerminalTextInfo
                    )
                    Text(
                        text = "Desplaza suavemente al último registro al recibir eventos",
                        style = MaterialTheme.typography.bodySmall,
                        color = TerminalTimestamp
                    )
                }
                Switch(
                    checked = autoScrollEnabled,
                    onCheckedChange = onToggleAutoScroll,
                    modifier = Modifier.testTag("console_autoscroll_switch")
                )
            }
        }

        // 2. Network & Security Probes
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = TerminalBg,
            border = BorderStroke(0.5.dp, TerminalDivider)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.NetworkCheck,
                            contentDescription = null,
                            tint = SpaceAmber,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "Pruebas de red y seguridad",
                            style = MaterialTheme.typography.titleSmall,
                            color = SpaceAmber
                        )
                    }
                    AioActionButton(
                        onClick = onRunDiagnostics,
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("diagnostics_run_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Ejecutar pruebas", fontSize = 12.sp)
                    }
                }

                Text(
                    text = if (isTunnelConnected) {
                        "Modo conectado: DNS, DoH y TTFB se miden a través del túnel activo."
                    } else {
                        "Modo desconectado: pruebas directas de red y endpoint."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isTunnelConnected) TerminalSuccess else TerminalTimestamp,
                    modifier = Modifier.testTag("diagnostics_mode_label")
                )

                HorizontalDivider(thickness = 0.5.dp, color = TerminalDivider)

                checks.forEach { check ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        when (check.status) {
                            DiagnosticStatus.IDLE -> Icon(
                                Icons.Default.Schedule,
                                contentDescription = "Pendiente",
                                tint = TerminalTimestamp,
                                modifier = Modifier.size(18.dp)
                            )
                            DiagnosticStatus.RUNNING -> CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            DiagnosticStatus.PASSED -> Icon(
                                Icons.Default.CheckCircle,
                                contentDescription = "Correcto",
                                tint = TerminalSuccess,
                                modifier = Modifier.size(18.dp)
                            )
                            DiagnosticStatus.FAILED -> Icon(
                                Icons.Default.Error,
                                contentDescription = "Error",
                                tint = TerminalError,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = check.title,
                                style = MaterialTheme.typography.labelMedium,
                                color = TerminalTextInfo
                            )
                            Text(
                                text = check.summary,
                                style = MaterialTheme.typography.labelSmall,
                                color = TerminalTimestamp
                            )
                        }
                        if (check.latencyMs != null) {
                            val uiStyle = LocalAioUiStyle.current
                            Text(
                                text = "${check.latencyMs} ms",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = uiStyle.terminalFontFamily,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = SpaceCyan
                            )
                        }
                    }
                }
            }
        }

        // 3. Trusted SSH Host Keys (Fingerprints)
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = TerminalBg,
            border = BorderStroke(0.5.dp, TerminalDivider)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Fingerprint,
                        contentDescription = null,
                        tint = TerminalSuccess,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Claves SSH confiables (${knownHosts.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = TerminalTextInfo
                    )
                }

                if (knownHosts.isEmpty()) {
                    Text(
                        text = "No hay huellas SSH registradas aún. Se solicitará confirmación al conectar por primera vez.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TerminalTimestamp
                    )
                } else {
                    knownHosts.forEach { rec ->
                        val parts = rec.endpoint.split(':')
                        val host = parts.getOrElse(0) { rec.endpoint }
                        val port = parts.getOrNull(1)?.toIntOrNull() ?: 22
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                val displayedEndpoint = if (isAdminMode) {
                                    rec.endpoint
                                } else {
                                    ClientLogSanitizer.sanitizeKnownHostEndpoint(rec.endpoint)
                                }
                                Text(
                                    text = "$displayedEndpoint (${rec.keyType})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TerminalTextInfo
                                )
                                val uiStyle = LocalAioUiStyle.current
                                Text(
                                    text = rec.sha256Fingerprint,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = uiStyle.terminalFontFamily,
                                        fontSize = (10f * uiStyle.terminalFontScale).coerceIn(8.5f, 14f).sp
                                    ),
                                    color = TerminalTimestamp
                                )
                            }
                            TextButton(onClick = { onRemoveKnownHost(host, port) }) {
                                Text("Revocar", color = TerminalError)
                            }
                        }
                    }
                }
            }
        }
    }
}
