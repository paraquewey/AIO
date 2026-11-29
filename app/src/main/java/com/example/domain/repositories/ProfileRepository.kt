package com.example.domain.repositories

import com.example.data.database.TunnelProfileDao
import com.example.data.database.toDomain
import com.example.data.database.toEntity
import com.example.data.security.KeystoreCryptoManager
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

class ProfileRepository(
    private val dao: TunnelProfileDao,
    private val cryptoManager: KeystoreCryptoManager,
    private val settingsRepository: SettingsRepository? = null
) {
    private val allocationMutex = Mutex()
    private var inMemoryMaxAssignedNumber: Int = 0

    val profiles: Flow<List<TunnelProfile>> = dao.observeAll().map { list ->
        list.map { it.toDomain() }
    }

    suspend fun getAllProfiles(): List<TunnelProfile> =
        dao.getAllOnce().map { it.toDomain() }

    suspend fun getProfile(id: String): TunnelProfile? =
        dao.getById(id)?.toDomain()

    fun getSecrets(profileId: String): ProfileSecrets =
        cryptoManager.loadProfileSecrets(profileId)

    suspend fun saveProfile(profile: TunnelProfile, secrets: ProfileSecrets?) {
        allocationMutex.withLock {
            val existing = dao.getById(profile.id)?.toDomain()
            val maxInDb = dao.getAllOnce().maxOfOrNull { it.serverNumber } ?: 0
            val persistedMax = settingsRepository?.settings?.first()?.lastAssignedServerNumber ?: 0
            var currentCeiling = maxOf(maxInDb, persistedMax, inMemoryMaxAssignedNumber)

            val resolvedServerNumber = when {
                existing != null && existing.serverNumber > 0 -> {
                    if (profile.serverNumber > 0) profile.serverNumber else existing.serverNumber
                }
                profile.serverNumber > 0 -> profile.serverNumber
                else -> {
                    currentCeiling += 1
                    currentCeiling
                }
            }
            val newCeiling = maxOf(currentCeiling, resolvedServerNumber)
            inMemoryMaxAssignedNumber = newCeiling

            val resolvedCreatedAt = existing?.createdAtMillis ?: profile.createdAtMillis
            val resolvedUpdatedAt = if (existing == null) {
                profile.updatedAtMillis.coerceAtLeast(resolvedCreatedAt)
            } else {
                profile.updatedAtMillis.coerceAtLeast(existing.updatedAtMillis)
            }
            val resolvedEditCount = if (existing == null) {
                profile.editCount.coerceAtLeast(0)
            } else {
                maxOf(existing.editCount, profile.editCount)
            }

            val finalProfile = profile.copy(
                serverNumber = resolvedServerNumber,
                createdAtMillis = resolvedCreatedAt,
                updatedAtMillis = resolvedUpdatedAt,
                editCount = resolvedEditCount
            )
            dao.upsert(finalProfile.toEntity())
            if (secrets != null) {
                cryptoManager.saveProfileSecrets(finalProfile.id, secrets)
            }
            val settingsRepo = settingsRepository
            if (settingsRepo != null && newCeiling > persistedMax) {
                runCatching {
                    settingsRepo.update { s ->
                        s.copy(lastAssignedServerNumber = maxOf(s.lastAssignedServerNumber, newCeiling))
                    }
                }
            }
        }
    }

    suspend fun backfillMissingServerNumbers() {
        allocationMutex.withLock {
            val all = dao.getAllOnce().map { it.toDomain() }
            val persistedMax = settingsRepository?.settings?.first()?.lastAssignedServerNumber ?: 0
            val maxInDb = all.maxOfOrNull { it.serverNumber } ?: 0
            var nextCeiling = maxOf(persistedMax, maxInDb, inMemoryMaxAssignedNumber)

            val missing = all.filter { it.serverNumber <= 0 }.sortedBy { it.createdAtMillis }
            for (item in missing) {
                nextCeiling += 1
                dao.upsert(item.copy(serverNumber = nextCeiling).toEntity())
            }
            inMemoryMaxAssignedNumber = nextCeiling
            if (settingsRepository != null && nextCeiling > persistedMax) {
                settingsRepository.update { s ->
                    s.copy(lastAssignedServerNumber = maxOf(s.lastAssignedServerNumber, nextCeiling))
                }
            }
        }
    }

    suspend fun duplicateProfile(profileId: String): TunnelProfile? {
        val original = getProfile(profileId) ?: return null
        val originalSecrets = getSecrets(profileId)
        val now = System.currentTimeMillis()
        val copy = original.copy(
            id = UUID.randomUUID().toString(),
            serverNumber = 0,
            name = "${original.name} (Copia)",
            isFavorite = false,
            lastLatencyMs = null,
            healthStatus = ServerHealthStatus.UNTESTED,
            healthFailureReason = null,
            createdAtMillis = now,
            updatedAtMillis = now,
            editCount = 0
        )
        saveProfile(copy, originalSecrets)
        return getProfile(copy.id)
    }

    suspend fun deleteProfile(profileId: String) {
        // Deliberately NEVER decrements lastAssignedServerNumber or renumbers existing profiles
        dao.deleteById(profileId)
        cryptoManager.deleteProfileSecrets(profileId)
    }

    suspend fun setFavorite(profileId: String, favorite: Boolean) {
        dao.setFavorite(profileId, favorite)
    }

    suspend fun updateLatency(profileId: String, latencyMs: Long?) {
        dao.updateLatency(profileId, latencyMs)
    }

    suspend fun updateHealth(
        profileId: String,
        status: ServerHealthStatus,
        latencyMs: Long?,
        failureReason: String?
    ) {
        dao.updateHealth(
            id = profileId,
            healthStatusName = status.name,
            latencyMs = latencyMs,
            healthFailureReason = failureReason
        )
    }
}
