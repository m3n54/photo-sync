package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedBucketFingerprint
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem

data class DuplicateIndex(
    val recordsById: Map<Long, SyncedItemEntity>,
    val syncedBucketFingerprints: Set<Pair<String, String>>
) {
    companion object {
        fun from(
            records: List<SyncedItemEntity>,
            extraSyncedBucketFingerprints: List<SyncedBucketFingerprint> = emptyList()
        ): DuplicateIndex {
            val byId = records.associateBy { it.mediaStoreId }
            val syncedBucketFps = buildSet {
                records.forEach { rec ->
                    if (rec.status == SyncStatus.SYNCED || rec.status == SyncStatus.LOCAL_DELETED) {
                        add(rec.bucketName to rec.fingerprint)
                    }
                }
                extraSyncedBucketFingerprints.forEach { item ->
                    add(item.bucketName to item.fingerprint)
                }
            }
            return DuplicateIndex(
                recordsById = byId,
                syncedBucketFingerprints = syncedBucketFps
            )
        }
    }
}

object DuplicateChecker {
    fun isAlreadySynced(
        item: LocalMediaItem,
        index: DuplicateIndex
    ): Boolean = isAlreadySynced(
        mediaStoreId = item.mediaStoreId,
        bucketName = item.bucketName,
        fingerprint = item.fingerprint,
        index = index
    )

    fun isAlreadySynced(
        mediaStoreId: Long,
        bucketName: String,
        fingerprint: String,
        index: DuplicateIndex
    ): Boolean {
        val byId = index.recordsById[mediaStoreId]
        if (byId != null) {
            if (byId.fingerprint != fingerprint) return false
            return byId.status == SyncStatus.SYNCED || byId.status == SyncStatus.LOCAL_DELETED
        }
        return (bucketName to fingerprint) in index.syncedBucketFingerprints
    }

    fun isEligibleForFreeUp(
        item: LocalMediaItem,
        record: SyncedItemEntity?
    ): Boolean {
        if (record == null) return false
        return record.mediaStoreId == item.mediaStoreId &&
            record.status == SyncStatus.SYNCED &&
            record.fingerprint == item.fingerprint &&
            !record.googleMediaItemId.isNullOrBlank() &&
            !record.contentSha256.isNullOrBlank()
    }
}
