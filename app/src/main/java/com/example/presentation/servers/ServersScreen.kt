package com.example.presentation.servers

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.NetworkPing
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.core.config.AppBuildMode
import com.example.data.security.CatalogAppUpdate
import com.example.data.security.CloudAdminConfig
import com.example.domain.models.TunnelProfile
import com.example.presentation.components.AioActionButton
import com.example.presentation.components.GlassCard
import com.example.presentation.components.LatencyPill
import com.example.presentation.components.ProtocolBadge
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.TextureOverlayLayer
import com.example.ui.theme.TextureSlot
import java.nio.charset.StandardCharsets

private enum class ServerFilter(val label: String) {
    ALL("Todos"),
    FAVORITES("Favoritos"),
    BUILTIN("Integrados"),
    NATIVE("Núcleo nativo")
}

@Composable
fun ServersScreen(
    profiles: List<TunnelProfile>,
    selectedProfileId: String?,
    isMeasuringLatency: Boolean,
    onSelectProfile: (String) -> Unit,
    onToggleFavorite: (TunnelProfile) -> Unit,
    onMeasureAllLatency: () -> Unit,
    onAutoSelectFastest: () -> Unit,
    onAddProfile: () -> Unit,
    isAdminMode: Boolean = AppBuildMode.isAdminMode,
    cloudAdminConfig: CloudAdminConfig = CloudAdminConfig(),
    catalogVersion: Int = 0,
    catalogAnnouncement: String = "",
    isSyncingCatalog: Boolean = false,
    isPublishingCatalog: Boolean = false,
    onSaveCloudConfig: (CloudAdminConfig) -> Unit = {},
    onPublishCatalog: (String, CatalogAppUpdate) -> Unit = { _, _ -> },
    onBuildOfflineCatalogJson: (String, CatalogAppUpdate, (Int, String) -> Unit) -> Unit = { _, _, _ -> },
    onSyncCatalog: () -> Unit = {},
    onNotify: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ServerFilter.ALL) }
    var showCloudConfigDialog by remember { mutableStateOf(false) }
    var showPublishDialog by remember { mutableStateOf(false) }
    var pendingOfflineJson by remember { mutableStateOf<String?>(null) }

    val saveLocalJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val jsonContent = pendingOfflineJson
        pendingOfflineJson = null
        if (uri != null && jsonContent != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(jsonContent.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                } ?: error("No se pudo abrir el archivo de destino.")
            }.onSuccess {
                onNotify("Catálogo cifrado exportado en JSON local.")
            }.onFailure { err ->
                onNotify(err.message ?: "Error al guardar el JSON local.")
            }
        }
    }

    val filtered = remember(profiles, query, filter) {
        profiles.filter { p ->
            val matchesQuery = query.isBlank() ||
                p.name.contains(query, ignoreCase = true) ||
                p.host.contains(query, ignoreCase = true) ||
                p.category.contains(query, ignoreCase = true) ||
                p.protocol.badgeCode.contains(query, ignoreCase = true)
            val matchesFilter = when (filter) {
                ServerFilter.ALL -> true
                ServerFilter.FAVORITES -> p.isFavorite
                ServerFilter.BUILTIN -> p.protocol.isBuiltInEngine
                ServerFilter.NATIVE -> !p.protocol.isBuiltInEngine
            }
            matchesQuery && matchesFilter
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Servidores",
                        style = MaterialTheme.typography.headlineMedium
                    )
                    if (catalogVersion > 0) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = SpaceEmerald.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, SpaceEmerald.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = "v$catalogVersion",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = SpaceEmerald,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                if (isAdminMode) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { showCloudConfigDialog = true },
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("servers_cloud_settings_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = "Configurar nube GitHub"
                            )
                        }
                        IconButton(
                            onClick = onAddProfile,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("servers_add_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Añadir servidor"
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                item(key = "cloud_actions") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isAdminMode) {
                            AioActionButton(
                                onClick = { showPublishDialog = true },
                                enabled = !isPublishingCatalog,
                                containerColor = SpaceEmerald,
                                contentColor = Color(0xFF06130F),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("servers_publish_catalog_button")
                            ) {
                                if (isPublishingCatalog) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = Color(0xFF06130F)
                                    )
                                } else {
                                    Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = if (isPublishingCatalog) "Publicando catálogo..." else "Publicar Catálogo en Nube",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onSyncCatalog,
                                    enabled = !isSyncingCatalog,
                                    modifier = Modifier
                                        .weight(1f)
                                        .sizeIn(minHeight = 48.dp)
                                        .testTag("servers_sync_catalog_button")
                                ) {
                                    if (isSyncingCatalog) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Default.CloudSync, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    Text("Sincronizar", maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = {
                                        val fallbackUpdate = CatalogAppUpdate(
                                            latestVersionCode = maxOf(cloudAdminConfig.lastLatestVersionCode, BuildConfig.VERSION_CODE),
                                            latestVersionName = cloudAdminConfig.lastLatestVersionName.ifBlank { BuildConfig.VERSION_NAME },
                                            apkUrl = cloudAdminConfig.lastApkUrl,
                                            mandatory = cloudAdminConfig.lastUpdateMandatory
                                        )
                                        onBuildOfflineCatalogJson(cloudAdminConfig.lastAnnouncement, fallbackUpdate) { ver, jsonText ->
                                            pendingOfflineJson = jsonText
                                            saveLocalJsonLauncher.launch("servers_catalog_v${ver}.json")
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .sizeIn(minHeight = 48.dp)
                                        .testTag("servers_export_local_json_button")
                                ) {
                                    Icon(Icons.Default.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Exportar JSON local", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        } else {
                            AioActionButton(
                                onClick = onSyncCatalog,
                                enabled = !isSyncingCatalog,
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("servers_sync_catalog_button")
                            ) {
                                if (isSyncingCatalog) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                } else {
                                    Icon(Icons.Default.CloudSync, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(if (isSyncingCatalog) "Sincronizando catálogo..." else "Sincronizar catálogo")
                            }
                        }
                    }
                }

                if (catalogAnnouncement.isNotBlank()) {
                    item(key = "catalog_announcement") {
                        GlassCard(
                            borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                            contentPadding = 12.dp,
                            modifier = Modifier.testTag("servers_announcement_banner")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Campaign,
                                    contentDescription = "Anuncio del catálogo",
                                    tint = SpaceEmerald,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = catalogAnnouncement,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                item(key = "search_and_filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("Buscar por nombre, host o protocolo...") },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("servers_search_input")
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ServerFilter.entries.forEach { item ->
                                FilterChip(
                                    selected = filter == item,
                                    onClick = { filter = item },
                                    label = { Text(item.label, maxLines = 1) }
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = onMeasureAllLatency,
                                enabled = !isMeasuringLatency && profiles.isNotEmpty(),
                                modifier = Modifier
                                    .weight(1f)
                                    .sizeIn(minHeight = 48.dp)
                                    .testTag("servers_measure_latency_button")
                            ) {
                                if (isMeasuringLatency) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.NetworkPing, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("Medir latencia")
                            }
                            AioActionButton(
                                onClick = onAutoSelectFastest,
                                enabled = !isMeasuringLatency && profiles.isNotEmpty(),
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("servers_auto_select_button")
                            ) {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Más rápido")
                            }
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item(key = "empty_state") {
                        GlassCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = if (profiles.isEmpty()) {
                                        "Aún no tienes servidores guardados"
                                    } else {
                                        "Sin coincidencias para tu filtro"
                                    },
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = if (isAdminMode) {
                                        "Añade tus servidores autorizados o sincroniza el catálogo cifrado remoto."
                                    } else {
                                        "Pulsa Sincronizar para descargar el catálogo cifrado más reciente."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(12.dp))
                                if (isAdminMode) {
                                    AioActionButton(
                                        onClick = onAddProfile,
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary
                                    ) {
                                        Icon(Icons.Default.Add, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Añadir servidor")
                                    }
                                } else {
                                    AioActionButton(
                                        onClick = onSyncCatalog,
                                        enabled = !isSyncingCatalog,
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary
                                    ) {
                                        Icon(Icons.Default.CloudSync, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Sincronizar catálogo")
                                    }
                                }
                            }
                        }
                    }
                } else {
                    items(filtered, key = { it.id }) { profile ->
                        val isSelected = profile.id == selectedProfileId
                        ServerItemCard(
                            profile = profile,
                            isSelected = isSelected,
                            onSelect = { onSelectProfile(profile.id) },
                            onToggleFavorite = { onToggleFavorite(profile) }
                        )
                    }
                }
            }
        }
    }

    if (showCloudConfigDialog && isAdminMode) {
        CloudAdminSettingsDialog(
            initialConfig = cloudAdminConfig,
            onSave = onSaveCloudConfig,
            onDismiss = { showCloudConfigDialog = false }
        )
    }

    if (showPublishDialog && isAdminMode) {
        PublishCatalogDialog(
            serverCount = profiles.size,
            config = cloudAdminConfig,
            onOpenCloudConfig = {
                showPublishDialog = false
                showCloudConfigDialog = true
            },
            onConfirmPublish = onPublishCatalog,
            onDismiss = { showPublishDialog = false }
        )
    }
}

@Composable
private fun ServerItemCard(
    profile: TunnelProfile,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    val uiStyle = LocalAioUiStyle.current
    val borderColor = if (isSelected) SpaceEmerald else uiStyle.cardBorderColor
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .testTag("server_card_${profile.id}"),
        shape = RoundedCornerShape(20.dp),
        color = if (isSelected) {
            if (uiStyle.isLightForeground) SpaceEmerald.copy(alpha = 0.14f) else uiStyle.cardBackgroundColor
        } else {
            uiStyle.cardBackgroundColor
        },
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor)
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            TextureOverlayLayer(
                texturePath = uiStyle.cardTexturePath,
                textureVersion = uiStyle.cardTextureVersion,
                textureAlpha = uiStyle.cardTextureAlpha,
                scaleMode = uiStyle.cardTextureMode,
                maxDimensionPx = TextureSlot.CARD.maxDimensionPx,
                isLightForeground = uiStyle.isLightForeground,
                modifier = Modifier.matchParentSize()
            )
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(Color(profile.colorTagHex))
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Servidor activo",
                            tint = SpaceEmerald,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "${profile.host}:${profile.port} · ${profile.category}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ProtocolBadge(profile.protocol)
                    LatencyPill(profile.lastLatencyMs)
                }
            }
            IconButton(
                onClick = onToggleFavorite,
                modifier = Modifier.testTag("server_favorite_${profile.id}")
            ) {
                Icon(
                    imageVector = if (profile.isFavorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                    contentDescription = if (profile.isFavorite) "Quitar de favoritos" else "Marcar como favorito",
                    tint = if (profile.isFavorite) SpaceAmber else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            }
        }
    }
}
