package com.m3n54.photosync.ui.gallery

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.PendingQueueFilter
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MediaItemWithStatus(
    val media: LocalMediaItem,
    val status: SyncStatus,
    val errorMessage: String? = null
)

data class GalleryUiState(
    val items: List<MediaItemWithStatus> = emptyList(),
    val buckets: List<String> = listOf("All"),
    val selectedBucket: String = "All",
    val selectedIds: Set<Long> = emptySet(),
    val pendingBackupIds: List<Long> = emptyList(),
    val freeUpEligibleItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val syncProgress: SyncProgress = SyncProgress()
)

object GalleryStateMapper {
    fun merge(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        selectedBucket: String,
        settings: SyncSettings = SyncSettings()
    ): GalleryUiState {
        val byId = records.associateBy { it.mediaStoreId }
        val syncedFps = records
            .filter { it.status == SyncStatus.SYNCED || it.status == SyncStatus.LOCAL_DELETED }
            .map { it.fingerprint }
            .toSet()

        val allMerged = media.map { item ->
            val record = byId[item.mediaStoreId]
            val status = when {
                record?.status == SyncStatus.LOCAL_DELETED -> SyncStatus.LOCAL_DELETED
                DuplicateChecker.isAlreadySynced(item.mediaStoreId, item.fingerprint, byId, syncedFps) -> SyncStatus.SYNCED
                record != null -> record.status
                else -> SyncStatus.PENDING
            }
            MediaItemWithStatus(item, status, record?.errorMessage)
        }

        val filtered = if (selectedBucket == "All") {
            allMerged
        } else {
            allMerged.filter { it.media.bucketName == selectedBucket }
        }

        val pendingTargets = filtered.filter { entry ->
            val eligibleStatus = entry.status == SyncStatus.PENDING || entry.status == SyncStatus.FAILED
            val matchesScope = selectedBucket != "All" ||
                PendingQueueFilter.isFolderMonitored(entry.media.bucketName, settings)
            eligibleStatus && matchesScope
        }.map { it.media.mediaStoreId }

        val freeUpTargets = filtered.filter { it.status == SyncStatus.SYNCED }.map { it.media }
        return GalleryUiState(
            items = filtered,
            buckets = listOf("All") + MediaStoreRepository.extractBuckets(media),
            selectedBucket = selectedBucket,
            pendingBackupIds = pendingTargets,
            freeUpEligibleItems = freeUpTargets,
            freeUpBytes = freeUpTargets.sumOf { it.sizeBytes }
        )
    }
}

private data class GalleryInputs(
    val media: List<LocalMediaItem>,
    val records: List<SyncedItemEntity>,
    val bucket: String,
    val selection: Set<Long>,
    val settings: SyncSettings
)

class GalleryViewModel(application: Application) : AndroidViewModel(application) {
    private val db = SyncDatabase.getInstance(application)
    private val mediaRepo = MediaStoreRepository(application.contentResolver)
    private val prefsStore = SyncPreferencesStore.getInstance(application)

    private val localMedia = MutableStateFlow<List<LocalMediaItem>>(emptyList())
    private val selectedBucket = MutableStateFlow("All")
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())

    private val baseInputs = combine(
        localMedia,
        db.syncItemDao().observeAll(),
        selectedBucket,
        selectedIds,
        prefsStore.settings
    ) { media, records, bucket, selection, settings ->
        GalleryInputs(media, records, bucket, selection, settings)
    }

    val uiState: StateFlow<GalleryUiState> = combine(
        baseInputs,
        BackupProgressBus.progress
    ) { inputs, progress ->
        GalleryStateMapper.merge(
            media = inputs.media,
            records = inputs.records,
            selectedBucket = inputs.bucket,
            settings = inputs.settings
        ).copy(
            selectedIds = inputs.selection,
            syncProgress = progress
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryUiState())

    fun refreshGallery() {
        viewModelScope.launch {
            localMedia.value = mediaRepo.loadAllMedia()
        }
    }

    fun selectBucket(bucket: String) {
        selectedBucket.value = bucket
    }

    fun toggleSelection(id: Long) {
        selectedIds.value = if (id in selectedIds.value) {
            selectedIds.value - id
        } else {
            selectedIds.value + id
        }
    }

    fun clearSelection() {
        selectedIds.value = emptySet()
    }

    fun dismissBackupSummary() {
        BackupProgressBus.clearSummary()
    }

    fun markLocalDeleted(ids: List<Long>) {
        viewModelScope.launch {
            db.syncItemDao().updateStatusForIds(ids, SyncStatus.LOCAL_DELETED, System.currentTimeMillis())
            refreshGallery()
        }
    }
}
