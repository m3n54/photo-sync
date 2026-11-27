package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem

object PendingQueueFilter {

    fun isFolderMonitored(bucketName: String, settings: SyncSettings): Boolean {
        return settings.monitorAllFolders || bucketName in settings.monitoredFolders
    }

    fun selectPendingItems(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        settings: SyncSettings
    ): List<LocalMediaItem> {
        val byId = records.associateBy { it.mediaStoreId }
        val syncedFps = records
            .filter { it.status == SyncStatus.SYNCED || it.status == SyncStatus.LOCAL_DELETED }
            .map { it.fingerprint }
            .toSet()

        return media.filter { item ->
            isFolderMonitored(item.bucketName, settings) &&
                !DuplicateChecker.isAlreadySynced(item.mediaStoreId, item.fingerprint, byId, syncedFps)
        }
    }
}
