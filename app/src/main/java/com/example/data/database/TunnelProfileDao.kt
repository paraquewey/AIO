package com.example.data.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class VaultGcProfileSnapshot(
    val id: String,
    val secretRevision: Long,
    val hasLegacyRawPayload: Boolean
)

@Dao
interface TunnelProfileDao {
    @Query("SELECT * FROM tunnel_profiles WHERE pendingPrune = 0 ORDER BY isFavorite DESC, updatedAtMillis DESC")
    fun observeAll(): Flow<List<TunnelProfileEntity>>

    @Query("SELECT * FROM tunnel_profiles WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TunnelProfileEntity?

    @Query("SELECT * FROM tunnel_profiles WHERE remoteId = :remoteId LIMIT 1")
    suspend fun getByRemoteId(remoteId: String): TunnelProfileEntity?

    @Query("SELECT * FROM tunnel_profiles")
    suspend fun getAllOnce(): List<TunnelProfileEntity>

    @Query("SELECT * FROM tunnel_profiles WHERE pendingPrune = 1")
    suspend fun getPendingPruneProfiles(): List<TunnelProfileEntity>

    @Query("SELECT id, secretRevision, (CASE WHEN length(rawHttpPayload) > 0 THEN 1 ELSE 0 END) AS hasLegacyRawPayload FROM tunnel_profiles")
    suspend fun getVaultGcSnapshotInternal(): List<VaultGcProfileSnapshot>

    @Query("SELECT COUNT(*) FROM tunnel_profiles WHERE secretRevision = 0")
    suspend fun countLegacyRevisionProfilesInternal(): Int

    @Query("SELECT COUNT(*) FROM tunnel_profiles")
    suspend fun countProfiles(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TunnelProfileEntity)

    @Query("DELETE FROM tunnel_profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE tunnel_profiles SET pendingPrune = :pendingPrune WHERE id = :id")
    suspend fun markPendingPrune(id: String, pendingPrune: Boolean)

    @Query(
        "UPDATE tunnel_profiles SET secretRevision = :secretRevision, rawHttpPayload = '' WHERE id = :id AND secretRevision = :expectedOldRevision"
    )
    suspend fun updateSecretRevisionAndClearPayload(
        id: String,
        expectedOldRevision: Long,
        secretRevision: Long
    ): Int

    @Transaction
    suspend fun applyCatalogSyncTransaction(
        upserts: List<TunnelProfileEntity>,
        deleteIds: List<String>,
        pendingPruneIds: List<String>
    ) {
        upserts.forEach { upsert(it) }
        deleteIds.forEach { deleteById(it) }
        pendingPruneIds.forEach { markPendingPrune(it, true) }
    }

    @Query("UPDATE tunnel_profiles SET lastLatencyMs = :latencyMs WHERE id = :id")
    suspend fun updateLatency(id: String, latencyMs: Long?)

    @Query(
        "UPDATE tunnel_profiles SET healthStatusName = :healthStatusName, lastLatencyMs = :latencyMs, healthFailureReason = :healthFailureReason WHERE id = :id"
    )
    suspend fun updateHealth(
        id: String,
        healthStatusName: String,
        latencyMs: Long?,
        healthFailureReason: String?
    )

    @Query("UPDATE tunnel_profiles SET isFavorite = :favorite WHERE id = :id")
    suspend fun setFavorite(id: String, favorite: Boolean)
}
