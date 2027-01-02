package com.m3n54.photosync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class SyncedBucketFingerprint(
    val bucketName: String,
    val fingerprint: String
)

data class ClaimedRemoteMedia(
    val mediaStoreId: Long,
    val googleMediaItemId: String,
    val contentSha256: String?,
    val status: SyncStatus
)

data class GallerySyncRecord(
    val mediaStoreId: Long,
    val fingerprint: String,
    val bucketName: String,
    val status: SyncStatus,
    val errorMessage: String?,
    val googleMediaItemId: String?,
    val contentSha256: String?
) {
    val hasVerifiedBackupProof: Boolean
        get() = status == SyncStatus.SYNCED &&
            !googleMediaItemId.isNullOrBlank() &&
            !contentSha256.isNullOrBlank()
}

fun SyncedItemEntity.toGallerySyncRecord(): GallerySyncRecord = GallerySyncRecord(
    mediaStoreId = mediaStoreId,
    fingerprint = fingerprint,
    bucketName = bucketName,
    status = status,
    errorMessage = if (status == SyncStatus.FAILED) errorMessage else null,
    googleMediaItemId = googleMediaItemId,
    contentSha256 = contentSha256
)

@Dao
interface SyncItemDao {
    @Query("SELECT * FROM synced_items")
    fun observeAll(): Flow<List<SyncedItemEntity>>

    @Query(
        """
        SELECT mediaStoreId, fingerprint, bucketName, status,
               CASE WHEN status = 'FAILED' THEN errorMessage ELSE NULL END AS errorMessage,
               googleMediaItemId, contentSha256
        FROM synced_items
        """
    )
    fun observeGalleryRecords(): Flow<List<GallerySyncRecord>>

    @Query("SELECT * FROM synced_items")
    suspend fun getAll(): List<SyncedItemEntity>

    @Query(
        """
        SELECT mediaStoreId, fingerprint, bucketName, status,
               CASE WHEN status = 'FAILED' THEN errorMessage ELSE NULL END AS errorMessage,
               googleMediaItemId, contentSha256
        FROM synced_items
        """
    )
    suspend fun getGalleryRecords(): List<GallerySyncRecord>

    @Query("SELECT * FROM synced_items WHERE status = :status")
    suspend fun getByStatus(status: SyncStatus): List<SyncedItemEntity>

    @Query("SELECT DISTINCT bucketName, fingerprint FROM synced_items WHERE status IN ('SYNCED', 'LOCAL_DELETED')")
    suspend fun getSyncedBucketFingerprints(): List<SyncedBucketFingerprint>

    @Query(
        """
        SELECT mediaStoreId, googleMediaItemId, contentSha256, status
        FROM synced_items
        WHERE googleMediaItemId IS NOT NULL AND googleMediaItemId != ''
          AND status IN ('SYNCED', 'LOCAL_DELETED')
        """
    )
    suspend fun getClaimedRemoteMedia(): List<ClaimedRemoteMedia>

    @Query("SELECT * FROM synced_items WHERE mediaStoreId IN (:ids)")
    suspend fun getByIdsChunk(ids: List<Long>): List<SyncedItemEntity>

    @Transaction
    suspend fun getByIds(ids: List<Long>): List<SyncedItemEntity> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk -> getByIdsChunk(chunk) }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SyncedItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<SyncedItemEntity>)

    @Query("UPDATE synced_items SET status = :status, updatedAt = :updatedAt WHERE mediaStoreId IN (:ids)")
    suspend fun updateStatusForIdsChunk(ids: List<Long>, status: SyncStatus, updatedAt: Long)

    @Transaction
    suspend fun updateStatusForIds(ids: List<Long>, status: SyncStatus, updatedAt: Long) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            updateStatusForIdsChunk(chunk, status, updatedAt)
        }
    }

    @Query("UPDATE synced_items SET status = 'LOCAL_DELETED', updatedAt = :updatedAt WHERE mediaStoreId IN (:ids) AND status = 'SYNCED'")
    suspend fun markSyncedAsLocalDeletedChunk(ids: List<Long>, updatedAt: Long)

    @Transaction
    suspend fun markSyncedAsLocalDeleted(ids: List<Long>, updatedAt: Long) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            markSyncedAsLocalDeletedChunk(chunk, updatedAt)
        }
    }

    @Query("UPDATE synced_items SET status = :toStatus, updatedAt = :updatedAt WHERE status = :fromStatus")
    suspend fun resetStaleStatus(fromStatus: SyncStatus, toStatus: SyncStatus, updatedAt: Long)

    @Query("DELETE FROM synced_items")
    suspend fun clearAll()

    companion object {
        private const val SQLITE_IN_CHUNK_SIZE = 500
    }
}
