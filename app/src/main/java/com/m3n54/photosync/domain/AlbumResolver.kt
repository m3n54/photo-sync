package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.FolderAlbumEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AlbumResolver(
    private val folderAlbumDao: FolderAlbumDao,
    private val apiClient: PhotosRemoteGateway,
    private val canPersist: () -> Boolean = { true }
) {
    private val mutex = Mutex()
    private val remoteTitleToIdCache = mutableMapOf<String, String>()
    private var fetchedRemoteList = false

    suspend fun resolveOrCreateAlbumId(accessToken: String, bucketName: String): String = mutex.withLock {
        val cached = folderAlbumDao.getByBucket(bucketName)
        if (cached != null) return cached.googleAlbumId

        if (!fetchedRemoteList) {
            val remoteAlbums = apiClient.listAppAlbums(accessToken)
            for (album in remoteAlbums) {
                val title = BackupAlbumTarget.sanitizeAlbumTitle(album.title) ?: continue
                remoteTitleToIdCache.putIfAbsent(title, album.id)
            }
            fetchedRemoteList = true
        }

        val existingId = remoteTitleToIdCache[bucketName]
        val resolvedId = if (existingId != null) {
            existingId
        } else {
            val created = apiClient.createAlbum(accessToken, bucketName)
            remoteTitleToIdCache[bucketName] = created.id
            created.id
        }

        if (!canPersist()) {
            throw AuthExpiredException("Sesi akun berubah.")
        }
        folderAlbumDao.upsert(
            FolderAlbumEntity(
                bucketName = bucketName,
                googleAlbumId = resolvedId,
                albumTitle = bucketName,
                createdAt = System.currentTimeMillis()
            )
        )
        resolvedId
    }

    suspend fun evictBucket(bucketName: String) = mutex.withLock {
        folderAlbumDao.deleteByBucket(bucketName)
        remoteTitleToIdCache.remove(bucketName)
        fetchedRemoteList = false
    }
}
