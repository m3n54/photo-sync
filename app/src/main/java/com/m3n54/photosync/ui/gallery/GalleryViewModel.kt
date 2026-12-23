package com.m3n54.photosync.ui.gallery

import android.content.ContentResolver
import android.content.IntentSender
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.R
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.media.RecoverableDeleteItem
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import com.m3n54.photosync.domain.PendingQueueFilter
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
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
    val errorMessage: String? = null,
    val canDeleteLocal: Boolean = false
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
    val eligiblePendingIdSet: Set<Long> = emptySet(),
    val pendingBackupIds: List<Long> = emptyList(),
    val freeUpEligibleItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val hasPartialMediaAccess: Boolean = false,
    val isFreeUpInProgress: Boolean = false,
    val gridColumns: Int = SyncSettings.DEFAULT_GRID_COLUMNS
)

sealed interface FreeUpEvent {
    data class LaunchSystemDelete(val intentSender: IntentSender) : FreeUpEvent
    data class LaunchRecoverableDelete(val intentSender: IntentSender) : FreeUpEvent
    data class ShowToast(
        @StringRes val messageResId: Int,
        val formatArgs: List<Any> = emptyList(),
        val longDuration: Boolean = false
    ) : FreeUpEvent
}

object GalleryStateMapper {
    private fun dateFormatter(): DateTimeFormatter = DateTimeFormatter
        .ofPattern("dd MMM yyyy", Locale.forLanguageTag("id-ID"))
        .withZone(ZoneId.systemDefault())

