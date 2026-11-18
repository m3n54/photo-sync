package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity

object DuplicateChecker {
    fun isAlreadySynced(
        mediaStoreId: Long,
        fingerprint: String,
        recordsById: Map<Long, SyncedItemEntity>,
        syncedFingerprints: Set<String>
    ): Boolean {
        val byId = recordsById[mediaStoreId]
        if (byId?.status == SyncStatus.SYNCED || byId?.status == SyncStatus.LOCAL_DELETED) {
            return true
        }
        return fingerprint in syncedFingerprints
    }
}
