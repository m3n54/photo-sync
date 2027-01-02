package com.m3n54.photosync.ui.storage

import android.content.ContentResolver
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.ContentHasher
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.domain.DuplicateMediaScanner
import com.m3n54.photosync.domain.DuplicateScanProgress
import com.m3n54.photosync.domain.DuplicateScanSummary
import com.m3n54.photosync.domain.FolderSortMode
import com.m3n54.photosync.domain.LargeMediaPreset
import com.m3n54.photosync.domain.LargeMediaSummary
import com.m3n54.photosync.domain.RawDuplicateScanResult
import com.m3n54.photosync.domain.StorageAnalyzer
import com.m3n54.photosync.domain.StorageInsights
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

enum class StorageTab {
    OVERVIEW,
    LARGE_FILES,
    DUPLICATES,
    FAILED
}

@Immutable
sealed interface DuplicateScanUiState {
    data object Idle : DuplicateScanUiState

    @Immutable
    data class Scanning(
        val scannedCount: Int,
        val totalCandidates: Int
    ) : DuplicateScanUiState

    @Immutable
    data class Completed(
        val summary: DuplicateScanSummary,
        val hasNewerMediaSinceScan: Boolean
    ) : DuplicateScanUiState

    @Immutable
    data class Error(val message: String?) : DuplicateScanUiState
}

@Immutable
data class StorageManagerUiState(
    val selectedTab: StorageTab = StorageTab.OVERVIEW,
    val folderSortMode: FolderSortMode = FolderSortMode.TOTAL_SIZE,
    val largeMediaPreset: LargeMediaPreset = LargeMediaPreset.MB_10,
    val largeVideosOnly: Boolean = false,
    val insights: StorageInsights = StorageInsights(),
    val largeSummary: LargeMediaSummary = LargeMediaSummary(),
    val sizeCollisionCandidateCount: Int = 0,
    val duplicateScanState: DuplicateScanUiState = DuplicateScanUiState.Idle,
    val isRefreshing: Boolean = false
)

class StorageManagerViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val syncItemDao: SyncItemDao,
    private val mediaCacheRepo: MediaCacheRepository,
    private val contentResolver: ContentResolver,
    authSessionChangeSource: Flow<Any?> = flowOf(null),
    private val authEpochProvider: () -> Long = { 0L },
    private val onBeforeReadDb: suspend () -> Unit = {},
    private val onGuardedDbWrite: suspend (expectedEpoch: Long, block: suspend () -> Unit) -> Unit = { expectedEpoch, block ->
        if (authEpochProvider() == expectedEpoch) block()
    },
    private val hashContentFactory: () -> (suspend (Uri, () -> Unit) -> String) = {
        val buffer = ByteArray(ContentHasher.BUFFER_SIZE)
        val hasher: suspend (Uri, () -> Unit) -> String = { uri, onChunkRead ->
            ContentHasher.sha256(contentResolver, uri, onChunkRead, buffer)
        }
        hasher
    },
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private sealed interface RawScanHolder {
        data object Idle : RawScanHolder
        data class Scanning(val progress: DuplicateScanProgress) : RawScanHolder
        data class Completed(
            val raw: RawDuplicateScanResult,
            val scannedMediaIds: Set<Long>,
            val authEpoch: Long
        ) : RawScanHolder
        data class Error(val message: String?) : RawScanHolder
    }

    private val selectedTab = MutableStateFlow(
        savedStateHandle.get<String>(KEY_SELECTED_TAB)
            ?.let { name -> StorageTab.entries.firstOrNull { it.name == name } }
            ?: StorageTab.OVERVIEW
    )
    private val folderSortMode = MutableStateFlow(
        savedStateHandle.get<String>(KEY_FOLDER_SORT_MODE)
            ?.let { name -> FolderSortMode.entries.firstOrNull { it.name == name } }
            ?: FolderSortMode.TOTAL_SIZE
    )
    private val largeMediaPreset = MutableStateFlow(
        savedStateHandle.get<String>(KEY_LARGE_PRESET)
            ?.let { name -> LargeMediaPreset.entries.firstOrNull { it.name == name } }
            ?: LargeMediaPreset.MB_10
    )
    private val largeVideosOnly = MutableStateFlow(
        savedStateHandle.get<Boolean>(KEY_LARGE_VIDEOS_ONLY) ?: false
    )
    private val rawScanHolder = MutableStateFlow<RawScanHolder>(RawScanHolder.Idle)
    private val isRefreshing = MutableStateFlow(false)

    private val scanGeneration = AtomicLong(0L)
    private var duplicateScanJob: Job? = null
    private var refreshJob: Job? = null
    private var lastCompletedScan: RawScanHolder.Completed? = null

    private data class CoreMediaAnalysis(
        val media: List<LocalMediaItem>,
        val records: List<GallerySyncRecord>,
        val insights: StorageInsights,
        val candidateCount: Int
    )

    // Stage 1: Heavy O(N) analysis runs ONLY when local media or Room sync records change.
    private val coreAnalysisFlow = combine(
        mediaCacheRepo.mediaFlow,
        syncItemDao.observeGalleryRecords().conflate()
    ) { media, records ->
        CoreMediaAnalysis(
            media = media,
            records = records,
            insights = StorageAnalyzer.analyze(media, records, FolderSortMode.TOTAL_SIZE),
            candidateCount = DuplicateMediaScanner.findSizeCollisionCandidates(media).size
        )
    }.flowOn(defaultDispatcher)

    // Stage 2a: Re-sort folders only when folderSortMode or coreAnalysis changes.
    private val insightsWithSortedFoldersFlow = combine(
        coreAnalysisFlow,
        folderSortMode
    ) { core, sortMode ->
        val sortedInsights = if (sortMode == FolderSortMode.TOTAL_SIZE) {
            core.insights
        } else {
            core.insights.copy(
                folderBreakdowns = StorageAnalyzer.sortFolders(core.insights.folderBreakdowns, sortMode)
            )
        }
        Triple(sortedInsights, sortMode, core.candidateCount)
    }.flowOn(defaultDispatcher)

    // Stage 2b: Filter large media only when preset, videosOnly, or coreAnalysis changes.
    private val largeSummaryFlow = combine(
        coreAnalysisFlow,
        largeMediaPreset,
        largeVideosOnly
    ) { core, preset, videosOnly ->
        Triple(
            StorageAnalyzer.filterLargeItems(core.insights, preset, videosOnly),
            preset,
            videosOnly
        )
    }.flowOn(defaultDispatcher)

    // Stage 2c: Project duplicate groups only when coreAnalysis or rawScanHolder changes (never on tab/sort/refresh).
    private val duplicateStateFlow = combine(
        coreAnalysisFlow,
        rawScanHolder
    ) { core, scanHolder ->
        when (scanHolder) {
            RawScanHolder.Idle -> DuplicateScanUiState.Idle
            is RawScanHolder.Scanning -> DuplicateScanUiState.Scanning(
                scannedCount = scanHolder.progress.scannedCount,
                totalCandidates = scanHolder.progress.totalCandidates
            )
            is RawScanHolder.Completed -> {
                val summary = DuplicateMediaScanner.buildSummary(
                    raw = scanHolder.raw,
                    liveMedia = core.media,
                    liveRecords = core.records
                )
                val hasNewerMedia = core.media.any { it.mediaStoreId !in scanHolder.scannedMediaIds }
                DuplicateScanUiState.Completed(
                    summary = summary,
                    hasNewerMediaSinceScan = hasNewerMedia
                )
            }
            is RawScanHolder.Error -> DuplicateScanUiState.Error(scanHolder.message)
        }
    }.flowOn(defaultDispatcher)

    val uiState: StateFlow<StorageManagerUiState> = combine(
        insightsWithSortedFoldersFlow,
        largeSummaryFlow,
        duplicateStateFlow,
        selectedTab,
        isRefreshing
    ) { (insights, sortMode, candidateCount), (largeSummary, preset, videosOnly), duplicateState, tab, refreshing ->
        StorageManagerUiState(
            selectedTab = tab,
            folderSortMode = sortMode,
            largeMediaPreset = preset,
            largeVideosOnly = videosOnly,
            insights = insights,
            largeSummary = largeSummary,
            sizeCollisionCandidateCount = candidateCount,
            duplicateScanState = duplicateState,
            isRefreshing = refreshing
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = StorageManagerUiState(
            selectedTab = selectedTab.value,
            folderSortMode = folderSortMode.value,
            largeMediaPreset = largeMediaPreset.value,
            largeVideosOnly = largeVideosOnly.value
        )
    )

    init {
        viewModelScope.launch {
            var lastEpoch = authEpochProvider()
            authSessionChangeSource.distinctUntilChanged().collect {
                val currentEpoch = authEpochProvider()
                if (currentEpoch != lastEpoch) {
                    lastEpoch = currentEpoch
                    invalidateScanForAccountTransition()
                }
            }
        }
    }

    private fun invalidateScanForAccountTransition() {
        scanGeneration.incrementAndGet()
        duplicateScanJob?.cancel()
        duplicateScanJob = null
        lastCompletedScan = null
        rawScanHolder.value = RawScanHolder.Idle
    }

    fun selectTab(tab: StorageTab) {
        selectedTab.value = tab
        savedStateHandle[KEY_SELECTED_TAB] = tab.name
    }

    fun setFolderSortMode(mode: FolderSortMode) {
        folderSortMode.value = mode
        savedStateHandle[KEY_FOLDER_SORT_MODE] = mode.name
    }

    fun setLargeMediaPreset(preset: LargeMediaPreset) {
        largeMediaPreset.value = preset
        savedStateHandle[KEY_LARGE_PRESET] = preset.name
    }

    fun setLargeVideosOnly(videosOnly: Boolean) {
        largeVideosOnly.value = videosOnly
        savedStateHandle[KEY_LARGE_VIDEOS_ONLY] = videosOnly
    }

    fun refreshMedia() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            isRefreshing.value = true
            try {
                withContext(ioDispatcher) {
                    onBeforeReadDb()
                    mediaCacheRepo.refresh(force = true)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Keep last loaded snapshot on transient MediaStore read error
            } finally {
                isRefreshing.value = false
            }
        }
    }

    fun startDuplicateScan() {
        if (duplicateScanJob?.isActive == true) return
        val myGen = scanGeneration.incrementAndGet()
        duplicateScanJob = viewModelScope.launch {
            val startEpoch = authEpochProvider()
            try {
                val snapshot = withContext(ioDispatcher) {
                    onBeforeReadDb()
                    val existing = mediaCacheRepo.mediaFlow.value
                    if (existing.isEmpty()) mediaCacheRepo.refresh(force = true) else existing
                }
                if (scanGeneration.get() != myGen || authEpochProvider() != startEpoch) return@launch
                val totalCandidates = DuplicateMediaScanner.findSizeCollisionCandidates(snapshot).size
                rawScanHolder.value = RawScanHolder.Scanning(
                    DuplicateScanProgress(scannedCount = 0, totalCandidates = totalCandidates)
                )
                val hashFn = hashContentFactory()
                val raw = DuplicateMediaScanner.scanRaw(
                    media = snapshot,
                    hashContent = hashFn,
                    onProgress = { progress ->
                        if (scanGeneration.get() == myGen && authEpochProvider() == startEpoch) {
                            rawScanHolder.value = RawScanHolder.Scanning(progress)
                        }
                    },
                    ioDispatcher = ioDispatcher
                )
                if (scanGeneration.get() != myGen || authEpochProvider() != startEpoch) return@launch
                val completed = RawScanHolder.Completed(
                    raw = raw,
                    scannedMediaIds = snapshot.mapTo(HashSet(snapshot.size)) { it.mediaStoreId },
                    authEpoch = startEpoch
                )
                lastCompletedScan = completed
                rawScanHolder.value = completed
            } catch (ce: CancellationException) {
                if (scanGeneration.get() == myGen) {
                    rawScanHolder.value = lastCompletedScan ?: RawScanHolder.Idle
                }
                throw ce
            } catch (err: Exception) {
                if (scanGeneration.get() == myGen) {
                    rawScanHolder.value = RawScanHolder.Error(err.message)
                }
            }
        }
    }

    fun cancelDuplicateScan() {
        scanGeneration.incrementAndGet()
        val job = duplicateScanJob
        duplicateScanJob = null
        job?.cancel()
        rawScanHolder.value = lastCompletedScan ?: RawScanHolder.Idle
    }

    /**
     * Prepares redundant duplicate copies for Free Up Space by adopting the verified Google Photos
     * backup proof (`googleMediaItemId` + matching `contentSha256`) from an intact byte-identical
     * sibling copy in the same group. Writes are strictly guarded by [onGuardedDbWrite] and actual
     * file deletion still re-hashes every file live inside `FreeUpVerifier`.
     */
    fun prepareForFreeUp(
        items: List<LocalMediaItem>,
        onReady: (List<LocalMediaItem>) -> Unit
    ) {
        if (items.isEmpty()) return
        val completed = uiState.value.duplicateScanState as? DuplicateScanUiState.Completed
        if (completed == null) {
            onReady(items)
            return
        }
        val proofByItemId = HashMap<Long, Pair<LocalMediaItem, com.m3n54.photosync.domain.VerifiedDuplicateBackupProof>>()
        for (group in completed.summary.groups) {
            val proof = group.verifiedCloudProof ?: continue
            for (copy in group.copies) {
                if (!copy.isPrimaryKeep && copy.canDeleteLocal) {
                    proofByItemId[copy.media.mediaStoreId] = copy.media to proof
                }
            }
        }
        val itemsToAdopt = items.mapNotNull { item -> proofByItemId[item.mediaStoreId] }
        if (itemsToAdopt.isEmpty()) {
            onReady(items)
            return
        }
        viewModelScope.launch {
            val startEpoch = authEpochProvider()
            try {
                withContext(ioDispatcher) {
                    onBeforeReadDb()
                    if (authEpochProvider() != startEpoch) return@withContext
                    val existingById = syncItemDao.getByIds(itemsToAdopt.map { it.first.mediaStoreId })
                        .associateBy { it.mediaStoreId }
                    val now = nowMillis()
                    val rowsToUpsert = itemsToAdopt.mapNotNull { (media, proof) ->
                        val existing = existingById[media.mediaStoreId]
                        val alreadyVerified = existing != null &&
                            existing.status == SyncStatus.SYNCED &&
                            existing.fingerprint == media.fingerprint &&
                            !existing.googleMediaItemId.isNullOrBlank() &&
                            existing.contentSha256 == proof.contentSha256
                        if (alreadyVerified) return@mapNotNull null
                        SyncedItemEntity(
                            mediaStoreId = media.mediaStoreId,
                            fingerprint = media.fingerprint,
                            bucketName = media.bucketName,
                            mimeType = media.mimeType,
                            sizeBytes = media.sizeBytes,
                            status = SyncStatus.SYNCED,
                            googleMediaItemId = proof.googleMediaItemId,
                            googleAlbumId = existing?.googleAlbumId,
                            errorMessage = null,
                            updatedAt = now,
                            contentSha256 = proof.contentSha256
                        )
                    }
                    if (rowsToUpsert.isNotEmpty()) {
                        onGuardedDbWrite(startEpoch) {
                            syncItemDao.upsertAll(rowsToUpsert)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Fall through to FreeUpVerifier which will fail closed for any unverified items.
            }
            onReady(items)
        }
    }

    companion object {
        private const val KEY_SELECTED_TAB = "storage_selected_tab"
        private const val KEY_FOLDER_SORT_MODE = "storage_folder_sort_mode"
        private const val KEY_LARGE_PRESET = "storage_large_preset"
        private const val KEY_LARGE_VIDEOS_ONLY = "storage_large_videos_only"
    }
}
