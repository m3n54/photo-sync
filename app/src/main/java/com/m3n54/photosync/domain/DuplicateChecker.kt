package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedBucketFingerprint
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.local.toGallerySyncRecord
import com.m3n54.photosync.data.media.LocalMediaItem

data class DuplicateIndex(
    val recordsById: Map<Long, GallerySyncRecord>,
    val syncedFingerprintsByBucket: Map<String, Set<String>>
) {
    companion object {
        fun fromRecords(
            records: List<GallerySyncRecord>,
            extraSyncedBucketFingerprints: List<SyncedBucketFingerprint> = emptyList()
        ): DuplicateIndex {
            val byId = HashMap<Long, GallerySyncRecord>(records.size)
            val byBucket = HashMap<String, MutableSet<String>>()
            for (rec in records) {
                byId[rec.mediaStoreId] = rec
                if (rec.status == SyncStatus.SYNCED || rec.status == SyncStatus.LOCAL_DELETED) {
                    byBucket.getOrPut(rec.bucketName) { HashSet() }.add(rec.fingerprint)
                }
            }
            for (item in extraSyncedBucketFingerprints) {
                byBucket.getOrPut(item.bucketName) { HashSet() }.add(item.fingerprint)
            }
            return DuplicateIndex(
                recordsById = byId,
                syncedFingerprintsByBucket = byBucket
            )
        }

        fun from(
            records: List<SyncedItemEntity>,
            extraSyncedBucketFingerprints: List<SyncedBucketFingerprint> = emptyList()
        ): DuplicateIndex = fromRecords(
            records = records.map { it.toGallerySyncRecord() },
            extraSyncedBucketFingerprints = extraSyncedBucketFingerprints
        )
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
        val bucketFps = index.syncedFingerprintsByBucket[bucketName] ?: return false
        return fingerprint in bucketFps
    }

    fun isEligibleForFreeUpRecord(
        item: LocalMediaItem,
        record: GallerySyncRecord?
    ): Boolean {
        if (record == null) return false
        return record.mediaStoreId == item.mediaStoreId &&
            record.status == SyncStatus.SYNCED &&
            record.fingerprint == item.fingerprint &&
            record.hasVerifiedBackupProof
    }

    fun isEligibleForFreeUp(
        item: LocalMediaItem,
        record: SyncedItemEntity?
    ): Boolean = isEligibleForFreeUpRecord(item, record?.toGallerySyncRecord())
}
