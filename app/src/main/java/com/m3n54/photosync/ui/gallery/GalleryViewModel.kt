package com.m3n54.photosync.ui.gallery

import android.content.ContentResolver
import android.content.IntentSender
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.R
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.local.toGallerySyncRecord
import com.m3n54.photosync.data.media.ContentHasher
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.media.RecoverableDeleteItem
import com.m3n54.photosync.domain.BackupAlbumTarget
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import com.m3n54.photosync.domain.FreeUpVerifier
import com.m3n54.photosync.domain.PendingQueueFilter
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Immutable
data class MediaItemWithStatus(
    val media: LocalMediaItem,
    val status: SyncStatus,
    val errorMessage: String? = null,
    val canDeleteLocal: Boolean = false
)

@Immutable
sealed interface GalleryGridItem {
    @Immutable
    data class DateHeader(val dateLabel: String) : GalleryGridItem
    @Immutable
    data class MediaTile(val entry: MediaItemWithStatus) : GalleryGridItem
}

@Immutable
data class GalleryDateSection(
    val dateLabel: String,
    val items: List<MediaItemWithStatus>
)

data class GalleryUiState(
    val items: List<MediaItemWithStatus> = emptyList(),
    val groupedSections: List<GalleryDateSection> = emptyList(),
    val gridItems: List<GalleryGridItem> = emptyList(),
    val buckets: List<String> = emptyList(),
    val selectedBucket: String? = null,
    val selectedIds: Set<Long> = emptySet(),
    val visibleIdSet: Set<Long> = emptySet(),
    val eligiblePendingIdSet: Set<Long> = emptySet(),
    val pendingBackupIds: List<Long> = emptyList(),
    val freeUpEligibleItems: List<LocalMediaItem> = emptyList(),
    val freeUpEligibleById: Map<Long, LocalMediaItem> = emptyMap(),
    val freeUpBytes: Long = 0L,
    val activePendingBackupIds: List<Long> = emptyList(),
    val activeFreeUpTargets: List<LocalMediaItem> = emptyList(),
    val activeFreeUpBytes: Long = 0L,
    val hasPartialMediaAccess: Boolean = false,
    val isFreeUpInProgress: Boolean = false,
    val isRecoveringHistory: Boolean = false,
    val failedCount: Int = 0,
    val gridColumns: Int = SyncSettings.DEFAULT_GRID_COLUMNS
)

