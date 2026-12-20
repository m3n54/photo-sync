package com.m3n54.photosync.ui.gallery

import android.content.ContentResolver
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import com.m3n54.photosync.domain.PendingQueueFilter
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class MediaItemWithStatus(
    val media: LocalMediaItem,
    val status: SyncStatus,
    val errorMessage: String? = null
)

data class GalleryDateSection(
    val dateLabel: String,
    val items: List<MediaItemWithStatus>
)

data class GalleryUiState(
    val items: List<MediaItemWithStatus> = emptyList(),
    val groupedSections: List<GalleryDateSection> = emptyList(),
    val buckets: List<String> = emptyList(),
    val selectedBucket: String? = null,
    val selectedIds: Set<Long> = emptySet(),
    val pendingBackupIds: List<Long> = emptyList(),
    val freeUpEligibleItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val syncProgress: SyncProgress = SyncProgress(),
    val hasPartialMediaAccess: Boolean = false,
    val gridColumns: Int = SyncSettings.DEFAULT_GRID_COLUMNS
)

object GalleryStateMapper {
    private val dateFormatter: DateTimeFormatter = DateTimeFormatter
        .ofPattern("dd MMM yyyy", Locale.forLanguageTag("id-ID"))
        .withZone(ZoneId.systemDefault())

    fun merge(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        selectedBucket: String?,
        settings: SyncSettings = SyncSettings()
    ): GalleryUiState {
        val index = DuplicateIndex.from(records)
        val buckets = MediaStoreRepository.extractBuckets(media)
        val effectiveBucket = if (selectedBucket != null && selectedBucket in buckets) {
            selectedBucket
        } else {
            null
        }

        val allMerged = media.map { item ->
            val record = index.recordsById[item.mediaStoreId]
            val status = when {
                record?.status == SyncStatus.LOCAL_DELETED && record.fingerprint == item.fingerprint ->
                    SyncStatus.LOCAL_DELETED
                DuplicateChecker.isAlreadySynced(item.mediaStoreId, item.fingerprint, index) ->
                    SyncStatus.SYNCED
                record != null && record.fingerprint == item.fingerprint ->
                    record.status
                else -> SyncStatus.PENDING
            }
            MediaItemWithStatus(
                media = item,
                status = status,
                errorMessage = if (status == SyncStatus.FAILED) record?.errorMessage else null
            )
        }

        val filtered = if (effectiveBucket == null) {
            allMerged
        } else {
            allMerged.filter { it.media.bucketName == effectiveBucket }
        }

        val groupedSections = filtered
            .groupBy { dateFormatter.format(Instant.ofEpochMilli(it.media.dateTakenMillis)) }
            .map { (label, groupItems) -> GalleryDateSection(label, groupItems) }

        val pendingTargets = filtered.filter { entry ->
            val eligibleStatus = entry.status == SyncStatus.PENDING || entry.status == SyncStatus.FAILED
            val matchesScope = effectiveBucket != null ||
                PendingQueueFilter.isFolderMonitored(entry.media.bucketName, settings)
            eligibleStatus && matchesScope
        }.map { it.media.mediaStoreId }

        val freeUpTargets = filtered
            .filter { entry ->
                entry.status == SyncStatus.SYNCED &&
                    DuplicateChecker.isEligibleForFreeUp(entry.media, index.recordsById[entry.media.mediaStoreId])
            }
            .map { it.media }

        return GalleryUiState(
            items = filtered,
            groupedSections = groupedSections,
            buckets = buckets,
            selectedBucket = effectiveBucket,
            pendingBackupIds = pendingTargets,
            freeUpEligibleItems = freeUpTargets,
            freeUpBytes = freeUpTargets.sumOf { it.sizeBytes },
            gridColumns = settings.galleryGridColumns.coerceIn(
                SyncSettings.MIN_GRID_COLUMNS,
                SyncSettings.MAX_GRID_COLUMNS
            )
        )
    }

    fun selectFreeUpTargets(
        eligibleItems: List<LocalMediaItem>,
        selectedIds: Set<Long>
    ): List<LocalMediaItem> {
        if (selectedIds.isEmpty()) return eligibleItems
        return eligibleItems.filter { it.mediaStoreId in selectedIds }
    }
}

class GalleryViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val syncItemDao: SyncItemDao,
    private val mediaCacheRepo: MediaCacheRepository,
    private val mediaRepo: MediaStoreRepository,
    private val prefsStore: SyncPreferencesStore,
    private val contentResolver: ContentResolver
) : ViewModel() {

    private val selectedBucket = MutableStateFlow<String?>(null)
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val partialAccess = MutableStateFlow(false)

    var pendingDeleteIds: List<Long>
        get() = savedStateHandle.get<LongArray>(KEY_PENDING_DELETE_IDS)?.toList().orEmpty()
        set(value) {
            savedStateHandle[KEY_PENDING_DELETE_IDS] = value.toLongArray()
        }

    private val mergedStateFlow = combine(
        mediaCacheRepo.mediaFlow,
        syncItemDao.observeAll(),
        selectedBucket,
        prefsStore.settings
    ) { media, records, bucket, settings ->
        GalleryStateMapper.merge(
            media = media,
            records = records,
            selectedBucket = bucket,
            settings = settings
        )
    }.flowOn(Dispatchers.Default)

    val uiState: StateFlow<GalleryUiState> = combine(
        mergedStateFlow,
        selectedIds,
        BackupProgressBus.progress,
        partialAccess
    ) { base, selection, progress, isPartial ->
        val validSelection = if (selection.isEmpty()) emptySet() else {
            val visibleIds = base.items.asSequence().map { it.media.mediaStoreId }.toSet()
            selection.intersect(visibleIds)
        }
        base.copy(
            selectedIds = validSelection,
            syncProgress = progress,
            hasPartialMediaAccess = isPartial
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryUiState())

    fun refreshGallery() {
        viewModelScope.launch {
            mediaCacheRepo.refresh(force = true)
        }
    }

    fun setPartialAccess(isPartial: Boolean) {
        partialAccess.value = isPartial
    }

    fun selectBucket(bucket: String?) {
        selectedBucket.value = bucket
        selectedIds.value = emptySet()
    }

    fun setGalleryGridColumns(columns: Int) {
        prefsStore.setGalleryGridColumns(columns)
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

    suspend fun verifyEligibleForDelete(candidates: List<LocalMediaItem>): List<LocalMediaItem> {
        if (candidates.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            val recordsById = syncItemDao.getByIds(candidates.map { it.mediaStoreId })
                .associateBy { it.mediaStoreId }
            MediaDeleteHelper.verifyItemsBeforeDelete(
                items = candidates,
                recordsById = recordsById,
                liveLookup = { ids -> mediaRepo.loadMediaByIds(ids).associateBy { it.mediaStoreId } },
                contentResolver = contentResolver
            )
        }
    }

    fun markLocalDeleted(ids: List<Long>) {
        if (ids.isEmpty()) return
        val deletedSet = ids.toSet()
        selectedIds.value = selectedIds.value - deletedSet
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                syncItemDao.updateStatusForIds(ids, SyncStatus.LOCAL_DELETED, System.currentTimeMillis())
            }
            refreshGallery()
        }
    }

    private companion object {
        const val KEY_PENDING_DELETE_IDS = "pending_delete_ids"
    }
}
