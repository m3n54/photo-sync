package com.m3n54.photosync.domain

import androidx.compose.runtime.Immutable
import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import java.util.Locale

enum class LargeMediaPreset(val minBytes: Long) {
    MB_5(5L * 1024L * 1024L),
    MB_10(10L * 1024L * 1024L),
    MB_25(25L * 1024L * 1024L),
    MB_50(50L * 1024L * 1024L)
}

enum class FolderSortMode {
    TOTAL_SIZE,
    FREE_UP_SIZE,
    PENDING_COUNT
}

@Immutable
data class StorageItemInsight(
    val media: LocalMediaItem,
    val status: SyncStatus,
    val canDeleteLocal: Boolean,
    val errorMessage: String? = null
)

@Immutable
data class FolderStorageBreakdown(
    val bucketName: String,
    val totalCount: Int,
    val totalBytes: Long,
    val syncedCount: Int,
    val syncedBytes: Long,
    val freeUpItems: List<LocalMediaItem>,
    val freeUpBytes: Long,
    val pendingBackupIds: List<Long>,
    val pendingBytes: Long,
    val failedCount: Int,
    val failedBytes: Long
) {
    val syncedFraction: Float
        get() = if (totalCount <= 0) 0f else (syncedCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
}

@Immutable
data class LargeMediaSummary(
    val items: List<StorageItemInsight> = emptyList(),
    val totalBytes: Long = 0L,
    val freeUpItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val pendingBackupIds: List<Long> = emptyList(),
    val pendingBytes: Long = 0L
)

@Immutable
data class StorageInsights(
    val totalCount: Int = 0,
    val totalBytes: Long = 0L,
    val freeUpItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val syncedUnverifiedCount: Int = 0,
    val syncedUnverifiedBytes: Long = 0L,
    val pendingOnlyCount: Int = 0,
    val pendingOnlyBytes: Long = 0L,
    val uploadingCount: Int = 0,
    val uploadingBytes: Long = 0L,
    val failedItems: List<StorageItemInsight> = emptyList(),
    val failedBytes: Long = 0L,
    val allPendingBackupIds: List<Long> = emptyList(),
    val folderBreakdowns: List<FolderStorageBreakdown> = emptyList(),
    val entriesSortedBySizeDesc: List<StorageItemInsight> = emptyList()
) {
    val totalSyncedCount: Int
        get() = freeUpItems.size + syncedUnverifiedCount

    val totalSyncedBytes: Long
        get() = freeUpBytes + syncedUnverifiedBytes
}

object StorageAnalyzer {

    internal fun resolveStatus(
        item: LocalMediaItem,
        index: DuplicateIndex
    ): Triple<SyncStatus, Boolean, String?> {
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
        val errorMessage = if (status == SyncStatus.FAILED) record?.errorMessage else null
        return Triple(status, canDeleteLocal, errorMessage)
    }

    fun analyze(
        media: List<LocalMediaItem>,
        records: List<GallerySyncRecord>,
        folderSortMode: FolderSortMode = FolderSortMode.TOTAL_SIZE
    ): StorageInsights {
        if (media.isEmpty()) return StorageInsights()

        val index = DuplicateIndex.fromRecords(records)
        var totalBytes = 0L
        val freeUpItems = ArrayList<LocalMediaItem>()
        var freeUpBytes = 0L
        var syncedUnverifiedCount = 0
        var syncedUnverifiedBytes = 0L
        var pendingOnlyCount = 0
        var pendingOnlyBytes = 0L
        var uploadingCount = 0
        var uploadingBytes = 0L
        val failedItems = ArrayList<StorageItemInsight>()
        var failedBytes = 0L
        val allPendingBackupIds = ArrayList<Long>()
        val allEntries = ArrayList<StorageItemInsight>(media.size)

        class FolderAcc(val bucketName: String) {
            var totalCount = 0
            var totalBytes = 0L
            var syncedCount = 0
            var syncedBytes = 0L
            val freeUpItems = ArrayList<LocalMediaItem>()
            var freeUpBytes = 0L
            val pendingBackupIds = ArrayList<Long>()
            var pendingBytes = 0L
            var failedCount = 0
            var failedBytes = 0L
        }

        val folders = LinkedHashMap<String, FolderAcc>()

        for (item in media) {
            val safeSize = item.sizeBytes.coerceAtLeast(0L)
            totalBytes += safeSize

            val (status, canDeleteLocal, errorMessage) = resolveStatus(item, index)
            val entry = StorageItemInsight(
                media = item,
                status = status,
                canDeleteLocal = canDeleteLocal,
                errorMessage = errorMessage
            )
            allEntries.add(entry)

            val acc = folders.getOrPut(item.bucketName) { FolderAcc(item.bucketName) }
            acc.totalCount++
            acc.totalBytes += safeSize

            when {
                status == SyncStatus.SYNCED && canDeleteLocal -> {
                    freeUpItems.add(item)
                    freeUpBytes += safeSize
                    acc.syncedCount++
                    acc.syncedBytes += safeSize
                    acc.freeUpItems.add(item)
                    acc.freeUpBytes += safeSize
                }
                status == SyncStatus.SYNCED -> {
                    syncedUnverifiedCount++
                    syncedUnverifiedBytes += safeSize
                    acc.syncedCount++
                    acc.syncedBytes += safeSize
                }
                status == SyncStatus.FAILED -> {
                    failedItems.add(entry)
                    failedBytes += safeSize
                    allPendingBackupIds.add(item.mediaStoreId)
                    acc.failedCount++
                    acc.failedBytes += safeSize
                    acc.pendingBackupIds.add(item.mediaStoreId)
                    acc.pendingBytes += safeSize
                }
                status == SyncStatus.UPLOADING -> {
                    uploadingCount++
                    uploadingBytes += safeSize
                }
                status == SyncStatus.LOCAL_DELETED -> {
                    // Already marked deleted in Room while awaiting MediaStore refresh; do not count as pending.
                }
                else -> {
                    pendingOnlyCount++
                    pendingOnlyBytes += safeSize
                    allPendingBackupIds.add(item.mediaStoreId)
                    acc.pendingBackupIds.add(item.mediaStoreId)
                    acc.pendingBytes += safeSize
                }
            }
        }

        val unsortedFolders = folders.values.map { acc ->
            FolderStorageBreakdown(
                bucketName = acc.bucketName,
                totalCount = acc.totalCount,
                totalBytes = acc.totalBytes,
                syncedCount = acc.syncedCount,
                syncedBytes = acc.syncedBytes,
                freeUpItems = acc.freeUpItems,
                freeUpBytes = acc.freeUpBytes,
                pendingBackupIds = acc.pendingBackupIds,
                pendingBytes = acc.pendingBytes,
                failedCount = acc.failedCount,
                failedBytes = acc.failedBytes
            )
        }
        val folderBreakdowns = sortFolders(unsortedFolders, folderSortMode)

        val sortedBySize = allEntries.sortedWith(
            compareByDescending<StorageItemInsight> { it.media.sizeBytes.coerceAtLeast(0L) }
                .thenByDescending { it.media.dateTakenMillis }
                .thenBy { it.media.mediaStoreId }
        )

        val sortedFailed = failedItems.sortedWith(
            compareByDescending<StorageItemInsight> { it.media.dateTakenMillis }
                .thenBy { it.media.mediaStoreId }
        )

        return StorageInsights(
            totalCount = media.size,
            totalBytes = totalBytes,
            freeUpItems = freeUpItems,
            freeUpBytes = freeUpBytes,
            syncedUnverifiedCount = syncedUnverifiedCount,
            syncedUnverifiedBytes = syncedUnverifiedBytes,
            pendingOnlyCount = pendingOnlyCount,
            pendingOnlyBytes = pendingOnlyBytes,
            uploadingCount = uploadingCount,
            uploadingBytes = uploadingBytes,
            failedItems = sortedFailed,
            failedBytes = failedBytes,
            allPendingBackupIds = allPendingBackupIds,
            folderBreakdowns = folderBreakdowns,
            entriesSortedBySizeDesc = sortedBySize
        )
    }

    fun sortFolders(
        folders: List<FolderStorageBreakdown>,
        folderSortMode: FolderSortMode
    ): List<FolderStorageBreakdown> {
        val folderComparator = when (folderSortMode) {
            FolderSortMode.TOTAL_SIZE -> compareByDescending<FolderStorageBreakdown> { it.totalBytes }
                .thenByDescending { it.totalCount }
                .thenBy { it.bucketName.lowercase(Locale.ROOT) }
            FolderSortMode.FREE_UP_SIZE -> compareByDescending<FolderStorageBreakdown> { it.freeUpBytes }
                .thenByDescending { it.freeUpItems.size }
                .thenByDescending { it.totalBytes }
                .thenBy { it.bucketName.lowercase(Locale.ROOT) }
            FolderSortMode.PENDING_COUNT -> compareByDescending<FolderStorageBreakdown> { it.pendingBackupIds.size }
                .thenByDescending { it.pendingBytes }
                .thenByDescending { it.totalBytes }
                .thenBy { it.bucketName.lowercase(Locale.ROOT) }
        }
        return folders.sortedWith(folderComparator)
    }

    fun filterLargeItems(
        insights: StorageInsights,
        preset: LargeMediaPreset,
        videosOnly: Boolean
    ): LargeMediaSummary {
        val minBytes = preset.minBytes
        val matched = ArrayList<StorageItemInsight>()
        var totalBytes = 0L
        val freeUpItems = ArrayList<LocalMediaItem>()
        var freeUpBytes = 0L
        val pendingBackupIds = ArrayList<Long>()
        var pendingBytes = 0L

        for (entry in insights.entriesSortedBySizeDesc) {
            val size = entry.media.sizeBytes.coerceAtLeast(0L)
            if (size < minBytes) break
            if (videosOnly && !entry.media.isVideo) continue

            matched.add(entry)
            totalBytes += size
            if (entry.canDeleteLocal) {
                freeUpItems.add(entry.media)
                freeUpBytes += size
            } else if (entry.status == SyncStatus.PENDING || entry.status == SyncStatus.FAILED) {
                pendingBackupIds.add(entry.media.mediaStoreId)
                pendingBytes += size
            }
        }

        return LargeMediaSummary(
            items = matched,
            totalBytes = totalBytes,
            freeUpItems = freeUpItems,
            freeUpBytes = freeUpBytes,
            pendingBackupIds = pendingBackupIds,
            pendingBytes = pendingBytes
        )
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val locale = Locale.forLanguageTag("id-ID")
        return when {
            safe >= 1024L * 1024L * 1024L ->
                String.format(locale, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L ->
                String.format(locale, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L ->
                String.format(locale, "%.0f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }
}
