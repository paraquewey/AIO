package com.example.presentation.servers

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BuildConfig
import com.example.core.config.AppBuildMode
import com.example.data.security.CatalogAppUpdate
import com.example.data.security.CloudAdminConfig
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.presentation.components.AioActionButton
import com.example.presentation.components.GlassCard
import com.example.presentation.components.ProtocolBadge
import com.example.presentation.components.ServerAuditFormatters
import com.example.presentation.components.SignalQualityBars
import com.example.presentation.components.inferCountryFlagForProfile
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceCoral
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.TextureOverlayLayer
import com.example.ui.theme.TextureSlot
import java.nio.charset.StandardCharsets

private enum class ServerHealthFilter(val label: String, val tag: String) {
    ALL("Todos", "servers_filter_all"),
    WORKING("Sirve", "servers_filter_working"),
    FAILED("No sirve", "servers_filter_failed"),
    FAVORITES("Favoritos", "servers_filter_favorites")
}

private enum class ServerSortOrder(val label: String, val shortLabel: String) {
    NEWEST_FIRST("Más recientes (# Mayor -> Menor)", "Más recientes"),
    OLDEST_FIRST("Más antiguos (# Menor -> Mayor)", "Más antiguos"),
    FASTEST("Más rápidos (Menor latencia ms)", "Más rápidos")
}

