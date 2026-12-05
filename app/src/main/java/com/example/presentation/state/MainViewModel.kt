package com.example.presentation.state

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.AioTunnelApplication
import com.example.ui.theme.FontSlot
import com.example.ui.theme.TextureSlot
import com.example.ui.theme.ThemePackManager
import com.example.core.config.AppBuildMode
import com.example.core.logger.AppLogger
import com.example.core.logger.ConsoleEnvironmentReader
import com.example.core.logger.ConsoleFailureEvaluation
import com.example.core.logger.ConsoleLogProjector
import com.example.core.logger.ConsoleSessionHeader
import com.example.core.logger.IncrementalLogProjectionCache
import com.example.core.logger.ProjectedLogEntry
import com.example.core.network.AdaptiveNetworkTuner
import com.example.core.network.AdaptiveTuningResult
import com.example.data.import_export.ConfigParserAndExporter
import com.example.data.remote.CatalogSyncOutcome
import com.example.data.remote.PublishCatalogRequest
import com.example.data.security.CatalogAppUpdate
import com.example.data.security.CloudAdminConfig
import com.example.data.security.SshHostKeyStore
import com.example.domain.models.AppSettings
import com.example.domain.models.ConnectionState
import com.example.domain.models.ConsoleLogMode
import com.example.domain.models.DiagnosticCheckResult
import com.example.domain.models.DiagnosticStatus
import com.example.domain.models.DnsLeakReport
import com.example.domain.models.LatencyStabilityState
import com.example.domain.models.LogEntry
import com.example.domain.models.PortProbeEntry
import com.example.domain.models.PortScannerState
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.SpeedSample
import com.example.domain.models.SpeedTestState
import com.example.domain.models.SshHostKeyChallenge
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.domain.models.TunnelStatistics
import com.example.domain.repositories.SaveProfileOutcome
import com.example.vpn.tun.DnsManager
import com.example.vpn.tun.TunnelSocketBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.abs

