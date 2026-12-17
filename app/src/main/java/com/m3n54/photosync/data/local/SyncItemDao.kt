package com.m3n54.photosync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncItemDao {
    @Query("SELECT * FROM synced_items")
    fun observeAll(): Flow<List<SyncedItemEntity>>

    @Query("SELECT * FROM synced_items")
    suspend fun getAll(): List<SyncedItemEntity>

    @Query("SELECT * FROM synced_items WHERE status = :status")
    suspend fun getByStatus(status: SyncStatus): List<SyncedItemEntity>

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

    @Query("UPDATE synced_items SET status = :toStatus, updatedAt = :updatedAt WHERE status = :fromStatus")
    suspend fun resetStaleStatus(fromStatus: SyncStatus, toStatus: SyncStatus, updatedAt: Long)

    @Query("DELETE FROM synced_items")
    suspend fun clearAll()

    companion object {
        private const val SQLITE_IN_CHUNK_SIZE = 500
    }
}