    fun merge(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        selectedBucket: String?,
        settings: SyncSettings = SyncSettings()
    ): GalleryUiState {
        val formatter = dateFormatter()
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
                DuplicateChecker.isAlreadySynced(item, index) ->
                    SyncStatus.SYNCED
                record != null && record.fingerprint == item.fingerprint ->
                    record.status
                else -> SyncStatus.PENDING
            }
            val canDeleteLocal = status == SyncStatus.SYNCED &&
                DuplicateChecker.isEligibleForFreeUp(item, record)
            MediaItemWithStatus(
                media = item,
                status = status,
                errorMessage = if (status == SyncStatus.FAILED) record?.errorMessage else null,
                canDeleteLocal = canDeleteLocal
            )
        }

        val filtered = if (effectiveBucket == null) {
            allMerged
        } else {
            allMerged.filter { it.media.bucketName == effectiveBucket }
        }

        val groupedSections = filtered
            .groupBy { formatter.format(Instant.ofEpochMilli(it.media.dateTakenMillis)) }
            .map { (label, groupItems) -> GalleryDateSection(label, groupItems) }

        val eligiblePendingIdSet = filtered
            .asSequence()
            .filter { it.status == SyncStatus.PENDING || it.status == SyncStatus.FAILED }
            .map { it.media.mediaStoreId }
            .toSet()

        val pendingTargets = filtered.filter { entry ->
            val eligibleStatus = entry.status == SyncStatus.PENDING || entry.status == SyncStatus.FAILED
            val matchesScope = effectiveBucket != null ||
                PendingQueueFilter.isFolderMonitored(entry.media.bucketName, settings)
            eligibleStatus && matchesScope
        }.map { it.media.mediaStoreId }

        val freeUpTargets = filtered
            .filter { it.canDeleteLocal }
            .map { it.media }

        return GalleryUiState(
            items = filtered,
            groupedSections = groupedSections,
            buckets = buckets,
            selectedBucket = effectiveBucket,
            eligiblePendingIdSet = eligiblePendingIdSet,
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
    private val contentResolver: ContentResolver,
    private val authEpochProvider: () -> Long = { 0L },
    private val onBeforeReadDb: suspend () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val selectedBucket = MutableStateFlow<String?>(null)
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val partialAccess = MutableStateFlow(false)
    private val freeUpInProgress = MutableStateFlow(false)

    private val _freeUpEvents = MutableSharedFlow<FreeUpEvent>(extraBufferCapacity = 8)
    val freeUpEvents: SharedFlow<FreeUpEvent> = _freeUpEvents.asSharedFlow()

    val syncProgress: StateFlow<SyncProgress> = BackupProgressBus.progress

    private val recoverableQueue = ArrayDeque<RecoverableDeleteItem>()
    private var activeRecoverableItem: RecoverableDeleteItem? = null
    private var freeUpStartEpoch: Long = 0L

    var pendingDeleteIds: List<Long>
        get() = savedStateHandle.get<LongArray>(KEY_PENDING_DELETE_IDS)?.toList().orEmpty()
        set(value) {
            savedStateHandle[KEY_PENDING_DELETE_IDS] = value.toLongArray()
        }

    private val folderScopeFlow = prefsStore.settings
        .map { it.monitorAllFolders to it.monitoredFolders }
        .distinctUntilChanged()

    private val gridColumnsFlow = prefsStore.settings
        .map {
            it.galleryGridColumns.coerceIn(
                SyncSettings.MIN_GRID_COLUMNS,
                SyncSettings.MAX_GRID_COLUMNS
            )
        }
        .distinctUntilChanged()

    private val mergedStateFlow = combine(
        mediaCacheRepo.mediaFlow,
        syncItemDao.observeAll(),
        selectedBucket,
        folderScopeFlow
    ) { media, records, bucket, (monitorAll, monitoredFolders) ->
        val merged = GalleryStateMapper.merge(
            media = media,
            records = records,
            selectedBucket = bucket,
            settings = SyncSettings(
                monitorAllFolders = monitorAll,
                monitoredFolders = monitoredFolders
            )
        )
        if (bucket != null && media.isNotEmpty() && merged.selectedBucket == null) {
            selectedBucket.value = null
        }
        merged
    }.flowOn(defaultDispatcher)

    val uiState: StateFlow<GalleryUiState> = combine(
        mergedStateFlow,
        selectedIds,
        partialAccess,
        freeUpInProgress,
        gridColumnsFlow
    ) { base, selection, isPartial, isFreeUpBusy, gridColumns ->
        val validSelection = if (selection.isEmpty()) emptySet() else {
            val visibleIds = base.items.asSequence().map { it.media.mediaStoreId }.toSet()
            selection.intersect(visibleIds)
        }
        base.copy(
            selectedIds = validSelection,
            hasPartialMediaAccess = isPartial,
            isFreeUpInProgress = isFreeUpBusy,
            gridColumns = gridColumns
        )
    }.flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryUiState())

    init {
        viewModelScope.launch(ioDispatcher) {
            runCatching { onBeforeReadDb() }
        }
    }

    fun refreshGallery() {
        viewModelScope.launch {
            runCatching {
                onBeforeReadDb()
                mediaCacheRepo.refresh(force = true)
            }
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

    suspend fun verifyEligibleForDelete(
        candidates: List<LocalMediaItem>,
        maxVerified: Int = Int.MAX_VALUE
    ): List<LocalMediaItem> {
        if (candidates.isEmpty() || maxVerified <= 0) return emptyList()
        return withContext(ioDispatcher) {
            onBeforeReadDb()
            val recordsById = syncItemDao.getByIds(candidates.map { it.mediaStoreId })
                .associateBy { it.mediaStoreId }
            MediaDeleteHelper.verifyItemsBeforeDelete(
                items = candidates,
                recordsById = recordsById,
                liveLookup = { ids -> mediaRepo.loadMediaByIds(ids).associateBy { it.mediaStoreId } },
                contentResolver = contentResolver,
                maxVerified = maxVerified
            )
        }
    }

    fun startFreeUp(rawItems: List<LocalMediaItem>) {
        if (rawItems.isEmpty()) return
        if (freeUpInProgress.value || pendingDeleteIds.isNotEmpty() || BackupProgressBus.isSyncActive()) return

        freeUpInProgress.value = true
        freeUpStartEpoch = authEpochProvider()
        viewModelScope.launch {
            var awaitingUserAction = false
            try {
                val batchCap = MediaDeleteHelper.DELETE_BATCH_LIMIT
                val verified = verifyEligibleForDelete(rawItems, maxVerified = batchCap)
                if (authEpochProvider() != freeUpStartEpoch || BackupProgressBus.isSyncActive()) {
                    return@launch
                }
                if (verified.isEmpty()) {
                    _freeUpEvents.tryEmit(FreeUpEvent.ShowToast(R.string.free_up_no_valid_files))
                    refreshGallery()
                    return@launch
                }

                if (MediaDeleteHelper.requiresSystemDeleteConfirmation()) {
                    if (rawItems.size > MediaDeleteHelper.DELETE_BATCH_LIMIT) {
                        _freeUpEvents.tryEmit(
                            FreeUpEvent.ShowToast(
                                messageResId = R.string.free_up_batch_notice,
                                formatArgs = listOf(verified.size, MediaDeleteHelper.DELETE_BATCH_LIMIT),
                                longDuration = true
                            )
                        )
                    }
                    pendingDeleteIds = verified.map { it.mediaStoreId }
                    runCatching {
                        val sender = MediaDeleteHelper.createDeleteIntentSender(
                            contentResolver,
                            verified.map { it.contentUri }
                        )
                        awaitingUserAction = true
                        _freeUpEvents.emit(FreeUpEvent.LaunchSystemDelete(sender))
                    }.onFailure {
                        awaitingUserAction = false
                        pendingDeleteIds = emptyList()
                        _freeUpEvents.tryEmit(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
                        refreshGallery()
                    }
                } else {
                    val legacyResult = MediaDeleteHelper.deleteLegacy(contentResolver, verified)
                    if (legacyResult.deletedIds.isNotEmpty()) {
                        markLocalDeleted(legacyResult.deletedIds)
                        _freeUpEvents.tryEmit(
                            FreeUpEvent.ShowToast(
                                messageResId = R.string.free_up_deleted_count,
                                formatArgs = listOf(legacyResult.deletedIds.size)
                            )
                        )
                    }
                    if (legacyResult.recoverableItems.isNotEmpty()) {
                        recoverableQueue.clear()
                        recoverableQueue.addAll(legacyResult.recoverableItems)
                        awaitingUserAction = launchNextRecoverable()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                pendingDeleteIds = emptyList()
                _freeUpEvents.tryEmit(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
            } finally {
                if (!awaitingUserAction) {
                    freeUpInProgress.value = false
                }
            }
        }
    }

    fun onSystemDeleteResult(approved: Boolean) {
        val pending = pendingDeleteIds
        pendingDeleteIds = emptyList()
        freeUpInProgress.value = false
        if (approved && pending.isNotEmpty()) {
            markLocalDeleted(pending, showDeletedToast = true)
        }
    }

    fun onSystemDeleteLaunchFailed() {
        pendingDeleteIds = emptyList()
        freeUpInProgress.value = false
        _freeUpEvents.tryEmit(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
        refreshGallery()
    }

    fun onRecoverableDeleteResult(approved: Boolean) {
        val current = activeRecoverableItem
        activeRecoverableItem = null
        viewModelScope.launch {
            try {
                if (approved && current != null && authEpochProvider() == freeUpStartEpoch) {
                    val reVerified = verifyEligibleForDelete(listOf(current.media), maxVerified = 1)
                    if (reVerified.isNotEmpty() && authEpochProvider() == freeUpStartEpoch) {
                        if (MediaDeleteHelper.deleteSingleLegacyUri(contentResolver, current.contentUri)) {
                            markLocalDeleted(listOf(current.mediaStoreId))
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Continue draining remaining recoverable queue
            }
            if (!launchNextRecoverable()) {
                freeUpInProgress.value = false
            }
        }
    }

    fun onRecoverableDeleteLaunchFailed() {
        activeRecoverableItem = null
        _freeUpEvents.tryEmit(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
        viewModelScope.launch {
            if (!launchNextRecoverable()) {
                freeUpInProgress.value = false
            }
        }
    }

    private suspend fun launchNextRecoverable(): Boolean {
        if (authEpochProvider() != freeUpStartEpoch || recoverableQueue.isEmpty()) {
            recoverableQueue.clear()
            activeRecoverableItem = null
            return false
        }
        val next = recoverableQueue.removeFirst()
        activeRecoverableItem = next
        _freeUpEvents.emit(FreeUpEvent.LaunchRecoverableDelete(next.intentSender))
        return true
    }

    fun markLocalDeleted(ids: List<Long>, showDeletedToast: Boolean = false) {
        if (ids.isEmpty()) return
        val requestedSet = ids.toSet()
        selectedIds.value = selectedIds.value - requestedSet
        viewModelScope.launch {
            val actuallyDeleted = try {
                withContext(ioDispatcher) {
                    val stillPresent = mediaRepo.loadMediaByIds(requestedSet)
                        .asSequence()
                        .map { it.mediaStoreId }
                        .toSet()
                    val removed = ids.filter { it !in stillPresent }
                    if (removed.isNotEmpty()) {
                        syncItemDao.markSyncedAsLocalDeleted(removed, System.currentTimeMillis())
                    }
                    removed
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                emptyList()
            }
            if (showDeletedToast && actuallyDeleted.isNotEmpty()) {
                _freeUpEvents.tryEmit(FreeUpEvent.ShowToast(R.string.free_up_deleted_success))
            }
            refreshGallery()
        }
    }

    private companion object {
        const val KEY_PENDING_DELETE_IDS = "pending_delete_ids"
    }
}
