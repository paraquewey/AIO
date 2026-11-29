package com.example.presentation.servers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.data.security.CatalogAppUpdate
import com.example.data.security.CloudAdminConfig
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceCoral
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.SpaceViolet

@Composable
fun CloudAdminSettingsDialog(
    initialConfig: CloudAdminConfig,
    onSave: (CloudAdminConfig) -> Unit,
    onDismiss: () -> Unit
) {
    var pat by remember(initialConfig) { mutableStateOf(initialConfig.githubPat) }
    var showPat by remember { mutableStateOf(false) }
    var repository by remember(initialConfig) { mutableStateOf(initialConfig.repository) }
    var branch by remember(initialConfig) { mutableStateOf(initialConfig.branch) }
    var catalogPath by remember(initialConfig) { mutableStateOf(initialConfig.catalogPath) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "Configuración de nube GitHub",
                tint = SpaceViolet
            )
        },
        title = {
            Text(
                text = "Configurar Nube GitHub (Admin)",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = SpaceEmerald.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, SpaceEmerald.copy(alpha = 0.45f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = SpaceEmerald,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "El PAT se cifra en Android Keystore (AES-256-GCM). Nunca se incluye en el catálogo público.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                OutlinedTextField(
                    value = pat,
                    onValueChange = { pat = it },
                    label = { Text("GitHub Personal Access Token (PAT)") },
                    placeholder = { Text("ghp_...") },
                    singleLine = true,
                    visualTransformation = if (showPat) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPat = !showPat }) {
                            Icon(
                                imageVector = if (showPat) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (showPat) "Ocultar token" else "Mostrar token"
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cloud_config_pat_input")
                )

                OutlinedTextField(
                    value = repository,
                    onValueChange = { repository = it },
                    label = { Text("Repositorio GitHub (owner/repo)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cloud_config_repo_input")
                )

                OutlinedTextField(
                    value = branch,
                    onValueChange = { branch = it },
                    label = { Text("Rama") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cloud_config_branch_input")
                )

                OutlinedTextField(
                    value = catalogPath,
                    onValueChange = { catalogPath = it },
                    label = { Text("Ruta del catálogo cifrado") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cloud_config_path_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        initialConfig.copy(
                            githubPat = pat.trim(),
                            repository = repository.trim(),
                            branch = branch.trim(),
                            catalogPath = catalogPath.trim()
                        )
                    )
                    onDismiss()
                },
                modifier = Modifier.testTag("cloud_config_save_button")
            ) {
                Text("Guardar")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("cloud_config_cancel_button")
            ) {
                Text("Cancelar")
            }
        }
    )
}

