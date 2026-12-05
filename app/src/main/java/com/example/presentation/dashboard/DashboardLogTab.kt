package com.example.presentation.dashboard

import android.content.Intent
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
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.vector.ImageVector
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.logger.ConsoleEnvironmentReader
import com.example.core.logger.ConsoleLogProjector
import com.example.core.logger.ConsoleSessionHeader
import com.example.core.logger.ProjectedLogEntry
import com.example.core.logger.ProjectedLogTone
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
import com.example.domain.models.LogEntry
import com.example.domain.models.ServerMessageMode
import com.example.domain.models.TextureScaleMode
import com.example.presentation.components.EmeraldGlassCard
import com.example.presentation.components.ServerMessageWebView
import com.example.presentation.components.TerminalTextFormatter
import com.example.presentation.components.formatServerBannerAsHtml
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceCoral
import com.example.ui.theme.SpaceCyan
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.SpaceEmeraldDim
import com.example.ui.theme.TextureOverlayLayer
import com.example.ui.theme.TextureSlot
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun DashboardLogTabContent(
    connectionState: ConnectionState,
    logs: List<LogEntry>,
    isAdminMode: Boolean,
    onClearLogs: () -> Unit,
    onNotify: (String) -> Unit,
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
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val uiStyle = LocalAioUiStyle.current
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    var autoScrollEnabled by rememberSaveable { mutableStateOf(true) }
    var activeMode by rememberSaveable { mutableStateOf(consoleLogMode) }
    LaunchedEffect(consoleLogMode) {
        activeMode = consoleLogMode
    }

    val displayLogs = remember(projectedLogs, logs, activeMode, isAdminMode) {
        projectedLogs ?: ConsoleLogProjector.projectLogs(logs, activeMode, isAdminMode)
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

    // Pause auto-scroll on upward user drag; resume when back at bottom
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

    val totalListItems = displayLogs.size + if (serverBannerHtml != null && displayLogs.isNotEmpty()) 1 else 0
    val lastLogId = displayLogs.lastOrNull()?.id ?: 0L
    LaunchedEffect(lastLogId, displayLogs.size, serverBannerHtml, autoScrollEnabled) {
        if (autoScrollEnabled && totalListItems > 0 && (serverBannerHtml == null || displayLogs.size > 1)) {
            listState.animateScrollToItem(totalListItems - 1)
        }
    }

    fun formatLogsForShare(): String = ConsoleLogProjector.formatConsoleOutput(
        sessionHeader = effectiveHeader,
        projectedEntries = displayLogs,
        mode = activeMode
    )

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // 1. Dual Console Mode Selector: Sencillo | Dev
        DashboardLogModeSelector(
            selectedMode = activeMode,
            onSelectMode = { chosen ->
                activeMode = chosen
                onConsoleLogModeChange(chosen)
            }
        )

        // 2. Log Action Bar: Copiar / Limpiar / Exportar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LogActionChipButton(
                icon = Icons.Default.ContentCopy,
                label = "Copiar",
                enabled = true,
                onClick = {
                    val formatted = formatLogsForShare()
                    clipboard.setText(AnnotatedString(formatted))
                    onNotify("Registros copiados al portapapeles.")
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("dashboard_log_copy_button")
            )
            LogActionChipButton(
                icon = Icons.Default.DeleteSweep,
                label = "Limpiar",
                enabled = logs.isNotEmpty() || displayLogs.isNotEmpty(),
                onClick = onClearLogs,
                modifier = Modifier
                    .weight(1f)
                    .testTag("dashboard_log_clear_button")
            )
            LogActionChipButton(
                icon = Icons.Default.Share,
                label = "Exportar",
                enabled = true,
                onClick = {
                    val formatted = formatLogsForShare()
                    runCatching {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "AIO Tunnel VPN Logs (${activeMode.label})")
                            putExtra(Intent.EXTRA_TEXT, formatted)
                        }
                        val chooser = Intent.createChooser(sendIntent, "Exportar logs")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(chooser)
                    }.onFailure {
                        onNotify("No se encontró aplicación para compartir registros.")
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("dashboard_log_export_button")
            )
        }

        // 3. Suggestion Banner (auth expired immediately OR after 6 consecutive recoverable failures)
        AnimatedVisibility(visible = showSixFailureBanner) {
            val warnColor = if (isAuthFailureBanner) {
                if (uiStyle.isLightForeground) SpaceCoral else Color(0xFFBE123C)
            } else {
                TerminalTextFormatter.amberHighlight(isDarkTerminal = uiStyle.isLightForeground)
            }
            EmeraldGlassCard(
                borderColor = warnColor.copy(alpha = 0.70f),
                contentPadding = 10.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dashboard_log_six_failure_banner")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.WarningAmber,
                        contentDescription = if (isAuthFailureBanner) "Servidor vencido" else "Sugerencia tras fallos repetidos",
                        tint = warnColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (isAuthFailureBanner) {
                            "Este servidor venció o dejó de funcionar (error de autenticación). Prueba otro servidor o copia el diagnóstico."
                        } else {
                            "No se pudo conectar tras varios intentos seguidos. Prueba otro servidor o copia el diagnóstico."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = onSwitchServer,
                        modifier = Modifier.testTag("dashboard_log_six_failure_switch_button")
                    ) {
                        Text("Otro servidor", color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(formatLogsForShare()))
                            onNotify("Diagnóstico copiado al portapapeles.")
                        },
                        modifier = Modifier.testTag("dashboard_log_six_failure_copy_button")
                    ) {
                        Text("Copiar diagnóstico", color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = onDismissSixFailureBanner,
                        modifier = Modifier.testTag("dashboard_log_six_failure_dismiss_button")
                    ) {
                        Text("Cerrar", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        // 4. Unified Linear Terminal Stream Container (Persistent Session Header + Live Logs + ServerMessage)
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = uiStyle.cardBackgroundColor,
            border = BorderStroke(0.5.dp, uiStyle.cardBorderSubtleColor),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                TextureOverlayLayer(
                    texturePath = uiStyle.cardTexturePath,
                    textureVersion = uiStyle.cardTextureVersion,
                    textureAlpha = uiStyle.cardTextureAlpha,
                    scaleMode = uiStyle.cardTextureMode,
                    maxDimensionPx = TextureSlot.CARD.maxDimensionPx,
                    isLightForeground = uiStyle.isLightForeground,
                    modifier = Modifier.matchParentSize()
                )
                Column(modifier = Modifier.fillMaxSize()) {
                    // Persistent Linear Session Header (survives Limpiar LOG)
                    DashboardPersistentSessionHeaderBlock(header = effectiveHeader)

                    if (displayLogs.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            if (serverBannerHtml != null) {
                                DashboardServerMessageBannerCard(
                                    serverBannerHtml = serverBannerHtml,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Terminal,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Text(
                                        text = if (activeMode == ConsoleLogMode.SIMPLE) {
                                            "Sin eventos recientes.\nConecta el túnel para ver el progreso."
                                        } else {
                                            "Sin eventos técnicos en vivo.\nConecta el túnel para ver el flujo Dev."
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = uiStyle.terminalFontFamily,
                                            fontSize = 10.5.sp,
                                            lineHeight = 14.sp
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.testTag("dashboard_log_empty_state")
                                    )
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .testTag("dashboard_log_list"),
                            contentPadding = PaddingValues(vertical = 2.dp)
                        ) {
                            if (serverBannerHtml != null) {
                                item(key = "dashboard_server_banner") {
                                    DashboardServerMessageBannerCard(
                                        serverBannerHtml = serverBannerHtml,
                                        modifier = Modifier.padding(horizontal = 8.dp)
                                    )
                                }
                            }
                            items(
                                items = displayLogs,
                                key = { it.id }
                            ) { entry ->
                                DashboardLogEntryRow(
                                    entry = entry,
                                    mode = activeMode,
                                    formattedTime = timeFormat.format(Date(entry.timestampMillis))
                                )
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = uiStyle.cardBorderSubtleColor.copy(alpha = 0.55f)
                                )
                            }
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = !autoScrollEnabled && totalListItems > 0 && listState.canScrollForward,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                ) {
                    SmallFloatingActionButton(
                        onClick = {
                            autoScrollEnabled = true
                            coroutineScope.launch {
                                if (totalListItems > 0) {
                                    listState.animateScrollToItem(totalListItems - 1)
                                }
                            }
                        },
                        containerColor = uiStyle.cardElevatedColor,
                        contentColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("dashboard_log_scroll_bottom_fab")
                    ) {
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = "Ir al final del log"
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardServerMessageBannerCard(
    serverBannerHtml: String,
    modifier: Modifier = Modifier
) {
    EmeraldGlassCard(
        borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.50f),
        contentPadding = 6.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("dashboard_log_server_message")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(12.dp)
                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
            )
            Text(
                text = "MENSAJE DEL SERVIDOR",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                ),
                color = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(Modifier.height(2.dp))
        ServerMessageWebView(
            htmlContent = serverBannerHtml,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("dashboard_server_message_webview")
        )
    }
}

@Composable
private fun DashboardLogModeSelector(
    selectedMode: ConsoleLogMode,
    onSelectMode: (ConsoleLogMode) -> Unit
) {
    val uiStyle = LocalAioUiStyle.current
    val primaryColor = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = uiStyle.cardBackgroundColor,
        border = BorderStroke(1.dp, uiStyle.cardBorderSubtleColor),
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                Triple(ConsoleLogMode.SIMPLE, "Sencillo", "dashboard_log_mode_simple"),
                Triple(ConsoleLogMode.DEV, "Dev", "dashboard_log_mode_dev")
            ).forEach { (mode, label, tag) ->
                val selected = selectedMode == mode
                val bg = if (selected) {
                    primaryColor.copy(alpha = if (uiStyle.isLightForeground) 0.22f else 0.16f)
                } else {
                    Color.Transparent
                }
                val fg = if (selected) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant
                Surface(
                    onClick = { onSelectMode(mode) },
                    shape = RoundedCornerShape(8.dp),
                    color = bg,
                    border = if (selected) BorderStroke(1.dp, primaryColor.copy(alpha = 0.65f)) else null,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag(tag)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            ),
                            color = fg,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardPersistentSessionHeaderBlock(
    header: ConsoleSessionHeader
) {
    val uiStyle = LocalAioUiStyle.current
    val lines = remember(header) { header.toTerminalHeaderLines() }
    val timestampColor = MaterialTheme.colorScheme.onSurfaceVariant
    val baseColor = MaterialTheme.colorScheme.onSurface
    val greenColor = TerminalTextFormatter.greenHighlight(isDarkTerminal = uiStyle.isLightForeground)
    val amberColor = TerminalTextFormatter.amberHighlight(isDarkTerminal = uiStyle.isLightForeground)
    val dividerColor = uiStyle.cardBorderSubtleColor.copy(alpha = 0.50f)

    val annotated = remember(lines, timestampColor, baseColor, greenColor, amberColor) {
        TerminalTextFormatter.formatRawPrefixedLinesBlock(
            lines = lines,
            timestampColor = timestampColor,
            baseColor = baseColor,
            greenColor = greenColor,
            amberColor = amberColor
        )
    }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dashboard_log_session_header")
    ) {
        Text(
            text = annotated,
            style = TextStyle(
                fontFamily = uiStyle.terminalFontFamily,
                fontSize = 8.5.sp,
                lineHeight = 10.sp,
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            ),
            onTextLayout = { textLayout = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 2.dp)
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
private fun LogActionChipButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiStyle = LocalAioUiStyle.current
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        color = if (enabled) uiStyle.cardElevatedColor else uiStyle.cardBackgroundColor.copy(alpha = 0.55f),
        border = BorderStroke(
            width = 1.dp,
            color = if (enabled) uiStyle.cardBorderColor else uiStyle.cardBorderSubtleColor
        ),
        modifier = modifier.sizeIn(minHeight = 48.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center
        ) {
            TextureOverlayLayer(
                texturePath = uiStyle.actionButtonTexturePath,
                textureVersion = uiStyle.actionButtonTextureVersion,
                textureAlpha = uiStyle.actionButtonTextureAlpha,
                scaleMode = TextureScaleMode.CROP,
                maxDimensionPx = TextureSlot.ACTION_BUTTON.maxDimensionPx,
                isLightForeground = uiStyle.isLightForeground,
                modifier = Modifier.matchParentSize()
            )
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun DashboardLogEntryRow(
    entry: ProjectedLogEntry,
    mode: ConsoleLogMode,
    formattedTime: String
) {
    val uiStyle = LocalAioUiStyle.current
    val timestampColor = MaterialTheme.colorScheme.onSurfaceVariant
    val msgColor = remember(entry.tone, uiStyle.isLightForeground) {
        toneToDashboardColor(entry.tone, isLightForeground = uiStyle.isLightForeground)
    }
    val greenColor = TerminalTextFormatter.greenHighlight(isDarkTerminal = uiStyle.isLightForeground)
    val amberColor = TerminalTextFormatter.amberHighlight(isDarkTerminal = uiStyle.isLightForeground)
    val bodyText = remember(entry.id, mode, entry.message, entry.tag, entry.level) {
        if (mode == ConsoleLogMode.DEV) {
            "${entry.level}/${entry.tag}: ${entry.message}"
        } else {
            entry.message
        }
    }

    val lineText = remember(entry.id, bodyText, formattedTime, msgColor, timestampColor, greenColor, amberColor) {
        TerminalTextFormatter.formatTerminalLine(
            timestamp = formattedTime,
            body = bodyText,
            timestampColor = timestampColor,
            baseColor = msgColor,
            greenColor = greenColor,
            amberColor = amberColor
        )
    }

    val scaledSize = (11.5f * uiStyle.terminalFontScale.coerceIn(0.80f, 1.35f)).coerceIn(9f, 16f)
    val scaledLineHeight = scaledSize * 1.40f

    Text(
        text = lineText,
        fontFamily = uiStyle.terminalFontFamily,
        fontSize = scaledSize.sp,
        lineHeight = scaledLineHeight.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp)
    )
}

private fun toneToDashboardColor(tone: ProjectedLogTone, isLightForeground: Boolean): Color = when (tone) {
    ProjectedLogTone.ERROR -> if (isLightForeground) SpaceCoral else Color(0xFFBE123C)
    ProjectedLogTone.WARN -> TerminalTextFormatter.amberHighlight(isDarkTerminal = isLightForeground)
    ProjectedLogTone.SUCCESS -> TerminalTextFormatter.greenHighlight(isDarkTerminal = isLightForeground)
    ProjectedLogTone.DEBUG -> if (isLightForeground) Color(0xFF94A3B8) else Color(0xFF475569)
    ProjectedLogTone.INFO -> if (isLightForeground) SpaceCyan else Color(0xFF0284C7)
}
