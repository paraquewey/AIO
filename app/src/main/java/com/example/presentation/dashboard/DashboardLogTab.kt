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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.logger.ClientLogSanitizer
import com.example.domain.models.ConnectionState
import com.example.domain.models.LogEntry
import com.example.domain.models.LogLevel
import com.example.domain.models.ServerMessageMode
import com.example.domain.models.TextureScaleMode
import com.example.presentation.components.EmeraldGlassCard
import com.example.presentation.components.ServerMessageWebView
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
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val uiStyle = LocalAioUiStyle.current
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    var autoScrollEnabled by rememberSaveable { mutableStateOf(true) }

    val displayLogs = remember(logs, isAdminMode) {
        if (isAdminMode) logs else ClientLogSanitizer.sanitizeLogs(logs)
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

    val lastLogId = displayLogs.lastOrNull()?.id ?: 0L
    LaunchedEffect(lastLogId, displayLogs.size, autoScrollEnabled) {
        if (autoScrollEnabled && displayLogs.isNotEmpty()) {
            listState.animateScrollToItem(displayLogs.lastIndex)
        }
    }

    fun formatLogsForShare(): String = displayLogs.joinToString("\n") { entry ->
        "[${timeFormat.format(Date(entry.timestampMillis))}] ${entry.level}/${entry.tag}: ${entry.message}"
    }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. ServerMessage rendered EXCLUSIVELY at top of LOG tab (never in SSH tab)
        if (serverBannerHtml != null) {
            EmeraldGlassCard(
                borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.50f),
                contentPadding = 10.dp,
                modifier = Modifier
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
                            .height(14.dp)
                            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
                    )
                    Text(
                        text = "MENSAJE DEL SERVIDOR",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp
                        ),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(6.dp))
                ServerMessageWebView(
                    htmlContent = serverBannerHtml,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dashboard_server_message_webview")
                )
            }
        }

        // 2. Log Action Bar: Copiar / Limpiar / Exportar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LogActionChipButton(
                icon = Icons.Default.ContentCopy,
                label = "Copiar",
                enabled = displayLogs.isNotEmpty(),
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
                enabled = displayLogs.isNotEmpty(),
                onClick = onClearLogs,
                modifier = Modifier
                    .weight(1f)
                    .testTag("dashboard_log_clear_button")
            )
            LogActionChipButton(
                icon = Icons.Default.Share,
                label = "Exportar",
                enabled = displayLogs.isNotEmpty(),
                onClick = {
                    val formatted = formatLogsForShare()
                    runCatching {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "AIO Tunnel VPN Logs")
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

        // 3. Live Logs Stream Container
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = uiStyle.cardBackgroundColor,
            border = BorderStroke(1.dp, uiStyle.cardBorderColor),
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
                if (displayLogs.isEmpty()) {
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
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(30.dp)
                        )
                        Text(
                            text = "Sin eventos en vivo.\nConecta el túnel para ver el flujo en tiempo real.",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = uiStyle.terminalFontFamily
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.testTag("dashboard_log_empty_state")
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("dashboard_log_list"),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        items(
                            items = displayLogs,
                            key = { it.id }
                        ) { entry ->
                            DashboardLogEntryRow(
                                entry = entry,
                                formattedTime = timeFormat.format(Date(entry.timestampMillis))
                            )
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = uiStyle.cardBorderSubtleColor
                            )
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = !autoScrollEnabled && displayLogs.isNotEmpty() && listState.canScrollForward,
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
                                if (displayLogs.isNotEmpty()) {
                                    listState.animateScrollToItem(displayLogs.lastIndex)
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
    entry: LogEntry,
    formattedTime: String
) {
    val uiStyle = LocalAioUiStyle.current
    val timestampColor = MaterialTheme.colorScheme.onSurfaceVariant
    val msgColor = remember(entry.level, entry.message, uiStyle.isLightForeground) {
        classifyDashboardLogColor(entry, isLightForeground = uiStyle.isLightForeground)
    }

    val lineText = remember(entry.id, formattedTime, msgColor, timestampColor) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = timestampColor)) {
                append("[$formattedTime] ")
            }
            withStyle(SpanStyle(color = msgColor)) {
                append("[${entry.tag}] ${entry.message}")
            }
        }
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
            .padding(horizontal = 12.dp, vertical = 5.dp)
    )
}

private fun classifyDashboardLogColor(entry: LogEntry, isLightForeground: Boolean): Color {
    val msg = entry.message
    val isError = entry.level == LogLevel.ERROR ||
        msg.contains("error", ignoreCase = true) ||
        msg.contains("fallo", ignoreCase = true) ||
        msg.contains("falló", ignoreCase = true) ||
        msg.contains("fallida", ignoreCase = true) ||
        msg.contains("rechazado", ignoreCase = true) ||
        msg.contains("revocado", ignoreCase = true)

    if (isError) {
        return if (isLightForeground) SpaceCoral else Color(0xFFBE123C)
    }

    val isWarn = entry.level == LogLevel.WARN ||
        msg.contains("reintento", ignoreCase = true) ||
        msg.contains("reconex", ignoreCase = true) ||
        msg.contains("timeout", ignoreCase = true)

    if (isWarn) {
        return if (isLightForeground) SpaceAmber else Color(0xFFB45309)
    }

    val isSuccess = msg.contains("HTTP/1.1 101", ignoreCase = true) ||
        msg.contains("200 OK", ignoreCase = true) ||
        msg.contains("Sesión SSH establecida", ignoreCase = true) ||
        msg.contains("Sesión SSH activa", ignoreCase = true) ||
        msg.contains("Handshake completado", ignoreCase = true) ||
        msg.contains("Túnel activo", ignoreCase = true) ||
        msg.contains("Túnel protegido", ignoreCase = true) ||
        msg.contains("Auto-Replace", ignoreCase = true) ||
        msg.contains("Payload SSH/WS aceptado", ignoreCase = true) ||
        msg.contains("WakeLock acquire", ignoreCase = true) ||
        msg.contains("Protección WakeLock activa", ignoreCase = true) ||
        msg.contains("UDPGW conectado", ignoreCase = true)

    if (isSuccess) {
        return if (isLightForeground) SpaceEmerald else SpaceEmeraldDim
    }

    if (entry.level == LogLevel.DEBUG) {
        return if (isLightForeground) Color(0xFF94A3B8) else Color(0xFF475569)
    }

    return if (isLightForeground) SpaceCyan else Color(0xFF0284C7)
}
