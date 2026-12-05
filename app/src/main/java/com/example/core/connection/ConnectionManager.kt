package com.example.core.connection

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import com.example.core.logger.AppLogger
import com.example.domain.models.ConnectionState
import com.example.domain.models.SshHostKeyChallenge
import com.example.domain.repositories.ProfileRepository
import com.example.domain.repositories.SettingsRepository
import com.example.engines.adapter.TransportHealthState
import com.example.engines.adapter.TunnelEngine
import com.example.engines.adapter.TunnelTransportHolder
import com.example.vpn.service.AioVpnService
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ConnectionManager(
    private val appContext: Context,
    private val settingsRepository: SettingsRepository? = null,
    private val profileRepository: ProfileRepository? = null,
    val vpnSessionCoordinator: VpnSessionCoordinator = VpnSessionCoordinator()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val transportHolder = TunnelTransportHolder(0L)

    @Volatile
    var hasValidConnectivityProvider: () -> Boolean = { true }

    @Volatile
    var onStopWatchdogRequested: (() -> Unit)? = null

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    val reconnectCoordinator: ReconnectCoordinator = ReconnectCoordinator(
        scope = scope,
        hasValidConnectivity = { hasValidConnectivityProvider() },
        shouldAutoReconnect = {
            runCatching {
                settingsRepository?.settings?.first()?.keepTryingToConnect
            }.getOrNull() ?: true
        },
        onStateUpdate = { state -> _connectionState.value = state },
        onStopWatchdog = { onStopWatchdogRequested?.invoke() }
    )

    private val _pendingHostKeyChallenge = MutableStateFlow<SshHostKeyChallenge?>(null)
    val pendingHostKeyChallenge: StateFlow<SshHostKeyChallenge?> = _pendingHostKeyChallenge.asStateFlow()

    private val _wifiProxyActivePort = MutableStateFlow<Int?>(null)
    val wifiProxyActivePort: StateFlow<Int?> = _wifiProxyActivePort.asStateFlow()

    private val _activeLocalSocksPort = MutableStateFlow<Int?>(null)
    val activeLocalSocksPort: StateFlow<Int?> = _activeLocalSocksPort.asStateFlow()

    @Volatile
    private var _activeEngine: TunnelEngine? = null
    val activeEngine: TunnelEngine?
        get() = transportHolder.currentEngine ?: _activeEngine

    @Volatile
    private var _activeDnsConfig: DnsManager.ResolvedDnsConfig? = null
    val activeDnsConfig: DnsManager.ResolvedDnsConfig?
        get() = transportHolder.currentDnsConfig ?: _activeDnsConfig

    val userRequestedStop: Boolean
        get() = reconnectCoordinator.isUserStopped

    private var hostKeyDecisionDeferred: CompletableDeferred<Boolean>? = null

    fun setActiveTunnel(
        engine: TunnelEngine?,
        dnsConfig: DnsManager.ResolvedDnsConfig?,
        epoch: Long = reconnectCoordinator.currentEpoch
    ) {
        _activeEngine = engine
        _activeDnsConfig = dnsConfig
        if (engine != null) {
            val activeGen = transportHolder.activeGeneration()
            if (activeGen.state != TransportHealthState.ACTIVE ||
                activeGen.epoch != epoch ||
                activeGen.engine !== engine
            ) {
                transportHolder.activate(engine, epoch, dnsConfig)
            }
        }
        _activeLocalSocksPort.value = engine?.getLocalSocksPort()?.takeIf { it in 1..65535 }
    }

    fun clearActiveTunnel(epoch: Long = reconnectCoordinator.currentEpoch) {
        _activeEngine = null
        _activeDnsConfig = null
        _wifiProxyActivePort.value = null
        _activeLocalSocksPort.value = null
        if (transportHolder.currentState != TransportHealthState.STOPPED) {
            transportHolder.markStopped(epoch)
        }
    }

    fun setWifiProxyActivePort(port: Int?) {
        _wifiProxyActivePort.value = port
    }

    fun setLocalSocksPort(port: Int?) {
        _activeLocalSocksPort.value = port?.takeIf { it in 1..65535 }
    }

    fun currentLocalSocksPort(): Int? {
        val state = _connectionState.value
        if (state !is ConnectionState.Connected) return null
        val gen = transportHolder.activeGeneration()
        val holderPort = if (gen.state == TransportHealthState.ACTIVE) {
            gen.engine?.getLocalSocksPort()?.takeIf { it in 1..65535 }
        } else {
            null
        }
        return holderPort
            ?: _activeLocalSocksPort.value?.takeIf { it in 1..65535 }
            ?: activeEngine?.getLocalSocksPort()?.takeIf { it in 1..65535 }
    }

    fun setState(state: ConnectionState) {
        _connectionState.value = state
    }

    fun setStateIfEpochMatches(expectedEpoch: Long, state: ConnectionState): Boolean {
        return reconnectCoordinator.runIfEpochMatches(expectedEpoch) {
            _connectionState.value = state
        }
    }

    fun reportError(message: String) {
        _connectionState.value = ConnectionState.Error(message, recoverable = true)
    }

    fun clearError() {
        if (_connectionState.value is ConnectionState.Error) {
            _connectionState.value = ConnectionState.Disconnected
        }
    }

    fun prepareVpnIntent(): Intent? = VpnService.prepare(appContext)

    suspend fun prepareAndStartVpn(profileId: String): Result<Unit> {
        val repo = profileRepository
        val requestId = if (repo != null) {
            val prep = repo.prepareProfileForVpnLocked(profileId)
            if (prep.isFailure) {
                val err = prep.exceptionOrNull()
                    ?: IllegalStateException("No se pudo preparar la sesión VPN para $profileId.")
                reportError(err.message ?: "No se pudo preparar la sesión VPN.")
                return Result.failure(err)
            }
            prep.getOrThrow()
        } else {
            vpnSessionCoordinator.registerPreparing(profileId, null)
        }
        val newEpoch = reconnectCoordinator.onExplicitConnect(profileId, "Túnel")
        AppLogger.info(TAG, "Solicitando inicio de AioVpnService para perfil $profileId (epoch=$newEpoch)")
        launchVpnServiceConnect(profileId, newEpoch, requestId)
        return Result.success(Unit)
    }

    fun startVpn(profileId: String) {
        if (profileRepository == null) {
            val requestId = vpnSessionCoordinator.registerPreparing(profileId, null)
            val newEpoch = reconnectCoordinator.onExplicitConnect(profileId, "Túnel")
            AppLogger.info(TAG, "Solicitando inicio de AioVpnService para perfil $profileId (epoch=$newEpoch)")
            launchVpnServiceConnect(profileId, newEpoch, requestId)
        } else {
            scope.launch(Dispatchers.IO) {
                prepareAndStartVpn(profileId)
            }
        }
    }

    private fun launchVpnServiceConnect(
        profileId: String,
        expectedEpoch: Long,
        sessionRequestId: String? = null
    ) {
        val intent = Intent(appContext, AioVpnService::class.java).apply {
            action = AioVpnService.ACTION_CONNECT
            putExtra(AioVpnService.EXTRA_PROFILE_ID, profileId)
            putExtra(AioVpnService.EXTRA_EXPECTED_EPOCH, expectedEpoch)
            if (sessionRequestId != null) {
                putExtra(AioVpnService.EXTRA_SESSION_REQUEST_ID, sessionRequestId)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(intent)
        } else {
            appContext.startService(intent)
        }
    }

    fun stopVpn() {
        reconnectCoordinator.onManualDisconnect("Desconectado por el usuario")
        AppLogger.info(TAG, "Solicitando desconexión de AioVpnService")
        val intent = Intent(appContext, AioVpnService::class.java).apply {
            action = AioVpnService.ACTION_DISCONNECT
        }
        appContext.startService(intent)
    }

    fun markUserStopped() {
        reconnectCoordinator.onManualDisconnect("Detenido por el usuario")
    }

    suspend fun handleUnexpectedDisconnectOrFailure(
        profileId: String?,
        profileName: String,
        reason: String,
        expectedEpoch: Long? = null,
        initialFailure: Boolean = true,
        reconnectReason: ReconnectReason = ReconnectReason.CONNECTION_FAILED,
        recoverable: Boolean = true
    ) {
        if (reconnectCoordinator.isUserStopped) {
            _connectionState.value = ConnectionState.Disconnected
            return
        }
        val isAuthFailure = !recoverable || ReconnectCoordinator.isAuthenticationFailureMessage(reason)
        if (isAuthFailure) {
            val finalReason = if (ReconnectCoordinator.isAuthenticationFailureMessage(reason)) {
                ReconnectCoordinator.SERVER_EXPIRED_MESSAGE
            } else {
                reason
            }
            reconnectCoordinator.onNonRecoverableFailure(finalReason)
            _connectionState.value = ConnectionState.Error(finalReason, recoverable = false)
            return
        }
        val keepTrying = runCatching {
            settingsRepository?.settings?.first()?.keepTryingToConnect
        }.getOrNull() ?: true

        if (!keepTrying || profileId == null) {
            _connectionState.value = ConnectionState.Error(reason, recoverable = true)
            return
        }

        reconnectCoordinator.requestReconnect(
            reason = reconnectReason,
            expectedEpoch = expectedEpoch,
            profileId = profileId,
            profileName = profileName,
            initialFailure = initialFailure
        )
    }

    suspend fun requestSshHostKeyConfirmation(challenge: SshHostKeyChallenge): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        hostKeyDecisionDeferred = deferred
        _pendingHostKeyChallenge.value = challenge
        return try {
            deferred.await()
        } finally {
            _pendingHostKeyChallenge.value = null
            hostKeyDecisionDeferred = null
        }
    }

    fun resolveHostKeyChallenge(trust: Boolean) {
        hostKeyDecisionDeferred?.complete(trust)
    }

    companion object {
        private const val TAG = "ConnectionManager"
    }
}
