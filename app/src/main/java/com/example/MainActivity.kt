package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.core.config.AppBuildMode
import com.example.domain.models.ConnectionState
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.presentation.analysis.AnalysisScreen
import com.example.presentation.components.SpaceGlassBackground
import com.example.presentation.components.SshHostKeyDialog
import com.example.presentation.components.TexturedNavContainer
import com.example.presentation.configs.ConfigsScreen
import com.example.presentation.configs.ProfileEditorScreen
import com.example.presentation.dashboard.DashboardScreen
import com.example.presentation.diagnostics.DiagnosticsScreen
import com.example.presentation.navigation.AioRoute
import com.example.presentation.servers.AppUpdateDialog
import com.example.presentation.servers.ServersScreen
import com.example.presentation.settings.AboutAppSettingsScreen
import com.example.presentation.settings.NetworkResilienceSettingsScreen
import com.example.presentation.settings.SecuritySettingsScreen
import com.example.presentation.settings.SettingsScreen
import com.example.presentation.settings.SharingBackgroundSettingsScreen
import com.example.presentation.settings.UiCustomizationScreen
import com.example.presentation.settings.checkIgnoringBatteryOptimizations
import com.example.presentation.settings.launchBatteryOptimizationSettings
import com.example.presentation.state.MainViewModel
import com.example.ui.theme.AioTunnelTheme
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.computeEffectiveBackgroundLuminance

private data class TopLevelDestination(
    val route: AioRoute,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AioTunnelAppRoot()
        }
    }
}

