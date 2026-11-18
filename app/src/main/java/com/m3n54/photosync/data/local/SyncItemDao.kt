package com.m3n54.photosync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncItemDao {
    @Query("SELECT * FROM synced_items")
    fun observeAll(): Flow<List<SyncedItemEntity>>

    @Query("SELECT * FROM synced_items")
    suspend fun getAll(): List<SyncedItemEntity>

    @Query("SELECT * FROM synced_items WHERE status = :status")
    suspend fun getByStatus(status: SyncStatus): List<SyncedItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SyncedItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<SyncedItemEntity>)

    @Query("UPDATE synced_items SET status = :status, updatedAt = :updatedAt WHERE mediaStoreId IN (:ids)")
    suspend fun updateStatusForIds(ids: List<Long>, status: SyncStatus, updatedAt: Long)

    @Query("DELETE FROM synced_items")
    suspend fun clearAll()
}
