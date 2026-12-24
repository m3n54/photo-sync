package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.local.toGallerySyncRecord
import com.m3n54.photosync.data.media.LocalMediaItem

object PendingQueueFilter {

    fun isFolderMonitored(bucketName: String, settings: SyncSettings): Boolean {
        return settings.monitorAllFolders || bucketName in settings.monitoredFolders
    }

    fun selectPendingItemsFromRecords(
        media: List<LocalMediaItem>,
        records: List<GallerySyncRecord>,
        settings: SyncSettings
    ): List<LocalMediaItem> {
        val index = DuplicateIndex.fromRecords(records)
        return media.filter { item ->
            isFolderMonitored(item.bucketName, settings) &&
                !DuplicateChecker.isAlreadySynced(item, index)
        }
    }

    fun selectPendingItems(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        settings: SyncSettings
    ): List<LocalMediaItem> = selectPendingItemsFromRecords(
        media = media,
        records = records.map { it.toGallerySyncRecord() },
        settings = settings
    )
}
