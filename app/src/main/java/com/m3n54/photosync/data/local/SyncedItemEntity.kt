package com.m3n54.photosync.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "synced_items")
data class SyncedItemEntity(
    @PrimaryKey val mediaStoreId: Long,
    val fingerprint: String,
    val bucketName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val status: SyncStatus,
    val googleMediaItemId: String?,
    val googleAlbumId: String?,
    val errorMessage: String?,
    val updatedAt: Long
)
