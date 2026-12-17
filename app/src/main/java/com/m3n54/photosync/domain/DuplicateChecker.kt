package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem

data class DuplicateIndex(
    val recordsById: Map<Long, SyncedItemEntity>,
    val syncedFingerprints: Set<String>
) {
    companion object {
        fun from(records: List<SyncedItemEntity>): DuplicateIndex {
            val byId = records.associateBy { it.mediaStoreId }
            val syncedFps = records
                .asSequence()
                .filter { it.status == SyncStatus.SYNCED || it.status == SyncStatus.LOCAL_DELETED }
                .map { it.fingerprint }
                .toSet()
            return DuplicateIndex(recordsById = byId, syncedFingerprints = syncedFps)
        }
    }
}

object DuplicateChecker {
    fun isAlreadySynced(
        mediaStoreId: Long,
        fingerprint: String,
        index: DuplicateIndex
    ): Boolean {
        val byId = index.recordsById[mediaStoreId]
        if (byId != null) {
            if (byId.fingerprint != fingerprint) return false
            return byId.status == SyncStatus.SYNCED || byId.status == SyncStatus.LOCAL_DELETED
        }
        return fingerprint in index.syncedFingerprints
    }

    @Deprecated("Replaced in Task 9")
    fun isAlreadySynced(
        mediaStoreId: Long,
        fingerprint: String,
        recordsById: Map<Long, SyncedItemEntity>,
        syncedFingerprints: Set<String>
    ): Boolean = isAlreadySynced(mediaStoreId, fingerprint, DuplicateIndex(recordsById, syncedFingerprints))

    fun isEligibleForFreeUp(
        item: LocalMediaItem,
        record: SyncedItemEntity?
    ): Boolean {
        if (record == null) return false
        return record.mediaStoreId == item.mediaStoreId &&
            record.status == SyncStatus.SYNCED &&
            record.fingerprint == item.fingerprint &&
            !record.googleMediaItemId.isNullOrBlank()
    }
}
