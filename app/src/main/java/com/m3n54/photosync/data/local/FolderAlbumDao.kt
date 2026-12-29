package com.m3n54.photosync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface FolderAlbumDao {
    @Query("SELECT * FROM folder_album_map ORDER BY createdAt DESC, albumTitle COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<FolderAlbumEntity>>

    @Query("SELECT * FROM folder_album_map ORDER BY createdAt DESC, albumTitle COLLATE NOCASE ASC")
    suspend fun getAll(): List<FolderAlbumEntity>

    @Query("SELECT * FROM folder_album_map WHERE bucketName = :bucketName LIMIT 1")
    suspend fun getByBucket(bucketName: String): FolderAlbumEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: FolderAlbumEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<FolderAlbumEntity>)

    @Query("DELETE FROM folder_album_map WHERE bucketName = :bucketName")
    suspend fun deleteByBucket(bucketName: String)

    @Query("DELETE FROM folder_album_map")
    suspend fun clearAll()
}
