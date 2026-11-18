package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.remote.PhotosApiClient

class AlbumResolver(
    private val folderAlbumDao: FolderAlbumDao,
    private val apiClient: PhotosApiClient
) {
    suspend fun resolveOrCreateAlbumId(accessToken: String, bucketName: String): String {
        val cached = folderAlbumDao.getByBucket(bucketName)
        if (cached != null) return cached.googleAlbumId

        val existing = apiClient.listAppAlbums(accessToken)
            .firstOrNull { it.title.equals(bucketName, ignoreCase = false) }
        val target = existing ?: apiClient.createAlbum(accessToken, bucketName)

        folderAlbumDao.upsert(
            FolderAlbumEntity(
                bucketName = bucketName,
                googleAlbumId = target.id,
                albumTitle = target.title ?: bucketName,
                createdAt = System.currentTimeMillis()
            )
        )
        return target.id
    }
}