@Composable
fun ServersScreen(
    profiles: List<TunnelProfile>,
    selectedProfileId: String?,
    isMeasuringLatency: Boolean,
    onSelectProfile: (String) -> Unit,
    onToggleFavorite: (TunnelProfile) -> Unit,
    onProbeAllVisible: (List<String>) -> Unit,
    onSelectBestServer: () -> Unit,
    onAddProfile: () -> Unit,
    isAdminMode: Boolean = AppBuildMode.isAdminMode,
    cloudAdminConfig: CloudAdminConfig = CloudAdminConfig(),
    catalogVersion: Int = 0,
    catalogAnnouncement: String = "",
    isSyncingCatalog: Boolean = false,
    isPublishingCatalog: Boolean = false,
    catalogSyncError: String? = null,
    onDismissCatalogSyncError: () -> Unit = {},
    onSaveCloudConfig: (CloudAdminConfig) -> Unit = {},
    onPublishCatalog: (String, CatalogAppUpdate, Boolean) -> Unit = { _, _, _ -> },
    onBuildOfflineCatalogJson: (String, CatalogAppUpdate, Boolean, (Int, String) -> Unit) -> Unit = { _, _, _, _ -> },
    onSyncCatalog: () -> Unit = {},
    onNotify: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var healthFilter by remember { mutableStateOf(ServerHealthFilter.ALL) }
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    var sortOrder by remember { mutableStateOf(ServerSortOrder.NEWEST_FIRST) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showCloudConfigDialog by remember { mutableStateOf(false) }
    var showPublishDialog by remember { mutableStateOf(false) }
    var pendingOfflineJson by remember { mutableStateOf<String?>(null) }

    val nowMillis = remember(profiles) { System.currentTimeMillis() }

    val categoryCounts = remember(profiles) {
        val counts = linkedMapOf<String, Int>()
        profiles.forEach { p ->
            val cat = p.category.trim().ifBlank { "General" }
            counts[cat] = (counts[cat] ?: 0) + 1
        }
        counts.entries.sortedWith(
            compareBy<Map.Entry<String, Int>> { if (it.key.equals("General", ignoreCase = true)) 0 else 1 }
                .thenBy { it.key.lowercase() }
        )
    }

    val activeCategory = selectedCategory?.takeIf { cat -> categoryCounts.any { it.key == cat } }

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

    val filtered = remember(profiles, query, healthFilter, activeCategory, sortOrder, isAdminMode, nowMillis) {
        val base = profiles.filter { p ->
            val normalizedCat = p.category.trim().ifBlank { "General" }
            val matchesQuery = query.isBlank() ||
                p.name.contains(query, ignoreCase = true) ||
                normalizedCat.contains(query, ignoreCase = true) ||
                p.effectiveProtocolLabel().contains(query, ignoreCase = true) ||
                p.protocol.badgeCode.contains(query, ignoreCase = true) ||
                p.formattedServerNumber().contains(query, ignoreCase = true) ||
                (isAdminMode && p.host.contains(query, ignoreCase = true))

            val effStatus = p.effectiveHealthStatus(nowMillis)
            val matchesHealth = when (healthFilter) {
                ServerHealthFilter.ALL -> true
                ServerHealthFilter.WORKING -> effStatus == ServerHealthStatus.WORKING
                ServerHealthFilter.FAILED -> effStatus == ServerHealthStatus.FAILED
                ServerHealthFilter.FAVORITES -> p.isFavorite
            }
            val matchesCategory = activeCategory == null || normalizedCat == activeCategory
            matchesQuery && matchesHealth && matchesCategory
        }

        when (sortOrder) {
            ServerSortOrder.NEWEST_FIRST -> base.sortedWith(
                compareByDescending<TunnelProfile> { it.serverNumber }
                    .thenByDescending { it.createdAtMillis }
            )
            ServerSortOrder.OLDEST_FIRST -> base.sortedWith(
                compareBy<TunnelProfile> { if (it.serverNumber > 0) it.serverNumber else Int.MAX_VALUE }
                    .thenBy { it.createdAtMillis }
            )
            ServerSortOrder.FASTEST -> base.sortedWith(
                compareBy<TunnelProfile> { p ->
                    val status = p.effectiveHealthStatus(nowMillis)
                    when {
                        status == ServerHealthStatus.WORKING && p.lastLatencyMs != null -> 0
                        status == ServerHealthStatus.WORKING -> 1
                        status == ServerHealthStatus.UNTESTED && p.lastLatencyMs != null -> 2
                        status == ServerHealthStatus.UNTESTED -> 3
                        else -> 4
                    }
                }.thenBy { it.lastLatencyMs ?: Long.MAX_VALUE }
                    .thenByDescending { it.serverNumber }
            )
        }
    }

    val workingCount = remember(profiles, nowMillis) {
        profiles.count { it.effectiveHealthStatus(nowMillis) == ServerHealthStatus.WORKING }
    }
    val failedCount = remember(profiles, nowMillis) {
        profiles.count { it.effectiveHealthStatus(nowMillis) == ServerHealthStatus.FAILED }
    }
    val favoritesCount = remember(profiles) {
        profiles.count { it.isFavorite }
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
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("servers_lazy_column"),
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
                                        onBuildOfflineCatalogJson(
                                            cloudAdminConfig.lastAnnouncement,
                                            fallbackUpdate,
                                            false
                                        ) { ver, jsonText ->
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

                if (catalogSyncError != null) {
                    item(key = "catalog_sync_error") {
                        GlassCard(
                            borderColor = SpaceCoral.copy(alpha = 0.72f),
                            contentPadding = 12.dp,
                            modifier = Modifier.testTag("servers_sync_error_banner")
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = "Error de sincronización",
                                        tint = SpaceCoral,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Text(
                                        text = catalogSyncError,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(
                                        onClick = onDismissCatalogSyncError,
                                        modifier = Modifier.sizeIn(minHeight = 48.dp)
                                    ) {
                                        Text("Cerrar")
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    TextButton(
                                        onClick = onSyncCatalog,
                                        enabled = !isSyncingCatalog,
                                        modifier = Modifier
                                            .sizeIn(minHeight = 48.dp)
                                            .testTag("servers_sync_retry_button")
                                    ) {
                                        Text("Reintentar", color = SpaceCoral, fontWeight = FontWeight.Bold)
                                    }
                                }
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
                            placeholder = {
                                Text(
                                    if (isAdminMode) {
                                        "Buscar por #, nombre, categoría, host o protocolo..."
                                    } else {
                                        "Buscar por #, nombre, categoría o protocolo..."
                                    }
                                )
                            },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("servers_search_input")
                        )

                        // Row 1: Health Status Filters
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(ServerHealthFilter.entries, key = { it.name }) { item ->
                                val selected = healthFilter == item
                                val badgeCount = when (item) {
                                    ServerHealthFilter.ALL -> profiles.size
                                    ServerHealthFilter.WORKING -> workingCount
                                    ServerHealthFilter.FAILED -> failedCount
                                    ServerHealthFilter.FAVORITES -> favoritesCount
                                }
                                val accentColor = when (item) {
                                    ServerHealthFilter.WORKING -> SpaceEmerald
                                    ServerHealthFilter.FAILED -> SpaceCoral
                                    ServerHealthFilter.FAVORITES -> SpaceAmber
                                    ServerHealthFilter.ALL -> MaterialTheme.colorScheme.primary
                                }
                                FilterChip(
                                    selected = selected,
                                    onClick = { healthFilter = item },
                                    leadingIcon = if (item == ServerHealthFilter.WORKING || item == ServerHealthFilter.FAILED) {
                                        {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(accentColor)
                                            )
                                        }
                                    } else null,
                                    label = {
                                        Text("${item.label} ($badgeCount)", maxLines = 1)
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = accentColor.copy(alpha = 0.20f),
                                        selectedLabelColor = accentColor
                                    ),
                                    modifier = Modifier.testTag(item.tag)
                                )
                            }
                        }

                        // Row 2: Dynamic Categories
                        if (categoryCounts.isNotEmpty()) {
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                item(key = "cat_all") {
                                    FilterChip(
                                        selected = activeCategory == null,
                                        onClick = { selectedCategory = null },
                                        label = { Text("Todas (${profiles.size})", maxLines = 1) },
                                        modifier = Modifier.testTag("servers_category_chip_all")
                                    )
                                }
                                items(categoryCounts, key = { "cat_${it.key}" }) { (cat, count) ->
                                    FilterChip(
                                        selected = activeCategory == cat,
                                        onClick = {
                                            selectedCategory = if (activeCategory == cat) null else cat
                                        },
                                        label = { Text("$cat ($count)", maxLines = 1) },
                                        modifier = Modifier.testTag("servers_category_chip_$cat")
                                    )
                                }
                            }
                        }

                        // Sort selector row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${filtered.size} visible(s)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Box {
                                Surface(
                                    onClick = { showSortMenu = true },
                                    shape = RoundedCornerShape(12.dp),
                                    color = LocalAioUiStyle.current.cardBackgroundColor,
                                    border = BorderStroke(1.dp, LocalAioUiStyle.current.cardBorderColor),
                                    modifier = Modifier
                                        .sizeIn(minHeight = 40.dp)
                                        .testTag("servers_sort_button")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.Sort,
                                            contentDescription = "Ordenar servidores",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = sortOrder.shortLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Icon(
                                            imageVector = Icons.Default.ArrowDropDown,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                                DropdownMenu(
                                    expanded = showSortMenu,
                                    onDismissRequest = { showSortMenu = false }
                                ) {
                                    ServerSortOrder.entries.forEach { option ->
                                        DropdownMenuItem(
                                            text = { Text(option.label) },
                                            trailingIcon = if (sortOrder == option) {
                                                { Icon(Icons.Default.Check, contentDescription = null, tint = SpaceEmerald) }
                                            } else null,
                                            onClick = {
                                                sortOrder = option
                                                showSortMenu = false
                                            },
                                            modifier = Modifier.testTag("servers_sort_option_${option.name}")
                                        )
                                    }
                                }
                            }
                        }

                        // Batch health probe & Best server selector
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onProbeAllVisible(filtered.map { it.id }) },
                                enabled = !isMeasuringLatency && filtered.isNotEmpty(),
                                modifier = Modifier
                                    .weight(1f)
                                    .sizeIn(minHeight = 48.dp)
                                    .testTag("servers_test_all_button")
                            ) {
                                if (isMeasuringLatency) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("Probar Todos", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            AioActionButton(
                                onClick = onSelectBestServer,
                                enabled = !isMeasuringLatency && profiles.isNotEmpty(),
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("servers_best_server_button")
                            ) {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Mejor Servidor", maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                            isAdminMode = isAdminMode,
                            nowMillis = nowMillis,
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
            profiles = profiles,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerItemCard(
    profile: TunnelProfile,
    isSelected: Boolean,
    isAdminMode: Boolean,
    nowMillis: Long,
    onSelect: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    val uiStyle = LocalAioUiStyle.current
    val effHealth = profile.effectiveHealthStatus(nowMillis)
    val effReason = profile.effectiveHealthReason(nowMillis)
    val flagEmoji = remember(profile.name, profile.host, profile.tags) {
        inferCountryFlagForProfile(profile) ?: "🌐"
    }
    val categoryLabel = profile.category.trim().ifBlank { "General" }
    val expInfo = remember(profile.expiresAtMillis, nowMillis) {
        ServerAuditFormatters.formatExpiration(profile.expiresAtMillis, nowMillis)
    }
    val relativeTimestamp = remember(profile.updatedAtMillis, profile.editCount, nowMillis) {
        ServerAuditFormatters.formatRelativeEditTime(profile.updatedAtMillis, profile.editCount, nowMillis)
    }

    val borderColor = when {
        isSelected -> SpaceEmerald
        effHealth == ServerHealthStatus.FAILED -> SpaceCoral.copy(alpha = 0.45f)
        else -> uiStyle.cardBorderColor
    }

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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Header Row: #01 Badge + Flag + Name + Selected Check + Favorite
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(profile.colorTagHex).copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, Color(profile.colorTagHex).copy(alpha = 0.50f)),
                        modifier = Modifier.testTag("server_number_${profile.id}")
                    ) {
                        Text(
                            text = profile.formattedServerNumber(),
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(text = flagEmoji, fontSize = 18.sp)
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = profile.name,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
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
                        if (isAdminMode) {
                            Text(
                                text = "${profile.host}:${profile.port}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = uiStyle.terminalFontFamily),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("server_host_${profile.id}")
                            )
                        }
                    }
                    IconButton(
                        onClick = onToggleFavorite,
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .testTag("server_favorite_${profile.id}")
                    ) {
                        Icon(
                            imageVector = if (profile.isFavorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                            contentDescription = if (profile.isFavorite) "Quitar de favoritos" else "Marcar como favorito",
                            tint = if (profile.isFavorite) SpaceAmber else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Middle Badges Row: Protocol + Category + Health Indicator + Signal Bars
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ProtocolBadge(
                        protocol = profile.protocol,
                        customLabel = profile.effectiveProtocolLabel()
                    )

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, uiStyle.cardBorderColor)
                    ) {
                        Text(
                            text = categoryLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }

                    val (healthColor, healthText) = when (effHealth) {
                        ServerHealthStatus.WORKING -> {
                            val msText = profile.lastLatencyMs?.let { "$it ms" } ?: "OK"
                            SpaceEmerald to "Sirve • $msText"
                        }
                        ServerHealthStatus.FAILED -> {
                            val reasonSuffix = effReason?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
                            SpaceCoral to "No sirve$reasonSuffix"
                        }
                        ServerHealthStatus.UNTESTED -> {
                            MaterialTheme.colorScheme.onSurfaceVariant to "Sin probar"
                        }
                    }

                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(healthColor.copy(alpha = 0.14f))
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                            .testTag("server_health_${profile.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(healthColor)
                        )
                        Text(
                            text = healthText,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFamily = uiStyle.terminalFontFamily,
                                fontWeight = FontWeight.Medium
                            ),
                            color = healthColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (effHealth == ServerHealthStatus.WORKING) {
                            SignalQualityBars(
                                latencyMs = profile.lastLatencyMs,
                                status = effHealth
                            )
                        }
                    }
                }

                // Footer Row: Relative Timestamp + Optional Expiration Badge
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = relativeTimestamp,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (expInfo != null) {
                        val expColor = when {
                            expInfo.isExpired -> SpaceCoral
                            expInfo.isUrgent -> SpaceAmber
                            else -> SpaceEmerald
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = expColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, expColor.copy(alpha = 0.4f))
                        ) {
                            Text(
                                text = expInfo.label,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = expColor,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
