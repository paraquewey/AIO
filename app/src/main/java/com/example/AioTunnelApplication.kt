package com.example

import android.app.Application
import com.example.core.connection.ConnectionManager
import com.example.core.logger.AppLogger
import com.example.core.network.AdaptiveNetworkTuner
import com.example.core.stats.StatisticsManager
import com.example.data.database.AioDatabase
import com.example.data.preferences.SettingsDataStore
import com.example.data.remote.CatalogSyncRepository
import com.example.data.remote.CatalogSyncWorker
import com.example.data.remote.GitHubCatalogPublisher
import com.example.data.security.CloudAdminConfigStore
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.SshHostKeyStore
import com.example.domain.repositories.ProfileRepository
import com.example.domain.repositories.SettingsRepository
import com.example.engines.adapter.EngineFactory
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AioTunnelApplication : Application() {
    private val appInitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var database: AioDatabase
        private set
    lateinit var cryptoManager: KeystoreCryptoManager
        private set
    lateinit var sshHostKeyStore: SshHostKeyStore
        private set
    lateinit var cloudAdminConfigStore: CloudAdminConfigStore
        private set
    lateinit var profileRepository: ProfileRepository
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var statisticsManager: StatisticsManager
        private set
    lateinit var engineFactory: EngineFactory
        private set
    lateinit var connectionManager: ConnectionManager
        private set
    lateinit var adaptiveNetworkTuner: AdaptiveNetworkTuner
        private set
    lateinit var gitHubCatalogPublisher: GitHubCatalogPublisher
        private set
    lateinit var catalogSyncRepository: CatalogSyncRepository
        private set

    override fun onCreate() {
        super.onCreate()
        database = AioDatabase.getInstance(this)
        cryptoManager = KeystoreCryptoManager(this)
        sshHostKeyStore = SshHostKeyStore(this)
        cloudAdminConfigStore = CloudAdminConfigStore(this, cryptoManager)
        settingsRepository = SettingsRepository(SettingsDataStore(this))
        profileRepository = ProfileRepository(database.tunnelProfileDao(), cryptoManager, settingsRepository)
        statisticsManager = StatisticsManager()
        engineFactory = EngineFactory(sshHostKeyStore)
        connectionManager = ConnectionManager(this, settingsRepository)
        adaptiveNetworkTuner = AdaptiveNetworkTuner(this).also { it.startObserving() }
        val catalogDnsManager = DnsManager()
        val socksPortProvider: () -> Int? = { connectionManager.currentLocalSocksPort() }
        val tunnelDnsResolver: (String) -> List<java.net.InetAddress>? = { hostname ->
            val engine = connectionManager.activeEngine
            val dnsCfg = connectionManager.activeDnsConfig
            if (engine != null && dnsCfg != null) {
                kotlinx.coroutines.runBlocking {
                    catalogDnsManager.resolveHostnameAddressesThroughTunnel(hostname, dnsCfg, engine)
                }
            } else {
                null
            }
        }
        gitHubCatalogPublisher = GitHubCatalogPublisher(
            configStore = cloudAdminConfigStore,
            socksPortProvider = socksPortProvider,
            tunnelDnsResolver = tunnelDnsResolver
        )
        catalogSyncRepository = CatalogSyncRepository(
            context = this,
            profileRepository = profileRepository,
            settingsRepository = settingsRepository,
            socksPortProvider = socksPortProvider,
            tunnelDnsResolver = tunnelDnsResolver
        )
        appInitScope.launch {
            CatalogSyncWorker.schedulePeriodicSync(this@AioTunnelApplication)
            val hardwareBack = cryptoManager.isKeystoreHardwareAvailable()
            AppLogger.info("AioApp", "AIO Tunnel VPN inicializado (Keystore AES-GCM=$hardwareBack)")
        }
    }
}
