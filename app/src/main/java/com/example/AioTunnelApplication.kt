package com.example

import android.app.Application
import com.example.core.connection.ConnectionManager
import com.example.core.connection.VpnSessionCoordinator
import com.example.core.logger.AppLogger
import com.example.core.network.AdaptiveNetworkTuner
import com.example.core.stats.StatisticsManager
import com.example.data.database.AioDatabase
import com.example.data.preferences.SettingsDataStore
import com.example.data.remote.CatalogSyncRepository
import com.example.data.remote.CatalogSyncWorker
import com.example.data.remote.GitHubCatalogPublisher
import com.example.data.security.AndroidKeystoreKeyProvider
import com.example.data.security.CloudAdminConfigStore
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.SecretKeyProvider
import com.example.data.security.SshHostKeyStore
import com.example.data.security.VaultLockCoordinator
import com.example.domain.repositories.ProfileRepository
import com.example.domain.repositories.SettingsRepository
import com.example.engines.adapter.EngineFactory
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

open class AioTunnelApplication : Application() {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var database: AioDatabase
        private set
    lateinit var vaultLockCoordinator: VaultLockCoordinator
        private set
    lateinit var vpnSessionCoordinator: VpnSessionCoordinator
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
    @Volatile
    lateinit var startupInitJob: Job
        private set

    protected open fun createSecretKeyProvider(): SecretKeyProvider = AndroidKeystoreKeyProvider()

    override fun onCreate() {
        super.onCreate()
        database = AioDatabase.getInstance(this)
        vaultLockCoordinator = VaultLockCoordinator(requireStartupReconciliation = true)
        vpnSessionCoordinator = VpnSessionCoordinator()
        cryptoManager = KeystoreCryptoManager(
            context = this,
            keyProvider = createSecretKeyProvider(),
            lockCoordinator = vaultLockCoordinator
        )
        sshHostKeyStore = SshHostKeyStore(this)
        cloudAdminConfigStore = CloudAdminConfigStore(this, cryptoManager)
        settingsRepository = SettingsRepository(
            SettingsDataStore(this) { database.tunnelProfileDao().countProfiles() > 0 }
        )
        profileRepository = ProfileRepository(
            dao = database.tunnelProfileDao(),
            cryptoManager = cryptoManager,
            settingsRepository = settingsRepository,
            lockCoordinator = vaultLockCoordinator,
            vpnSessionCoordinator = vpnSessionCoordinator
        )
        statisticsManager = StatisticsManager()
        engineFactory = EngineFactory(sshHostKeyStore)
        connectionManager = ConnectionManager(
            appContext = this,
            settingsRepository = settingsRepository,
            profileRepository = profileRepository,
            vpnSessionCoordinator = vpnSessionCoordinator
        )
        adaptiveNetworkTuner = AdaptiveNetworkTuner(this).also { it.startObserving() }
        val catalogDnsManager = DnsManager(transportHolder = connectionManager.transportHolder)
        val socksPortProvider: () -> Int? = { connectionManager.currentLocalSocksPort() }
        val tunnelDnsResolver: (String) -> List<java.net.InetAddress>? = { hostname ->
            val gen = connectionManager.transportHolder.activeGeneration()
            val engine = if (gen.state == com.example.engines.adapter.TransportHealthState.ACTIVE) gen.engine else null
            val dnsCfg = gen.dnsConfig ?: connectionManager.activeDnsConfig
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
        startupInitJob = applicationScope.launch(Dispatchers.IO) {
            profileRepository.runStartupVaultReconciliation()
        }
        CatalogSyncWorker.schedulePeriodicSync(this)

        AppLogger.info("AioApp", "AIO Tunnel VPN inicializado (Keystore AES-GCM=${cryptoManager.isKeystoreHardwareAvailable()})")
    }

    fun retryStartupReconciliation(): Job {
        val job = applicationScope.launch(Dispatchers.IO) {
            profileRepository.retryStartupReconciliation()
        }
        startupInitJob = job
        return job
    }
}
