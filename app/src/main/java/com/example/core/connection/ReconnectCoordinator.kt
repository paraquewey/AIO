package com.example.core.connection

import com.example.core.logger.AppLogger
import com.example.domain.models.ConnectionState
import com.example.engines.adapter.MonotonicClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

enum class ReconnectReason {
    TRANSPORT_DEAD,
    NETWORK_LOST,
    NETWORK_CHANGED,
    TRAFFIC_STALL_TIMEOUT,
    CONNECTION_FAILED,
    MANUAL_RETRY
}

sealed interface ReconnectOutcome {
    data object Restored : ReconnectOutcome
    data class Failed(val reason: String, val recoverable: Boolean = true) : ReconnectOutcome
    data object PausedNoNetwork : ReconnectOutcome
    data object Aborted : ReconnectOutcome
}

/**
 * Single source of truth for tunnel lifecycle epochs, exponential backoff + jitter,
 * network-loss pause/resume, single-flight reconnect scheduling, and stale callback rejection.
 */
class ReconnectCoordinator(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    val lifecycleMutex: Mutex = Mutex(),
    private val clockMs: () -> Long = { MonotonicClock.elapsedRealtimeMs() },
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val jitterProvider: (Long) -> Long = { base ->
        if (base <= 0L) 0L else Random.nextLong(0L, (base / 5L).coerceIn(50L, 1_000L))
    },
    private val hasValidConnectivity: () -> Boolean = { true },
    private val shouldAutoReconnect: suspend () -> Boolean = { true },
    private val onStateUpdate: (ConnectionState) -> Unit = {},
    private val onStopWatchdog: () -> Unit = {},
    val maxRetryAttempts: Int = MAX_RETRY_ATTEMPTS
) {
    private val coordinatorLock = Any()
    private val epochCounter = AtomicLong(0L)
    private val userStopped = AtomicBoolean(false)
    private val networkAvailable = AtomicBoolean(true)
    private val awaitingNetworkResume = AtomicBoolean(false)

    private var reconnectJob: Job? = null
    private var consecutiveFailures: Int = 0
    private var activeProfileId: String? = null
    private var activeProfileName: String = "Túnel"

    @Volatile
    private var lastRestoredEpoch: Long = -1L

    @Volatile
    private var lastRestoredAtMs: Long = 0L

    @Volatile
    private var awaitingStableDataPlaneAfterRestore: Boolean = false

    @Volatile
    private var reconnectExecutor: (suspend (profileId: String, profileName: String, attempt: Int, newEpoch: Long, reason: ReconnectReason) -> ReconnectOutcome)? = null

    val currentEpoch: Long
        get() = epochCounter.get()

    val isUserStopped: Boolean
        get() = userStopped.get()

    val isReconnecting: Boolean
        get() = synchronized(coordinatorLock) { reconnectJob?.isActive == true }

    val isAwaitingNetworkResume: Boolean
        get() = awaitingNetworkResume.get()

    val currentConsecutiveFailures: Int
        get() = synchronized(coordinatorLock) { consecutiveFailures }

    fun registerExecutor(
        executor: (suspend (profileId: String, profileName: String, attempt: Int, newEpoch: Long, reason: ReconnectReason) -> ReconnectOutcome)?
    ) {
        reconnectExecutor = executor
    }

    fun isEpochCurrent(epoch: Long): Boolean = epochCounter.get() == epoch

    fun runIfEpochMatches(expectedEpoch: Long, block: () -> Unit): Boolean {
        val current = epochCounter.get()
        if (expectedEpoch != current) {
            AppLogger.info(
                TAG,
                "STALE_EPOCH_CALLBACK_IGNORED expected=$expectedEpoch current=$current"
            )
            return false
        }
        block()
        return true
    }

    /**
     * Starts a fresh explicit user connection: clears user-stop, resets failure counters,
     * cancels any pending reconnect loop, and returns a brand-new monotonic epoch.
     */
    fun onExplicitConnect(profileId: String, profileName: String): Long {
        val nextEpoch: Long
        synchronized(coordinatorLock) {
            userStopped.set(false)
            awaitingNetworkResume.set(false)
            awaitingStableDataPlaneAfterRestore = false
            consecutiveFailures = 0
            activeProfileId = profileId
            activeProfileName = profileName
            reconnectJob?.cancel()
            reconnectJob = null
            nextEpoch = epochCounter.incrementAndGet()
        }
        AppLogger.info(TAG, "EXPLICIT_CONNECT epoch=$nextEpoch profile=$profileName")
        return nextEpoch
    }

    /**
     * Marks an unexpected manual stop or VPN revocation: stops future reconnects immediately,
     * cancels any pending reconnect job, stops watchdogs, and advances epoch so stale callbacks are ignored.
     */
    fun onManualDisconnect(reason: String = "Desconectado por el usuario"): Long {
        val nextEpoch: Long
        synchronized(coordinatorLock) {
            userStopped.set(true)
            awaitingNetworkResume.set(false)
            awaitingStableDataPlaneAfterRestore = false
            consecutiveFailures = 0
            reconnectJob?.cancel()
            reconnectJob = null
            nextEpoch = epochCounter.incrementAndGet()
        }
        onStopWatchdog()
        AppLogger.info(TAG, "MANUAL_DISCONNECT epoch=$nextEpoch ($reason)")
        return nextEpoch
    }

    fun onVpnRevoked(): Long = onManualDisconnect("Permiso VPN revocado por el sistema")

    fun onNonRecoverableFailure(reason: String): Long {
        val nextEpoch: Long
        synchronized(coordinatorLock) {
            awaitingNetworkResume.set(false)
            awaitingStableDataPlaneAfterRestore = false
            consecutiveFailures = 0
            activeProfileId = null
            reconnectJob?.cancel()
            reconnectJob = null
            nextEpoch = epochCounter.incrementAndGet()
        }
        onStopWatchdog()
        AppLogger.warn(TAG, "RECONNECT_ABORTED_NON_RECOVERABLE epoch=$nextEpoch ($reason)")
        return nextEpoch
    }

    /**
     * Called when the transport / data plane has remained continuously healthy for [continuousHealthyMs].
     * Backoff counters are ONLY reset after >= 30s of sustained data-plane progress, never merely on SSH handshake.
     */
    fun reportStableDataPlaneProgress(epoch: Long, continuousHealthyMs: Long): Boolean {
        if (epoch != epochCounter.get()) return false
        if (continuousHealthyMs < STABLE_DATA_PLANE_RESET_MS) return false
        val resetApplied = synchronized(coordinatorLock) {
            if (epoch == epochCounter.get()) {
                awaitingStableDataPlaneAfterRestore = false
                if (consecutiveFailures > 0) {
                    consecutiveFailures = 0
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
        if (resetApplied) {
            AppLogger.info(TAG, "BACKOFF_RESET_STABLE_DATA_PLANE epoch=$epoch healthyMs=$continuousHealthyMs")
        }
        return resetApplied
    }

    fun computeBackoffDelayMs(failuresCount: Int, hasNetwork: Boolean): Long {
        if (!hasNetwork) return -1L
        if (failuresCount <= 0) return 0L
        val shift = (failuresCount - 1).coerceIn(0, 5)
        val base = (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        val jitter = jitterProvider(base).coerceIn(0L, MAX_JITTER_MS)
        return (base + jitter).coerceAtMost(MAX_BACKOFF_MS)
    }

    fun onAllNetworksLost() {
        networkAvailable.set(false)
        if (userStopped.get()) return
        val hadActiveReconnect = synchronized(coordinatorLock) {
            val active = reconnectJob?.isActive == true
            if (active || activeProfileId != null) {
                awaitingNetworkResume.set(true)
            }
            if (active) {
                reconnectJob?.cancel()
                reconnectJob = null
            }
            active
        }
        if (hadActiveReconnect || activeProfileId != null) {
            AppLogger.warn(TAG, "RECONNECT_PAUSED_NO_NETWORK epoch=${epochCounter.get()}")
            onStateUpdate(
                ConnectionState.Reconnecting(
                    profileName = activeProfileName,
                    attempt = synchronized(coordinatorLock) { consecutiveFailures.coerceAtLeast(1) },
                    reason = "Esperando red con acceso a Internet"
                )
            )
        }
    }

    fun onNetworkReadyForReconnect() {
        networkAvailable.set(true)
        if (userStopped.get()) return
        if (awaitingNetworkResume.compareAndSet(true, false)) {
            AppLogger.info(TAG, "NETWORK_READY_RESUMING_RECONNECT epoch=${epochCounter.get()}")
            requestReconnect(
                reason = ReconnectReason.NETWORK_CHANGED,
                expectedEpoch = epochCounter.get(),
                immediateOnResume = true
            )
        }
    }

    fun onTrafficStallConfirmed(
        expectedEpoch: Long,
        stallDurationMs: Long,
        detail: String
    ): Boolean {
        val isRepeatedUnstableStall = synchronized(coordinatorLock) {
            if (expectedEpoch != epochCounter.get()) {
                AppLogger.info(
                    TAG,
                    "STALE_STALL_IGNORED expectedEpoch=$expectedEpoch currentEpoch=${epochCounter.get()}"
                )
                return false
            }
            if (awaitingStableDataPlaneAfterRestore) {
                consecutiveFailures++
                true
            } else {
                false
            }
        }
        AppLogger.warn(
            TAG,
            "TRAFFIC_STALL_CONFIRMED epoch=$expectedEpoch stallDurationMs=$stallDurationMs repeated=$isRepeatedUnstableStall detail=$detail"
        )
        return requestReconnect(
            reason = ReconnectReason.TRAFFIC_STALL_TIMEOUT,
            expectedEpoch = expectedEpoch
        )
    }

    fun requestReconnect(
        reason: ReconnectReason,
        expectedEpoch: Long? = null,
        profileId: String? = null,
        profileName: String? = null,
        initialFailure: Boolean = false,
        immediateOnResume: Boolean = false
    ): Boolean {
        if (userStopped.get()) {
            AppLogger.debug(TAG, "RECONNECT_IGNORED_USER_STOPPED reason=$reason")
            return false
        }
        if (expectedEpoch != null && expectedEpoch != epochCounter.get()) {
            AppLogger.info(
                TAG,
                "STALE_RECONNECT_IGNORED reason=$reason expectedEpoch=$expectedEpoch currentEpoch=${epochCounter.get()}"
            )
            return false
        }

        val targetProfileId: String
        val targetProfileName: String
        synchronized(coordinatorLock) {
            if (reconnectJob?.isActive == true) {
                AppLogger.info(TAG, "RECONNECT_SINGLE_FLIGHT_DEDUP reason=$reason epoch=${epochCounter.get()}")
                return false
            }
            if (profileId != null) activeProfileId = profileId
            if (!profileName.isNullOrBlank()) activeProfileName = profileName
            targetProfileId = activeProfileId ?: return false
            targetProfileName = activeProfileName

            if (initialFailure && consecutiveFailures == 0) {
                consecutiveFailures = 1
            }

            if (!networkAvailable.get() || !hasValidConnectivity()) {
                awaitingNetworkResume.set(true)
                AppLogger.warn(TAG, "RECONNECT_DEFERRED_NO_NETWORK reason=$reason")
                onStateUpdate(
                    ConnectionState.Reconnecting(
                        profileName = targetProfileName,
                        attempt = consecutiveFailures.coerceAtLeast(1),
                        reason = "Sin red activa; esperando conectividad"
                    )
                )
                return false
            }

            reconnectJob = scope.launch {
                runReconnectLoop(
                    profileId = targetProfileId,
                    profileName = targetProfileName,
                    initialReason = reason,
                    forceImmediateFirst = immediateOnResume
                )
            }
            return true
        }
    }

    private suspend fun runReconnectLoop(
        profileId: String,
        profileName: String,
        initialReason: ReconnectReason,
        forceImmediateFirst: Boolean
    ) {
        var firstCycle = true
        while (scope.isActive && !userStopped.get()) {
            val autoAllowed = runCatching { shouldAutoReconnect() }.getOrDefault(true)
            if (!autoAllowed) {
                onStateUpdate(ConnectionState.Error("Reconexión automática desactivada ($initialReason)", recoverable = true))
                break
            }

            val hasNet = networkAvailable.get() && hasValidConnectivity()
            if (!hasNet) {
                awaitingNetworkResume.set(true)
                onStateUpdate(
                    ConnectionState.Reconnecting(
                        profileName = profileName,
                        attempt = synchronized(coordinatorLock) { consecutiveFailures.coerceAtLeast(1) },
                        reason = "Esperando red válida"
                    )
                )
                break
            }

            val failuresSnapshot = synchronized(coordinatorLock) { consecutiveFailures }
            if (failuresSnapshot >= maxRetryAttempts) {
                AppLogger.warn(TAG, "RECONNECT_MAX_ATTEMPTS_REACHED consecutiveFailures=$failuresSnapshot max=$maxRetryAttempts")
                onStopWatchdog()
                onStateUpdate(ConnectionState.Error("No se pudo conectar tras $maxRetryAttempts intentos", recoverable = true))
                break
            }

            val delayMs = if (firstCycle && forceImmediateFirst) {
                0L
            } else {
                computeBackoffDelayMs(failuresSnapshot, hasNetwork = true)
            }
            firstCycle = false

            val attemptNumber = failuresSnapshot + 1
            onStateUpdate(
                ConnectionState.Reconnecting(
                    profileName = profileName,
                    attempt = attemptNumber,
                    reason = formatReasonLabel(initialReason, delayMs, attemptNumber)
                )
            )

            if (delayMs > 0L) {
                AppLogger.info(TAG, "RECONNECT_BACKOFF attempt=$attemptNumber delay=${delayMs}ms reason=$initialReason")
                try {
                    delayFn(delayMs)
                } catch (ce: CancellationException) {
                    throw ce
                }
            } else {
                AppLogger.info(TAG, "RECONNECT_IMMEDIATE attempt=$attemptNumber reason=$initialReason")
            }

            if (userStopped.get() || !scope.isActive) break
            if (!networkAvailable.get() || !hasValidConnectivity()) {
                awaitingNetworkResume.set(true)
                continue
            }

            val executor = reconnectExecutor
            if (executor == null) {
                AppLogger.warn(TAG, "RECONNECT_NO_EXECUTOR_REGISTERED")
                break
            }

            val newEpoch = epochCounter.incrementAndGet()
            val outcome = try {
                executor(profileId, profileName, attemptNumber, newEpoch, initialReason)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val isAuth = isAuthenticationFailureMessage(t.message)
                ReconnectOutcome.Failed(
                    reason = if (isAuth) SERVER_EXPIRED_MESSAGE else (t.message ?: t.javaClass.simpleName),
                    recoverable = !isAuth
                )
            }

            when (outcome) {
                is ReconnectOutcome.Restored -> {
                    synchronized(coordinatorLock) {
                        lastRestoredEpoch = newEpoch
                        lastRestoredAtMs = clockMs()
                        awaitingStableDataPlaneAfterRestore = true
                    }
                    AppLogger.info(TAG, "RECONNECT_RESTORED epoch=$newEpoch attempt=$attemptNumber (backoff intacto hasta 30s estables)")
                    break
                }
                is ReconnectOutcome.PausedNoNetwork -> {
                    awaitingNetworkResume.set(true)
                    onStateUpdate(
                        ConnectionState.Reconnecting(
                            profileName = profileName,
                            attempt = attemptNumber,
                            reason = "Sin conectividad; en pausa"
                        )
                    )
                    break
                }
                is ReconnectOutcome.Aborted -> {
                    break
                }
                is ReconnectOutcome.Failed -> {
                    if (!outcome.recoverable || isAuthenticationFailureMessage(outcome.reason)) {
                        val finalReason = if (isAuthenticationFailureMessage(outcome.reason)) {
                            SERVER_EXPIRED_MESSAGE
                        } else {
                            outcome.reason
                        }
                        onNonRecoverableFailure(finalReason)
                        onStateUpdate(ConnectionState.Error(finalReason, recoverable = false))
                        break
                    }
                    synchronized(coordinatorLock) {
                        consecutiveFailures++
                    }
                    AppLogger.warn(TAG, "RECONNECT_ATTEMPT_FAILED attempt=$attemptNumber reason=${outcome.reason}")
                    if (attemptNumber >= maxRetryAttempts) {
                        AppLogger.warn(TAG, "RECONNECT_MAX_ATTEMPTS_REACHED attempt=$attemptNumber max=$maxRetryAttempts")
                        onStopWatchdog()
                        onStateUpdate(
                            ConnectionState.Error(
                                "No se pudo conectar tras $maxRetryAttempts intentos (${outcome.reason})",
                                recoverable = true
                            )
                        )
                        break
                    }
                }
            }
        }
    }

    private fun formatReasonLabel(reason: ReconnectReason, delayMs: Long, attemptNumber: Int): String {
        return "Intentando.. (Intento $attemptNumber/6)"
    }

    companion object {
        private const val TAG = "ReconnectCoordinator"
        const val MAX_RETRY_ATTEMPTS = 6
        const val SERVER_EXPIRED_MESSAGE = "Servidor vencido..."
        internal const val BASE_BACKOFF_MS = 500L
        internal const val MAX_BACKOFF_MS = 15_000L
        internal const val MAX_JITTER_MS = 1_000L
        internal const val STABLE_DATA_PLANE_RESET_MS = 30_000L

        private val authFailureKeywords = listOf(
            "servidor vencido",
            "auth fail",
            "userauth fail",
            "auth cancel",
            "authentication failed",
            "autenticación socks5 fallida",
            "permission denied",
            "invalid credentials",
            "invalid password",
            "credenciales incorrectas",
            "credenciales inválidas",
            "clave privada rechazada"
        )

        fun isAuthenticationFailureMessage(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val lower = message.lowercase()
            if (lower.startsWith("autenticando sesión ssh")) return false
            if (lower.contains("reject hostkey") || lower.contains("unknownhostkey")) return false
            return authFailureKeywords.any { lower.contains(it) }
        }
    }
}
