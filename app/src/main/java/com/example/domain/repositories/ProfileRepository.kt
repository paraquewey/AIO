package com.example.domain.repositories

import com.example.core.config.AppBuildMode
import com.example.core.connection.VpnSessionCoordinator
import com.example.core.logger.AppLogger
import com.example.core.network.HttpEndpointProber
import com.example.data.database.TunnelProfileDao
import com.example.data.database.TunnelProfileEntity
import com.example.data.database.toDomain
import com.example.data.database.toEntity
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.VaultLockCoordinator
import com.example.domain.models.ProfileOrigin
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SecretsLoadState
import com.example.domain.models.ServerHealthStatus
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import java.util.UUID

sealed interface SaveProfileOutcome {
    data class Saved(val profile: TunnelProfile) : SaveProfileOutcome
    data class DetachedLocalCopy(val copiedProfile: TunnelProfile) : SaveProfileOutcome
}

data class HttpEndpointDiagnosticOutcome(
    val latencyMs: Long,
    val statusLine: String,
    val hasRawPayload: Boolean
)

data class CatalogBatchApplyResult(
    val syncedProfiles: List<TunnelProfile>,
    val immediatelyPrunedIds: Set<String>,
    val deferredPruneIds: Set<String>
)

class ProfileRepository(
    private val dao: TunnelProfileDao,
    private val cryptoManager: KeystoreCryptoManager,
    private val settingsRepository: SettingsRepository? = null,
    internal val lockCoordinator: VaultLockCoordinator = cryptoManager.lockCoordinator,
    internal val vpnSessionCoordinator: VpnSessionCoordinator = VpnSessionCoordinator()
) {
    private var inMemoryMaxAssignedNumber: Int = 0

    val profiles: Flow<List<TunnelProfile>> = dao.observeAll().map { list ->
        list.map { it.toDomain() }
    }

    suspend fun getAllProfiles(): List<TunnelProfile> =
        dao.getAllOnce().filter { !it.pendingPrune }.map { it.toDomain() }

    suspend fun getProfile(id: String): TunnelProfile? =
        dao.getById(id)?.toDomain()

    private suspend fun awaitStartupReadyOrThrow() {
        lockCoordinator.awaitStartupReconciliation()
        lockCoordinator.requireStartupReadyOrThrow()
    }

    /**
     * Centralized fail-closed lazy migration of pre-2B profiles (`secretRevision == 0`).
     * Caller MUST already hold N3 (`lockCoordinator.profileMutex(entity.id)`).
     * Never re-acquires N3 (non-reentrant Kotlin Mutex).
     */
    private suspend fun ensureMigratedMaterialAlreadyLocked(
        entity: TunnelProfileEntity
    ): Pair<TunnelProfileEntity, ProfileSecrets> {
        if (entity.secretRevision != 0L) {
            val state = cryptoManager.loadProfileSecretsStateVersionedLocked(entity.id, entity.secretRevision)
            when (state) {
                is SecretsLoadState.Loaded -> {
                    if (entity.rawHttpPayload.isNotEmpty() && state.secrets.rawHttpPayload.isEmpty()) {
                        val merged = state.secrets.copy(rawHttpPayload = entity.rawHttpPayload)
                        var committedRev = entity.secretRevision
                        val res = cryptoManager.saveProfileSecretsVersionedLocked(
                            profileId = entity.id,
                            expectedOldRevision = entity.secretRevision,
                            secrets = merged,
                            allowClearExisting = false,
                            canDeleteLegacyFile = { dao.countLegacyRevisionProfilesInternal() == 0 },
                            commitRoomRevision = { newRev ->
                                val updated = dao.updateSecretRevisionAndClearPayload(
                                    id = entity.id,
                                    expectedOldRevision = entity.secretRevision,
                                    secretRevision = newRev
                                )
                                check(updated == 1) { "No se pudo limpiar rawHttpPayload heredado de ${entity.id}" }
                                committedRev = newRev
                            }
                        )
                        if (res.isFailure) {
                            throw res.exceptionOrNull()
                                ?: IllegalStateException("Error al migrar payload HTTP de ${entity.id}")
                        }
                        return entity.copy(secretRevision = committedRev, rawHttpPayload = "") to merged
                    }
                    return entity to state.secrets
                }
                is SecretsLoadState.Error ->
                    throw IllegalStateException("Credenciales inaccesibles para ${entity.id}: ${state.reason}")
                SecretsLoadState.Loading ->
                    throw IllegalStateException("Estado de bóveda inválido para ${entity.id}.")
            }
        }

        // Legacy row (`secretRevision == 0`): read legacy `.enc` (if present) and combine with SQLite `rawHttpPayload`
        val legacyState = cryptoManager.loadLegacyProfileSecretsStateLocked(entity.id)
        val legacySecrets = when (legacyState) {
            is SecretsLoadState.Loaded -> legacyState.secrets
            is SecretsLoadState.Error ->
                throw IllegalStateException("Bóveda legada corrupta para ${entity.id}: ${legacyState.reason}")
            SecretsLoadState.Loading ->
                throw IllegalStateException("Estado de bóveda legada inválido para ${entity.id}.")
        }
        val mergedSecrets = legacySecrets.copy(
            rawHttpPayload = legacySecrets.rawHttpPayload.ifEmpty { entity.rawHttpPayload }
        )

        var committedRev = 0L
        val writeRes = cryptoManager.saveProfileSecretsVersionedLocked(
            profileId = entity.id,
            expectedOldRevision = 0L,
            secrets = mergedSecrets,
            allowClearExisting = false,
            canDeleteLegacyFile = { dao.countLegacyRevisionProfilesInternal() == 0 },
            commitRoomRevision = { newRev ->
                val updated = dao.updateSecretRevisionAndClearPayload(
                    id = entity.id,
                    expectedOldRevision = 0L,
                    secretRevision = newRev
                )
                check(updated == 1) { "Conflicto optimista al migrar secretRevision para ${entity.id}" }
                committedRev = newRev
            }
        )
        if (writeRes.isFailure) {
            throw writeRes.exceptionOrNull()
                ?: IllegalStateException("No se pudo migrar las credenciales de ${entity.id} a revisión v8.")
        }
        return entity.copy(secretRevision = committedRev, rawHttpPayload = "") to mergedSecrets
    }

    /**
     * Hydrates a snapshot-ready `(TunnelProfile, ProfileSecrets)` for VPN execution in both Admin & Client.
     * Injects `rawHttpPayload` from Vault into the returned in-memory `TunnelProfile` copy while
     * keeping SQLite `rawHttpPayload == ""`. Fails closed if Vault decryption fails.
     */
    suspend fun loadSessionMaterialForVpn(profileId: String): Result<Pair<TunnelProfile, ProfileSecrets>> {
        return try {
            awaitStartupReadyOrThrow()
            lockCoordinator.profileMutex(profileId).withLock {
                val entity = dao.getById(profileId)
                    ?: return@withLock Result.failure(NoSuchElementException("El perfil seleccionado ya no existe."))
                if (entity.pendingPrune) {
                    return@withLock Result.failure(IllegalStateException("El servidor ya no está disponible en el catálogo."))
                }
                val resolvedProtocol = TunnelProtocol.fromStoredName(entity.protocolName)
                if (!resolvedProtocol.isSupportedSsh) {
                    return@withLock Result.failure(
                        UnsupportedOperationException(
                            "El perfil '${entity.name}' (${entity.protocolName}) usa un protocolo legado o desconocido y no puede iniciar un túnel. Edítalo y guárdalo como SSH."
                        )
                    )
                }
                val (migratedEntity, secrets) = ensureMigratedMaterialAlreadyLocked(entity)
                val hydratedProfile = migratedEntity.toDomain()
                    .copy(rawHttpPayload = secrets.rawHttpPayload)
                    .deepCopyForSnapshot()
                Result.success(hydratedProfile to secrets)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Executes HTTP endpoint diagnostic inside the repository boundary without returning raw secrets or payload
     * to Client UI layers.
     */
    suspend fun runHttpEndpointDiagnostic(
        profileId: String,
        timeoutMs: Int = 3_500
    ): Result<HttpEndpointDiagnosticOutcome> {
        val sessionMat = loadSessionMaterialForVpn(profileId).getOrElse { return Result.failure(it) }
        val (hydratedProfile, secrets) = sessionMat
        return runCatching {
            val (latency, statusLine) = HttpEndpointProber.probeHttpEndpoint(
                profile = hydratedProfile,
                secrets = secrets,
                timeoutMs = timeoutMs
            )
            dao.updateLatency(profileId, latency)
            HttpEndpointDiagnosticOutcome(
                latencyMs = latency,
                statusLine = statusLine,
                hasRawPayload = hydratedProfile.rawHttpPayload.isNotBlank()
            )
        }
    }

    /**
     * Admin-only secret decryption for ProfileEditorScreen. Throws SecurityException in Client builds.
     */
    suspend fun loadProfileSecretsForUi(profileId: String): SecretsLoadState {
        if (!AppBuildMode.isAdminMode) {
            throw SecurityException("Acceso denegado: lectura de credenciales en UI solo permitida en modo Admin.")
        }
        return try {
            awaitStartupReadyOrThrow()
            lockCoordinator.profileMutex(profileId).withLock {
                val entity = dao.getById(profileId)
                    ?: return@withLock SecretsLoadState.Loaded(ProfileSecrets(), hasStoredVaultEntry = false)
                val (_, secrets) = ensureMigratedMaterialAlreadyLocked(entity)
                SecretsLoadState.Loaded(
                    secrets = secrets,
                    hasStoredVaultEntry = secrets.hasAnyVaultMaterial()
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SecretsLoadState.Error(
                reason = t.message ?: "Error al descifrar credenciales desde Android Keystore.",
                hasStoredVaultEntry = true
            )
        }
    }

    /**
     * Sanitized profile export available to both Admin and Client.
     * Respects `isExportable` (excludes REMOTE profiles in Client) and strips all secrets + `rawHttpPayload`.
     */
    suspend fun loadSanitizedProfilesForExport(
        profileIds: List<String>? = null
    ): List<Pair<TunnelProfile, ProfileSecrets>> {
        val targetIds = profileIds?.toSet()
        return dao.getAllOnce()
            .asSequence()
            .filter { !it.pendingPrune }
            .filter { it.isExportable }
            .filter { targetIds == null || it.id in targetIds }
            .map { entity ->
                entity.toDomain().copy(rawHttpPayload = "") to ProfileSecrets()
            }
            .toList()
    }

    /**
     * Admin-only export with decrypted secrets + `rawHttpPayload`.
     * Throws SecurityException in Client builds. Respects `isExportable`.
     */
    suspend fun loadUserExportableProfilesWithSecrets(
        profileIds: List<String>? = null
    ): Result<List<Pair<TunnelProfile, ProfileSecrets>>> {
        if (!AppBuildMode.isAdminMode) {
            return Result.failure(SecurityException("Exportación con credenciales solo permitida en modo Admin."))
        }
        return try {
            awaitStartupReadyOrThrow()
            val targetIds = profileIds?.toSet()
            val candidates = dao.getAllOnce()
                .filter { !it.pendingPrune && it.isExportable && (targetIds == null || it.id in targetIds) }
            val result = ArrayList<Pair<TunnelProfile, ProfileSecrets>>(candidates.size)
            for (entity in candidates) {
                lockCoordinator.profileMutex(entity.id).withLock {
                    val fresh = dao.getById(entity.id) ?: return@withLock
                    val (migrated, secrets) = ensureMigratedMaterialAlreadyLocked(fresh)
                    result += migrated.toDomain().copy(rawHttpPayload = "") to secrets
                }
            }
            Result.success(result)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Admin-only loader for publishing all active profiles + encrypted Vault material to GitHub / offline JSON.
     */
    suspend fun loadCatalogPublishEntries(): Result<List<Pair<TunnelProfile, ProfileSecrets>>> {
        if (!AppBuildMode.isAdminMode) {
            return Result.failure(SecurityException("Publicación de catálogo solo permitida en modo Admin."))
        }
        return try {
            awaitStartupReadyOrThrow()
            val candidates = dao.getAllOnce().filter { !it.pendingPrune }
            val result = ArrayList<Pair<TunnelProfile, ProfileSecrets>>(candidates.size)
            for (entity in candidates) {
                lockCoordinator.profileMutex(entity.id).withLock {
                    val fresh = dao.getById(entity.id) ?: return@withLock
                    val (migrated, secrets) = ensureMigratedMaterialAlreadyLocked(fresh)
                    result += migrated.toDomain().copy(rawHttpPayload = "") to secrets
                }
            }
            Result.success(result)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Admin-only profile creation/update.
     * - Strips `rawHttpPayload = ""` from SQLite and encrypts it inside Vault.
     * - Editing an existing `REMOTE` profile detaches into a new `DETACHED_LOCAL_COPY`, leaving the
     *   original `REMOTE` profile untouched.
     */
    suspend fun saveUserProfileResult(
        profile: TunnelProfile,
        secrets: ProfileSecrets?,
        allowClearExistingSecrets: Boolean = false
    ): Result<SaveProfileOutcome> {
        if (!AppBuildMode.isAdminMode) {
            return Result.failure(SecurityException("Modificación de perfiles solo permitida en modo Admin."))
        }
        return try {
            awaitStartupReadyOrThrow()
            lockCoordinator.batchOrGcMutex.withLock {
                val existingSnapshot = dao.getById(profile.id)
                val maxInDb = dao.getAllOnce().maxOfOrNull { it.serverNumber } ?: 0
                val persistedMax = settingsRepository?.settings?.first()?.lastAssignedServerNumber ?: 0
                var currentCeiling = maxOf(maxInDb, persistedMax, inMemoryMaxAssignedNumber)

                // If Admin edits a synced REMOTE server, detach into a fresh DETACHED_LOCAL_COPY
                if (existingSnapshot != null && existingSnapshot.originName == ProfileOrigin.REMOTE.name) {
                    val sourceSecrets = secrets?.let { incoming ->
                        if (incoming.rawHttpPayload.isEmpty() && profile.rawHttpPayload.isNotEmpty()) {
                            incoming.copy(rawHttpPayload = profile.rawHttpPayload)
                        } else incoming
                    } ?: lockCoordinator.profileMutex(existingSnapshot.id).withLock {
                        val freshRemote = dao.getById(existingSnapshot.id) ?: existingSnapshot
                        ensureMigratedMaterialAlreadyLocked(freshRemote).second
                    }

                    val detachedId = UUID.randomUUID().toString()
                    val now = System.currentTimeMillis()
                    currentCeiling += 1
                    val newCeiling = currentCeiling
                    val detachedBase = profile.copy(
                        id = detachedId,
                        serverNumber = newCeiling,
                        rawHttpPayload = "",
                        origin = ProfileOrigin.DETACHED_LOCAL_COPY,
                        remoteId = null,
                        catalogVersion = 0L,
                        secretRevision = 0L,
                        isEditable = true,
                        isExportable = true,
                        pendingPrune = false,
                        createdAtMillis = now,
                        updatedAtMillis = now,
                        editCount = 0
                    )

                    var committedRev = 0L
                    lockCoordinator.profileMutex(detachedId).withLock {
                        val res = cryptoManager.saveProfileSecretsVersionedLocked(
                            profileId = detachedId,
                            expectedOldRevision = 0L,
                            secrets = sourceSecrets,
                            allowClearExisting = false,
                            canDeleteLegacyFile = { dao.countLegacyRevisionProfilesInternal() == 0 },
                            commitRoomRevision = { newRev ->
                                dao.upsert(detachedBase.copy(secretRevision = newRev, rawHttpPayload = "").toEntity())
                                committedRev = newRev
                            }
                        )
                        if (res.isFailure) {
                            throw res.exceptionOrNull()
                                ?: IllegalStateException("No se pudo crear la copia local desacoplada.")
                        }
                    }

                    inMemoryMaxAssignedNumber = newCeiling
                    updatePersistedServerCeiling(newCeiling, persistedMax)
                    return@withLock Result.success(
                        SaveProfileOutcome.DetachedLocalCopy(detachedBase.copy(secretRevision = committedRev))
                    )
                }

                // Normal LOCAL / DETACHED_LOCAL_COPY save under N3
                lockCoordinator.profileMutex(profile.id).withLock {
                    val existingEntity = dao.getById(profile.id)
                    val existing = existingEntity?.toDomain()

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
                    val resolvedOrigin = when (existing?.origin) {
                        ProfileOrigin.DETACHED_LOCAL_COPY -> ProfileOrigin.DETACHED_LOCAL_COPY
                        else -> ProfileOrigin.LOCAL
                    }

                    val finalBase = profile.copy(
                        serverNumber = resolvedServerNumber,
                        rawHttpPayload = "",
                        origin = resolvedOrigin,
                        remoteId = null,
                        catalogVersion = 0L,
                        isEditable = true,
                        isExportable = true,
                        pendingPrune = false,
                        createdAtMillis = resolvedCreatedAt,
                        updatedAtMillis = resolvedUpdatedAt,
                        editCount = resolvedEditCount
                    )

                    val finalSavedProfile: TunnelProfile
                    if (existingEntity != null && secrets == null) {
                        val (migratedEntity, _) = ensureMigratedMaterialAlreadyLocked(existingEntity)
                        val updatedProfile = finalBase.copy(secretRevision = migratedEntity.secretRevision)
                        dao.upsert(updatedProfile.toEntity())
                        finalSavedProfile = updatedProfile
                    } else {
                        val oldRev = existingEntity?.secretRevision ?: 0L
                        val effectiveSecrets = (secrets ?: ProfileSecrets()).let { s ->
                            if (s.rawHttpPayload.isEmpty() && profile.rawHttpPayload.isNotEmpty()) {
                                s.copy(rawHttpPayload = profile.rawHttpPayload)
                            } else s
                        }
                        var committedRev = oldRev
                        val writeResult = cryptoManager.saveProfileSecretsVersionedLocked(
                            profileId = finalBase.id,
                            expectedOldRevision = oldRev,
                            secrets = effectiveSecrets,
                            allowClearExisting = allowClearExistingSecrets,
                            canDeleteLegacyFile = { dao.countLegacyRevisionProfilesInternal() == 0 },
                            commitRoomRevision = { newRev ->
                                dao.upsert(finalBase.copy(secretRevision = newRev, rawHttpPayload = "").toEntity())
                                committedRev = newRev
                            }
                        )
                        if (writeResult.isFailure) {
                            return@withLock Result.failure(
                                writeResult.exceptionOrNull()
                                    ?: IllegalStateException("No se pudieron guardar las credenciales cifradas.")
                            )
                        }
                        finalSavedProfile = finalBase.copy(secretRevision = committedRev)
                    }

                    inMemoryMaxAssignedNumber = newCeiling
                    updatePersistedServerCeiling(newCeiling, persistedMax)
                    Result.success(SaveProfileOutcome.Saved(finalSavedProfile))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun backfillMissingServerNumbers() {
        lockCoordinator.batchOrGcMutex.withLock {
            val all = dao.getAllOnce().map { it.toDomain() }
            val persistedMax = settingsRepository?.settings?.first()?.lastAssignedServerNumber ?: 0
            val maxInDb = all.maxOfOrNull { it.serverNumber } ?: 0
            var nextCeiling = maxOf(persistedMax, maxInDb, inMemoryMaxAssignedNumber)

            val missing = all.filter { it.serverNumber <= 0 }.sortedBy { it.createdAtMillis }
            for (item in missing) {
                nextCeiling += 1
                lockCoordinator.profileMutex(item.id).withLock {
                    val fresh = dao.getById(item.id) ?: return@withLock
                    if (fresh.serverNumber <= 0) {
                        dao.upsert(fresh.copy(serverNumber = nextCeiling))
                    }
                }
            }
            inMemoryMaxAssignedNumber = nextCeiling
            updatePersistedServerCeiling(nextCeiling, persistedMax)
        }
    }

    suspend fun duplicateUserProfile(profileId: String): TunnelProfile? {
        if (!AppBuildMode.isAdminMode) {
            throw SecurityException("Duplicar perfiles solo está permitido en modo Admin.")
        }
        awaitStartupReadyOrThrow()
        return lockCoordinator.batchOrGcMutex.withLock {
            val (original, originalSecrets) = lockCoordinator.profileMutex(profileId).withLock {
                val entity = dao.getById(profileId) ?: return@withLock null
                try {
                    val (migrated, secrets) = ensureMigratedMaterialAlreadyLocked(entity)
                    migrated.toDomain() to secrets
                } catch (_: Throwable) {
                    null
                }
            } ?: return@withLock null

            val maxInDb = dao.getAllOnce().maxOfOrNull { it.serverNumber } ?: 0
            val persistedMax = settingsRepository?.settings?.first()?.lastAssignedServerNumber ?: 0
            val newNumber = maxOf(maxInDb, persistedMax, inMemoryMaxAssignedNumber) + 1
            val now = System.currentTimeMillis()
            val copyId = UUID.randomUUID().toString()
            val copyProfile = original.copy(
                id = copyId,
                serverNumber = newNumber,
                name = "${original.name} (Copia)",
                rawHttpPayload = "",
                origin = ProfileOrigin.LOCAL,
                remoteId = null,
                catalogVersion = 0L,
                secretRevision = 0L,
                isEditable = true,
                isExportable = true,
                pendingPrune = false,
                isFavorite = false,
                lastLatencyMs = null,
                healthStatus = ServerHealthStatus.UNTESTED,
                healthFailureReason = null,
                createdAtMillis = now,
                updatedAtMillis = now,
                editCount = 0
            )
            var committedRev = 0L
            var saveOk = false
            lockCoordinator.profileMutex(copyId).withLock {
                val res = cryptoManager.saveProfileSecretsVersionedLocked(
                    profileId = copyId,
                    expectedOldRevision = 0L,
                    secrets = originalSecrets,
                    allowClearExisting = false,
                    canDeleteLegacyFile = { dao.countLegacyRevisionProfilesInternal() == 0 },
                    commitRoomRevision = { newRev ->
                        dao.upsert(copyProfile.copy(secretRevision = newRev, rawHttpPayload = "").toEntity())
                        committedRev = newRev
                    }
                )
                saveOk = res.isSuccess
            }
            if (!saveOk) return@withLock null
            inMemoryMaxAssignedNumber = newNumber
            updatePersistedServerCeiling(newNumber, persistedMax)
            copyProfile.copy(secretRevision = committedRev)
        }
    }

    suspend fun deleteUserProfile(profileId: String): Result<Unit> {
        if (!AppBuildMode.isAdminMode) {
            return Result.failure(SecurityException("Eliminación de perfiles solo permitida en modo Admin."))
        }
        return try {
            awaitStartupReadyOrThrow()
            lockCoordinator.profileMutex(profileId).withLock {
                val entity = dao.getById(profileId) ?: return@withLock Result.success(Unit)
                if (vpnSessionCoordinator.isProfileProtected(entity.id, entity.remoteId)) {
                    return@withLock Result.failure(
                        IllegalStateException("Desconecta la sesión VPN activa antes de eliminar este perfil.")
                    )
                }
                dao.deleteById(profileId)
                cryptoManager.deleteProfileSecretsVersionedLocked(
                    profileId = profileId,
                    canDeleteLegacyFile = dao.countLegacyRevisionProfilesInternal() == 0
                )
                Result.success(Unit)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Pre-service VPN guard: verifies profile exists, is not pending prune, Vault is ready/valid,
     * and atomically registers the 15s Preparing reservation under N3 -> N5.
     */
    suspend fun prepareProfileForVpnLocked(profileId: String): Result<String> {
        return try {
            awaitStartupReadyOrThrow()
            lockCoordinator.profileMutex(profileId).withLock {
                val entity = dao.getById(profileId)
                    ?: return@withLock Result.failure(NoSuchElementException("El perfil seleccionado ya no existe."))
                if (entity.pendingPrune) {
                    return@withLock Result.failure(IllegalStateException("El servidor fue retirado del catálogo."))
                }
                val resolvedProtocol = TunnelProtocol.fromStoredName(entity.protocolName)
                if (!resolvedProtocol.isSupportedSsh) {
                    return@withLock Result.failure(
                        UnsupportedOperationException(
                            "El perfil '${entity.name}' (${entity.protocolName}) usa un protocolo legado o desconocido. Edítalo y guárdalo como SSH antes de conectar."
                        )
                    )
                }
                ensureMigratedMaterialAlreadyLocked(entity)
                val requestId = vpnSessionCoordinator.registerPreparing(entity.id, entity.remoteId)
                Result.success(requestId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun upsertCatalogBatch(
        syncedEntries: List<Pair<TunnelProfile, ProfileSecrets>>,
        catalogVersion: Long,
        pruneRemovedRemoteProfiles: Boolean
    ): Result<CatalogBatchApplyResult> {
        return try {
            awaitStartupReadyOrThrow()
            lockCoordinator.batchOrGcMutex.withLock {
                val allExisting = dao.getAllOnce()
                val existingById = allExisting.associateBy { it.id }
                val persistedMax = settingsRepository?.settings?.first()?.lastAssignedServerNumber ?: 0
                var currentCeiling = maxOf(
                    allExisting.maxOfOrNull { it.serverNumber } ?: 0,
                    persistedMax,
                    inMemoryMaxAssignedNumber
                )

                val syncedLocalIds = HashSet<String>(syncedEntries.size)
                val syncedRemoteIds = HashSet<String>(syncedEntries.size)
                val syncedProfiles = ArrayList<TunnelProfile>(syncedEntries.size)
                val isAdmin = AppBuildMode.isAdminMode

                for ((rawProfile, rawSecrets) in syncedEntries) {
                    val remoteKey = rawProfile.remoteId?.takeIf { it.isNotBlank() } ?: rawProfile.id
                    syncedRemoteIds.add(remoteKey)

                    val matchedByRemote = dao.getByRemoteId(remoteKey)
                    val matchedExisting = matchedByRemote ?: existingById[rawProfile.id]?.takeIf {
                        it.originName == ProfileOrigin.REMOTE.name ||
                            CLOUD_CATALOG_TAG in it.toDomain().tags
                    }

                    val targetId = matchedExisting?.id ?: run {
                        if (existingById[rawProfile.id] == null) {
                            rawProfile.id
                        } else {
                            // Never overwrite a LOCAL or DETACHED_LOCAL_COPY row sharing the same UUID
                            val candidate = "remote-$remoteKey"
                            if (existingById[candidate] == null) candidate else UUID.randomUUID().toString()
                        }
                    }
                    syncedLocalIds.add(targetId)

                    val existingDomain = matchedExisting?.toDomain()
                    val resolvedNumber = when {
                        existingDomain != null && existingDomain.serverNumber > 0 -> {
                            if (rawProfile.serverNumber > 0) rawProfile.serverNumber else existingDomain.serverNumber
                        }
                        rawProfile.serverNumber > 0 -> rawProfile.serverNumber
                        else -> {
                            currentCeiling += 1
                            currentCeiling
                        }
                    }
                    currentCeiling = maxOf(currentCeiling, resolvedNumber)

                    val sameRevision = existingDomain != null &&
                        existingDomain.updatedAtMillis == rawProfile.updatedAtMillis
                    val keepExistingHealth = sameRevision && existingDomain != null &&
                        existingDomain.healthStatus != ServerHealthStatus.UNTESTED

                    val effectiveRawPayload = rawSecrets.rawHttpPayload.ifEmpty { rawProfile.rawHttpPayload }
                    val mergedSecrets = rawSecrets.copy(rawHttpPayload = effectiveRawPayload)
                    val mergedTags = (rawProfile.tags + CLOUD_CATALOG_TAG).distinct()

                    val targetBase = rawProfile.copy(
                        id = targetId,
                        serverNumber = resolvedNumber,
                        rawHttpPayload = "",
                        origin = ProfileOrigin.REMOTE,
                        remoteId = remoteKey,
                        catalogVersion = catalogVersion,
                        isEditable = isAdmin,
                        isExportable = isAdmin,
                        pendingPrune = false,
                        isFavorite = existingDomain?.isFavorite ?: rawProfile.isFavorite,
                        lastLatencyMs = if (sameRevision && existingDomain != null) {
                            existingDomain.lastLatencyMs ?: rawProfile.lastLatencyMs
                        } else {
                            rawProfile.lastLatencyMs
                        },
                        healthStatus = if (keepExistingHealth && existingDomain != null) {
                            existingDomain.healthStatus
                        } else {
                            rawProfile.healthStatus
                        },
                        healthFailureReason = if (keepExistingHealth && existingDomain != null) {
                            existingDomain.healthFailureReason
                        } else {
                            rawProfile.healthFailureReason
                        },
                        noteHtmlEnabled = if (isAdmin) existingDomain?.noteHtmlEnabled ?: false else false,
                        noteHtml = if (isAdmin) existingDomain?.noteHtml.orEmpty() else "",
                        tags = mergedTags
                    )

                    var committedProfile = targetBase
                    lockCoordinator.profileMutex(targetId).withLock {
                        val currentRow = dao.getById(targetId)
                        val oldRev = currentRow?.secretRevision ?: 0L
                        val writeRes = cryptoManager.saveProfileSecretsVersionedLocked(
                            profileId = targetId,
                            expectedOldRevision = oldRev,
                            secrets = mergedSecrets,
                            allowClearExisting = true,
                            canDeleteLegacyFile = { dao.countLegacyRevisionProfilesInternal() == 0 },
                            commitRoomRevision = { newRev ->
                                val toPersist = targetBase.copy(secretRevision = newRev, rawHttpPayload = "")
                                dao.upsert(toPersist.toEntity())
                                committedProfile = toPersist
                            }
                        )
                        if (writeRes.isFailure) {
                            throw writeRes.exceptionOrNull()
                                ?: IllegalStateException("Error al guardar secretos del servidor remoto $targetId")
                        }
                    }
                    syncedProfiles += committedProfile
                }

                val immediatelyPruned = HashSet<String>()
                val deferredPruned = HashSet<String>()
                if (pruneRemovedRemoteProfiles) {
                    val staleCandidates = allExisting.filter { local ->
                        val isRemote = local.originName == ProfileOrigin.REMOTE.name ||
                            CLOUD_CATALOG_TAG in local.toDomain().tags
                        val remoteMatch = local.remoteId?.let { it in syncedRemoteIds } ?: false
                        isRemote && local.id !in syncedLocalIds && !remoteMatch
                    }
                    for (stale in staleCandidates) {
                        lockCoordinator.profileMutex(stale.id).withLock {
                            val fresh = dao.getById(stale.id) ?: return@withLock
                            if (vpnSessionCoordinator.isProfileProtected(fresh.id, fresh.remoteId)) {
                                dao.markPendingPrune(fresh.id, true)
                                deferredPruned.add(fresh.id)
                            } else {
                                dao.deleteById(fresh.id)
                                cryptoManager.deleteProfileSecretsVersionedLocked(
                                    profileId = fresh.id,
                                    canDeleteLegacyFile = dao.countLegacyRevisionProfilesInternal() == 0
                                )
                                immediatelyPruned.add(fresh.id)
                            }
                        }
                    }
                }

                inMemoryMaxAssignedNumber = currentCeiling
                updatePersistedServerCeiling(currentCeiling, persistedMax)
                Result.success(
                    CatalogBatchApplyResult(
                        syncedProfiles = syncedProfiles,
                        immediatelyPrunedIds = immediatelyPruned,
                        deferredPruneIds = deferredPruned
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun reconcilePendingPrunes(): Int {
        if (lockCoordinator.isStartupFailed()) return 0
        return runCatching {
            lockCoordinator.batchOrGcMutex.withLock {
                val pending = dao.getPendingPruneProfiles()
                var prunedCount = 0
                for (candidate in pending) {
                    lockCoordinator.profileMutex(candidate.id).withLock {
                        val fresh = dao.getById(candidate.id) ?: return@withLock
                        if (!fresh.pendingPrune) return@withLock
                        if (!vpnSessionCoordinator.isProfileProtected(fresh.id, fresh.remoteId)) {
                            dao.deleteById(fresh.id)
                            cryptoManager.deleteProfileSecretsVersionedLocked(
                                profileId = fresh.id,
                                canDeleteLegacyFile = dao.countLegacyRevisionProfilesInternal() == 0
                            )
                            prunedCount++
                        }
                    }
                }
                if (prunedCount > 0) {
                    AppLogger.info(TAG, "Limpieza diferida de catálogo completada ($prunedCount servidor(es) retirado(s))")
                }
                prunedCount
            }
        }.getOrDefault(0)
    }

    suspend fun runStartupVaultReconciliation(): Result<Unit> {
        val gcResult = cryptoManager.reconcileVaultStartupInternal(
            snapshotProvider = { dao.getVaultGcSnapshotInternal() },
            legacyCountProvider = { dao.countLegacyRevisionProfilesInternal() }
        )
        if (gcResult.isSuccess) {
            reconcilePendingPrunes()
        }
        return gcResult
    }

    suspend fun retryStartupReconciliation(): Result<Unit> {
        lockCoordinator.resetForRetry()
        return runStartupVaultReconciliation()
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

    private suspend fun updatePersistedServerCeiling(newCeiling: Int, persistedMax: Int) {
        val settingsRepo = settingsRepository ?: return
        if (newCeiling > persistedMax) {
            runCatching {
                settingsRepo.update { s ->
                    s.copy(lastAssignedServerNumber = maxOf(s.lastAssignedServerNumber, newCeiling))
                }
            }
        }
    }

    companion object {
        private const val TAG = "ProfileRepo"
        private const val CLOUD_CATALOG_TAG = "cloud-catalog"
    }
}
