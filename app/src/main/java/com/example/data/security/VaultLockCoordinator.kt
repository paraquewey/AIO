package com.example.data.security

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

sealed interface StartupReconciliationState {
    data object NotStarted : StartupReconciliationState
    data object Running : StartupReconciliationState
    data object Succeeded : StartupReconciliationState
    data class Failed(
        val reason: String,
        val failedProfileIds: List<String> = emptyList()
    ) : StartupReconciliationState
}

/**
 * Coordinates the acyclic Vault lock hierarchy:
 *   N2 (batchOrGcMutex) -> N3 (profileMutex(safeKey))
 * N1 (ReconnectCoordinator.lifecycleMutex) is always above N2/N3,
 * N4 (Room @Transaction) and N5 (VpnSessionCoordinator.stateLock) sit below N3.
 */
class VaultLockCoordinator(
    requireStartupReconciliation: Boolean = false
) {
    /** Level N2: coarse mutex for batch catalog sync and startup Vault GC. */
    val batchOrGcMutex = Mutex()

    private val profileMutexes = ConcurrentHashMap<String, Mutex>()

    /** Tracks active in-flight temporary Vault filenames so GC never touches live writes. */
    internal val activeTempFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val stateMonitor = Any()

    @Volatile
    private var startupDeferred: CompletableDeferred<Unit> =
        if (requireStartupReconciliation) {
            CompletableDeferred()
        } else {
            CompletableDeferred(Unit)
        }

    private val _startupState = MutableStateFlow<StartupReconciliationState>(
        if (requireStartupReconciliation) {
            StartupReconciliationState.NotStarted
        } else {
            StartupReconciliationState.Succeeded
        }
    )
    val startupState: StateFlow<StartupReconciliationState> = _startupState.asStateFlow()

    fun safeFileKey(profileId: String): String =
        profileId.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    /** Level N3: per-safeFileKey mutex serializing all Vault/Room mutations for a profile key. */
    fun profileMutexForSafeKey(safeKey: String): Mutex =
        profileMutexes.computeIfAbsent(safeKey) { Mutex() }

    /** Level N3: per-profile mutex keyed by safeFileKey(profileId). */
    fun profileMutex(profileId: String): Mutex =
        profileMutexForSafeKey(safeFileKey(profileId))

    suspend fun awaitStartupReconciliation() {
        startupDeferred.await()
    }

    fun isStartupFailed(): Boolean = _startupState.value is StartupReconciliationState.Failed

    fun requireStartupReadyOrThrow() {
        val current = _startupState.value
        if (current is StartupReconciliationState.Failed) {
            throw IllegalStateException("Bóveda bloqueada tras fallo de reconciliación inicial: ${current.reason}")
        }
    }

    fun tryBeginStartupReconciliation(): Boolean {
        synchronized(stateMonitor) {
            return when (_startupState.value) {
                StartupReconciliationState.NotStarted,
                is StartupReconciliationState.Failed -> {
                    if (startupDeferred.isCompleted) {
                        startupDeferred = CompletableDeferred()
                    }
                    _startupState.value = StartupReconciliationState.Running
                    true
                }
                StartupReconciliationState.Running,
                StartupReconciliationState.Succeeded -> false
            }
        }
    }

    fun markStartupSucceeded() {
        synchronized(stateMonitor) {
            _startupState.value = StartupReconciliationState.Succeeded
            startupDeferred.complete(Unit)
        }
    }

    fun markStartupFailed(reason: String, failedProfileIds: List<String> = emptyList()) {
        synchronized(stateMonitor) {
            _startupState.value = StartupReconciliationState.Failed(
                reason = reason,
                failedProfileIds = failedProfileIds
            )
            // Complete deferred so callers unblock and fail-closed on requireStartupReadyOrThrow()
            startupDeferred.complete(Unit)
        }
    }

    fun resetForRetry() {
        synchronized(stateMonitor) {
            if (_startupState.value is StartupReconciliationState.Failed) {
                startupDeferred = CompletableDeferred()
                _startupState.value = StartupReconciliationState.NotStarted
            }
        }
    }
}