data class AlbumPickerState(
    val albumTitles: List<String> = emptyList(),
    val isLoadingRemote: Boolean = false,
    val remoteError: Boolean = false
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
    private val dayFormatter: DateTimeFormatter = DateTimeFormatter
        .ofPattern("dd MMM yyyy", Locale.forLanguageTag("id-ID"))

    fun merge(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        selectedBucket: String?,
        settings: SyncSettings = SyncSettings()
    ): GalleryUiState = mergeRecords(
        media = media,
        records = records.map { it.toGallerySyncRecord() },
        selectedBucket = selectedBucket,
        settings = settings
    )

    fun mergeRecords(
        media: List<LocalMediaItem>,
        records: List<GallerySyncRecord>,
        selectedBucket: String?,
        settings: SyncSettings = SyncSettings()
    ): GalleryUiState {
        val clampedColumns = settings.galleryGridColumns.coerceIn(
            SyncSettings.MIN_GRID_COLUMNS,
            SyncSettings.MAX_GRID_COLUMNS
        )
        if (media.isEmpty()) {
            return GalleryUiState(gridColumns = clampedColumns)
        }
        val index = DuplicateIndex.fromRecords(records)
        val buckets = MediaStoreRepository.extractBuckets(media)
        val effectiveBucket = if (selectedBucket != null && selectedBucket in buckets) {
            selectedBucket
        } else {
            null
        }

        val globalFailedCount = media.count { item ->
            val record = index.recordsById[item.mediaStoreId]
            record != null &&
                record.status == SyncStatus.FAILED &&
                record.fingerprint == item.fingerprint &&
                !DuplicateChecker.isAlreadySynced(item, index)
        }

        val scopedMedia = if (effectiveBucket == null) {
            media
        } else {
            media.filter { it.bucketName == effectiveBucket }
        }

        val filtered = scopedMedia.map { item ->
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
                DuplicateChecker.isEligibleForFreeUpRecord(item, record)
            MediaItemWithStatus(
                media = item,
                status = status,
                errorMessage = if (status == SyncStatus.FAILED) record?.errorMessage else null,
                canDeleteLocal = canDeleteLocal
            )
        }

        val zone = ZoneId.systemDefault()
        var cachedDayStart = Long.MIN_VALUE
        var cachedDayEnd = Long.MIN_VALUE
        var cachedLabel = ""
        val sectionsMap = LinkedHashMap<String, MutableList<MediaItemWithStatus>>()
        val visibleIdSet = HashSet<Long>(filtered.size)
        val eligiblePendingIdSet = HashSet<Long>()
        val pendingTargets = ArrayList<Long>()
        val freeUpTargets = ArrayList<LocalMediaItem>()
        val freeUpEligibleById = HashMap<Long, LocalMediaItem>()
        var freeUpBytes = 0L

        for (entry in filtered) {
            val id = entry.media.mediaStoreId
            visibleIdSet.add(id)

            val ts = entry.media.dateTakenMillis
            val label = if (ts in cachedDayStart until cachedDayEnd) {
                cachedLabel
            } else {
                val localDate = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
                cachedDayStart = localDate.atStartOfDay(zone).toInstant().toEpochMilli()
                cachedDayEnd = localDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                dayFormatter.format(localDate).also { cachedLabel = it }
            }
            sectionsMap.getOrPut(label) { mutableListOf() }.add(entry)

            val eligibleStatus = entry.status == SyncStatus.PENDING || entry.status == SyncStatus.FAILED
            if (eligibleStatus) {
                eligiblePendingIdSet.add(id)
                val matchesScope = effectiveBucket != null ||
                    PendingQueueFilter.isFolderMonitored(entry.media.bucketName, settings)
                if (matchesScope) {
                    pendingTargets.add(id)
                }
            }
            if (entry.canDeleteLocal) {
                freeUpTargets.add(entry.media)
                freeUpEligibleById[id] = entry.media
                freeUpBytes += entry.media.sizeBytes
            }
        }

        val groupedSections = ArrayList<GalleryDateSection>(sectionsMap.size)
        val gridItems = ArrayList<GalleryGridItem>(filtered.size + sectionsMap.size)
        for ((label, groupItems) in sectionsMap) {
            groupedSections.add(GalleryDateSection(label, groupItems))
            gridItems.add(GalleryGridItem.DateHeader(label))
            for (entry in groupItems) {
                gridItems.add(GalleryGridItem.MediaTile(entry))
            }
        }

        return GalleryUiState(
            items = filtered,
            groupedSections = groupedSections,
            gridItems = gridItems,
            buckets = buckets,
            selectedBucket = effectiveBucket,
            visibleIdSet = visibleIdSet,
            eligiblePendingIdSet = eligiblePendingIdSet,
            pendingBackupIds = pendingTargets,
            freeUpEligibleItems = freeUpTargets,
            freeUpEligibleById = freeUpEligibleById,
            freeUpBytes = freeUpBytes,
            activePendingBackupIds = pendingTargets,
            activeFreeUpTargets = freeUpTargets,
            activeFreeUpBytes = freeUpBytes,
            failedCount = globalFailedCount,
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
    private val progressBus: BackupProgressBus = BackupProgressBus(),
    isSignedInSource: Flow<Boolean> = flowOf(false),
    isRecoveringHistorySource: Flow<Boolean> = flowOf(false),
    private val folderAlbumDao: FolderAlbumDao? = null,
    private val fetchRemoteAppAlbums: (suspend () -> List<RemoteAlbumInfo>)? = null,
    private val onRefreshAuthSession: () -> Unit = {},
    private val onStartBackupAction: (List<Long>, BackupAlbumTarget) -> Boolean = { _, _ -> true },
    private val onStopBackupAction: () -> Unit = {},
    private val authEpochProvider: () -> Long = { 0L },
    private val onBeforeReadDb: suspend () -> Unit = {},
    private val onGuardedDbWrite: suspend (expectedEpoch: Long, block: suspend () -> Unit) -> Unit? = { expectedEpoch, block ->
        if (authEpochProvider() == expectedEpoch) block() else null
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val selectedBucket = MutableStateFlow<String?>(null)
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val partialAccess = MutableStateFlow(false)
    private val freeUpInProgress = MutableStateFlow(false)
    private val albumSyncLoading = MutableStateFlow(false)
    private val albumSyncError = MutableStateFlow(false)
    private val lastUsedCustomAlbum = MutableStateFlow<String?>(null)

    @Volatile
    private var albumRefreshJob: Job? = null

    private val _freeUpEvents = Channel<FreeUpEvent>(Channel.BUFFERED)
    val freeUpEvents: Flow<FreeUpEvent> = _freeUpEvents.receiveAsFlow()

    val syncProgress: StateFlow<SyncProgress> = progressBus.progress

    val isSyncRunning: StateFlow<Boolean> = progressBus.progress
        .map { it.isRunning }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), progressBus.progress.value.isRunning)

    val isSignedIn: StateFlow<Boolean> = isSignedInSource
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val localAlbumTitlesFlow: Flow<List<String>> =
        (folderAlbumDao?.observeAll()?.conflate() ?: flowOf(emptyList()))
            .map { entities ->
                entities.mapNotNull { BackupAlbumTarget.sanitizeAlbumTitle(it.albumTitle) }.distinct()
            }
            .distinctUntilChanged()

    val albumPickerState: StateFlow<AlbumPickerState> = combine(
        localAlbumTitlesFlow,
        lastUsedCustomAlbum,
        albumSyncLoading,
        albumSyncError
    ) { localTitles, lastCustom, isLoading, hasError ->
        val ordered = if (lastCustom != null && lastCustom in localTitles) {
            listOf(lastCustom) + localTitles.filterNot { it == lastCustom }
        } else {
            localTitles
        }
        AlbumPickerState(
            albumTitles = ordered,
            isLoadingRemote = isLoading,
            remoteError = hasError
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AlbumPickerState())

    private val recoverableQueue = ArrayDeque<RecoverableDeleteItem>()
    private var activeRecoverableItem: RecoverableDeleteItem? = null
    private var recoverableDeletedCount: Int = 0
    private var freeUpStartEpoch: Long = 0L

    internal var pendingDeleteIds: List<Long>
        get() = savedStateHandle.get<LongArray>(KEY_PENDING_DELETE_IDS)?.toList().orEmpty()
        private set(value) {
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

    val isFreeUpInProgress: StateFlow<Boolean> = freeUpInProgress.asStateFlow()

    val isRecoveringHistory: StateFlow<Boolean> = isRecoveringHistorySource
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val busyFlagsFlow = combine(
        freeUpInProgress,
        isRecoveringHistorySource.distinctUntilChanged()
    ) { isFreeUpBusy, isRecovering ->
        isFreeUpBusy to isRecovering
    }.distinctUntilChanged()

    private val mergedStateFlow = combine(
        mediaCacheRepo.mediaFlow,
        syncItemDao.observeGalleryRecords().conflate(),
        selectedBucket,
        folderScopeFlow
    ) { media, records, bucket, (monitorAll, monitoredFolders) ->
        GalleryStateMapper.mergeRecords(
            media = media,
            records = records,
            selectedBucket = bucket,
            settings = SyncSettings(
                monitorAllFolders = monitorAll,
                monitoredFolders = monitoredFolders
            )
        )
    }.flowOn(defaultDispatcher)

    val uiState: StateFlow<GalleryUiState> = combine(
        mergedStateFlow,
        selectedIds,
        partialAccess,
        busyFlagsFlow,
        gridColumnsFlow
    ) { base, selection, isPartial, (isFreeUpBusy, isRecovering), gridColumns ->
        val validSelection = if (selection.isEmpty()) emptySet() else {
            selection.filterTo(LinkedHashSet(selection.size)) { it in base.visibleIdSet }
        }
        val activePendingIds = if (validSelection.isEmpty()) {
            base.pendingBackupIds
        } else {
            validSelection.filter { it in base.eligiblePendingIdSet }
        }
        val activeFreeUpTargets = if (validSelection.isEmpty()) {
            base.freeUpEligibleItems
        } else {
            validSelection.mapNotNull { base.freeUpEligibleById[it] }
        }
        val activeFreeUpBytes = if (validSelection.isEmpty()) {
            base.freeUpBytes
        } else {
            activeFreeUpTargets.sumOf { it.sizeBytes }
        }
        base.copy(
            selectedIds = validSelection,
            activePendingBackupIds = activePendingIds,
            activeFreeUpTargets = activeFreeUpTargets,
            activeFreeUpBytes = activeFreeUpBytes,
            hasPartialMediaAccess = isPartial,
            isFreeUpInProgress = isFreeUpBusy,
            isRecoveringHistory = isRecovering,
            gridColumns = gridColumns
        )
    }.flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryUiState())

    init {
        viewModelScope.launch(ioDispatcher) {
            try {
                onBeforeReadDb()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Startup clean will retry on next DB access
            }
        }
        viewModelScope.launch {
            isSignedIn.collect { signedIn ->
                if (!signedIn) {
                    albumRefreshJob?.cancel()
                }
            }
        }
    }

    fun refreshAuthSession() {
        viewModelScope.launch(ioDispatcher) {
            try {
                onRefreshAuthSession()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best effort session refresh
            }
        }
    }

    fun refreshAvailableAlbums() {
        val fetcher = fetchRemoteAppAlbums ?: return
        val dao = folderAlbumDao ?: return
        if (albumRefreshJob?.isActive == true) return

        val startEpoch = authEpochProvider()
        albumSyncLoading.value = true
        albumSyncError.value = false
        albumRefreshJob = viewModelScope.launch(ioDispatcher) {
            try {
                onBeforeReadDb()
                if (authEpochProvider() != startEpoch) return@launch
                val remoteAlbums = fetcher()
                if (authEpochProvider() != startEpoch) return@launch

                val remoteIdsByTitle = LinkedHashMap<String, MutableList<String>>()
                for (album in remoteAlbums) {
                    val title = BackupAlbumTarget.sanitizeAlbumTitle(album.title) ?: continue
                    val id = album.id.trim().takeIf { it.isNotEmpty() } ?: continue
                    remoteIdsByTitle.getOrPut(title) { mutableListOf() }.add(id)
                }
                if (remoteIdsByTitle.isNotEmpty()) {
                    onGuardedDbWrite(startEpoch) {
                        val existingByBucket = dao.getAll().associateBy { it.bucketName }
                        val now = System.currentTimeMillis()
                        val merged = ArrayList<FolderAlbumEntity>(remoteIdsByTitle.size)
                        for ((title, ids) in remoteIdsByTitle) {
                            val existing = existingByBucket[title]
                            val preferredId = existing?.googleAlbumId?.takeIf { it in ids } ?: ids.first()
                            merged.add(
                                FolderAlbumEntity(
                                    bucketName = title,
                                    googleAlbumId = preferredId,
                                    albumTitle = title,
                                    createdAt = existing?.createdAt ?: now
                                )
                            )
                        }
                        if (merged.isNotEmpty()) {
                            dao.upsertAll(merged)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (authEpochProvider() == startEpoch) {
                    albumSyncError.value = true
                }
            } finally {
                albumSyncLoading.value = false
            }
        }
    }

    fun startBackup(
        ids: List<Long>,
        albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder,
        clearCurrentSelection: Boolean = false
    ) {
        if (ids.isEmpty()) return
        if (albumTarget is BackupAlbumTarget.CustomAlbum) {
            lastUsedCustomAlbum.value = BackupAlbumTarget.sanitizeAlbumTitle(albumTarget.title)
        }
        val started = try {
            onStartBackupAction(ids, albumTarget)
        } catch (_: Exception) {
            false
        }
        if (!started) {
            _freeUpEvents.trySend(FreeUpEvent.ShowToast(R.string.sync_start_failed))
            return
        }
        if (clearCurrentSelection) {
            clearSelection()
        }
    }

    fun stopBackup() {
        onStopBackupAction()
    }

    fun refreshGallery() {
        viewModelScope.launch(ioDispatcher) {
            try {
                onBeforeReadDb()
                mediaCacheRepo.refresh(force = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best effort gallery refresh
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

    fun ensureItemVisibleInGallery(mediaStoreId: Long) {
        if (selectedBucket.value != null && mediaStoreId !in uiState.value.visibleIdSet) {
            selectBucket(null)
        }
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
        progressBus.clearSummary()
    }

    private suspend fun verifyEligibleForDelete(
        candidates: List<LocalMediaItem>,
        maxVerified: Int = Int.MAX_VALUE
    ): List<LocalMediaItem> {
        if (candidates.isEmpty() || maxVerified <= 0) return emptyList()
        return withContext(ioDispatcher) {
            onBeforeReadDb()
            val hashBuffer = ByteArray(ContentHasher.BUFFER_SIZE)
            FreeUpVerifier.verifyItemsBeforeDelete(
                items = candidates,
                recordsLookup = { ids ->
                    syncItemDao.getByIds(ids.toList()).associateBy { it.mediaStoreId }
                },
                liveLookup = { ids ->
                    mediaRepo.loadMediaByIds(ids).associateBy { it.mediaStoreId }
                },
                hashContent = { uri, onChunkRead ->
                    ContentHasher.sha256(contentResolver, uri, onChunkRead, hashBuffer)
                },
                maxVerified = maxVerified,
                ioDispatcher = ioDispatcher
            )
        }
    }

    fun startFreeUp(rawItems: List<LocalMediaItem>) {
        if (rawItems.isEmpty()) return
        if (freeUpInProgress.value || pendingDeleteIds.isNotEmpty() || progressBus.isSyncActive()) return

        freeUpInProgress.value = true
        freeUpStartEpoch = authEpochProvider()
        viewModelScope.launch {
            var awaitingUserAction = false
            try {
                val batchCap = MediaDeleteHelper.DELETE_BATCH_LIMIT
                val verified = verifyEligibleForDelete(rawItems, maxVerified = batchCap)
                if (authEpochProvider() != freeUpStartEpoch || progressBus.isSyncActive()) {
                    return@launch
                }
                if (verified.isEmpty()) {
                    _freeUpEvents.trySend(FreeUpEvent.ShowToast(R.string.free_up_no_valid_files))
                    refreshGallery()
                    return@launch
                }

                if (MediaDeleteHelper.requiresSystemDeleteConfirmation()) {
                    if (rawItems.size > MediaDeleteHelper.DELETE_BATCH_LIMIT) {
                        _freeUpEvents.trySend(
                            FreeUpEvent.ShowToast(
                                messageResId = R.string.free_up_batch_notice,
                                formatArgs = listOf(verified.size, MediaDeleteHelper.DELETE_BATCH_LIMIT),
                                longDuration = true
                            )
                        )
                    }
                    pendingDeleteIds = verified.map { it.mediaStoreId }
                    try {
                        val sender = MediaDeleteHelper.createDeleteIntentSender(
                            contentResolver,
                            verified.map { it.contentUri }
                        )
                        awaitingUserAction = true
                        _freeUpEvents.send(FreeUpEvent.LaunchSystemDelete(sender))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        awaitingUserAction = false
                        pendingDeleteIds = emptyList()
                        _freeUpEvents.trySend(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
                        refreshGallery()
                    }
                } else {
                    val legacyResult = MediaDeleteHelper.deleteLegacy(contentResolver, verified)
                    if (legacyResult.deletedIds.isNotEmpty()) {
                        markLocalDeleted(legacyResult.deletedIds)
                        _freeUpEvents.trySend(
                            FreeUpEvent.ShowToast(
                                messageResId = R.string.free_up_deleted_count,
                                formatArgs = listOf(legacyResult.deletedIds.size)
                            )
                        )
                    }
                    if (legacyResult.recoverableItems.isNotEmpty()) {
                        recoverableQueue.clear()
                        recoverableDeletedCount = 0
                        recoverableQueue.addAll(legacyResult.recoverableItems)
                        awaitingUserAction = launchNextRecoverable()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                pendingDeleteIds = emptyList()
                _freeUpEvents.trySend(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
            } finally {
                if (!awaitingUserAction) {
                    freeUpInProgress.value = false
                }
            }
        }
    }

    fun reconcileOrphanedPendingDelete() {
        if (freeUpInProgress.value || pendingDeleteIds.isEmpty()) return
        val orphaned = pendingDeleteIds
        pendingDeleteIds = emptyList()
        markLocalDeleted(orphaned)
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
        _freeUpEvents.trySend(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
        refreshGallery()
    }

    fun onRecoverableDeleteResult(approved: Boolean) {
        val current = activeRecoverableItem
        activeRecoverableItem = null
        if (!approved) {
            recoverableQueue.clear()
            val deletedSoFar = recoverableDeletedCount
            recoverableDeletedCount = 0
            freeUpInProgress.value = false
            if (deletedSoFar > 0) {
                _freeUpEvents.trySend(
                    FreeUpEvent.ShowToast(
                        messageResId = R.string.free_up_deleted_count,
                        formatArgs = listOf(deletedSoFar)
                    )
                )
            }
            return
        }
        viewModelScope.launch {
            try {
                if (current != null && authEpochProvider() == freeUpStartEpoch) {
                    val reVerified = verifyEligibleForDelete(listOf(current.media), maxVerified = 1)
                    if (reVerified.isNotEmpty() && authEpochProvider() == freeUpStartEpoch) {
                        if (MediaDeleteHelper.deleteSingleLegacyUri(contentResolver, reVerified.first())) {
                            recoverableDeletedCount++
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
                val totalDeleted = recoverableDeletedCount
                recoverableDeletedCount = 0
                freeUpInProgress.value = false
                if (totalDeleted > 0) {
                    _freeUpEvents.trySend(
                        FreeUpEvent.ShowToast(
                            messageResId = R.string.free_up_deleted_count,
                            formatArgs = listOf(totalDeleted)
                        )
                    )
                }
            }
        }
    }

    fun onRecoverableDeleteLaunchFailed() {
        activeRecoverableItem = null
        _freeUpEvents.trySend(FreeUpEvent.ShowToast(R.string.free_up_permission_error))
        viewModelScope.launch {
            if (!launchNextRecoverable()) {
                val totalDeleted = recoverableDeletedCount
                recoverableDeletedCount = 0
                freeUpInProgress.value = false
                if (totalDeleted > 0) {
                    _freeUpEvents.trySend(
                        FreeUpEvent.ShowToast(
                            messageResId = R.string.free_up_deleted_count,
                            formatArgs = listOf(totalDeleted)
                        )
                    )
                }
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
        _freeUpEvents.send(FreeUpEvent.LaunchRecoverableDelete(next.intentSender))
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
                _freeUpEvents.trySend(FreeUpEvent.ShowToast(R.string.free_up_deleted_success))
            }
            refreshGallery()
        }
    }

    internal companion object {
        const val KEY_PENDING_DELETE_IDS = "pending_delete_ids"
    }
}