@Composable
fun AioTunnelAppRoot(viewModel: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val isSettingsHydrated by viewModel.isSettingsHydrated.collectAsStateWithLifecycle()
    val isInitialClientSyncing by viewModel.isInitialClientSyncing.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val hostKeyChallenge by viewModel.pendingHostKeyChallenge.collectAsStateWithLifecycle()
    val pendingAppUpdate by viewModel.pendingAppUpdate.collectAsStateWithLifecycle()
    val userMessage by viewModel.userMessage.collectAsStateWithLifecycle()

    var isIgnoringBatteryOpt by remember { mutableStateOf(checkIgnoringBatteryOptimizations(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = checkIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    var pendingProfileIdForVpn by remember { mutableStateOf<String?>(null) }
    var pendingInstallApkUri by remember { mutableStateOf<Uri?>(null) }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val uri = pendingInstallApkUri
        pendingInstallApkUri = null
        if (uri != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls())) {
            launchApkInstallIntent(context, uri) { msg -> viewModel.postMessage(msg) }
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val profileId = pendingProfileIdForVpn
        pendingProfileIdForVpn = null
        if (result.resultCode == Activity.RESULT_OK && profileId != null) {
            viewModel.startVpnConnection(profileId)
        } else {
            viewModel.postMessage("Permiso VPN del sistema denegado por el usuario.")
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Foreground VPN service works regardless, though persistent status notification requires grant on API 33+
    }

    LaunchedEffect(userMessage) {
        userMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeMessage()
        }
    }

    val selectedProfile = remember(profiles, settings.selectedProfileId) {
        profiles.firstOrNull { it.id == settings.selectedProfileId } ?: profiles.firstOrNull()
    }

    val startOrStopVpn = {
        if (connectionState.isActiveOrTransitioning) {
            viewModel.stopVpnConnection()
        } else {
            val target = selectedProfile
            if (target == null) {
                viewModel.postMessage(
                    if (AppBuildMode.isAdminMode) {
                        "Crea o importa un perfil antes de conectar."
                    } else {
                        "Sincroniza el catálogo de servidores antes de conectar."
                    }
                )
            } else if (!target.protocol.isSupportedSsh) {
                viewModel.postMessage(
                    "El perfil '${target.name}' (${target.effectiveProtocolLabel()}) usa un protocolo legado retirado. Edítalo y guárdalo como SSH válido."
                )
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    pendingProfileIdForVpn = target.id
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    viewModel.startVpnConnection(target.id)
                }
            }
        }
    }

    val isAdminMode = AppBuildMode.isAdminMode
    val topDestinations = remember(isAdminMode) {
        buildList {
            add(TopLevelDestination(AioRoute.Home, "Inicio", Icons.Filled.Home, Icons.Outlined.Home, "nav_home"))
            add(TopLevelDestination(AioRoute.Servers, "Servidores", Icons.Filled.Dns, Icons.Outlined.Dns, "nav_servers"))
            if (isAdminMode) {
                add(TopLevelDestination(AioRoute.Configs, "Perfiles", Icons.Filled.Tune, Icons.Outlined.Tune, "nav_configs"))
            }
            add(TopLevelDestination(AioRoute.Analysis, "Análisis", Icons.Filled.Analytics, Icons.Outlined.Analytics, "nav_analysis"))
            add(TopLevelDestination(AioRoute.Settings, "Ajustes", Icons.Filled.Settings, Icons.Outlined.Settings, "nav_settings"))
        }
    }

    val hasCustomBg = !settings.customBackgroundPath.isNullOrBlank()
    val effectiveLuminance = remember(
        hasCustomBg,
        settings.customBackgroundLuminance,
        settings.backgroundDimmerAlpha,
        settings.useLightTheme
    ) {
        computeEffectiveBackgroundLuminance(
            hasCustomBg = hasCustomBg,
            rawBgLuminance = settings.customBackgroundLuminance,
            dimmerAlpha = settings.backgroundDimmerAlpha,
            useLightTheme = settings.useLightTheme
        )
    }
    val primaryAccent = Color(settings.primaryAccentArgb)

    AioTunnelTheme(
        useLightTheme = settings.useLightTheme,
        primaryAccent = primaryAccent,
        fontColorMode = settings.fontColorMode,
        effectiveBackgroundLuminance = effectiveLuminance,
        hasCustomBackground = hasCustomBg,
        cardTexturePath = settings.cardTexturePath,
        cardTextureMode = settings.cardTextureMode,
        cardTextureAlpha = settings.cardTextureAlpha,
        cardTextureVersion = settings.cardTextureVersion,
        heroButtonTexturePath = settings.heroButtonTexturePath,
        heroButtonTextureAlpha = settings.heroButtonTextureAlpha,
        heroButtonTextureVersion = settings.heroButtonTextureVersion,
        actionButtonTexturePath = settings.actionButtonTexturePath,
        actionButtonTextureAlpha = settings.actionButtonTextureAlpha,
        actionButtonTextureVersion = settings.actionButtonTextureVersion,
        navBarTexturePath = settings.navBarTexturePath,
        navBarTextureAlpha = settings.navBarTextureAlpha,
        navBarTextureVersion = settings.navBarTextureVersion,
        customRabbitGifPath = settings.customRabbitGifPath,
        customRabbitGifVersion = settings.customRabbitGifVersion,
        titleFontPath = settings.titleFontPath,
        titleFontScale = settings.titleFontScale,
        titleFontVersion = settings.titleFontVersion,
        bodyFontPath = settings.bodyFontPath,
        bodyFontScale = settings.bodyFontScale,
        bodyFontVersion = settings.bodyFontVersion,
        terminalFontPath = settings.terminalFontPath,
        terminalFontScale = settings.terminalFontScale,
        terminalFontVersion = settings.terminalFontVersion,
        onFontWarning = { warning -> viewModel.postMessage(warning) }
    ) {
        val navController = rememberNavController()
        val backStackEntry by navController.currentBackStackEntryAsState()
        val currentDestination = backStackEntry?.destination
        val isSubScreen = currentDestination?.hasRoute<AioRoute.ProfileEditor>() == true ||
            currentDestination?.hasRoute<AioRoute.Diagnostics>() == true ||
            currentDestination?.hasRoute<AioRoute.UiCustomization>() == true ||
            currentDestination?.hasRoute<AioRoute.NetworkSettings>() == true ||
            currentDestination?.hasRoute<AioRoute.SharingBackgroundSettings>() == true ||
            currentDestination?.hasRoute<AioRoute.SecuritySettings>() == true ||
            currentDestination?.hasRoute<AioRoute.AboutSettings>() == true

        val navigateTopLevel: (AioRoute) -> Unit = { route ->
            navController.navigate(route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }

        val uiStyle = LocalAioUiStyle.current
        val navBarColor = uiStyle.cardElevatedColor
        val activeAccent = MaterialTheme.colorScheme.primary

        SpaceGlassBackground(
            isConnected = connectionState is ConnectionState.Connected,
            useLightTheme = settings.useLightTheme,
            customBackgroundPath = settings.customBackgroundPath,
            customBackgroundVersion = settings.customBackgroundVersion,
            backgroundDimmerAlpha = settings.backgroundDimmerAlpha,
            backgroundBlurRadiusDp = settings.backgroundBlurRadiusDp,
            primaryAccent = activeAccent,
            modifier = Modifier.fillMaxSize()
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val useNavRail = maxWidth >= 600.dp

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onBackground,
                    contentWindowInsets = WindowInsets.safeDrawing,
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        if (!useNavRail && !isSubScreen) {
                            TexturedNavContainer(backgroundColor = navBarColor) {
                                NavigationBar(
                                    windowInsets = WindowInsets.navigationBars,
                                    containerColor = Color.Transparent,
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                ) {
                                    topDestinations.forEach { dest ->
                                        val selected = currentDestination?.hasRoute(dest.route::class) == true
                                        NavigationBarItem(
                                            selected = selected,
                                            onClick = { navigateTopLevel(dest.route) },
                                            icon = {
                                                Icon(
                                                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                    contentDescription = dest.label
                                                )
                                            },
                                            label = { Text(dest.label, maxLines = 1) },
                                            colors = NavigationBarItemDefaults.colors(
                                                selectedIconColor = SpaceEmerald,
                                                selectedTextColor = SpaceEmerald,
                                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                                indicatorColor = activeAccent.copy(alpha = 0.22f)
                                            ),
                                            modifier = Modifier.testTag(dest.testTag)
                                        )
                                    }
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        if (useNavRail && !isSubScreen) {
                            TexturedNavContainer(backgroundColor = navBarColor) {
                                NavigationRail(
                                    containerColor = Color.Transparent,
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                ) {
                                    topDestinations.forEach { dest ->
                                        val selected = currentDestination?.hasRoute(dest.route::class) == true
                                        NavigationRailItem(
                                            selected = selected,
                                            onClick = { navigateTopLevel(dest.route) },
                                            icon = {
                                                Icon(
                                                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                    contentDescription = dest.label
                                                )
                                            },
                                            label = { Text(dest.label) },
                                            colors = NavigationRailItemDefaults.colors(
                                                selectedIconColor = SpaceEmerald,
                                                selectedTextColor = SpaceEmerald,
                                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                                indicatorColor = activeAccent.copy(alpha = 0.22f)
                                            ),
                                            modifier = Modifier.testTag(dest.testTag)
                                        )
                                    }
                                }
                            }
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            NavHost(
                                navController = navController,
                                startDestination = AioRoute.Home
                            ) {
                                composable<AioRoute.Home> {
                                     val statistics by viewModel.statistics.collectAsStateWithLifecycle()
                                     val isRefreshingExitIp by viewModel.isRefreshingExitIp.collectAsStateWithLifecycle()
                                     val isInitialClientSyncing by viewModel.isInitialClientSyncing.collectAsStateWithLifecycle()
                                     val catalogSyncError by viewModel.catalogSyncError.collectAsStateWithLifecycle()
                                     val logs by viewModel.logs.collectAsStateWithLifecycle()
                                     val projectedLogs by viewModel.projectedConsoleLogs.collectAsStateWithLifecycle()
                                     val sessionHeader by viewModel.consoleSessionHeader.collectAsStateWithLifecycle()
                                     val showSixFailureBanner by viewModel.showSixFailureBanner.collectAsStateWithLifecycle()
                                     val failureEval by viewModel.consoleFailureEvaluation.collectAsStateWithLifecycle()
                                     DashboardScreen(
                                         connectionState = connectionState,
                                         profiles = profiles,
                                         selectedProfile = selectedProfile,
                                         sessionDurationSeconds = statistics.sessionDurationSeconds,
                                         isRefreshingExitIp = isRefreshingExitIp,
                                         onToggleConnection = startOrStopVpn,
                                         onSelectProfile = { id -> viewModel.selectProfile(id) },
                                         onRefreshExitIp = { viewModel.refreshExitIp() },
                                         onOpenServers = { navigateTopLevel(AioRoute.Servers) },
                                         onOpenCreateConfig = {
                                             if (isAdminMode) navController.navigate(AioRoute.ProfileEditor(null))
                                         },
                                         onOpenConsole = { navController.navigate(AioRoute.Diagnostics) },
                                         onDismissError = { viewModel.clearConnectionError() },
                                         isAdminMode = isAdminMode,
                                         isInitialClientSyncing = isInitialClientSyncing,
                                         catalogSyncError = catalogSyncError,
                                         logs = logs,
                                         projectedLogs = projectedLogs,
                                         consoleLogMode = settings.consoleLogMode,
                                         consoleSessionHeader = sessionHeader,
                                         showSixFailureBanner = showSixFailureBanner,
                                         isAuthFailureBanner = failureEval.lastFailureWasAuth,
                                         onConsoleLogModeChange = { mode -> viewModel.setConsoleLogMode(mode) },
                                         onDismissSixFailureBanner = { viewModel.dismissSixFailureBanner() },
                                         onClearLogs = { viewModel.clearLogs() },
                                         onNotify = { viewModel.postMessage(it) }
                                     )
                                 }
                                composable<AioRoute.Servers> {
                                    val isMeasuringLatency by viewModel.isMeasuringLatency.collectAsStateWithLifecycle()
                                    val cloudAdminConfig by viewModel.cloudAdminConfig.collectAsStateWithLifecycle()
                                    val isSyncingCatalog by viewModel.isSyncingCatalog.collectAsStateWithLifecycle()
                                    val isPublishingCatalog by viewModel.isPublishingCatalog.collectAsStateWithLifecycle()
                                    val catalogSyncError by viewModel.catalogSyncError.collectAsStateWithLifecycle()
                                    ServersScreen(
                                        profiles = profiles,
                                        selectedProfileId = selectedProfile?.id,
                                        isMeasuringLatency = isMeasuringLatency,
                                        onSelectProfile = { id ->
                                            viewModel.selectProfile(id)
                                            navigateTopLevel(AioRoute.Home)
                                        },
                                        onToggleFavorite = { viewModel.toggleFavorite(it) },
                                        onProbeAllVisible = { visibleIds ->
                                            viewModel.probeServersHealth(targetProfileIds = visibleIds, autoSelectBest = false)
                                        },
                                        onSelectBestServer = { viewModel.selectBestWorkingServer() },
                                        onAddProfile = {
                                            if (isAdminMode) navController.navigate(AioRoute.ProfileEditor(null))
                                        },
                                        isAdminMode = isAdminMode,
                                        cloudAdminConfig = cloudAdminConfig,
                                        catalogVersion = settings.lastCatalogVersion.toInt(),
                                        catalogAnnouncement = settings.lastCatalogAnnouncement,
                                        isSyncingCatalog = isSyncingCatalog,
                                        isPublishingCatalog = isPublishingCatalog,
                                        catalogSyncError = catalogSyncError,
                                        onDismissCatalogSyncError = { viewModel.dismissCatalogSyncError() },
                                        onSaveCloudConfig = { viewModel.saveCloudAdminConfig(it) },
                                        onPublishCatalog = { announcement, update, onlyWorking ->
                                            viewModel.publishCatalogToGitHub(announcement, update, onlyWorking)
                                        },
                                        onBuildOfflineCatalogJson = { announcement, update, onlyWorking, onReady ->
                                            viewModel.buildOfflineCatalogJson(announcement, update, onlyWorking, onReady)
                                        },
                                        onSyncCatalog = { viewModel.syncRemoteCatalog(forceNetworkCheck = true) },
                                        onNotify = { viewModel.postMessage(it) }
                                    )
                                }
                                if (isAdminMode) {
                                    composable<AioRoute.Configs> {
                                        ConfigsScreen(
                                            profiles = profiles,
                                            onCreateNew = { navController.navigate(AioRoute.ProfileEditor(null)) },
                                            onEditProfile = { id -> navController.navigate(AioRoute.ProfileEditor(id)) },
                                            onDuplicateProfile = { id -> viewModel.duplicateProfile(id) },
                                            onDeleteProfile = { id -> viewModel.deleteProfile(id) },
                                            onImportRawText = { text -> viewModel.importConfigurations(text) },
                                            onBuildExportJson = { ids, inc -> viewModel.buildExportJson(ids, inc) },
                                            onExportUri = { profile -> viewModel.exportProfileUri(profile) },
                                            onShowMessage = { msg -> viewModel.postMessage(msg) }
                                        )
                                    }
                                }
                                composable<AioRoute.Analysis> {
                                    val speedTestState by viewModel.speedTestState.collectAsStateWithLifecycle()
                                    val stabilityState by viewModel.stabilityState.collectAsStateWithLifecycle()
                                    val portScannerState by viewModel.portScannerState.collectAsStateWithLifecycle()
                                    val dnsLeakReport by viewModel.dnsLeakReport.collectAsStateWithLifecycle()
                                    AnalysisScreen(
                                        connectionState = connectionState,
                                        selectedProfile = selectedProfile,
                                        speedTestState = speedTestState,
                                        stabilityState = stabilityState,
                                        portScannerState = portScannerState,
                                        dnsLeakReport = dnsLeakReport,
                                        onRunSpeedTest = { viewModel.runSpeedAndBurstTest() },
                                        onRunStabilityTest = { viewModel.runStabilityAndJitterTest(selectedProfile) },
                                        onRunPortScan = { rawHost -> viewModel.runBugHostPortScan(rawHost) },
                                        onRunDnsAudit = { viewModel.runDnsLeakAndIpAudit(selectedProfile) },
                                        isAdminMode = isAdminMode
                                    )
                                }
                                composable<AioRoute.Diagnostics> {
                                    val diagnosticResults by viewModel.diagnosticResults.collectAsStateWithLifecycle()
                                    val logs by viewModel.logs.collectAsStateWithLifecycle()
                                    val projectedLogs by viewModel.projectedConsoleLogs.collectAsStateWithLifecycle()
                                    val sessionHeader by viewModel.consoleSessionHeader.collectAsStateWithLifecycle()
                                    val showSixFailureBanner by viewModel.showSixFailureBanner.collectAsStateWithLifecycle()
                                    val failureEval by viewModel.consoleFailureEvaluation.collectAsStateWithLifecycle()
                                    val knownHosts by viewModel.knownHostKeys.collectAsStateWithLifecycle()
                                    LaunchedEffect(Unit) {
                                        viewModel.refreshConsoleSessionHeader()
                                    }
                                    DiagnosticsScreen(
                                        checks = diagnosticResults,
                                        logs = logs,
                                        knownHosts = knownHosts,
                                        connectionState = connectionState,
                                        onRunDiagnostics = { viewModel.runFullDiagnostics(selectedProfile) },
                                        onClearLogs = { viewModel.clearLogs() },
                                        onRemoveKnownHost = { host, port -> viewModel.removeKnownHost(host, port) },
                                        onNotify = { viewModel.postMessage(it) },
                                        onBack = { navController.popBackStack() },
                                        isAdminMode = isAdminMode,
                                        projectedLogs = projectedLogs,
                                        consoleLogMode = settings.consoleLogMode,
                                        consoleSessionHeader = sessionHeader,
                                        showSixFailureBanner = showSixFailureBanner,
                                        isAuthFailureBanner = failureEval.lastFailureWasAuth,
                                        onConsoleLogModeChange = { mode -> viewModel.setConsoleLogMode(mode) },
                                        onDismissSixFailureBanner = { viewModel.dismissSixFailureBanner() },
                                        onSwitchServer = {
                                            navController.popBackStack()
                                            navigateTopLevel(AioRoute.Servers)
                                        }
                                    )
                                }
                                composable<AioRoute.Settings> {
                                    val wifiProxyActivePort by viewModel.wifiProxyActivePort.collectAsStateWithLifecycle()
                                    val adaptiveTuning by viewModel.adaptiveTuningState.collectAsStateWithLifecycle()
                                    val knownHosts by viewModel.knownHostKeys.collectAsStateWithLifecycle()
                                    SettingsScreen(
                                        settings = settings,
                                        wifiProxyActivePort = wifiProxyActivePort,
                                        adaptiveTuning = adaptiveTuning,
                                        knownHostsCount = knownHosts.size,
                                        onUpdateSettings = { viewModel.updateSettings(it) },
                                        onOpenUiCustomization = { navController.navigate(AioRoute.UiCustomization) },
                                        onOpenNetworkSettings = { navController.navigate(AioRoute.NetworkSettings) },
                                        onOpenSharingBackgroundSettings = { navController.navigate(AioRoute.SharingBackgroundSettings) },
                                        onOpenSecuritySettings = { navController.navigate(AioRoute.SecuritySettings) },
                                        onOpenAboutSettings = { navController.navigate(AioRoute.AboutSettings) },
                                        onShowMessage = { viewModel.postMessage(it) }
                                    )
                                }
                                composable<AioRoute.UiCustomization> {
                                    UiCustomizationScreen(
                                        settings = settings,
                                        onUpdateSettings = { viewModel.updateSettings(it) },
                                        onPickCustomBackground = { uri -> viewModel.importCustomBackground(uri) },
                                        onResetCustomBackground = { viewModel.clearCustomBackground() },
                                        onPickCustomRabbitGif = { uri -> viewModel.importCustomRabbitGif(uri) },
                                        onResetCustomRabbitGif = { viewModel.clearCustomRabbitGif() },
                                        onImportTexture = { slot, uri -> viewModel.importTexture(slot, uri) },
                                        onClearTexture = { slot -> viewModel.clearTexture(slot) },
                                        onImportFont = { slot, uri -> viewModel.importFont(slot, uri) },
                                        onClearFont = { slot -> viewModel.clearFont(slot) },
                                        onExportThemePackage = { onReady -> viewModel.exportThemePackage(onReady) },
                                        onImportThemePackage = { uri -> viewModel.importThemePackage(uri) },
                                        onRestoreFactoryDefaults = { viewModel.restoreFactoryUiDefaults() },
                                        onBack = { navController.popBackStack() }
                                    )
                                }
                                composable<AioRoute.NetworkSettings> {
                                    NetworkResilienceSettingsScreen(
                                        settings = settings,
                                        onUpdateSettings = { viewModel.updateSettings(it) },
                                        onBack = { navController.popBackStack() }
                                    )
                                }
                                composable<AioRoute.SharingBackgroundSettings> {
                                    val wifiProxyActivePort by viewModel.wifiProxyActivePort.collectAsStateWithLifecycle()
                                    SharingBackgroundSettingsScreen(
                                        settings = settings,
                                        wifiProxyActivePort = wifiProxyActivePort,
                                        onUpdateSettings = { viewModel.updateSettings(it) },
                                        onShowMessage = { viewModel.postMessage(it) },
                                        onBack = { navController.popBackStack() }
                                    )
                                }
                                composable<AioRoute.SecuritySettings> {
                                    val keystoreAvailable by viewModel.keystoreHardwareAvailable.collectAsStateWithLifecycle()
                                    val knownHosts by viewModel.knownHostKeys.collectAsStateWithLifecycle()
                                    SecuritySettingsScreen(
                                        settings = settings,
                                        keystoreAvailable = keystoreAvailable,
                                        knownHosts = knownHosts,
                                        onUpdateSettings = { viewModel.updateSettings(it) },
                                        onRemoveKnownHost = { host, port -> viewModel.removeKnownHost(host, port) },
                                        onClearKnownHosts = { viewModel.clearAllKnownHosts() },
                                        onBack = { navController.popBackStack() },
                                        isAdminMode = isAdminMode
                                    )
                                }
                                composable<AioRoute.AboutSettings> {
                                    AboutAppSettingsScreen(
                                        onBack = { navController.popBackStack() }
                                    )
                                }
                                if (isAdminMode) {
                                    composable<AioRoute.ProfileEditor> { entry ->
                                        val args = entry.toRoute<AioRoute.ProfileEditor>()
                                        val existing = profiles.firstOrNull { it.id == args.profileId }
                                        val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()
                                        val secretsLoadState by produceState<SecretsLoadState>(
                                            initialValue = if (args.profileId == null) {
                                                SecretsLoadState.Loaded(ProfileSecrets(), hasStoredVaultEntry = false)
                                            } else {
                                                SecretsLoadState.Loading
                                            },
                                            key1 = args.profileId
                                        ) {
                                            value = if (args.profileId == null) {
                                                SecretsLoadState.Loaded(ProfileSecrets(), hasStoredVaultEntry = false)
                                            } else {
                                                viewModel.loadSecretsStateForEditorAsync(args.profileId)
                                            }
                                        }
                                        val editorScope = rememberCoroutineScope()
                                        var isSaving by remember(args.profileId) { mutableStateOf(false) }
                                        var saveErrorMessage by remember(args.profileId) { mutableStateOf<String?>(null) }

                                        ProfileEditorScreen(
                                            existingProfile = existing,
                                            existingSecrets = (secretsLoadState as? SecretsLoadState.Loaded)?.secrets ?: ProfileSecrets(),
                                            secretsLoadState = secretsLoadState,
                                            expectedProfileId = args.profileId,
                                            isSaving = isSaving,
                                            saveErrorMessage = saveErrorMessage,
                                            appSettings = settings,
                                            installedApps = installedApps,
                                            onLoadInstalledApps = { viewModel.loadInstalledLaunchableApps() },
                                            onSave = { profile, secrets ->
                                                if (!isSaving) {
                                                    isSaving = true
                                                    saveErrorMessage = null
                                                    editorScope.launch(Dispatchers.Main.immediate) {
                                                        val res = viewModel.saveProfileAndAwait(profile, secrets)
                                                        withContext(Dispatchers.Main.immediate) {
                                                            isSaving = false
                                                            if (res.isSuccess) {
                                                                navController.popBackStack()
                                                            } else {
                                                                saveErrorMessage = res.exceptionOrNull()?.message
                                                                    ?: "No se pudieron guardar las credenciales."
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            onSaveRequest = { profile, secretsToPersist, allowClearExisting ->
                                                if (!isSaving) {
                                                    isSaving = true
                                                    saveErrorMessage = null
                                                    editorScope.launch(Dispatchers.Main.immediate) {
                                                        val res = viewModel.saveProfileAndAwait(
                                                            profile = profile,
                                                            secrets = secretsToPersist,
                                                            allowClearExistingSecrets = allowClearExisting
                                                        )
                                                        withContext(Dispatchers.Main.immediate) {
                                                            isSaving = false
                                                            if (res.isSuccess) {
                                                                navController.popBackStack()
                                                            } else {
                                                                saveErrorMessage = res.exceptionOrNull()?.message
                                                                    ?: "No se pudieron guardar las credenciales."
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            onBack = { navController.popBackStack() }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                hostKeyChallenge?.let { challenge ->
                    SshHostKeyDialog(
                        challenge = challenge,
                        onTrust = { viewModel.resolveHostKeyChallenge(true) },
                        onReject = { viewModel.resolveHostKeyChallenge(false) }
                    )
                }

                pendingAppUpdate?.let { update ->
                    val apkDownloadProgress by viewModel.apkDownloadProgress.collectAsStateWithLifecycle()
                    AppUpdateDialog(
                        update = update,
                        downloadProgress = apkDownloadProgress,
                        onDownloadAndInstall = {
                            viewModel.downloadAndPrepareApkUpdate(update.apkUrl) { apkUri ->
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                                    !context.packageManager.canRequestPackageInstalls()
                                ) {
                                    pendingInstallApkUri = apkUri
                                    val permIntent = Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    viewModel.postMessage("Concede permiso de instalación de aplicaciones para completar la actualización.")
                                    unknownSourcesLauncher.launch(permIntent)
                                } else {
                                    launchApkInstallIntent(context, apkUri) { msg ->
                                        viewModel.postMessage(msg)
                                    }
                                }
                            }
                        },
                        onDismissLater = { viewModel.dismissPendingUpdate(update.latestVersionCode) }
                    )
                }

                val showFirstLaunchBatteryPrompt = isSettingsHydrated &&
                    !settings.hasSeenBatteryOptimizationPrompt &&
                    !isIgnoringBatteryOpt &&
                    !isInitialClientSyncing &&
                    hostKeyChallenge == null &&
                    pendingAppUpdate == null

                if (showFirstLaunchBatteryPrompt) {
                    AlertDialog(
                        onDismissRequest = { viewModel.markBatteryOptimizationPromptShown() },
                        title = {
                            Text("Ejecución en segundo plano")
                        },
                        text = {
                            Text(
                                "Para evitar que Android cierre el túnel VPN con la pantalla apagada, " +
                                    "te recomendamos permitir la ejecución sin restricciones de batería."
                            )
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    viewModel.markBatteryOptimizationPromptShown()
                                    launchBatteryOptimizationSettings(context)
                                },
                                modifier = Modifier.testTag("battery_opt_prompt_confirm_button")
                            ) {
                                Text("Configurar ahora")
                            }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = { viewModel.markBatteryOptimizationPromptShown() },
                                modifier = Modifier.testTag("battery_opt_prompt_dismiss_button")
                            ) {
                                Text("Ahora no")
                            }
                        }
                    )
                }
            }
        }
    }
}

private fun launchApkInstallIntent(
    context: Context,
    apkUri: Uri,
    onError: (String) -> Unit
) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure { err ->
        onError(err.message ?: "No se pudo iniciar el instalador del paquete.")
    }
}