@Composable
fun PublishCatalogDialog(
    profiles: List<TunnelProfile>,
    config: CloudAdminConfig,
    onOpenCloudConfig: () -> Unit,
    onConfirmPublish: (announcement: String, appUpdate: CatalogAppUpdate, onlyWorkingServers: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val nowMillis = remember(profiles) { System.currentTimeMillis() }
    val workingCount = remember(profiles, nowMillis) {
        profiles.count { it.effectiveHealthStatus(nowMillis) == ServerHealthStatus.WORKING }
    }
    val failedCount = remember(profiles, nowMillis) {
        profiles.count { it.effectiveHealthStatus(nowMillis) == ServerHealthStatus.FAILED }
    }
    val untestedCount = remember(profiles, workingCount, failedCount) {
        (profiles.size - workingCount - failedCount).coerceAtLeast(0)
    }

    var onlyWorkingServers by remember(profiles) { mutableStateOf(failedCount > 0) }
    var announcement by remember(config) { mutableStateOf(config.lastAnnouncement) }
    var versionCodeText by remember(config) {
        mutableStateOf(
            maxOf(config.lastLatestVersionCode, BuildConfig.VERSION_CODE).toString()
        )
    }
    var versionName by remember(config) {
        mutableStateOf(config.lastLatestVersionName.ifBlank { BuildConfig.VERSION_NAME })
    }
    var apkUrl by remember(config) { mutableStateOf(config.lastApkUrl) }
    var mandatory by remember(config) { mutableStateOf(config.lastUpdateMandatory) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val nextVersionPreview = maxOf(1, config.lastPublishedVersion + 1)
    val patMissing = config.githubPat.isBlank()
    val effectivePublishCount = if (onlyWorkingServers) workingCount else profiles.size

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.CloudUpload,
                contentDescription = "Publicar catálogo en GitHub",
                tint = SpaceEmerald
            )
        },
        title = {
            Text(
                text = "Publicar Catálogo v$nextVersionPreview",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Se empaquetarán $effectivePublishCount de ${profiles.size} servidor(es) con AES-256-CBC y codificación Unicode ofuscada antes de subir a ${config.repository} (${config.branch}).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (profiles.isNotEmpty()) {
                    val hasFailed = failedCount > 0
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (hasFailed) SpaceCoral.copy(alpha = 0.12f) else SpaceEmerald.copy(alpha = 0.10f),
                        border = BorderStroke(
                            1.dp,
                            if (hasFailed) SpaceCoral.copy(alpha = 0.45f) else SpaceEmerald.copy(alpha = 0.35f)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Estado: $workingCount Sirven · $failedCount No sirven · $untestedCount Sin probar",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (hasFailed) SpaceAmber else SpaceEmerald
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Incluir solo servidores que sirven (Recomendado)",
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                    Text(
                                        text = if (hasFailed) {
                                            "Evita subir nodos caídos o vencidos al catálogo."
                                        } else {
                                            "Filtra únicamente nodos verificados en verde."
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = onlyWorkingServers,
                                    onCheckedChange = {
                                        onlyWorkingServers = it
                                        validationError = null
                                    },
                                    modifier = Modifier.testTag("publish_only_working_switch")
                                )
                            }
                        }
                    }
                }

                if (patMissing) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = SpaceAmber.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, SpaceAmber.copy(alpha = 0.55f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Falta configurar tu GitHub PAT.",
                                style = MaterialTheme.typography.labelMedium,
                                color = SpaceAmber,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onOpenCloudConfig) {
                                Text("Configurar")
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = announcement,
                    onValueChange = { announcement = it },
                    label = { Text("Anuncio global (opcional)") },
                    placeholder = { Text("Ej: Nuevos nodos MX y US activos") },
                    maxLines = 3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("publish_announcement_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = versionCodeText,
                        onValueChange = { versionCodeText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("VersionCode") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("publish_version_code_input")
                    )
                    OutlinedTextField(
                        value = versionName,
                        onValueChange = { versionName = it },
                        label = { Text("VersionName") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("publish_version_name_input")
                    )
                }

                OutlinedTextField(
                    value = apkUrl,
                    onValueChange = { apkUrl = it },
                    label = { Text("URL descarga APK HTTPS (opcional)") },
                    placeholder = { Text("https://github.com/paraquewey/AIO/releases/...") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("publish_apk_url_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Actualización obligatoria",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "Impide posponer el diálogo cuando haya APK nuevo.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = mandatory,
                        onCheckedChange = { mandatory = it },
                        modifier = Modifier.testTag("publish_mandatory_switch")
                    )
                }

                if (validationError != null) {
                    Text(
                        text = validationError!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val code = versionCodeText.toIntOrNull()
                    if (code == null || code < 1) {
                        validationError = "Ingresa un VersionCode válido (>= 1)."
                        return@Button
                    }
                    val trimmedUrl = apkUrl.trim()
                    if (trimmedUrl.isNotEmpty() && !trimmedUrl.startsWith("https://", ignoreCase = true)) {
                        validationError = "La URL del APK debe comenzar por https://"
                        return@Button
                    }
                    if (onlyWorkingServers && profiles.isNotEmpty() && workingCount == 0) {
                        validationError = "No hay servidores en estado 'Sirve'. Ejecuta 'Probar Todos' o desactiva el filtro."
                        return@Button
                    }
                    onConfirmPublish(
                        announcement.trim(),
                        CatalogAppUpdate(
                            latestVersionCode = code,
                            latestVersionName = versionName.trim().ifBlank { BuildConfig.VERSION_NAME },
                            apkUrl = trimmedUrl,
                            mandatory = mandatory
                        ),
                        onlyWorkingServers
                    )
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = SpaceEmerald),
                modifier = Modifier.testTag("publish_confirm_button")
            ) {
                Text("Publicar ahora")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("publish_cancel_button")
            ) {
                Text("Cancelar")
            }
        }
    )
}

@Composable
fun AppUpdateDialog(
    update: CatalogAppUpdate,
    downloadProgress: Int?,
    onDownloadAndInstall: () -> Unit,
    onDismissLater: () -> Unit
) {
    val isDownloading = downloadProgress != null
    AlertDialog(
        onDismissRequest = {
            if (!update.mandatory && !isDownloading) {
                onDismissLater()
            }
        },
        icon = {
            Icon(
                imageVector = Icons.Default.SystemUpdate,
                contentDescription = "Actualización disponible",
                tint = SpaceEmerald,
                modifier = Modifier.size(30.dp)
            )
        },
        title = {
            Text(
                text = "Actualización disponible · v${update.latestVersionName}",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Hay una nueva versión de AIO Tunnel VPN (build ${update.latestVersionCode}) disponible para instalar.",
                    style = MaterialTheme.typography.bodyMedium
                )
                if (update.mandatory) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = SpaceAmber.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, SpaceAmber.copy(alpha = 0.55f))
                    ) {
                        Text(
                            text = "Actualización obligatoria recomendada por el administrador.",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = SpaceAmber,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
                if (downloadProgress != null) {
                    Spacer(Modifier.height(2.dp))
                    LinearProgressIndicator(
                        progress = { (downloadProgress.coerceIn(0, 100)) / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "Descargando APK... $downloadProgress%",
                        style = MaterialTheme.typography.labelMedium,
                        color = SpaceEmerald
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDownloadAndInstall,
                enabled = !isDownloading,
                colors = ButtonDefaults.buttonColors(containerColor = SpaceEmerald),
                modifier = Modifier.testTag("app_update_install_button")
            ) {
                Text(if (isDownloading) "Descargando..." else "Descargar e instalar")
            }
        },
        dismissButton = {
            if (!update.mandatory && !isDownloading) {
                OutlinedButton(
                    onClick = onDismissLater,
                    modifier = Modifier.testTag("app_update_later_button")
                ) {
                    Text("Más tarde")
                }
            }
        }
    )
}
