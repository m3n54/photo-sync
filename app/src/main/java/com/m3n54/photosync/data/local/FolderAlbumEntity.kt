package com.m3n54.photosync.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "folder_album_map")
data class FolderAlbumEntity(
    @PrimaryKey val bucketName: String,
    val googleAlbumId: String,
    val albumTitle: String,
    val createdAt: Long
)
