package com.example.core.connection

import android.os.SystemClock
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import java.util.UUID

data class ActiveSessionSnapshot(
    val sessionId: String,
    val requestId: String?,
    val generation: Long,
    val hydratedProfile: TunnelProfile,
    val secrets: ProfileSecrets,
    val connectedAtElapsedMs: Long
)

sealed interface SessionPhase {
    data object Disconnected : SessionPhase

    data class Preparing(
        val profileId: String,
        val remoteId: String?,
        val requestId: String,
        val createdAtElapsedMs: Long
    ) : SessionPhase

    data class Starting(
        val sessionId: String,
        val profileId: String,
        val remoteId: String?,
        val requestId: String?,
        val generation: Long,
        val hydratedProfile: TunnelProfile,
        val secrets: ProfileSecrets
    ) : SessionPhase

    data class Active(
        val snapshot: ActiveSessionSnapshot
    ) : SessionPhase
}

/**
 * Coordinates the 4-phase VPN session lifecycle (Disconnected -> Preparing -> Starting -> Active)
 * and holds an immutable ActiveSessionSnapshot so active/reconnecting sessions are isolated
 * from concurrent DB prunes or catalog updates.
 *
 * Lock level N5 (lowest in the acyclic lock hierarchy N1 -> N2 -> N3 -> N4 -> N5):
 * O(1) RAM-only operations under stateLock; never performs IO, suspend calls, or callbacks inside stateLock.
 */
class VpnSessionCoordinator(
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val stateLock = Any()
    private var phase: SessionPhase = SessionPhase.Disconnected
    private var pendingPrepare: SessionPhase.Preparing? = null
    private var generationCounter: Long = 0L

    private fun evictExpiredPreparingLocked(nowMs: Long) {
        val current = phase
        if (current is SessionPhase.Preparing && (nowMs - current.createdAtElapsedMs) > PREPARING_TTL_MS) {
            phase = SessionPhase.Disconnected
        }
        val pending = pendingPrepare
        if (pending != null && (nowMs - pending.createdAtElapsedMs) > PREPARING_TTL_MS) {
            pendingPrepare = null
        }
    }

    fun registerPreparing(profileId: String, remoteId: String?): String {
        val requestId = UUID.randomUUID().toString()
        synchronized(stateLock) {
            val now = clockMs()
            evictExpiredPreparingLocked(now)
            val entry = SessionPhase.Preparing(
                profileId = profileId,
                remoteId = remoteId,
                requestId = requestId,
                createdAtElapsedMs = now
            )
            when (phase) {
                SessionPhase.Disconnected,
                is SessionPhase.Preparing -> {
                    phase = entry
                    pendingPrepare = null
                }
                is SessionPhase.Starting,
                is SessionPhase.Active -> {
                    pendingPrepare = entry
                }
            }
            return requestId
        }
    }

    fun cancelPreparing(requestId: String) {
        synchronized(stateLock) {
            if (pendingPrepare?.requestId == requestId) {
                pendingPrepare = null
            }
            val current = phase
            if (current is SessionPhase.Preparing && current.requestId == requestId) {
                phase = SessionPhase.Disconnected
            }
        }
    }

    fun beginStarting(
        profileId: String,
        remoteId: String?,
        requestId: String?,
        sessionId: String,
        hydratedProfile: TunnelProfile,
        secrets: ProfileSecrets
    ): Long {
        synchronized(stateLock) {
            val now = clockMs()
            evictExpiredPreparingLocked(now)
            if (requestId != null && pendingPrepare?.requestId == requestId) {
                pendingPrepare = null
            }
            val nextGen = ++generationCounter
            val snapshotProfile = hydratedProfile.deepCopyForSnapshot()
            phase = SessionPhase.Starting(
                sessionId = sessionId,
                profileId = profileId,
                remoteId = remoteId ?: snapshotProfile.remoteId,
                requestId = requestId,
                generation = nextGen,
                hydratedProfile = snapshotProfile,
                secrets = secrets
            )
            return nextGen
        }
    }

    fun promoteToActive(sessionId: String, generation: Long): ActiveSessionSnapshot? {
        synchronized(stateLock) {
            val current = phase as? SessionPhase.Starting ?: return null
            if (current.sessionId != sessionId || current.generation != generation) {
                return null
            }
            val snap = ActiveSessionSnapshot(
                sessionId = current.sessionId,
                requestId = current.requestId,
                generation = current.generation,
                hydratedProfile = current.hydratedProfile,
                secrets = current.secrets,
                connectedAtElapsedMs = clockMs()
            )
            phase = SessionPhase.Active(snap)
            return snap
        }
    }

    fun transitionToDisconnected(expectedGeneration: Long? = null): Boolean {
        synchronized(stateLock) {
            val current = phase
            if (expectedGeneration == null) {
                pendingPrepare = null
                phase = SessionPhase.Disconnected
                return true
            }
            val matches = when (current) {
                is SessionPhase.Starting -> current.generation == expectedGeneration
                is SessionPhase.Active -> current.snapshot.generation == expectedGeneration
                SessionPhase.Disconnected,
                is SessionPhase.Preparing -> false
            }
            if (matches) {
                phase = SessionPhase.Disconnected
                return true
            }
            return false
        }
    }

    fun isProfileProtected(profileId: String, remoteId: String?): Boolean {
        synchronized(stateLock) {
            val now = clockMs()
            evictExpiredPreparingLocked(now)
            fun matches(candidateProfileId: String, candidateRemoteId: String?): Boolean =
                candidateProfileId == profileId || (remoteId != null && candidateRemoteId == remoteId)

            val pending = pendingPrepare
            if (pending != null && matches(pending.profileId, pending.remoteId)) {
                return true
            }
            return when (val current = phase) {
                SessionPhase.Disconnected -> false
                is SessionPhase.Preparing -> matches(current.profileId, current.remoteId)
                is SessionPhase.Starting -> matches(
                    current.hydratedProfile.id,
                    current.remoteId ?: current.hydratedProfile.remoteId
                )
                is SessionPhase.Active -> matches(
                    current.snapshot.hydratedProfile.id,
                    current.snapshot.hydratedProfile.remoteId
                )
            }
        }
    }

    fun currentActiveSnapshot(): ActiveSessionSnapshot? {
        synchronized(stateLock) {
            return (phase as? SessionPhase.Active)?.snapshot
        }
    }

    fun currentPhase(): SessionPhase {
        synchronized(stateLock) {
            evictExpiredPreparingLocked(clockMs())
            return phase
        }
    }

    companion object {
        const val PREPARING_TTL_MS = 15_000L
    }
}