data class InstalledAppInfo(
    val packageName: String,
    val label: String
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AioTunnelApplication
    private val profileRepo = app.profileRepository
    private val settingsRepo = app.settingsRepository
    private val connectionManager = app.connectionManager
    private val statisticsManager = app.statisticsManager
    private val hostKeyStore = app.sshHostKeyStore
    private val cloudAdminStore = app.cloudAdminConfigStore
    private val gitHubPublisher = app.gitHubCatalogPublisher
    private val catalogSyncRepo = app.catalogSyncRepository

    val profiles: StateFlow<List<TunnelProfile>> = profileRepo.profiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val settings: StateFlow<AppSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    private val _isSettingsHydrated = MutableStateFlow(false)
    val isSettingsHydrated: StateFlow<Boolean> = _isSettingsHydrated.asStateFlow()

    val connectionState: StateFlow<ConnectionState> = connectionManager.connectionState
    val statistics: StateFlow<TunnelStatistics> = statisticsManager.stats
    val pendingHostKeyChallenge: StateFlow<SshHostKeyChallenge?> = connectionManager.pendingHostKeyChallenge
    val wifiProxyActivePort: StateFlow<Int?> = connectionManager.wifiProxyActivePort
    val logs: StateFlow<List<LogEntry>> = AppLogger.logs

    private val logProjectionCache = IncrementalLogProjectionCache()

    val projectedConsoleLogs: StateFlow<List<ProjectedLogEntry>> = combine(
        AppLogger.logs,
        settingsRepo.settings
    ) { rawLogs, currentSettings ->
        logProjectionCache.project(
            rawLogs = rawLogs,
            mode = currentSettings.consoleLogMode,
            isAdminMode = AppBuildMode.isAdminMode
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val sessionHeaderRefreshTick = MutableStateFlow(0L)
    @Volatile
    private var sessionHeaderTimestampMillis: Long = System.currentTimeMillis()
    @Volatile
    private var sessionHeaderAttemptCount: Int = 0
    @Volatile
    private var lastHeaderWasInactive: Boolean = true

    val consoleSessionHeader: StateFlow<ConsoleSessionHeader> = combine(
        connectionState,
        app.adaptiveNetworkTuner.state,
        sessionHeaderRefreshTick
    ) { connState, _, _ ->
        when (connState) {
            is ConnectionState.Preparing,
            is ConnectionState.Connecting -> {
                if (lastHeaderWasInactive) {
                    sessionHeaderTimestampMillis = System.currentTimeMillis()
                    sessionHeaderAttemptCount = 1
                }
                lastHeaderWasInactive = false
            }
            is ConnectionState.Reconnecting -> {
                sessionHeaderAttemptCount = connState.attempt
                lastHeaderWasInactive = false
            }
            is ConnectionState.Connected -> {
                sessionHeaderAttemptCount = 0
                lastHeaderWasInactive = false
            }
            is ConnectionState.Disconnected,
            is ConnectionState.Error -> {
                sessionHeaderAttemptCount = 0
                lastHeaderWasInactive = true
            }
            is ConnectionState.Disconnecting -> Unit
        }
        val snapshot = ConsoleEnvironmentReader.readSnapshot(
            context = app,
            connectionState = connState,
            isAdminMode = AppBuildMode.isAdminMode
        )
        val dnsConfig = connectionManager.activeDnsConfig ?: run {
            val selected = profiles.value.firstOrNull { it.id == settings.value.selectedProfileId }
            val physList = listOfNotNull(snapshot.primaryDns.takeIf { it.isNotBlank() }, snapshot.secondaryDns.takeIf { it.isNotBlank() })
            DnsManager.resolveActiveDnsConfig(selected, settings.value, physList)
        }
        ConsoleSessionHeader(
            sessionTimestampMillis = sessionHeaderTimestampMillis,
            appVersionLabel = snapshot.appVersionLabel,
            deviceLabel = snapshot.deviceLabel,
            networkTransportLabel = snapshot.networkTransportLabel,
            carrierName = snapshot.carrierName,
            physicalIpAddress = snapshot.physicalIpAddress,
            tunIpAddress = snapshot.tunIpAddress,
            connectionStateLabel = when (connState) {
                is ConnectionState.Connected -> "CONECTADO"
                is ConnectionState.Preparing,
                is ConnectionState.Connecting,
                is ConnectionState.Reconnecting -> "INTENTANDO"
                is ConnectionState.Disconnecting,
                is ConnectionState.Error,
                ConnectionState.Disconnected -> "DESCONECTADO"
            },
            attemptCount = sessionHeaderAttemptCount,
            hardwareLabel = snapshot.hardwareLabel,
            androidOsLabel = snapshot.androidOsLabel,
            primaryDns = dnsConfig.primaryDns,
            secondaryDns = dnsConfig.secondaryDns
        )
    }.flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, ConsoleSessionHeader())

    private val _dismissedFailureSequenceKey = MutableStateFlow<String?>(null)

    val consoleFailureEvaluation: StateFlow<ConsoleFailureEvaluation> = combine(
        AppLogger.logs,
        connectionState
    ) { rawLogs, connState ->
        ConsoleLogProjector.evaluateFailures(
            rawLogs = rawLogs,
            connectionState = connState,
            readOnlyCoordinatorFailures = connectionManager.reconnectCoordinator.currentConsecutiveFailures
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, ConsoleFailureEvaluation())

    val showSixFailureBanner: StateFlow<Boolean> = combine(
        consoleFailureEvaluation,
        _dismissedFailureSequenceKey
    ) { eval, dismissedKey ->
        val sameDismissedSequence = dismissedKey != null && (
            eval.sequenceKey == dismissedKey ||
                eval.sequenceKey == "session_default" ||
                eval.sequenceKey.startsWith("reconn_")
            )
        eval.shouldSuggestReport && !sameDismissedSequence
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _diagnosticResults = MutableStateFlow(defaultDiagnosticChecks())
    val diagnosticResults: StateFlow<List<DiagnosticCheckResult>> = _diagnosticResults.asStateFlow()

    private val _knownHostKeys = MutableStateFlow<List<SshHostKeyStore.KnownHostRecord>>(emptyList())
    val knownHostKeys: StateFlow<List<SshHostKeyStore.KnownHostRecord>> = _knownHostKeys.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _isMeasuringLatency = MutableStateFlow(false)
    val isMeasuringLatency: StateFlow<Boolean> = _isMeasuringLatency.asStateFlow()

    private val _isRefreshingExitIp = MutableStateFlow(false)
    val isRefreshingExitIp: StateFlow<Boolean> = _isRefreshingExitIp.asStateFlow()

    private val _speedTestState = MutableStateFlow(SpeedTestState())
    val speedTestState: StateFlow<SpeedTestState> = _speedTestState.asStateFlow()

    private val _stabilityState = MutableStateFlow(LatencyStabilityState())
    val stabilityState: StateFlow<LatencyStabilityState> = _stabilityState.asStateFlow()

    private val _portScannerState = MutableStateFlow(PortScannerState())
    val portScannerState: StateFlow<PortScannerState> = _portScannerState.asStateFlow()

    private val _dnsLeakReport = MutableStateFlow(DnsLeakReport())
    val dnsLeakReport: StateFlow<DnsLeakReport> = _dnsLeakReport.asStateFlow()

    val adaptiveTuningState: StateFlow<AdaptiveTuningResult> = combine(
        settingsRepo.settings,
        app.adaptiveNetworkTuner.state
    ) { currentSettings, _ ->
        app.adaptiveNetworkTuner.computeForSettings(currentSettings)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        app.adaptiveNetworkTuner.state.value
    )

    private val _keystoreHardwareAvailable = MutableStateFlow(false)
    val keystoreHardwareAvailable: StateFlow<Boolean> = _keystoreHardwareAvailable.asStateFlow()

    private val _cloudAdminConfig = MutableStateFlow(CloudAdminConfig())
    val cloudAdminConfig: StateFlow<CloudAdminConfig> = _cloudAdminConfig.asStateFlow()

    private val _isSyncingCatalog = MutableStateFlow(false)
    val isSyncingCatalog: StateFlow<Boolean> = _isSyncingCatalog.asStateFlow()

    private val _isInitialClientSyncing = MutableStateFlow(false)
    val isInitialClientSyncing: StateFlow<Boolean> = _isInitialClientSyncing.asStateFlow()

    private val _catalogSyncError = MutableStateFlow<String?>(null)
    val catalogSyncError: StateFlow<String?> = _catalogSyncError.asStateFlow()

    private val _isPublishingCatalog = MutableStateFlow(false)
    val isPublishingCatalog: StateFlow<Boolean> = _isPublishingCatalog.asStateFlow()

    private val _pendingAppUpdate = MutableStateFlow<CatalogAppUpdate?>(null)
    val pendingAppUpdate: StateFlow<CatalogAppUpdate?> = _pendingAppUpdate.asStateFlow()

    private val _apkDownloadProgress = MutableStateFlow<Int?>(null)
    val apkDownloadProgress: StateFlow<Int?> = _apkDownloadProgress.asStateFlow()

    private val _userMessage = MutableStateFlow<String?>(null)
    val userMessage: StateFlow<String?> = _userMessage.asStateFlow()

    private val diagnosticsDnsManager = DnsManager(
        protectSocket = { true },
        protectDatagramSocket = { true }
    )

    override fun onCleared() {
        runCatching { diagnosticsDnsManager.close() }
        super.onCleared()
    }

    init {
        viewModelScope.launch {
            settingsRepo.settings.collect { current ->
                AppLogger.verboseEnabled = current.verboseDebugLogs
                _isSettingsHydrated.value = true
            }
        }
        viewModelScope.launch {
            connectionState.collect { connState ->
                if (connState is ConnectionState.Connected) {
                    _dismissedFailureSequenceKey.value = null
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.ensureDnsDefaultsMigrated()
            _knownHostKeys.value = hostKeyStore.getAllRecords()
            _keystoreHardwareAvailable.value = app.cryptoManager.isKeystoreHardwareAvailable()
            _cloudAdminConfig.value = cloudAdminStore.load()
            runCatching { app.startupInitJob.join() }
            profileRepo.backfillMissingServerNumbers()
            val localEmpty = profileRepo.getAllProfiles().isEmpty()
            if (!AppBuildMode.isAdminMode && localEmpty) {
                performInitialClientAutoSync()
            } else {
                syncRemoteCatalog(forceNetworkCheck = false)
            }
        }
    }

    fun markBatteryOptimizationPromptShown() {
        viewModelScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            settingsRepo.update { it.copy(hasSeenBatteryOptimizationPrompt = true) }
        }
    }

    private suspend fun performInitialClientAutoSync() {
        _isInitialClientSyncing.value = true
        _isSyncingCatalog.value = true
        _catalogSyncError.value = null
        try {
            val result = catalogSyncRepo.syncCatalog(forceNetworkCheck = true)
            result.onSuccess { outcome ->
                _catalogSyncError.value = null
                val all = profileRepo.getAllProfiles()
                val now = System.currentTimeMillis()
                val firstActive = all.firstOrNull {
                    it.effectiveHealthStatus(now) == ServerHealthStatus.WORKING
                } ?: all.firstOrNull { !it.isExpired(now) } ?: all.firstOrNull()
                if (firstActive != null) {
                    settingsRepo.selectProfile(firstActive.id)
                }
                if (outcome is CatalogSyncOutcome.Updated) {
                    outcome.pendingAppUpdate?.let { _pendingAppUpdate.value = it }
                }
            }.onFailure { err ->
                val reason = err.message?.takeIf { it.isNotBlank() } ?: "Error de red o timeout"
                val notice = "No se pudo conectar con el servidor de catálogo: $reason"
                _catalogSyncError.value = notice
            }
        } finally {
            _isSyncingCatalog.value = false
            _isInitialClientSyncing.value = false
        }
    }

    fun dismissCatalogSyncError() {
        _catalogSyncError.value = null
    }

    fun consumeMessage() {
        _userMessage.value = null
    }

    fun postMessage(msg: String) {
        _userMessage.value = msg
    }

    fun selectProfile(profileId: String) {
        viewModelScope.launch {
            settingsRepo.selectProfile(profileId)
        }
    }

    fun toggleFavorite(profile: TunnelProfile) {
        viewModelScope.launch {
            profileRepo.setFavorite(profile.id, !profile.isFavorite)
        }
    }

    fun saveProfile(profile: TunnelProfile, secrets: ProfileSecrets?, selectAfterSave: Boolean = true) {
        viewModelScope.launch {
            saveProfileAndAwait(
                profile = profile,
                secrets = secrets,
                allowClearExistingSecrets = false,
                selectAfterSave = selectAfterSave
            )
        }
    }

    suspend fun saveProfileAndAwait(
        profile: TunnelProfile,
        secrets: ProfileSecrets?,
        allowClearExistingSecrets: Boolean = false,
        selectAfterSave: Boolean = true
    ): Result<Unit> {
        val result = withContext(Dispatchers.IO) {
            profileRepo.saveUserProfileResult(
                profile = profile,
                secrets = secrets,
                allowClearExistingSecrets = allowClearExistingSecrets
            )
        }
        result.onSuccess { outcome ->
            when (outcome) {
                is SaveProfileOutcome.Saved -> {
                    if (selectAfterSave) {
                        settingsRepo.selectProfile(outcome.profile.id)
                    }
                    AppLogger.info("Profiles", "Perfil '${outcome.profile.name}' (${outcome.profile.protocol.badgeCode}) guardado.")
                    _userMessage.value = "Perfil '${outcome.profile.name}' guardado."
                }
                is SaveProfileOutcome.DetachedLocalCopy -> {
                    if (selectAfterSave) {
                        settingsRepo.selectProfile(outcome.copiedProfile.id)
                    }
                    AppLogger.info("Profiles", "Servidor remoto clonado localmente como '${outcome.copiedProfile.name}'.")
                    _userMessage.value = "Servidor remoto clonado a copia local: '${outcome.copiedProfile.name}'."
                }
            }
        }.onFailure { err ->
            val reason = err.message?.takeIf { it.isNotBlank() }
                ?: "Error al guardar credenciales en el almacén seguro."
            AppLogger.warn("Profiles", "No se pudo guardar '${profile.name}': $reason")
            _userMessage.value = reason
        }
        return result.map { }
    }

    suspend fun loadSecretsStateForEditorAsync(profileId: String): SecretsLoadState =
        withContext(Dispatchers.IO) {
            profileRepo.loadProfileSecretsForUi(profileId)
        }

    fun duplicateProfile(profileId: String) {
        viewModelScope.launch {
            val copy = runCatching { profileRepo.duplicateUserProfile(profileId) }.getOrNull()
            if (copy != null) {
                _userMessage.value = "Perfil duplicado: '${copy.name}'."
            } else {
                _userMessage.value = "No se pudo duplicar el perfil porque sus credenciales no pudieron leerse."
            }
        }
    }

    fun deleteProfile(profileId: String) {
        viewModelScope.launch {
            profileRepo.deleteUserProfile(profileId)
                .onSuccess {
                    if (settings.value.selectedProfileId == profileId) {
                        val remaining = profiles.value.firstOrNull { it.id != profileId }?.id
                        settingsRepo.selectProfile(remaining)
                    }
                    _userMessage.value = "Perfil eliminado de forma segura."
                }
                .onFailure { err ->
                    _userMessage.value = err.message ?: "No se pudo eliminar el perfil."
                }
        }
    }

    fun importConfigurations(rawText: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                ConfigParserAndExporter.importFromText(rawText)
            }
            result.onSuccess { entries ->
                val existingNames = profileRepo.getAllProfiles().map { it.name }.toMutableSet()
                var lastId: String? = null
                var importedCount = 0
                var firstError: String? = null
                for (entry in entries) {
                    var candidateName = entry.profile.name
                    if (existingNames.contains(candidateName)) {
                        candidateName = "$candidateName (Importado)"
                    }
                    existingNames.add(candidateName)
                    val safeProfile = entry.profile.copy(name = candidateName)
                    profileRepo.saveUserProfileResult(safeProfile, entry.secrets)
                        .onSuccess { outcome ->
                            importedCount++
                            lastId = when (outcome) {
                                is SaveProfileOutcome.Saved -> outcome.profile.id
                                is SaveProfileOutcome.DetachedLocalCopy -> outcome.copiedProfile.id
                            }
                        }
                        .onFailure { err ->
                            if (firstError == null) firstError = err.message
                        }
                }
                if (importedCount > 0) {
                    if (settings.value.selectedProfileId == null && lastId != null) {
                        settingsRepo.selectProfile(lastId)
                    }
                    AppLogger.info("Import", "Importados $importedCount perfil(es) tras validación estricta.")
                    _userMessage.value = "Se importaron $importedCount perfil(es) correctamente."
                } else {
                    _userMessage.value = firstError ?: "No se pudieron importar los perfiles."
                }
            }.onFailure { err ->
                AppLogger.warn("Import", "Importación rechazada: ${err.message}")
                _userMessage.value = err.message ?: "Error al importar configuración."
            }
        }
    }

    suspend fun buildExportJson(profileIds: List<String>?, includeSecrets: Boolean): String {
        return withContext(Dispatchers.IO) {
            val pairs = if (includeSecrets) {
                profileRepo.loadUserExportableProfilesWithSecrets(profileIds).getOrThrow()
            } else {
                profileRepo.loadSanitizedProfilesForExport(profileIds)
            }
            ConfigParserAndExporter.exportProfilesToJson(pairs, includeSecrets = includeSecrets)
        }
    }

    fun exportProfileUri(profile: TunnelProfile): String =
        ConfigParserAndExporter.exportProfileToUri(profile)

    fun saveCloudAdminConfig(config: CloudAdminConfig) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                cloudAdminStore.save(config)
            }
            _cloudAdminConfig.value = withContext(Dispatchers.IO) { cloudAdminStore.load() }
            _userMessage.value = "Configuración de nube guardada en Android Keystore."
        }
    }

    fun publishCatalogToGitHub(
        announcement: String,
        appUpdate: CatalogAppUpdate,
        onlyWorkingServers: Boolean = false
    ) {
        if (_isPublishingCatalog.value) return
        viewModelScope.launch {
            _isPublishingCatalog.value = true
            try {
                val allServers = withContext(Dispatchers.IO) {
                    profileRepo.loadCatalogPublishEntries()
                }.getOrElse { err ->
                    _userMessage.value = err.message ?: "No se pudieron cargar los servidores para publicar."
                    return@launch
                }
                val filteredServers = if (onlyWorkingServers) {
                    allServers.filter { it.first.effectiveHealthStatus() == ServerHealthStatus.WORKING }
                } else {
                    allServers
                }
                if (onlyWorkingServers && allServers.isNotEmpty() && filteredServers.isEmpty()) {
                    _userMessage.value = "No hay servidores en estado 'Sirve' para publicar. Ejecuta 'Probar Todos' primero."
                    return@launch
                }
                val result = gitHubPublisher.publishCatalog(
                    servers = filteredServers,
                    request = PublishCatalogRequest(
                        announcement = announcement,
                        appUpdate = appUpdate
                    )
                )
                result.onSuccess { pub ->
                    _cloudAdminConfig.value = withContext(Dispatchers.IO) { cloudAdminStore.load() }
                    settingsRepo.update {
                        it.copy(
                            lastCatalogVersion = pub.catalogVersion.toLong(),
                            lastCatalogAnnouncement = announcement.trim()
                        )
                    }
                    _userMessage.value = "Catálogo v${pub.catalogVersion} publicado (${pub.serverCount} servidores)"
                }.onFailure { err ->
                    _userMessage.value = err.message ?: "Error al publicar el catálogo en GitHub."
                }
            } finally {
                _isPublishingCatalog.value = false
            }
        }
    }

    fun buildOfflineCatalogJson(
        announcement: String,
        appUpdate: CatalogAppUpdate,
        onlyWorkingServers: Boolean = false,
        onReady: (Int, String) -> Unit
    ) {
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                profileRepo.loadCatalogPublishEntries().map { all ->
                    val servers = if (onlyWorkingServers) {
                        all.filter { it.first.effectiveHealthStatus() == ServerHealthStatus.WORKING }
                    } else {
                        all
                    }
                    gitHubPublisher.buildOfflineCatalogJson(
                        servers = servers,
                        request = PublishCatalogRequest(announcement = announcement, appUpdate = appUpdate)
                    )
                }
            }
            outcome.onSuccess { (version, jsonText) ->
                onReady(version, jsonText)
            }.onFailure { err ->
                _userMessage.value = err.message ?: "No se pudo generar el catálogo offline."
            }
        }
    }

    fun syncNow(force: Boolean = true) = syncRemoteCatalog(forceNetworkCheck = force)

    fun syncRemoteCatalog(forceNetworkCheck: Boolean = true) {
        if (_isSyncingCatalog.value) return
        viewModelScope.launch {
            _isSyncingCatalog.value = true
            _catalogSyncError.value = null
            try {
                val result = catalogSyncRepo.syncCatalog(forceNetworkCheck = forceNetworkCheck)
                result.onSuccess { outcome ->
                    _catalogSyncError.value = null
                    when (outcome) {
                        is CatalogSyncOutcome.Updated -> {
                            outcome.pendingAppUpdate?.let { _pendingAppUpdate.value = it }
                            if (forceNetworkCheck) {
                                _userMessage.value = "Catálogo v${outcome.catalogVersion} sincronizado (${outcome.importedCount} servidores)."
                            }
                        }
                        is CatalogSyncOutcome.NotModified -> {
                            if (forceNetworkCheck && !outcome.cooldownSkipped) {
                                _userMessage.value = "El catálogo ya está actualizado (v${outcome.catalogVersion} · 304)."
                            }
                        }
                    }
                }.onFailure { err ->
                    if (forceNetworkCheck) {
                        val reason = err.message?.takeIf { it.isNotBlank() } ?: "Error de red o timeout"
                        val notice = "No se pudo conectar con el servidor de catálogo: $reason"
                        _catalogSyncError.value = notice
                        _userMessage.value = notice
                    }
                }
            } finally {
                _isSyncingCatalog.value = false
            }
        }
    }

    fun dismissPendingUpdate(versionCode: Int) {
        _pendingAppUpdate.value = null
        viewModelScope.launch {
            settingsRepo.update { it.copy(dismissedUpdateVersionCode = versionCode) }
        }
    }

    fun downloadAndPrepareApkUpdate(apkUrl: String, onApkUriReady: (Uri) -> Unit) {
        if (_apkDownloadProgress.value != null) return
        viewModelScope.launch {
            _apkDownloadProgress.value = 0
            try {
                val res = catalogSyncRepo.downloadApkUpdate(apkUrl) { pct ->
                    _apkDownloadProgress.value = pct
                }
                res.onSuccess { uri ->
                    onApkUriReady(uri)
                }.onFailure { err ->
                    _userMessage.value = err.message ?: "Error al descargar la actualización APK."
                }
            } finally {
                _apkDownloadProgress.value = null
            }
        }
    }

    fun startVpnConnection(profileId: String) {
        _dismissedFailureSequenceKey.value = null
        viewModelScope.launch {
            connectionManager.prepareAndStartVpn(profileId).onFailure { err ->
                _userMessage.value = err.message ?: "Error al iniciar túnel."
            }
        }
    }

    fun stopVpnConnection() {
        connectionManager.stopVpn()
    }

    fun clearConnectionError() {
        connectionManager.clearError()
    }

    fun resolveHostKeyChallenge(trust: Boolean) {
        connectionManager.resolveHostKeyChallenge(trust)
        refreshKnownHosts()
    }

    fun refreshKnownHosts() {
        _knownHostKeys.value = hostKeyStore.getAllRecords()
    }

    fun removeKnownHost(host: String, port: Int) {
        hostKeyStore.removeHostKey(host, port)
        refreshKnownHosts()
    }

    fun clearAllKnownHosts() {
        hostKeyStore.clearAll()
        refreshKnownHosts()
        _userMessage.value = "Claves de host SSH eliminadas."
    }

    fun refreshExitIp() {
        if (_isRefreshingExitIp.value) return
        val engine = connectionManager.activeEngine
        val currentState = connectionState.value as? ConnectionState.Connected
        if (engine == null || currentState == null) {
            _userMessage.value = "Conecta el túnel primero para consultar tu IP de salida."
            return
        }
        viewModelScope.launch {
            _isRefreshingExitIp.value = true
            try {
                val t0 = System.currentTimeMillis()
                val exitInfo = withContext(Dispatchers.IO) {
                    diagnosticsDnsManager.fetchExitIpInfoThroughTunnel(engine)
                }
                val measuredLatency = if (exitInfo != null) {
                    (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                } else {
                    currentState.latencyMs
                }
                val latest = connectionState.value
                if (latest is ConnectionState.Connected && latest.profileId == currentState.profileId && exitInfo != null) {
                    connectionManager.setState(
                        latest.copy(
                            exitIp = exitInfo.ip,
                            exitCountry = exitInfo.country,
                            exitCountryCode = exitInfo.countryCode,
                            exitCity = exitInfo.city,
                            latencyMs = measuredLatency
                        )
                    )
                    _userMessage.value = "IP de salida actualizada: ${exitInfo.ip}"
                } else if (exitInfo == null) {
                    _userMessage.value = "No se pudo consultar la IP de salida en este momento."
                }
            } finally {
                _isRefreshingExitIp.value = false
            }
        }
    }

    fun runSpeedAndBurstTest() {
        if (_speedTestState.value.isRunning) return
        viewModelScope.launch {
            val activeEngine = connectionManager.activeEngine
            val isConnected = connectionState.value is ConnectionState.Connected && activeEngine != null
            _speedTestState.value = SpeedTestState(
                isRunning = true,
                phaseLabel = if (isConnected) "Midiendo descarga vía túnel..." else "Midiendo descarga directa...",
                usedTunnel = isConnected
            )

            withContext(Dispatchers.IO) {
                var bridge: TunnelSocketBridge? = null
                try {
                    val client = if (isConnected && activeEngine != null) {
                        val b = TunnelSocketBridge(activeEngine)
                        bridge = b
                        OkHttpClient.Builder()
                            .socketFactory(b.createSocketFactory())
                            .protocols(listOf(Protocol.HTTP_1_1))
                            .connectTimeout(6_000L, TimeUnit.MILLISECONDS)
                            .readTimeout(9_000L, TimeUnit.MILLISECONDS)
                            .writeTimeout(9_000L, TimeUnit.MILLISECONDS)
                            .build()
                    } else {
                        OkHttpClient.Builder()
                            .protocols(listOf(Protocol.HTTP_1_1))
                            .connectTimeout(6_000L, TimeUnit.MILLISECONDS)
                            .readTimeout(9_000L, TimeUnit.MILLISECONDS)
                            .writeTimeout(9_000L, TimeUnit.MILLISECONDS)
                            .build()
                    }

                    val samples = mutableListOf<SpeedSample>()
                    val startNs = System.nanoTime()
                    var peakMbps = 0f
                    var timeToPeakSec: Float? = null
                    var totalDownloaded = 0L

                    val dlUrls = listOf(
                        "https://speed.cloudflare.com/__down?bytes=5000000",
                        "http://speed.cloudflare.com/__down?bytes=5000000"
                    )
                    var downloadSucceeded = false
                    for (url in dlUrls) {
                        val ok = runCatching {
                            val req = Request.Builder()
                                .url(url)
                                .header("User-Agent", "AIOTunnelVPN/2.0")
                                .build()
                            client.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful) return@use false
                                val stream = resp.body?.byteStream() ?: return@use false
                                val buf = ByteArray(16_384)
                                var windowBytes = 0L
                                var windowStartNs = System.nanoTime()
                                while (true) {
                                    val nowNs = System.nanoTime()
                                    val totalElapsedSec = (nowNs - startNs) / 1_000_000_000f
                                    if (totalElapsedSec >= 7.0f) break
                                    val n = stream.read(buf)
                                    if (n == -1) break
                                    if (n > 0) {
                                        totalDownloaded += n
                                        windowBytes += n
                                        val dtWindow = (nowNs - windowStartNs) / 1_000_000_000f
                                        if (dtWindow >= 0.40f) {
                                            val instMbps = (windowBytes * 8f) / (dtWindow * 1_000_000f)
                                            if (instMbps > peakMbps) {
                                                peakMbps = instMbps
                                                timeToPeakSec = totalElapsedSec
                                            }
                                            samples.add(SpeedSample(elapsedSec = totalElapsedSec, downloadMbps = instMbps))
                                            _speedTestState.value = _speedTestState.value.copy(
                                                downloadMbps = instMbps,
                                                peakDownloadMbps = peakMbps,
                                                timeToPeakSec = timeToPeakSec,
                                                samples = samples.toList()
                                            )
                                            windowBytes = 0L
                                            windowStartNs = nowNs
                                        }
                                    }
                                }
                                true
                            }
                        }.getOrDefault(false)
                        if (ok && totalDownloaded > 0L) {
                            downloadSucceeded = true
                            break
                        }
                    }

                    val totalDlSec = ((System.nanoTime() - startNs) / 1_000_000_000f).coerceAtLeast(0.1f)
                    val avgDlMbps = if (downloadSucceeded) (totalDownloaded * 8f) / (totalDlSec * 1_000_000f) else null
                    if (avgDlMbps != null && samples.isEmpty()) {
                        samples.add(SpeedSample(totalDlSec, avgDlMbps))
                        peakMbps = maxOf(peakMbps, avgDlMbps)
                        timeToPeakSec = timeToPeakSec ?: totalDlSec
                    }

                    _speedTestState.value = _speedTestState.value.copy(
                        phaseLabel = "Midiendo velocidad de subida...",
                        downloadMbps = avgDlMbps,
                        peakDownloadMbps = peakMbps.takeIf { it > 0f },
                        timeToPeakSec = timeToPeakSec,
                        samples = samples.toList()
                    )

                    // Upload phase (512 KB HTTP POST burst)
                    val uploadPayload = ByteArray(512 * 1024)
                    val ulStartNs = System.nanoTime()
                    val uploadSucceeded = runCatching {
                        val req = Request.Builder()
                            .url("https://speed.cloudflare.com/__up")
                            .post(uploadPayload.toRequestBody("application/octet-stream".toMediaType()))
                            .build()
                        client.newCall(req).execute().use { it.isSuccessful }
                    }.getOrDefault(false)
                    val ulElapsedSec = ((System.nanoTime() - ulStartNs) / 1_000_000_000f).coerceAtLeast(0.05f)
                    val ulMbps = if (uploadSucceeded) (uploadPayload.size * 8f) / (ulElapsedSec * 1_000_000f) else null

                    if (samples.isNotEmpty() && ulMbps != null) {
                        val last = samples.last()
                        samples[samples.lastIndex] = last.copy(uploadMbps = ulMbps)
                    }

                    _speedTestState.value = _speedTestState.value.copy(
                        isRunning = false,
                        phaseLabel = if (downloadSucceeded) "Test completado" else "Sin respuesta del servidor de prueba",
                        downloadMbps = avgDlMbps,
                        uploadMbps = ulMbps,
                        peakDownloadMbps = peakMbps.takeIf { it > 0f },
                        timeToPeakSec = timeToPeakSec,
                        samples = samples.toList(),
                        errorMessage = if (!downloadSucceeded) "No se pudo completar la transferencia de prueba." else null
                    )
                } catch (err: Throwable) {
                    _speedTestState.value = _speedTestState.value.copy(
                        isRunning = false,
                        phaseLabel = "Error en test de velocidad",
                        errorMessage = err.message ?: "Error de red"
                    )
                } finally {
                    runCatching { bridge?.close() }
                }
            }
        }
    }

    fun runStabilityAndJitterTest(activeProfile: TunnelProfile?) {
        if (_stabilityState.value.isRunning) return
        viewModelScope.launch {
            val activeEngine = connectionManager.activeEngine
            val isConnected = connectionState.value is ConnectionState.Connected && activeEngine != null
            _stabilityState.value = LatencyStabilityState(
                isRunning = true,
                usedTunnel = isConnected
            )

            withContext(Dispatchers.IO) {
                val results = mutableListOf<Long?>()
                val totalPings = 20
                for (i in 0 until totalPings) {
                    val sampleMs: Long? = if (isConnected && activeEngine != null) {
                        diagnosticsDnsManager.probeTunnelExitTtfb(activeEngine)?.ttfbMs
                            ?: runCatching {
                                val t0 = System.nanoTime()
                                activeEngine.openTcpTunnel("1.1.1.1", 443).use { }
                                ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                            }.getOrNull()
                    } else {
                        val host = activeProfile?.host?.takeIf { it.isNotBlank() } ?: "1.1.1.1"
                        val port = activeProfile?.port?.takeIf { it in 1..65535 } ?: 443
                        runCatching {
                            val t0 = System.nanoTime()
                            Socket().use { sock ->
                                sock.tcpNoDelay = true
                                sock.connect(InetSocketAddress(host, port), 2_500)
                            }
                            ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        }.getOrNull()
                    }
                    results.add(sampleMs)

                    val valid = results.filterNotNull()
                    val minMs = valid.minOrNull()
                    val maxMs = valid.maxOrNull()
                    val avgMs = if (valid.isNotEmpty()) valid.sum() / valid.size else null
                    val jitterMs = computeJitterMs(valid)
                    val lossPct = ((results.count { it == null }.toFloat() / results.size.toFloat()) * 100f)

                    _stabilityState.value = LatencyStabilityState(
                        isRunning = i < totalPings - 1,
                        pingSamplesMs = results.toList(),
                        minMs = minMs,
                        avgMs = avgMs,
                        maxMs = maxMs,
                        jitterMs = jitterMs,
                        packetLossPercent = lossPct,
                        qualityGrade = if (i == totalPings - 1) classifyQuality(avgMs, jitterMs, lossPct) else null,
                        usedTunnel = isConnected
                    )
                    if (i == totalPings - 1 && avgMs != null) {
                        app.adaptiveNetworkTuner.recordLatencySample(avgMs, jitterMs)
                    }
                }
            }
        }
    }

    fun runBugHostPortScan(rawHost: String) {
        if (_portScannerState.value.isRunning) return
        val targetHost = rawHost.trim().removePrefix("https://").removePrefix("http://").substringBefore("/").substringBefore(":")
        if (targetHost.isBlank() || targetHost.any { it.isWhitespace() }) {
            _portScannerState.value = PortScannerState(
                isRunning = false,
                targetHost = rawHost,
                errorMessage = "Ingresa un dominio o IP válido para escanear."
            )
            return
        }

        viewModelScope.launch {
            _portScannerState.value = PortScannerState(
                isRunning = true,
                targetHost = targetHost
            )
            val ports = listOf(80, 443, 8080, 8443, 2052, 2082)
            val results = withContext(Dispatchers.IO) {
                ports.map { port ->
                    async { probeSingleBugHostPort(targetHost, port) }
                }.awaitAll().sortedBy { ports.indexOf(it.port) }
            }
            _portScannerState.value = PortScannerState(
                isRunning = false,
                targetHost = targetHost,
                results = results
            )
        }
    }

    private fun probeSingleBugHostPort(host: String, port: Int): PortProbeEntry {
        val isTlsPort = port == 443 || port == 8443
        val t0 = System.nanoTime()
        return runCatching {
            Socket().use { rawSocket ->
                rawSocket.tcpNoDelay = true
                rawSocket.soTimeout = 2_500
                rawSocket.connect(InetSocketAddress(host, port), 2_500)

                val ioSocket: Socket = if (isTlsPort) {
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(rawSocket, host, port, true) as SSLSocket
                    runCatching {
                        val params = ssl.sslParameters
                        params.serverNames = listOf(SNIHostName(host))
                        ssl.sslParameters = params
                    }
                    ssl.soTimeout = 2_500
                    ssl.startHandshake()
                    ssl
                } else {
                    rawSocket
                }

                val out = ioSocket.getOutputStream()
                val req = "HEAD / HTTP/1.1\r\nHost: $host\r\nUser-Agent: AIOTunnelVPN/2.0\r\nConnection: close\r\n\r\n"
                out.write(req.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                val reader = BufferedReader(InputStreamReader(ioSocket.getInputStream(), StandardCharsets.ISO_8859_1))
                val statusLine = reader.readLine().orEmpty()
                val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                val dt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                if (isTlsPort) runCatching { ioSocket.close() }

                PortProbeEntry(
                    port = port,
                    isOpen = true,
                    httpCode = code,
                    tlsOk = if (isTlsPort) true else null,
                    latencyMs = dt,
                    note = statusLine.ifBlank { "Puerto TCP abierto" }
                )
            }
        }.getOrElse { err ->
            PortProbeEntry(
                port = port,
                isOpen = false,
                tlsOk = if (isTlsPort) false else null,
                note = err.message?.take(48) ?: "Cerrado / Timeout"
            )
        }
    }

    fun runDnsLeakAndIpAudit(activeProfile: TunnelProfile?) {
        if (_dnsLeakReport.value.isRunning) return
        viewModelScope.launch {
            val activeEngine = connectionManager.activeEngine
            val isConnected = connectionState.value is ConnectionState.Connected && activeEngine != null
            val dnsConfig = connectionManager.activeDnsConfig
                ?: DnsManager.resolveActiveDnsConfig(activeProfile, settings.value)

            _dnsLeakReport.value = DnsLeakReport(
                isRunning = true,
                activeModeLabel = dnsConfig.dnsMode.name,
                primaryResolver = dnsConfig.primaryDns,
                secondaryResolver = dnsConfig.secondaryDns,
                usedTunnel = isConnected
            )

            withContext(Dispatchers.IO) {
                val query = diagnosticsDnsManager.buildSampleDnsQuery("cloudflare.com")
                val (dohStatus, leakStatus, exitIpInfo) = if (isConnected && activeEngine != null) {
                    val dohRes = diagnosticsDnsManager.resolveViaTunnelDohWithDetails(
                        queryBytes = query,
                        dnsConfig = dnsConfig,
                        engine = activeEngine,
                        bypassCache = true
                    )
                    val tcpRes = diagnosticsDnsManager.resolveViaTunnelTcpWithFallback(
                        queryBytes = query,
                        primaryDns = dnsConfig.primaryDns,
                        secondaryDns = dnsConfig.secondaryDns,
                        engine = activeEngine,
                        bypassCache = true
                    )
                    val exitInfo = diagnosticsDnsManager.fetchExitIpInfoThroughTunnel(activeEngine)
                    val dohText = if (dohRes.responseBytes != null) {
                        "DoH activo (${dohRes.serverLabel})"
                    } else {
                        "DoH fallback -> ${tcpRes.serverLabel}"
                    }
                    val leakText = if (dohRes.responseBytes != null || tcpRes.responseBytes != null) {
                        "Sin fugas: DNS resuelto dentro del túnel VPN"
                    } else {
                        "Advertencia: no hubo respuesta DNS dentro del túnel"
                    }
                    Triple(dohText, leakText, exitInfo)
                } else {
                    val directDoh = diagnosticsDnsManager.resolveViaDohDirect(query, dnsConfig.dohUrl)
                    val directExit = fetchDirectExitIpInfo()
                    val dohText = if (directDoh != null) {
                        "DoH directo disponible (${dnsConfig.dohUrl})"
                    } else {
                        "DoH directo inaccesible sin túnel"
                    }
                    Triple(dohText, "Túnel desconectado (auditoría de red directa)", directExit)
                }

                _dnsLeakReport.value = DnsLeakReport(
                    isRunning = false,
                    activeModeLabel = when (dnsConfig.dnsMode) {
                        com.example.domain.models.DnsMode.DNS_OVER_HTTPS -> "DNS-over-HTTPS (RFC 8484)"
                        com.example.domain.models.DnsMode.PLAIN_DNS -> "DNS-over-TCP en túnel"
                        com.example.domain.models.DnsMode.SYSTEM_DEFAULT -> "Interceptación TUN activa"
                    },
                    primaryResolver = dnsConfig.primaryDns,
                    secondaryResolver = dnsConfig.secondaryDns,
                    dohStatus = dohStatus,
                    leakStatus = leakStatus,
                    exitIpInfo = exitIpInfo,
                    usedTunnel = isConnected
                )
            }
        }
    }

    private fun fetchDirectExitIpInfo(): DnsManager.ExitIpInfo? = runCatching {
        val client = OkHttpClient.Builder()
            .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
            .readTimeout(4_000L, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder()
            .url("http://ip-api.com/json/?fields=status,country,countryCode,city,isp,as,query")
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string() ?: return@use null
            DnsManager.parseIpApiJson(body)
        }
    }.getOrNull()

    private fun computeJitterMs(samples: List<Long>): Long? {
        if (samples.size < 2) return if (samples.size == 1) 0L else null
        var sumDiff = 0L
        for (i in 1 until samples.size) {
            sumDiff += abs(samples[i] - samples[i - 1])
        }
        return sumDiff / (samples.size - 1)
    }

    private fun classifyQuality(avgMs: Long?, jitterMs: Long?, lossPct: Float): String = when {
        avgMs == null || lossPct > 15f -> "Inestable"
        lossPct == 0f && avgMs < 130L && (jitterMs ?: 0L) < 35L -> "Excelente"
        lossPct <= 10f && avgMs < 260L -> "Estable"
        else -> "Inestable"
    }

    fun selectBestWorkingServer() {
        if (_isMeasuringLatency.value) return
        viewModelScope.launch {
            val all = withContext(Dispatchers.IO) { profileRepo.getAllProfiles() }
            if (all.isEmpty()) {
                _userMessage.value = "No hay servidores disponibles para seleccionar."
                return@launch
            }
            val now = System.currentTimeMillis()
            val bestWorking = all
                .filter {
                    it.protocol.isBuiltInEngine &&
                        it.effectiveHealthStatus(now) == ServerHealthStatus.WORKING &&
                        it.lastLatencyMs != null
                }
                .minByOrNull { it.lastLatencyMs ?: Long.MAX_VALUE }

            if (bestWorking != null) {
                settingsRepo.selectProfile(bestWorking.id)
                _userMessage.value =
                    "Mejor servidor: ${bestWorking.formattedServerNumber()} ${bestWorking.name} (${bestWorking.lastLatencyMs} ms)."
            } else {
                probeServersHealth(targetProfileIds = null, autoSelectBest = true)
            }
        }
    }

    fun probeServersHealth(
        targetProfileIds: List<String>? = null,
        autoSelectBest: Boolean = false
    ) {
        if (_isMeasuringLatency.value) return
        viewModelScope.launch {
            _isMeasuringLatency.value = true
            try {
                val all = profileRepo.getAllProfiles()
                val targets = if (targetProfileIds == null) {
                    all
                } else {
                    val idSet = targetProfileIds.toSet()
                    all.filter { it.id in idSet }
                }
                if (targets.isEmpty()) {
                    _userMessage.value = "No hay servidores visibles para probar."
                    return@launch
                }

                val semaphore = Semaphore(4)
                val now = System.currentTimeMillis()
                val outcomes = withContext(Dispatchers.IO) {
                    targets.map { profile ->
                        async {
                            semaphore.withPermit {
                                val probe = probeSingleServerHealth(profile, now)
                                profileRepo.updateHealth(
                                    profileId = profile.id,
                                    status = probe.status,
                                    latencyMs = probe.latencyMs,
                                    failureReason = probe.reason
                                )
                                profile to probe
                            }
                        }
                    }.awaitAll()
                }

                val workingList = outcomes.filter { it.second.status == ServerHealthStatus.WORKING }
                val failedCount = outcomes.size - workingList.size

                if (autoSelectBest) {
                    val best = workingList
                        .filter { it.first.protocol.isBuiltInEngine && it.second.latencyMs != null }
                        .minByOrNull { it.second.latencyMs ?: Long.MAX_VALUE }
                    if (best != null) {
                        settingsRepo.selectProfile(best.first.id)
                        _userMessage.value =
                            "Mejor servidor: ${best.first.formattedServerNumber()} ${best.first.name} (${best.second.latencyMs} ms)."
                    } else {
                        _userMessage.value = "Ningún servidor respondió en estado 'Sirve'."
                    }
                } else {
                    _userMessage.value =
                        "Prueba completada: ${workingList.size} sirven · $failedCount no sirven."
                }
            } finally {
                _isMeasuringLatency.value = false
            }
        }
    }

    private data class HealthProbeOutcome(
        val status: ServerHealthStatus,
        val latencyMs: Long?,
        val reason: String?
    )

    private fun probeSingleServerHealth(profile: TunnelProfile, nowMillis: Long): HealthProbeOutcome {
        if (profile.isExpired(nowMillis)) {
            return HealthProbeOutcome(ServerHealthStatus.FAILED, null, "Vencido")
        }
        return runCatching {
            val start = System.currentTimeMillis()
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(profile.host, profile.port), 4_000)
                if (profile.protocol == TunnelProtocol.HTTPS_PROXY || profile.tlsEnabled) {
                    val sni = profile.tlsServerName.ifBlank { profile.host }
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(socket, sni, profile.port, true) as SSLSocket
                    ssl.soTimeout = 4_000
                    ssl.startHandshake()
                    if (profile.verifyTlsCertificate) {
                        val ok = HttpsURLConnection.getDefaultHostnameVerifier().verify(sni, ssl.session)
                        if (!ok) throw SecurityException("Hostname TLS inválido")
                    }
                    ssl.close()
                }
            }
            val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            HealthProbeOutcome(ServerHealthStatus.WORKING, latency, null)
        }.getOrElse { err ->
            val reason = when (err) {
                is SocketTimeoutException -> "Timeout"
                is UnknownHostException -> "DNS fallido"
                is ConnectException -> "Rechazado"
                is SSLException, is SecurityException -> "Error TLS"
                else -> "Error red"
            }
            HealthProbeOutcome(ServerHealthStatus.FAILED, null, reason)
        }
    }

    private fun probeTcpHandshakeMs(profile: TunnelProfile): Long? = runCatching {
        val start = System.currentTimeMillis()
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(profile.host, profile.port), 4_000)
            if (profile.protocol == TunnelProtocol.HTTPS_PROXY || profile.tlsEnabled) {
                val sni = profile.tlsServerName.ifBlank { profile.host }
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(socket, sni, profile.port, true) as SSLSocket
                ssl.soTimeout = 4_000
                ssl.startHandshake()
                if (profile.verifyTlsCertificate) {
                    val ok = HttpsURLConnection.getDefaultHostnameVerifier().verify(sni, ssl.session)
                    if (!ok) throw SecurityException("Hostname TLS inválido")
                }
                ssl.close()
            }
        }
        (System.currentTimeMillis() - start).coerceAtLeast(1L)
    }.getOrNull()

    fun runFullDiagnostics(activeProfile: TunnelProfile?) {
        viewModelScope.launch {
            val activeEngine = connectionManager.activeEngine
            val isConnected = connectionState.value is ConnectionState.Connected && activeEngine != null
            val currentSettings = settings.value
            val dnsConfig = connectionManager.activeDnsConfig
                ?: DnsManager.resolveActiveDnsConfig(activeProfile, currentSettings)

            val runningChecks = defaultDiagnosticChecks(isConnected).map {
                it.copy(status = DiagnosticStatus.RUNNING, summary = "Ejecutando prueba real...")
            }
            _diagnosticResults.value = runningChecks

            val dnsMgr = diagnosticsDnsManager

            // 1. DNS Resolution check (In-tunnel TCP when connected vs direct UDP when disconnected)
            val dnsResult = withContext(Dispatchers.IO) {
                val t0 = System.nanoTime()
                val query = dnsMgr.buildSampleDnsQuery("example.com")
                if (isConnected) {
                    val res = dnsMgr.resolveViaTunnelTcpWithFallback(
                        queryBytes = query,
                        primaryDns = dnsConfig.primaryDns,
                        secondaryDns = dnsConfig.secondaryDns,
                        engine = activeEngine,
                        bypassCache = true
                    )
                    val dt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    if (res.responseBytes != null && res.responseBytes.size >= 12) {
                        DiagnosticCheckResult(
                            id = "dns_udp",
                            title = "DNS en túnel (${res.serverLabel})",
                            status = DiagnosticStatus.PASSED,
                            summary = if (res.usedFallback) {
                                "DNS 1 no respondió; respaldo DNS 2 operativo (${res.responseBytes.size} bytes)"
                            } else {
                                "Respuesta DNS-over-TCP dentro del túnel (${res.responseBytes.size} bytes)"
                            },
                            latencyMs = dt,
                            timestampMillis = System.currentTimeMillis()
                        )
                    } else {
                        DiagnosticCheckResult(
                            id = "dns_udp",
                            title = "DNS en túnel (${dnsConfig.primaryDns} / ${dnsConfig.secondaryDns})",
                            status = DiagnosticStatus.FAILED,
                            summary = res.errorSummary ?: "Sin respuesta DNS por TCP dentro del túnel",
                            timestampMillis = System.currentTimeMillis()
                        )
                    }
                } else {
                    val res = dnsMgr.resolveViaProtectedUdpWithFallback(
                        queryBytes = query,
                        primaryDns = dnsConfig.primaryDns,
                        secondaryDns = dnsConfig.secondaryDns
                    )
                    val dt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    if (res.responseBytes != null && res.responseBytes.size >= 12) {
                        DiagnosticCheckResult(
                            id = "dns_udp",
                            title = "DNS directo sin túnel (${res.serverLabel})",
                            status = DiagnosticStatus.PASSED,
                            summary = "Salida UDP directa operativa (${res.responseBytes.size} bytes)",
                            latencyMs = dt,
                            timestampMillis = System.currentTimeMillis()
                        )
                    } else {
                        DiagnosticCheckResult(
                            id = "dns_udp",
                            title = "DNS directo sin túnel (${dnsConfig.primaryDns} / ${dnsConfig.secondaryDns})",
                            status = DiagnosticStatus.FAILED,
                            summary = "Sin salida UDP directa desde ${dnsConfig.primaryDns}/${dnsConfig.secondaryDns} (habitual en red móvil sin saldo; al conectar usará TCP/DoH por el túnel)",
                            timestampMillis = System.currentTimeMillis()
                        )
                    }
                }
            }
            updateDiagnosticItem(dnsResult)

            // 2. DoH RFC 8484 check (In-tunnel when connected vs direct when disconnected)
            val dohResult = withContext(Dispatchers.IO) {
                val t0 = System.nanoTime()
                val query = dnsMgr.buildSampleDnsQuery("cloudflare.com")
                if (isConnected) {
                    val res = dnsMgr.resolveViaTunnelDohWithDetails(
                        queryBytes = query,
                        dnsConfig = dnsConfig,
                        engine = activeEngine,
                        bypassCache = true
                    )
                    val dt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    if (res.responseBytes != null && res.responseBytes.size >= 12) {
                        DiagnosticCheckResult(
                            id = "doh",
                            title = "DoH por túnel (RFC 8484)",
                            status = DiagnosticStatus.PASSED,
                            summary = "${res.serverLabel} (${res.responseBytes.size} bytes)",
                            latencyMs = dt,
                            timestampMillis = System.currentTimeMillis()
                        )
                    } else {
                        DiagnosticCheckResult(
                            id = "doh",
                            title = "DoH por túnel (RFC 8484)",
                            status = DiagnosticStatus.FAILED,
                            summary = "${res.errorSummary ?: "DoH no disponible"} (se usa respaldo DNS-over-TCP)",
                            timestampMillis = System.currentTimeMillis()
                        )
                    }
                } else {
                    val resp = dnsMgr.resolveViaDohDirect(query, dnsConfig.dohUrl)
                    val dt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    if (resp != null && resp.size >= 12) {
                        DiagnosticCheckResult(
                            id = "doh",
                            title = "DoH directo sin túnel (RFC 8484)",
                            status = DiagnosticStatus.PASSED,
                            summary = "DoH directo operativo (${resp.size} bytes)",
                            latencyMs = dt,
                            timestampMillis = System.currentTimeMillis()
                        )
                    } else {
                        DiagnosticCheckResult(
                            id = "doh",
                            title = "DoH directo sin túnel (RFC 8484)",
                            status = DiagnosticStatus.FAILED,
                            summary = "Sin salida directa hacia ${dnsConfig.dohUrl} (en red sin salida externa el DoH se enrutará por el túnel al conectar)",
                            timestampMillis = System.currentTimeMillis()
                        )
                    }
                }
            }
            updateDiagnosticItem(dohResult)

            // 3. Server Endpoint / Tunnel Flow probe
            val serverResult = withContext(Dispatchers.IO) {
                if (activeProfile == null) {
                    DiagnosticCheckResult(
                        id = "server_probe",
                        title = "Conectividad del servidor seleccionado",
                        status = DiagnosticStatus.FAILED,
                        summary = "Selecciona o crea un perfil para probar el endpoint.",
                        timestampMillis = System.currentTimeMillis()
                    )
                } else if (isConnected) {
                    val knownExitIp = (connectionState.value as? ConnectionState.Connected)?.exitIp
                    val ttfbProbe = dnsMgr.probeTunnelExitTtfb(activeEngine, cachedExitIp = knownExitIp)
                    if (ttfbProbe != null) {
                        val resolvedExitIp = knownExitIp ?: dnsMgr.fetchExitIpThroughTunnel(activeEngine)
                        val ipText = resolvedExitIp?.let { " · IP de salida: $it" }.orEmpty()
                        DiagnosticCheckResult(
                            id = "server_probe",
                            title = "Salida del túnel (${activeProfile.host}:${activeProfile.port})",
                            status = DiagnosticStatus.PASSED,
                            summary = "TTFB HTTP ${ttfbProbe.statusCode} sin descarga de cuerpo$ipText",
                            latencyMs = ttfbProbe.ttfbMs,
                            timestampMillis = System.currentTimeMillis()
                        )
                    } else {
                        val t0 = System.nanoTime()
                        val fallbackTcp = dnsMgr.resolveViaTunnelTcp(
                            queryBytes = dnsMgr.buildSampleDnsQuery("example.com"),
                            dnsIp = dnsConfig.primaryDns,
                            engine = activeEngine
                        )
                        val dt2 = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        if (fallbackTcp != null) {
                            DiagnosticCheckResult(
                                id = "server_probe",
                                title = "Salida del túnel (${activeProfile.host}:${activeProfile.port})",
                                status = DiagnosticStatus.PASSED,
                                summary = "Túnel TCP operativo (endpoint 204 no respondió, DNS TCP OK)",
                                latencyMs = dt2,
                                timestampMillis = System.currentTimeMillis()
                            )
                        } else {
                            DiagnosticCheckResult(
                                id = "server_probe",
                                title = "Salida del túnel (${activeProfile.host}:${activeProfile.port})",
                                status = DiagnosticStatus.FAILED,
                                summary = "El túnel conectado no devolvió tráfico de salida (${dt2} ms)",
                                timestampMillis = System.currentTimeMillis()
                            )
                        }
                    }
                } else {
                    val t0 = System.currentTimeMillis()
                    val useTls = activeProfile.protocol == TunnelProtocol.HTTPS_PROXY || activeProfile.tlsEnabled
                    if (activeProfile.protocol == TunnelProtocol.HTTP_PROXY || activeProfile.protocol == TunnelProtocol.HTTPS_PROXY) {
                        val probe = profileRepo.runHttpEndpointDiagnostic(activeProfile.id, timeoutMs = 3_500)
                        val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        probe.fold(
                            onSuccess = { outcome ->
                                val modeTag = if (useTls) "TLS + HTTP" else "TCP + HTTP (sin TLS)"
                                val payloadTag = if (outcome.hasRawPayload) "Payload crudo" else "directo"
                                DiagnosticCheckResult(
                                    id = "server_probe",
                                    title = "Endpoint ${activeProfile.host}:${activeProfile.port}",
                                    status = DiagnosticStatus.PASSED,
                                    summary = "$modeTag ($payloadTag) -> ${outcome.statusLine}",
                                    latencyMs = outcome.latencyMs,
                                    timestampMillis = System.currentTimeMillis()
                                )
                            },
                            onFailure = { err ->
                                DiagnosticCheckResult(
                                    id = "server_probe",
                                    title = "Endpoint ${activeProfile.host}:${activeProfile.port}",
                                    status = DiagnosticStatus.FAILED,
                                    summary = "${err.message ?: "Error de conexión"} (${dt} ms)",
                                    timestampMillis = System.currentTimeMillis()
                                )
                            }
                        )
                    } else {
                        val latency = probeTcpHandshakeMs(activeProfile)
                        val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        if (latency != null) {
                            profileRepo.updateLatency(activeProfile.id, latency)
                            val modeTag = if (useTls) "TCP + TLS" else "TCP directo"
                            DiagnosticCheckResult(
                                id = "server_probe",
                                title = "Endpoint ${activeProfile.host}:${activeProfile.port}",
                                status = DiagnosticStatus.PASSED,
                                summary = "Handshake $modeTag exitoso (${activeProfile.protocol.badgeCode})",
                                latencyMs = latency,
                                timestampMillis = System.currentTimeMillis()
                            )
                        } else {
                            DiagnosticCheckResult(
                                id = "server_probe",
                                title = "Endpoint ${activeProfile.host}:${activeProfile.port}",
                                status = DiagnosticStatus.FAILED,
                                summary = if (useTls) {
                                    "Timeout o certificado TLS rechazado (${dt} ms)"
                                } else {
                                    "Sin respuesta TCP en ${activeProfile.host}:${activeProfile.port} (${dt} ms)"
                                },
                                timestampMillis = System.currentTimeMillis()
                            )
                        }
                    }
                }
            }
            updateDiagnosticItem(serverResult)

            // 4. Keystore AES-GCM health
            val keystoreResult = withContext(Dispatchers.IO) {
                val ok = app.cryptoManager.isKeystoreHardwareAvailable()
                DiagnosticCheckResult(
                    id = "keystore",
                    title = "Almacén criptográfico Android Keystore",
                    status = if (ok) DiagnosticStatus.PASSED else DiagnosticStatus.FAILED,
                    summary = if (ok) "Clave AES-256-GCM verificada" else "Keystore no disponible en este entorno",
                    timestampMillis = System.currentTimeMillis()
                )
            }
            updateDiagnosticItem(keystoreResult)
        }
    }

    private fun updateDiagnosticItem(item: DiagnosticCheckResult) {
        _diagnosticResults.value = _diagnosticResults.value.map {
            if (it.id == item.id) item else it
        }
    }

    fun loadInstalledLaunchableApps() {
        if (_installedApps.value.isNotEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val pm = app.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            val apps = resolved
                .mapNotNull { info ->
                    val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                    if (pkg == app.packageName) return@mapNotNull null
                    val label = info.loadLabel(pm).toString()
                    InstalledAppInfo(pkg, label)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
            _installedApps.value = apps
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            settingsRepo.update(transform)
        }
    }

    fun importCustomBackground(uri: Uri) {
        viewModelScope.launch {
            val imported = withContext(Dispatchers.IO) {
                ThemePackManager.importThemeImage(app, uri, slotPrefix = "bg", maxDimensionPx = 1440)
            }
            imported.onSuccess { res ->
                settingsRepo.update {
                    it.copy(
                        customBackgroundPath = res.filePath,
                        customBackgroundLuminance = res.luminance,
                        customBackgroundVersion = res.version
                    )
                }
                _userMessage.value = "Fondo personalizado aplicado correctamente."
            }.onFailure { err ->
                _userMessage.value = err.message ?: "No se pudo cargar la imagen de galería."
            }
        }
    }

    fun clearCustomBackground() {
        viewModelScope.launch {
            val currentPath = settings.value.customBackgroundPath
            withContext(Dispatchers.IO) {
                ThemePackManager.clearThemeImage(app, slotPrefix = "bg", currentPath = currentPath)
            }
            settingsRepo.update {
                it.copy(
                    customBackgroundPath = null,
                    customBackgroundLuminance = 0.04f,
                    customBackgroundVersion = 0L
                )
            }
            _userMessage.value = "Fondo espacial restaurado."
        }
    }

    fun importTexture(slot: TextureSlot, uri: Uri) {
        viewModelScope.launch {
            val imported = withContext(Dispatchers.IO) {
                ThemePackManager.importThemeImage(
                    context = app,
                    uri = uri,
                    slotPrefix = slot.id,
                    maxDimensionPx = slot.maxDimensionPx
                )
            }
            imported.onSuccess { res ->
                settingsRepo.update { current ->
                    when (slot) {
                        TextureSlot.CARD -> current.copy(
                            cardTexturePath = res.filePath,
                            cardTextureVersion = res.version
                        )
                        TextureSlot.HERO_BUTTON -> current.copy(
                            heroButtonTexturePath = res.filePath,
                            heroButtonTextureVersion = res.version
                        )
                        TextureSlot.ACTION_BUTTON -> current.copy(
                            actionButtonTexturePath = res.filePath,
                            actionButtonTextureVersion = res.version
                        )
                        TextureSlot.NAV_BAR -> current.copy(
                            navBarTexturePath = res.filePath,
                            navBarTextureVersion = res.version
                        )
                    }
                }
                _userMessage.value = "Textura aplicada en ${slot.label}."
            }.onFailure { err ->
                _userMessage.value = err.message ?: "No se pudo aplicar la textura seleccionada."
            }
        }
    }

    fun clearTexture(slot: TextureSlot) {
        viewModelScope.launch {
            val currentSettings = settings.value
            val currentPath = when (slot) {
                TextureSlot.CARD -> currentSettings.cardTexturePath
                TextureSlot.HERO_BUTTON -> currentSettings.heroButtonTexturePath
                TextureSlot.ACTION_BUTTON -> currentSettings.actionButtonTexturePath
                TextureSlot.NAV_BAR -> currentSettings.navBarTexturePath
            }
            withContext(Dispatchers.IO) {
                ThemePackManager.clearThemeImage(app, slotPrefix = slot.id, currentPath = currentPath)
            }
            settingsRepo.update { current ->
                when (slot) {
                    TextureSlot.CARD -> current.copy(cardTexturePath = null, cardTextureVersion = 0L)
                    TextureSlot.HERO_BUTTON -> current.copy(heroButtonTexturePath = null, heroButtonTextureVersion = 0L)
                    TextureSlot.ACTION_BUTTON -> current.copy(actionButtonTexturePath = null, actionButtonTextureVersion = 0L)
                    TextureSlot.NAV_BAR -> current.copy(navBarTexturePath = null, navBarTextureVersion = 0L)
                }
            }
            _userMessage.value = "Textura restaurada en ${slot.label}."
        }
    }

    fun importFont(slot: FontSlot, uri: Uri) {
        viewModelScope.launch {
            val imported = withContext(Dispatchers.IO) {
                ThemePackManager.importThemeFont(app, uri, slot)
            }
            imported.onSuccess { res ->
                settingsRepo.update { current ->
                    when (slot) {
                        FontSlot.TITLE -> current.copy(
                            titleFontPath = res.filePath,
                            titleFontVersion = res.version
                        )
                        FontSlot.BODY -> current.copy(
                            bodyFontPath = res.filePath,
                            bodyFontVersion = res.version
                        )
                        FontSlot.TERMINAL -> current.copy(
                            terminalFontPath = res.filePath,
                            terminalFontVersion = res.version
                        )
                    }
                }
                _userMessage.value = "Fuente aplicada en ${slot.label}: ${res.displayName}"
            }.onFailure { err ->
                _userMessage.value = err.message ?: "No se pudo validar o cargar la fuente."
            }
        }
    }

    fun clearFont(slot: FontSlot) {
        viewModelScope.launch {
            val currentSettings = settings.value
            val currentPath = when (slot) {
                FontSlot.TITLE -> currentSettings.titleFontPath
                FontSlot.BODY -> currentSettings.bodyFontPath
                FontSlot.TERMINAL -> currentSettings.terminalFontPath
            }
            withContext(Dispatchers.IO) {
                ThemePackManager.clearThemeFont(app, slot, currentPath)
            }
            settingsRepo.update { current ->
                when (slot) {
                    FontSlot.TITLE -> current.copy(titleFontPath = null, titleFontVersion = 0L)
                    FontSlot.BODY -> current.copy(bodyFontPath = null, bodyFontVersion = 0L)
                    FontSlot.TERMINAL -> current.copy(terminalFontPath = null, terminalFontVersion = 0L)
                }
            }
            _userMessage.value = "Fuente predeterminada restaurada en ${slot.label}."
        }
    }

    fun exportThemePackage(onReadyToShare: (Uri) -> Unit) {
        viewModelScope.launch {
            val snapshot = settings.value
            val result = withContext(Dispatchers.IO) {
                ThemePackManager.exportThemePackage(app, snapshot)
            }
            result.onSuccess { file ->
                val contentUri = runCatching {
                    FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
                }.getOrNull()
                if (contentUri != null) {
                    onReadyToShare(contentUri)
                } else {
                    _userMessage.value = "No se pudo generar el enlace seguro del tema."
                }
            }.onFailure { err ->
                _userMessage.value = err.message ?: "Error al exportar el tema (.aiotheme)."
            }
        }
    }

    fun importThemePackage(uri: Uri) {
        viewModelScope.launch {
            val current = settings.value
            val result = withContext(Dispatchers.IO) {
                ThemePackManager.importThemePackage(app, uri, current)
            }
            result.onSuccess { updated ->
                settingsRepo.update { updated }
                _userMessage.value = "Paquete de tema (.aiotheme) importado y aplicado."
            }.onFailure { err ->
                _userMessage.value = err.message ?: "El archivo .aiotheme no es válido."
            }
        }
    }

    fun importCustomRabbitGif(uri: Uri) {
        viewModelScope.launch {
            val imported = withContext(Dispatchers.IO) {
                ThemePackManager.importRabbitGif(app, uri)
            }
            imported.onSuccess { res ->
                settingsRepo.update { current ->
                    current.copy(
                        customRabbitGifPath = res.filePath,
                        customRabbitGifVersion = res.version
                    )
                }
                withContext(Dispatchers.IO) {
                    ThemePackManager.deleteOtherRabbitGifs(app, keepPath = res.filePath)
                }
                _userMessage.value = "GIF animado del conejo aplicado correctamente."
            }.onFailure { err ->
                _userMessage.value = err.message ?: "El archivo seleccionado no es un GIF válido."
            }
        }
    }

    fun clearCustomRabbitGif() {
        viewModelScope.launch {
            val oldPath = settings.value.customRabbitGifPath
            settingsRepo.update {
                it.copy(
                    customRabbitGifPath = null,
                    customRabbitGifVersion = 0L
                )
            }
            withContext(Dispatchers.IO) {
                ThemePackManager.clearRabbitGif(app, oldPath)
            }
            _userMessage.value = "GIF original del conejo restaurado."
        }
    }

    fun restoreFactoryUiDefaults() {
        viewModelScope.launch {
            settingsRepo.update { it.restoreFactoryUiDefaults() }
            withContext(Dispatchers.IO) {
                ThemePackManager.clearAllThemeAssets(app)
            }
            _userMessage.value = "Aspecto visual de fábrica restaurado."
        }
    }

    fun clearLogs() {
        AppLogger.clear()
    }

    fun setConsoleLogMode(mode: ConsoleLogMode) {
        viewModelScope.launch {
            settingsRepo.update { it.copy(consoleLogMode = mode) }
        }
    }

    fun dismissSixFailureBanner() {
        _dismissedFailureSequenceKey.value = consoleFailureEvaluation.value.sequenceKey
    }

    fun refreshConsoleSessionHeader() {
        sessionHeaderRefreshTick.value = System.nanoTime()
    }

    fun formatConsoleForShare(): String = ConsoleLogProjector.formatConsoleOutput(
        sessionHeader = consoleSessionHeader.value,
        projectedEntries = projectedConsoleLogs.value,
        mode = settings.value.consoleLogMode
    )

    private fun defaultDiagnosticChecks(connected: Boolean = false): List<DiagnosticCheckResult> = listOf(
        DiagnosticCheckResult(
            "dns_udp",
            if (connected) "Resolución DNS por túnel (TCP)" else "Resolución DNS directa"
        ),
        DiagnosticCheckResult(
            "doh",
            if (connected) "DNS-over-HTTPS por túnel (RFC 8484)" else "DNS-over-HTTPS directo (RFC 8484)"
        ),
        DiagnosticCheckResult(
            "server_probe",
            if (connected) "Salida del túnel activo" else "Conectividad del servidor"
        ),
        DiagnosticCheckResult("keystore", "Android Keystore AES-256-GCM")
    )
}
